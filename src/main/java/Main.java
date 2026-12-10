import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionTool;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.core.JsonValue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {
    static LSPClient lsp = null;
    static JsonNode lspConfig = null;
    static Map<String, Integer> docVersions = new HashMap<>();
    static int notifCursor = 0;
    static Map<String, Set<String>> shownDiagnostics = new HashMap<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"-p".equals(args[0])) {
            System.err.println("Usage: program -p <prompt>");
            System.exit(1);
        }

        String prompt = args[1];

        String apiKey = System.getenv("OPENROUTER_API_KEY");
        String baseUrl = System.getenv("OPENROUTER_BASE_URL");
        if (baseUrl == null || baseUrl.isEmpty()) {
            baseUrl = "https://openrouter.ai/api/v1";
        }

        if (apiKey == null || apiKey.isEmpty()) {
            throw new RuntimeException("OPENROUTER_API_KEY is not set");
        }

        OpenAIClient client = OpenAIOkHttpClient.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .build();

        if (System.getenv("CODECRAFTERS_LSP_URL") != null) {
            lsp = new LSPClient();
            String config = lsp.call("configuration", "{}");
            lspConfig = new ObjectMapper().readTree(config);
            System.err.println("LSP client connected");
        }

        ChatCompletionCreateParams.Builder paramsBuilder = newBuilder(true);
        if (lsp != null) {
            paramsBuilder.addSystemMessage(
                    "Tool results may end with a <new-diagnostics> block from the language server. "
                            + "These are problems in the current code, including files you did not edit. "
                            + "Fix them with Write before finishing.");
        }

        StringBuilder skills = new StringBuilder();
        Path skillsDir = Path.of(".claude/skills");
        if (Files.isDirectory(skillsDir)) {
            List<Path> skillDirs;
            try (var s = Files.list(skillsDir)) {
                skillDirs = s.filter(Files::isDirectory).sorted().toList();
            }
            for (Path dir : skillDirs) {
                String description = "";
                for (String line : Files.readAllLines(dir.resolve("SKILL.md"))) {
                    if (line.startsWith("description:")) {
                        description = line.substring("description:".length()).trim();
                    }
                }
                skills.append("- ").append(dir.getFileName()).append(": ").append(description).append("\n");
            }
        }
        String skillsPrompt = "You have access to the following skills:\n\n" + skills
                + "\nIf a skill matches the user's request, call the Skill tool with its name\n"
                + "and follow the instructions it returns.";
        if (skills.length() > 0) {
            paramsBuilder.addSystemMessage(skillsPrompt);
        }

        List<String> userMessages = new ArrayList<>();
        if (prompt.startsWith("/")) {
            String[] words = prompt.trim().split("\\s+");
            List<String> skillNames = new ArrayList<>();
            int k = 0;
            while (k < words.length) {
                String w = words[k];
                if (w.startsWith("/")
                        && Files.exists(Path.of(".claude/skills", w.substring(1), "SKILL.md"))) {
                    skillNames.add(w.substring(1));
                    k++;
                } else {
                    break;
                }
            }
            String argsString = String.join(" ", Arrays.copyOfRange(words, k, words.length));
            String[] argv = argsString.isEmpty() ? new String[0] : argsString.split("\\s+");
            System.err.println("skills: " + skillNames + " | args: " + argsString);

            for (String skillName : skillNames) {
                List<String> lines = Files.readAllLines(Path.of(".claude/skills", skillName, "SKILL.md"));
                int dashCount = 0;
                int bodyStart = 0;
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).trim().equals("---")) {
                        dashCount++;
                        if (dashCount == 2) {
                            bodyStart = i + 1;
                            break;
                        }
                    }
                }
                String body = String.join("\n", lines.subList(bodyStart, lines.size())).trim();
                Matcher m = Pattern
                        .compile("\\$ARGUMENTS\\[(\\d+)\\]|\\$ARGUMENTS|\\$(\\d+)")
                        .matcher(body);
                body = m.replaceAll(r -> {
                    String idx = r.group(1) != null ? r.group(1) : r.group(2);
                    if (idx == null) {
                        return Matcher.quoteReplacement(argsString);
                    }
                    int n = Integer.parseInt(idx);
                    return Matcher.quoteReplacement(n < argv.length ? argv[n] : "");
                });
                String header = "Skill: " + skillName + " (located at .claude/skills/" + skillName + ")\n"
                        + "Paths in the instructions below are relative to that folder.\n\n";
                userMessages.add(header + body);
            }
        }
        if (userMessages.isEmpty()) {
            userMessages.add(prompt);
        }
        for (String msg : userMessages) {
            paramsBuilder.addUserMessage(msg);
        }

        System.err.println("Logs from your program will appear here!");
        String answer = runAgent(client, paramsBuilder);
        System.out.print(answer);
    }

    static String runAgent(OpenAIClient client, ChatCompletionCreateParams.Builder paramsBuilder) throws Exception {
        for (int i = 0; i < 30; i++) {
            ChatCompletion response = client.chat().completions().create(paramsBuilder.build());

            if (response.choices().isEmpty()) {
                throw new RuntimeException("no choices in response");
            }

            var message = response.choices().get(0).message();
            System.err.println(message);
            paramsBuilder.addMessage(message);

            if (message.toolCalls().isPresent()) {
                var calls = message.toolCalls().get();
                for (int t = 0; t < calls.size(); t++) {
                    var toolCall = calls.get(t);
                    String name = toolCall.function().name();
                    String arguments = toolCall.function().arguments();
                    JsonNode node = new ObjectMapper().readTree(arguments);

                    String result;
                    if (name.equals("Read")) {
                        result = Files.readString(Path.of(node.get("file_path").asText()));
                    } else if (name.equals("Write")) {
                        Path path = Path.of(node.get("file_path").asText());
                        Files.writeString(path, node.get("content").asText());
                        syncAfterWrite(path.toAbsolutePath().normalize());
                        result = "Wrote to " + path;
                    } else if (name.equals("Bash")) {
                        ProcessBuilder pb = new ProcessBuilder("bash", "-c", node.get("command").asText());
                        pb.redirectErrorStream(true);
                        Process process = pb.start();
                        String output = new String(process.getInputStream().readAllBytes());
                        int exitCode = process.waitFor();
                        result = output + "exit code = " + exitCode;
                    } else if (name.equals("Skill")) {
                        String skillName = node.get("name").asText();
                        Path skillFile = Path.of(".claude/skills", skillName, "SKILL.md");
                        if (!Files.exists(skillFile)) {
                            result = "unknown skill: " + skillName;
                        } else {
                            List<String> lines = Files.readAllLines(skillFile);
                            int dashCount = 0;
                            int bodyStart = 0;
                            for (int j = 0; j < lines.size(); j++) {
                                if (lines.get(j).trim().equals("---")) {
                                    dashCount++;
                                    if (dashCount == 2) {
                                        bodyStart = j + 1;
                                        break;
                                    }
                                }
                            }
                            String body = String.join("\n", lines.subList(bodyStart, lines.size())).trim();
                            String header = "Skill: " + skillName + " (located at .claude/skills/" + skillName + ")\n"
                                    + "Paths in the instructions below are relative to that folder.\n\n";

                            boolean fork = false;
                            for (String line : lines.subList(0, bodyStart)) {
                                if (line.trim().equals("context: fork")) {
                                    fork = true;
                                }
                            }

                            if (fork) {
                                ChatCompletionCreateParams.Builder sub = newBuilder(false);
                                sub.addUserMessage(header + body);
                                String subAnswer = runAgent(client, sub);
                                result = "Skill " + skillName + " ran in a separate context and returned: " + subAnswer;
                            } else {
                                result = header + body;
                            }
                        }
                    } else if (name.equals("LSP")) {
                        result = lspTool(node);
                    } else {
                        result = "unknown tool: " + name;
                    }

                    if (t == calls.size() - 1) {
                        result += collectDiagnostics();
                    }

                    paramsBuilder.addMessage(ChatCompletionToolMessageParam.builder()
                            .toolCallId(toolCall.id())
                            .content(result)
                            .build());
                }
            } else {
                return message.content().orElse("");
            }
        }
        return "";
    }

    static String languageIdFor(Path absPath) {
        String fileName = absPath.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return null;
        }
        JsonNode lang = lspConfig.get("extensionToLanguage").get(fileName.substring(dot));
        return lang == null ? null : lang.asText();
    }

    static String openDocument(Path absPath) throws Exception {
        String uri = absPath.toUri().toString();
        if (!docVersions.containsKey(uri)) {
            ObjectMapper mapper = new ObjectMapper();
            var open = mapper.createObjectNode();
            open.put("method", "textDocument/didOpen");
            var doc = open.putObject("params").putObject("textDocument");
            doc.put("uri", uri);
            doc.put("languageId", languageIdFor(absPath));
            doc.put("version", 1);
            doc.put("text", Files.readString(absPath));

            lsp.call("notify", mapper.writeValueAsString(open));
            docVersions.put(uri, 1);
        }
        return uri;
    }

    static void syncAfterWrite(Path absPath) throws Exception {
        if (lsp == null || languageIdFor(absPath) == null) {
            return;
        }
        String uri = absPath.toUri().toString();
        if (!docVersions.containsKey(uri)) {
            openDocument(absPath);
            return;
        }
        int next = docVersions.get(uri) + 1;
        ObjectMapper mapper = new ObjectMapper();
        var change = mapper.createObjectNode();
        change.put("method", "textDocument/didChange");
        var params = change.putObject("params");
        var doc = params.putObject("textDocument");
        doc.put("uri", uri);
        doc.put("version", next);
        params.putArray("contentChanges").addObject().put("text", Files.readString(absPath));

        lsp.call("notify", mapper.writeValueAsString(change));
        docVersions.put(uri, next);
    }

    static String collectDiagnostics() throws Exception {
        if(lsp == null) {
            return "";
        }

        ObjectMapper mapper = new ObjectMapper();
        var q = mapper.createObjectNode();

        q.put("after", notifCursor);
        q.put("timeoutMs", 0);
        JsonNode resp = mapper.readTree(lsp.call("notifications", mapper.writeValueAsString(q)));
        System.err.println("notifications: " + resp);
        notifCursor = resp.get("cursor").asInt();

        Map<String, List<String>> fresh = new LinkedHashMap<>();
        for(JsonNode n : resp.get("notifications")){
            if (!n.get("method").asText().equals("textDocument/publishDiagnostics")){
                continue;
            }

            JsonNode params = n.get("params");
            String uri = params.get("uri").asText();
            JsonNode ver = params.get("version");

            if(ver !=  null && !ver.isNull()){
                Integer current = docVersions.get(uri);
                if(current == null || current != ver.asInt()){
                    continue;
                }
            }

            Set<String> previous = shownDiagnostics.getOrDefault(uri, new HashSet<>());
            Set<String> now = new HashSet<>();

            for (JsonNode d : params.get("diagnostics")) {
                int l = d.get("range").get("start").get("line").asInt() + 1;
                int c = d.get("range").get("start").get("character").asInt() + 1;
                String line = "[Line " + l + ":" + c + "] " + d.get("message").asText();
                now.add(line);
                if (!previous.contains(line)) {                                        // (4)
                    fresh.computeIfAbsent(relPath(uri), k -> new ArrayList<>()).add(line);
                }
            }
            shownDiagnostics.put(uri, now);
        }

        if(fresh.isEmpty()){
            return "";
        }

        StringBuilder sb = new StringBuilder("\n\n<new-diagnostics>The following new diagnostic issues were detected:\n");
        for (var e : fresh.entrySet()) {
            sb.append("\n").append(e.getKey()).append(":\n");
            for (String line : e.getValue()) {
                sb.append("  ").append(line).append("\n");
            }
        }
        sb.append("</new-diagnostics>");
        return sb.toString();
    }

    static String relPath(String uri) {
        return Path.of("").toAbsolutePath().relativize(Path.of(URI.create(uri))).toString();
    }

    static String lspTool(JsonNode args) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String operation = args.get("operation").asText();
        Path absPath = Path.of(args.get("filePath").asText()).toAbsolutePath().normalize();
        int line = args.get("line").asInt();
        int character = args.get("character").asInt();

        String uri = openDocument(absPath);

        var req = mapper.createObjectNode();
        var params = req.putObject("params");
        params.putObject("textDocument").put("uri", uri);
        var pos = params.putObject("position");
        pos.put("line", line - 1);
        pos.put("character", character - 1);

        if (operation.equals("findReferences")) {
            req.put("method", "textDocument/references");
            params.putObject("context").put("includeDeclaration", true);

            String response = lsp.call("request", mapper.writeValueAsString(req));
            System.err.println("references response: " + response);
            JsonNode arr = mapper.readTree(response);

            if (arr.size() == 0) {
                return "No references found";
            }

            Map<String, List<String>> byFile = new LinkedHashMap<>();
            for (JsonNode loc : arr) {
                String file = relPath(loc.get("uri").asText());
                int l = loc.get("range").get("start").get("line").asInt() + 1;
                int c = loc.get("range").get("start").get("character").asInt() + 1;
                byFile.computeIfAbsent(file, key -> new ArrayList<>()).add("Line " + l + ":" + c);
            }

            StringBuilder sb = new StringBuilder();
            sb.append("Found ").append(arr.size()).append(" references across ")
                    .append(byFile.size()).append(" files:\n");
            for (var entry : byFile.entrySet()) {
                sb.append("\n").append(entry.getKey()).append(":\n");
                for (String loc : entry.getValue()) {
                    sb.append("  ").append(loc).append("\n");
                }
            }
            return sb.toString();
        }

        req.put("method", "textDocument/definition");
        String response = lsp.call("request", mapper.writeValueAsString(req));
        System.err.println("definition response: " + response);
        JsonNode def = mapper.readTree(response);
        int defLine = def.get("range").get("start").get("line").asInt() + 1;
        int defChar = def.get("range").get("start").get("character").asInt() + 1;
        return "Defined in " + relPath(def.get("uri").asText()) + ":" + defLine + ":" + defChar;
    }

    static ChatCompletionCreateParams.Builder newBuilder(boolean withSkill) {
        ChatCompletionCreateParams.Builder b = ChatCompletionCreateParams.builder()
                .model("anthropic/claude-haiku-4.5");
        b.addTool(ChatCompletionTool.builder()
                .type(JsonValue.from("function"))
                .function(FunctionDefinition.builder()
                        .name("Read")
                        .description("Read and return the contents of a file")
                        .parameters(FunctionParameters.builder()
                                .putAdditionalProperty("type", JsonValue.from("object"))
                                .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                        "file_path", Map.of("type", "string", "description", "The path to the file to read"))))
                                .putAdditionalProperty("required", JsonValue.from(List.of("file_path")))
                                .build())
                        .build())
                .build());
        b.addTool(ChatCompletionTool.builder()
                .type(JsonValue.from("function"))
                .function(FunctionDefinition.builder()
                        .name("Write")
                        .description("Write content to a file. Use this for every file edit.")
                        .parameters(FunctionParameters.builder()
                                .putAdditionalProperty("type", JsonValue.from("object"))
                                .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                        "file_path", Map.of("type", "string", "description", "The path of the file to write to"),
                                        "content", Map.of("type", "string", "description", "The content to write to the file"))))
                                .putAdditionalProperty("required", JsonValue.from(List.of("file_path", "content")))
                                .build())
                        .build())
                .build());
        b.addTool(ChatCompletionTool.builder()
                .type(JsonValue.from("function"))
                .function(FunctionDefinition.builder()
                        .name("Bash")
                        .description("Execute a shell command")
                        .parameters(FunctionParameters.builder()
                                .putAdditionalProperty("type", JsonValue.from("object"))
                                .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                        "command", Map.of("type", "string", "description", "The command to execute"))))
                                .putAdditionalProperty("required", JsonValue.from(List.of("command")))
                                .build())
                        .build())
                .build());
        if (withSkill) {
            b.addTool(ChatCompletionTool.builder()
                    .type(JsonValue.from("function"))
                    .function(FunctionDefinition.builder()
                            .name("Skill")
                            .description("Load a skill's instructions into the conversation")
                            .parameters(FunctionParameters.builder()
                                    .putAdditionalProperty("type", JsonValue.from("object"))
                                    .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                            "name", Map.of("type", "string", "description", "The name of the skill to use"),
                                            "args", Map.of("type", "string", "description", "Optional arguments for the skill"))))
                                    .putAdditionalProperty("required", JsonValue.from(List.of("name")))
                                    .build())
                            .build())
                    .build());
        }
        if (lsp != null) {
            b.addTool(ChatCompletionTool.builder()
                    .type(JsonValue.from("function"))
                    .function(FunctionDefinition.builder()
                            .name("LSP")
                            .description("Find where a symbol is defined (goToDefinition) or everywhere it is referenced (findReferences). Point at the symbol with filePath and 1-based line and character.")
                            .parameters(FunctionParameters.builder()
                                    .putAdditionalProperty("type", JsonValue.from("object"))
                                    .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                            "operation", Map.of(
                                                    "type", "string",
                                                    "enum", List.of("goToDefinition", "findReferences")),
                                            "filePath", Map.of(
                                                    "type", "string",
                                                    "description", "Absolute path, or a path relative to the agent's current working directory."),
                                            "line", Map.of(
                                                    "type", "integer",
                                                    "minimum", 1,
                                                    "description", "1-based line number of the symbol."),
                                            "character", Map.of(
                                                    "type", "integer",
                                                    "minimum", 1,
                                                    "description", "1-based character offset in UTF-16 code units (same as character count for ASCII)."))))
                                    .putAdditionalProperty("required", JsonValue.from(List.of("operation", "filePath", "line", "character")))
                                    .build())
                            .build())
                    .build());
        }
        return b;
    }
}