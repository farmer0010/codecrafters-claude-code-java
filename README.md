[![progress-banner](https://backend.codecrafters.io/progress/claude-code/ca876701-8200-4aca-a5eb-af8998b49ae2)](https://app.codecrafters.io/users/farmer0010?r=2qF)

# Build Your Own Claude Code (Java)

[CodeCrafters "Build Your Own Claude Code"](https://codecrafters.io/challenges/claude-code) 과제를 Java로 구현한 저장소입니다.
과제 통과보다 LLM 에이전트가 HTTP 요청/응답 수준에서 어떻게 동작하는지 이해하는 것을 목표로 진행했습니다.

- 기간: 2026-11 ~ 2026-12-10
- 진행: 기본 과정 + Skills 확장 + LSP 확장 (18 스테이지)
- 언어: Java 25, `openai-java` 0.36.0 (OpenRouter, OpenAI 호환 API)

## 구현 범위

| 영역 | 내용 |
| --- | --- |
| 기본 | LLM 요청/응답, 도구 광고(`tools`), 도구 호출 처리(`tool_calls`), 에이전트 루프 |
| 도구 | Read, Write, Bash |
| Skills | 스킬 목록 광고(점진적 공개), `/이름` 호출, 인자 치환(`$ARGUMENTS`, `$n`), 여러 스킬 겹쳐 호출, 스킬 스크립트 경로 안내, `Skill` 도구로 모델이 직접 선택, `context: fork` 서브에이전트 |
| LSP | 언어 서버 연결, `goToDefinition`, `findReferences`, Write 후 `didOpen`/`didChange` 동기화, `publishDiagnostics` 진단 전달 |

## 문서

- [날짜별 학습 기록](docs/STUDY_LOG.md)
- [향후 계획](docs/ROADMAP.md)

## 실행

```sh
export OPENROUTER_API_KEY=...
./your_program.sh -p "프롬프트"
```

진입점은 `src/main/java/Main.java`이며, `mvn`으로 빌드합니다.
`CODECRAFTERS_LSP_URL`이 설정되어 있으면 언어 서버에 연결해 LSP 도구를 사용합니다.
