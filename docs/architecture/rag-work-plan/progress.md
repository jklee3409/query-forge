# RAG 공통 실행과 Spring AI 작업 진행 기록

| 작업 | 상태 | 검증 기록 |
| --- | --- | --- |
| [01 설정과 API 계약](01-runtime-and-api-contracts.md) | 구현·검증 완료 | Java 102건, Python 38건, React HTTP 계약 확인 |
| [02 Java 검색과 재작성 공통화](02-java-retrieval-execution.md) | 구현·검증 완료 | 대상 Java 87건 통과 |
| [03 공식 연구 평가 교정과 검색 결과 재사용](03-research-evaluation.md) | 공식 스냅샷·실행 설정 보완과 산출물 복구 완료, Anchor 실측 대기 | 03-C Java 53건(PostgreSQL 통합 12건 포함), Python 10건 통과 |
| [04 Spring AI 모델 호출과 프롬프트](04-spring-ai-provider-and-prompts.md) | 구현·기본 경로 전환 완료, 실제 공급자 확인 보류 | 대상 Java 284건 통과, 실제 생성 호출 4회는 모두 HTTP 402 |
| [05 Spring AI RAG와 Tool](05-spring-ai-rag-and-tools.md) | 설계 완료 | 구현 대기 |

## 2026-12-27 · 04-E 기능별 전환

- 보류로 적은 뒤 소유자가 실제 확인 없이 전환하기로 결정했다. 계획, 답변, 재작성 순으로 기본 전송 경로를 `http`에서 `spring_ai`로 바꿨다.
- 실제 공급자에서 성공한 응답으로 확인한 적은 없다. 계획 기능의 실제 호출 4회는 두 경로 모두 HTTP 402였고 원인은 확인하지 못했다. 답변, 재작성과 OpenAI는 실제로 호출하지 않았다. 전환 근거는 가짜 서버로 요청과 결과를 비교한 테스트다.
- OpenAI와 `gemini-2.5-flash-lite`는 기본값으로 Spring AI를 쓴다. `topP`를 확인하지 않은 다른 Gemini 모델은 계속 `http`로 간다.
- 재작성은 온라인, 미리보기, Agentic 하위 질의, 평가에 같은 기본값을 쓴다. 이전 평가 결과는 `http`로 실행했으므로 새 결과와 비교할 때는 `generation.transport`를 확인하고 한쪽 경로로 맞춘다.

| 기능 | 기본값 | 되돌리는 값 |
| --- | --- | --- |
| 계획 | `spring_ai` | `QUERY_FORGE_LLM_PLANNER_CLIENT=http` |
| 답변 | `spring_ai` | `QUERY_FORGE_LLM_ANSWER_CLIENT=http` |
| 재작성 | `spring_ai` | `QUERY_FORGE_LLM_REWRITE_CLIENT=http` |
| 전체 | `spring_ai` | 기능별 키를 비우고 `QUERY_FORGE_LLM_CLIENT=http` |

| 완료 기준 | 결과 |
| --- | --- |
| 여섯 조합의 `spring_ai` 동작과 `http` 복구 | 가짜 서버 테스트에서 충족 |
| 결과·오류·호출 횟수의 동등성 | 기록된 응답에서 충족. OpenAI SDK가 302를 따라가 추가 호출하는 차이는 남아 있다. |
| 대상 테스트 통과 | 충족. 15개 클래스 284건 통과, `RealProviderCheckTest` 3건 건너뜀 |

- 확인하지 못한 것: 실제 공급자의 성공 응답, 지연과 응답 모델, `topP` 기본값과 전환을 반영한 뒤의 Spring 컨텍스트 기동(Docker가 꺼져 있었다).
- 남은 일: 결제가 가능해지면 `RealProviderCheckTest`로 세 기능을 확인한다. 생성 호출 12회가 필요하고 실행 전에 승인을 받는다. 문제가 있으면 위의 값으로 되돌린다.

## 2026-12-27 · 04-E 보류

- 지금은 결제를 할 수 없어 실제 공급자 확인을 건너뛴다. 기본 전송 경로는 세 기능 모두 `http`로 유지하고 전환은 보류한다.
- 다시 시작할 때는 `RealProviderCheckTest`로 계획 → 답변 → 재작성 순으로 확인한 뒤 기능별로 전환한다. `topP` 기본값을 넣은 뒤의 Spring 컨텍스트 기동도 아직 확인하지 않았다.

## 2026-12-27 · 04-E 실제 확인 시도

- 모델 정보 API를 1회 조회해 `gemini-2.5-flash-lite`(version `001`)의 기본값 `topP` 0.95, `temperature` 1, `topK` 64를 확인했다(2026-12-27). `topP`는 `QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P`의 기본값으로 넣었다. 스위치를 `spring_ai`로 켜면 이 모델은 Spring AI로 가고, 확인하지 않은 다른 Gemini 모델은 `http`로 간다.
- 계획 기능으로 생성 호출을 4회 보냈지만 모두 HTTP 402로 거절돼 성공한 호출이 없다. 오류 본문을 남기지 않아 원인은 확인하지 못했다. 답변과 재작성은 호출하지 않았다.

| 기능 | 경로 | 결과 | 지연(ms) | 응답 모델 |
| --- | --- | --- | --- | --- |
| 계획 | `http` | 2회 모두 402 | 704, 101 | 없음 |
| 계획 | `spring_ai` | 2회 모두 402 | 1848, 131 | 없음 |

- 두 경로 모두 호출마다 1회만 전송했고 원 질의 하나로 만든 계획으로 대체했다. 거절된 응답이므로 지연을 비교하지 않는다.
- 세 기능의 기본 전송 경로는 `http`로 유지한다. 실제 확인이 성공한 뒤에 전환한다.
- 수동 확인 테스트 `RealProviderCheckTest`는 `QUERY_FORGE_REAL_PROVIDER_CHECK=true`일 때만 실행되며 평소 실행에서 3건 모두 건너뛰는 것을 확인했다.
- 대상 Java 15개 클래스 277건을 통과했다. `topP` 기본값을 넣은 뒤의 Spring 컨텍스트 기동은 Docker가 꺼져 있어 확인하지 못했다.
- 남은 일: 402 원인 확인, 세 기능의 실제 확인과 전환. 토큰 수는 현재 결과 타입에 없어 기록하지 못한다. OpenAI와 다른 Gemini 모델은 실제로 호출하지 않았다.

## 2026-12-27 · 04-E 준비: 재작성 진단의 전송 경로

- 재작성 생성 진단에 선택 필드 `transport`를 추가했다. 값은 실제로 쓴 경로인 `http` 또는 `spring_ai`이고 모델을 호출하지 않았으면 null이다. 기존 필드는 그대로다.
- 이 진단은 공식 평가 응답의 trace에만 나온다. 온라인, 미리보기, Agentic 응답에는 없다. Python 평가는 진단 묶음을 `rewrite_cases_<실험 키>.json`에 그대로 적으므로 수정이 필요 없다. DB에는 이 묶음을 저장하지 않아 migration도 없고, Admin 화면에서는 전송 경로가 보이지 않는다.
- 대상 Java 8개 클래스 221건을 통과했다. 기본 스위치는 `http` 그대로이고 실제 공급자는 호출하지 않았다.

## 2026-12-27 · 04-D Spring AI 구현

- `SpringAiChatClient`를 추가해 `spring_ai` 스위치를 쓸 수 있게 했다. 기본 스위치는 `http`이고 운영 동작은 바뀌지 않는다. 공급자·주소·자격 증명·timeout이 같으면 client를 재사용하며 최대 8개를 둔다.
- 재작성·계획·답변과 OpenAI·Gemini의 여섯 조합을 가짜 서버로 비교했다. 요청 본문의 차이는 Gemini의 `systemInstruction.role`과 `topP`뿐이다. planner의 출력 상한 0과 -1도 그대로 전달된다. 401·429·503, 빈 응답, 결과 없음, 잘못된 JSON, 키 미설정, timeout에서 결과, 예외 메시지, 호출 횟수가 같다.
- Gemini는 `QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P`에 값이 있는 모델만 Spring AI로 보낸다. 실제 모델의 `topP`는 아직 확인하지 않아 기본값이 비어 있고, `spring_ai`로 바꿔도 Gemini는 `http`로 간다. 04-E 전에 값과 확인 날짜를 적어야 한다.
- 설계와 달랐던 점: 연결 timeout을 지정하려고 OkHttp client를 직접 넘기면 Gemini SDK가 `HttpOptions.timeout`을 무시해 `callTimeout`으로 옮겼다. 후보에 `parts`가 없는 Gemini 응답은 어댑터가 예외를 던져 빈 응답으로 분류했다. 응답하지 않는 주소로 두 구현 모두 약 10초에 연결을 포기하는 것을 확인했으며, 이 확인은 자동 테스트에 없다.
- 남은 차이는 3xx 처리다. OpenAI SDK는 302를 따라가 호출이 늘어난다. 내용은 [요청이 같다는 기준](04-spring-ai-provider-and-prompts.md#요청이-같다는-기준)에 적었다.
- `spring-ai-google-genai`를 추가해 바뀐 기존 라이브러리 버전은 `error_prone_annotations` 하나다. `spring.ai.model.chat=none`에서 `ChatModel`과 `ChatClient` Bean이 생기지 않고 Gemini 자동 설정도 없다.
- 대상 Java 14개 클래스 262건과 PostgreSQL 통합 테스트 `AdminConsoleRagIntegrationTest` 12건을 통과했다. 실제 공급자는 호출하지 않았다. 다음은 04-E다.

## 2026-12-27 · 04-C 설정 정리

- `application.yml`의 Spring OpenAI 기본 주소를 `https://api.openai.com/v1`로 고쳤다. 이 값을 쓰는 앱 경로는 Spring AI 임베딩뿐이다. `application.yml` 기본값으로 `EmbeddingModel`을 만들고 `SpringAiEmbeddingGateway`로 호출해 `/v1/embeddings` 요청을 가짜 서버에서 확인했다. `QUERY_FORGE_SPRING_AI_OPENAI_BASE_URL`을 따로 지정한 환경은 `/v1`까지 적어야 한다.
- 읽는 곳이 없어진 `spring.ai.openai.chat.*`를 지웠다. `spring.ai.model.chat=none`에서 채팅 모델 Bean이 생기지 않는 것도 테스트로 고정했다.
- 재작성은 프롬프트 파일보다 전송 경로 설정을 먼저 확인한다. 프롬프트가 없을 때 잘못된 스위치 값이 휴리스틱 후보에 가려지지 않는다.
- `.env.example`에 기능별 스위치를 추가하고 [01의 유효값](01-runtime-and-api-contracts.md#배포와-모델)을 현재 선택 규칙으로 고쳤다.
- 대상 Java 8개 클래스 107건과 PostgreSQL 통합 테스트 `AdminConsoleRagIntegrationTest` 12건을 통과했다. 다음은 04-D다.

## 2026-12-27 · 04-B gateway 계약과 직접 HTTP 통합

- 재작성·계획·답변의 OpenAI·Gemini 요청을 `HttpChatClient`로 모으고, `ChatModelGateway`가 기능별 스위치로 전송 경로를 고른다. 프롬프트 구성과 파싱은 기능별 클래스로 나눴고 파서는 합치지 않았다. Spring AI 선행 시도와 실패 후 직접 HTTP 재호출을 제거했다.
- 기능별 키는 `http`만 받고 `spring_ai`와 그 밖의 값은 설정 오류(HTTP 500)로 알린다. 공통 키 `QUERY_FORGE_LLM_CLIENT`는 `spring_ai`·`spring-ai`만 오류로 처리하고 나머지는 기존처럼 직접 HTTP를 쓴다. 공통 키에 `spring_ai`를 둔 환경은 04-D 전까지 값을 `http`로 바꾸거나 지워야 한다.
- 재작성 진단과 `plannerModel`은 실제로 요청한 모델을 기록하고 `attemptCount`는 실제 HTTP 호출 횟수다. `spring-ai`로 기록되던 `planner_provider`는 이제 `openai` 또는 `gemini`다.
- 응답이 없는 가짜 서버로 요청 timeout의 결과와 호출 1회, 운영 기본값 45초·60초를 확인했다. 연결 timeout 10초는 코드 값만 유지했고 테스트하지 않았다.
- 대상 Java 12개 클래스 176건과 PostgreSQL을 띄운 `AdminConsoleRagIntegrationTest` 12건을 통과해 Spring 컨텍스트 기동까지 확인했다.
- 다음은 04-C다. `application.yml`, `.env.example`, 01의 전송 경로 설명은 아직 이전 규칙을 적고 있다.

## 2026-12-27 · 04-A 기준 테스트 보강

- 직접 HTTP의 Gemini 요청과 두 공급자의 실패 처리·호출 횟수를 `ProviderRequestContractTest`에 고정했다. 현재 Spring AI 경로의 결함 다섯 가지는 `CurrentSpringAiPathTest`에서 실제 `ChatClient`로 재현했다. 503은 재현했고 429의 SDK 재시도는 따로 실행하지 않았다.
- 계획도 Spring AI 경로에서 공통 모델로 요청하면서 `plannerModel`에는 계획 모델을 기록하고, 잘못된 JSON이면 직접 HTTP로 다시 호출한다. 04의 결함 표에는 재작성만 적혀 있으므로 04-B에서 함께 다룬다. Gemini 답변은 후보가 없을 때 빈 응답과 같은 오류를 낸다.
- timeout은 서비스 코드에 고정돼 있어 테스트에서 줄일 수 없다. 요청 45초·60초와 연결 10초의 확인은 04-B에 남긴다.
- `ProviderRequestContractTest` 53건, `CurrentSpringAiPathTest` 8건, `ChatAnswerServiceTest` 3건, `RewriteGenerationDiagnosticsTest` 3건, `AgenticQueryPlannerServiceTest` 2건, `ChatModelSettingsTest` 2건을 통과했다.

## 2026-12-27 · 04 설계 개정

- 현재 Spring AI 경로를 Spring AI 2.0.0과 가짜 공급자로 확인했다. 기본 설정의 Bean 예외, `/v1` 누락, 단계별 모델·온도 미적용, 503·429에서 최대 5회 호출을 찾았다. 기준 동작을 직접 HTTP로 정하고 OpenAI와 Gemini를 함께 옮기도록 [04](04-spring-ai-provider-and-prompts.md)를 04-A–E로 나눴다.
- 표의 "회귀 기준 확보"는 OpenAI 직접 호출에 해당한다. Gemini 요청, timeout, 실제 `ChatClient`의 기준 테스트는 04-A에 남아 있다. 이번에는 문서만 고쳤고 저장소 테스트는 실행하지 않았다.

## 2026-11-26 · 03-C 검색 산출물 복구

- `cb45a3e`를 기준으로 유효한 검색 산출물은 재사용한다. 유실·형식 손상은 기존 작업 잠금과 재시도 한도를 사용해 `eval-retrieval`부터 복구하고 새 run ID를 답변에 전달한다. 완료된 메모리와 이전 검색 결과 이력은 보존한다.
- 실행 조건이 일치하지 않으면 실패 원인을 기록한다. 한도를 소진한 파일 오류는 수동 재시도로 복구할 수 있고 일반 답변 실패는 기존 검색을 재사용한다.
- `LlmJobFinalizationIntegrationTest` 12건과 `RagRetrievalEvalServiceTest` 41건을 통과했다. `test_answer_retrieval_context`, `test_answer_eval_csv`, `test_answer_eval_latency` 10건을 통과했다. Java 작업 테스트는 PostgreSQL과 Python 응답 fixture를, Python 테스트는 임시 산출물과 DB mock을 사용했다.

## 2026-11-26 · 공식 평가 스냅샷과 등록 설정 적용

- 공식 재작성 행의 명시적 batch·run UUID와 해당 스냅샷의 서버 readiness를 검사한다. PostgreSQL에서 메모리가 없는 완료 스냅샷의 요청이 400으로 거절됨을 확인했다.
- 평가에서 등록된 모델은 카탈로그 provider의 직접 HTTP 경로로 실행한다. Admin 사전 검사와 Java가 같은 서버 자격 증명 규칙을 사용한다. Agentic 제한은 요청 최상위 값이 metadata보다 우선한다.
- 대상 Java 102건과 Python 53건을 통과했다. 가짜 OpenAI 서버에서 선택한 모델·인증 헤더·호출 수를 확인했다.

## 2026-11-26

현재 코드와 설정을 검토하고 5개 설계를 작성했다. 공식 평가 정책 변경의 적용 위치와 Spring AI 전환의 동등성 기준을 정했다. 구현 단계가 완료될 때 이 표에 변경 경로, 실행한 검증과 결과, 다음 단계 조건을 기록한다.

## 2026-11-26 · 01 구현 및 검증

- 실행 모델의 수치 키를 등록·승격에서 재사용했다. 검색기 기본값·입력 범위, Agentic 실행 범위, 목록이 비었을 때의 단수 스냅샷 호환, 직접 Java 모델 기본값과 단계별 override를 공유했다. Spring 설정 바인딩, DB 조회, 카탈로그 검증, 평가 override는 각 진입점에 있다.
- scoped advice 내부에서 `ProblemDetail` 조립을 공유했다. Java 평가의 `code`와 Gemini 503의 확장 필드, Admin 409와 RAG 500을 확인했다. Python 전송은 Java가 읽는 필드로 제한했다.
- 대상 Java 12개 클래스에서 102건 통과, 실패·오류·건너뜀 0건. Testcontainers PostgreSQL은 Admin 등록·승격, 구형 run의 누락 필드, 채팅 readiness와 Admin runtime 카탈로그를 검증했다. 코드 변경 전 자격 증명 누락 테스트의 환경 의존성을 확인하고 테스트 조회를 격리했다. 등록 fixture는 임시 파일 경로와 stub executor를 사용한다.
- `python -m unittest pipeline.tests.test_java_retrieval_client pipeline.tests.test_retrieval_eval_compare -q` 38건 통과. Node 가짜 fetch로 React의 503 retry 필드와 400 code 매핑을 확인했다. `git diff --check` 통과.
- 공식 `raw_only` 행에 run 강제 모드가 적용되는 03-A 재현과 활성 채팅 목록이 평가의 단수 스냅샷을 가리는 03-B 재현을 남겼다. [유효값 표와 재현 조건](01-runtime-and-api-contracts.md#응답-계약과-후속-재현)

```powershell
# backend에서 실행
.\gradlew.bat test --max-workers=2 `
  --tests "*.RagRetrievalExecutionModelTest" `
  --tests "*.RagControllerWebTest" `
  --tests "*.RagRetrievalEvalControllerTest" `
  --tests "*.RagRetrievalEvalServiceTest" `
  --tests "*.AdminConsoleRagIntegrationTest" `
  --tests "*.DomainWorkspaceIntegrationTest" `
  --tests "*.RagServiceTest" `
  --tests "*.ChatAnswerServiceTest" `
  --tests "*.AgenticQueryPlannerServiceTest" `
  --tests "*.ChatModelSettingsTest" `
  --tests "*.RagRetrievalExecutionServiceTest" `
  --tests "*.AdminConsoleGatingIntegrationTest"
```

## 2026-11-26 · 03-A와 Spring AI 기준 테스트

- 공식 rewrite 비교는 원 질의 행과 selective 행의 Java 요청을 분리한다. 요청과 응답의 실행 모드가 다르면 채점 전에 실패한다. 단일 모드와 비교 runner의 명시 선택을 보존했다.
- 재작성·Planner·답변의 실제 OpenAI 요청을 가짜 provider로 캡처했다. 단계별 모델, 메시지 역할·순서, 토큰, 온도 및 실패 대체 경로를 확인했다. 직접 호출 온도는 재작성 0.2, 답변·Planner 0.1이다.

## 02 Java 공통 검색 실행

- 채팅·Agentic·Java 평가의 메모리 범위와 문맥 조립, 재작성 점수·판정을 공유했다. 온라인은 후보 입력 순서, 기존 평가에는 후보 인덱스에 따른 동점 판정과 빈 후보 결과를 유지했다.
- Agentic의 재순위화 실패 전 진행 trace와 평가의 무기록 경계를 유지했다. 대상 Java 테스트 87건을 통과했다.

## 2026-11-26 · 03-B·C 공식 평가 v2

- 공식 게이팅 세 행의 스냅샷, `skip_to_raw`, Java 원 질의 대조군과 무기록 응답을 검증했다. 답변 평가가 행별 스냅샷과 retrieval run ID를 확인하고 Java 청크 순서대로 본문을 읽는다. PostgreSQL 작업 재시도 테스트는 완료된 검색 실행을 재사용한다.
- Java 대상 테스트 79건과 Python 58건을 통과했다. 동일 스냅샷 입력에서 Anchor 스위치에 따라 공급자 프롬프트에 들어가는 힌트를 확인했고 React 번들을 갱신했다. Anchor on/off의 실제 코퍼스 지표와 모델 지연은 측정하지 않았다.
