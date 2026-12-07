import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;

import com.openai.core.JsonValue;
import com.openai.models.FunctionDefinition;
import com.openai.models.chat.completions.ChatCompletionTool;
import com.openai.models.FunctionParameters;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;

public class Main {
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

        ChatCompletionCreateParams.Builder paramsBuilder = ChatCompletionCreateParams.builder()
                .model("anthropic/claude-haiku-4.5")
                .addTool(ChatCompletionTool.builder()
                        .type(JsonValue.from("function"))
                        .function(FunctionDefinition.builder()
                                .name("Read")
                                .description("Read and return the contents of a file")
                                .parameters(FunctionParameters.builder()
                                        .putAdditionalProperty("type", JsonValue.from("object"))
                                        .putAdditionalProperty("properties", JsonValue.from(Map.of("file_path", Map.of("type", "string", "description", "The path to the file to read"))))
                                        .putAdditionalProperty("required", JsonValue.from(List.of("file_path")))
                                        .build())
                                .build())
                        .build());
        paramsBuilder.addTool(ChatCompletionTool.builder()
                .type(JsonValue.from("function"))
                .function(FunctionDefinition.builder()
                        .name("Write")
                        .description("Write content to a file")
                        .parameters(FunctionParameters.builder()
                                .putAdditionalProperty("type", JsonValue.from("object"))
                                .putAdditionalProperty("properties", JsonValue.from(Map.of(
                                        "file_path", Map.of("type", "string", "description", "The path of the file to write to"),
                                        "content", Map.of("type", "string", "description", "The content to write to the file"))))
                                .putAdditionalProperty("required", JsonValue.from(List.of("file_path", "content")))
                                .build())
                        .build())
                .build());
        paramsBuilder.addTool(ChatCompletionTool.builder()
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
        String skillsPrompt = "You have access to the following skills:\n\n" + skills;
        if(skills.length() > 0) {
            paramsBuilder.addSystemMessage(skillsPrompt);
        }

        List<String> userMessages = new ArrayList<>();          // (1)
        if (prompt.startsWith("/")) {
            String[] words = prompt.trim().split("\\s+");                  // (2)
            List<String> skillNames = new ArrayList<>();
            int k = 0;
            while (k < words.length) {                                    // (3)
                String w = words[k];
                if (w.startsWith("/")
                        && Files.exists(Path.of(".claude/skills", w.substring(1), "SKILL.md"))) {
                    skillNames.add(w.substring(1));
                    k++;
                } else {
                    break;                                                // (4)
                }
            }
            String argsString = String.join(" ",
                    java.util.Arrays.copyOfRange(words, k, words.length)); // (5)
            String[] argv = argsString.isEmpty() ? new String[0] : argsString.split("\\s+");
            System.err.println("skills: " + skillNames + " | args: " + argsString);

            for (String skillName : skillNames) {                         // (6)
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
                var m = java.util.regex.Pattern
                        .compile("\\$ARGUMENTS\\[(\\d+)\\]|\\$ARGUMENTS|\\$(\\d+)")
                        .matcher(body);
                body = m.replaceAll(r -> {
                    String idx = r.group(1) != null ? r.group(1) : r.group(2);
                    if (idx == null) {
                        return java.util.regex.Matcher.quoteReplacement(argsString);
                    }
                    int n = Integer.parseInt(idx);
                    return java.util.regex.Matcher.quoteReplacement(n < argv.length ? argv[n] : "");
                });
                userMessages.add(body);                                   // (7)
            }
        }
        if (userMessages.isEmpty()) {                                     // (8)
            userMessages.add(prompt);
        }
        for (String msg : userMessages) {
            paramsBuilder.addUserMessage(msg);                            // (9)
        }

        // You can use print statements as follows for debugging, they'll be visible when running tests.
        System.err.println("Logs from your program will appear here!");

        for (int i = 0; i < 10; i++) {
            ChatCompletion response = client.chat().completions().create(paramsBuilder.build());

            if (response.choices().isEmpty()) {
                throw new RuntimeException("no choices in response");
            }

            var message = response.choices().get(0).message();
            System.err.println(message);
            paramsBuilder.addMessage(message);

            if (message.toolCalls().isPresent()) {
                var toolCall = message.toolCalls().get().get(0);
                String name = toolCall.function().name();
                String arguments = toolCall.function().arguments();
                var node = new ObjectMapper().readTree(arguments);

                String result;
                if(name.equals("Read")){
                    result = Files.readString(Path.of(node.get("file_path").asText()));
                }
                else if(name.equals("Write")){
                    Path path = Path.of(node.get("file_path").asText());
                    Files.writeString(path, node.get("content").asText());
                    result = "Wrote to " + path;
                }
                else if(name.equals("Bash")){
                    ProcessBuilder pb = new ProcessBuilder("bash", "-c", node.get("command").asText());
                    pb.redirectErrorStream(true);
                    Process process = pb.start();
                    String output = new String(process.getInputStream().readAllBytes());
                    int exitCode = process.waitFor();
                    result = output + "exit code = " + exitCode;
                }
                else{
                    result = "unknown tool: " + name;
                }

                paramsBuilder.addMessage(ChatCompletionToolMessageParam.builder()
                        .toolCallId(toolCall.id())
                        .content(result)
                        .build());
            } else {
                System.out.print(message.content().orElse(""));
                break;
            }
        }
    }
}