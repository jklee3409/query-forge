# 04. Spring AI 모델 호출과 프롬프트

질의 재작성, Agentic 계획, 답변 생성이 각자 구현한 OpenAI·Gemini 호출을 하나의 gateway 계약으로 모으고, 전송을 Spring AI `ChatClient`로 옮긴다. OpenAI와 Gemini를 모두 옮긴다. 모델, 프롬프트, 파싱 결과와 실패 처리는 바꾸지 않는다.

기준 의존성은 [build.gradle](../../../backend/build.gradle)의 Spring AI BOM 2.0.0과 Spring Boot 4.1.0이다. 2026-12-27에 실제 어댑터의 동작을 확인하고 이 설계를 고쳤다. [개정 기록](progress.md)

## 결정

| 항목 | 결정 |
| --- | --- |
| 기준 동작 | 지금의 직접 HTTP 경로다. 현재 Spring AI 경로는 아래 결함이 있어 기준으로 쓰지 않는다. |
| 공급자 범위 | OpenAI와 Gemini를 같은 단계에서 함께 전환한다. 한쪽만 끝난 상태는 완료가 아니다. |
| 한 요청의 전송 경로 | 호출 전에 직접 HTTP와 Spring AI 중 하나를 고른다. 실패해도 다른 경로로 다시 보내지 않는다. |
| 재시도 | 애플리케이션만 재시도한다. SDK와 Spring AI의 자동 재시도는 끈다. |
| 전환 순서 | 계획 → 답변 → 재작성. 재작성은 온라인 채팅과 연구 평가가 함께 쓰므로 마지막이다. |
| 복구 | 기능별 스위치를 `http`로 되돌린다. 직접 HTTP 구현은 04가 끝날 때까지 남긴다. |
| 범위 밖 | 모델 교체, 프롬프트 문구 변경, DB 활성 binding 우선 적용, streaming, native JSON Schema, 임베딩, Python의 LLM 호출 |

## 확인된 사실

답변·재작성 서비스와 `application.yml`을 복사해 Spring AI 2.0.0과 가짜 공급자 서버로 실행했고, 옵션 처리는 어댑터 소스로 확인했다. 실제 공급자는 호출하지 않았다. 이 확인 코드는 저장소에 없으므로 04-A에서 테스트로 만든다.

### 현재 Spring AI 경로의 결함

04-B에서 제거하기 전의 동작이다. 당시 구현은 `SpringAiChatGateway`에 있었다.

| 조건 | 결과 |
| --- | --- |
| provider가 `openai`, `spring.ai.model.chat`이 기본값 `none` | `SpringAiChatGateway`의 `getIfAvailable()`이 `UnsatisfiedDependencyException`을 던진다. `try` 밖이라 직접 HTTP로 넘어가지 못한다. |
| 채팅 모델을 켜고 기본 base URL 사용 | Spring AI 2.0은 base URL에 `/v1`이 있다고 본다. 기본값 `https://api.openai.com`으로는 `/chat/completions`를 호출한다. 실패를 기록 없이 버리고 직접 HTTP를 다시 부른다. |
| 재작성 호출 | 재작성 모델과 온도 0.2 대신 공통 모델과 0.1을 보낸다. |
| 계획 호출 | 공통 모델로 요청하면서 `plannerModel`에는 계획 모델을 기록한다. 잘못된 JSON이면 직접 HTTP로 한 번 더 호출한다. |
| 503 또는 429 | Spring AI가 4회, 직접 HTTP가 1회 호출한다. 재작성 진단의 `attemptCount`는 2다. |
| 잘못된 JSON 응답 | 답변은 바로 오류가 나고, 재작성은 직접 HTTP로 한 번 더 호출한다. |

### Spring AI로 기존 요청을 재현하는 조건

| 항목 | OpenAI | Gemini |
| --- | --- | --- |
| 모델·온도·출력 상한·JSON 형식 | 호출별 옵션으로 기존 값과 같게 보낼 수 있다. | 같다. |
| 추가로 전송되는 값 | 없음 | `topP`를 지정하지 않으면 1.0이 붙고, `systemInstruction`에 `role: user`가 붙는다. |
| 재시도 끄기 | client를 만들 때 `maxRetries(0)` | `HttpRetryOptions`의 `attempts(1)`과 `initialDelay(0)`, Spring `RetryTemplate`의 재시도 0회. `initialDelay`를 그대로 두면 마지막 실패 뒤에도 약 1초를 기다린다. |
| timeout | client를 만들 때만 적용된다. 호출별 옵션은 무시된다. | OkHttp client의 `callTimeout`으로 지정한다. 직접 만든 OkHttp client를 넘기면 SDK가 `HttpOptions.timeout`을 무시한다. |
| 연결 timeout 10초 | OkHttp interceptor에서 지정한다. | 같다. |
| OkHttp 자체 재전송 | `Retry-After: 0`인 503 등을 다시 보낼 수 있어 요청 본문을 한 번만 쓰도록 표시한다. | 같다. |
| 오류 분류 | `OpenAIServiceException`의 상태 코드, I/O 예외 | `RuntimeException`의 원인인 `ApiException`의 상태 코드, `GenAiIOException` |
| 빈 결과 | 응답의 결과가 없을 수 있어 null을 검사한다. | 후보가 없으면 `getResult()`가 null이다. 안전 필터 등으로 후보에 `parts`가 없으면 어댑터가 `NoSuchElementException`을 던지므로 빈 응답으로 분류한다. |
| 인증 | 기존과 같은 Bearer 헤더 | URL query 대신 `x-goog-api-key` 헤더 |

`ChatClient`는 템플릿 변수를 넘길 때만 문자열을 렌더링한다. 지금 프롬프트에는 변수가 없으므로 `{Order}` 같은 중괄호가 그대로 전달된다. `PromptTemplate`은 도입하지 않는다.

## 목표 구조

```text
재작성 / 계획 / 답변 서비스
  ├─ 프롬프트 구성, 응답 파싱, 기능별 fallback
  └─ 모델 호출 gateway  ← 요청: stage, provider, model, system/user, 온도, 출력 상한, timeout
       ├─ http       기존 OpenAI·Gemini 요청 코드를 한곳으로 모은 구현
       └─ spring_ai  provider별 ChatModel을 직접 만들어 쓰는 구현
```

- 결과에는 응답 텍스트, 실제 응답 모델, 사용한 전송 경로, 실제 HTTP 호출 횟수를 담는다. 실패는 `설정 누락`, `HTTP 오류(상태 코드)`, `timeout·I/O`, `빈 응답`으로 나누고 원인 예외를 보존한다. 파싱 실패는 각 기능이 판단한다.
- 모델, endpoint, 출력 상한은 [ChatModelSettings.java](../../../backend/src/main/java/io/queryforge/backend/rag/provider/environment/model/ChatModelSettings.java)와 [RewriteModelSelection.java](../../../backend/src/main/java/io/queryforge/backend/rag/provider/environment/model/RewriteModelSelection.java)가 결정한 값을 그대로 쓴다. gateway는 환경변수를 다시 해석하지 않는다. 이 값들은 호출할 때 읽는 기존 규칙을 유지한다.
- Spring AI 구현은 자동 구성된 `ChatClient.Builder`를 주입받지 않는다. 자동 구성은 채팅 모델 하나에만 연결되지만, 평가 요청은 호출마다 OpenAI와 Gemini를 바꿔 지정할 수 있다. provider별 `ChatModel`을 직접 만들고 `ChatClient.builder(chatModel)`을 쓴다.
- client는 provider, endpoint, 자격 증명, timeout이 같을 때 재사용한다. 재사용 키나 자격 증명을 로그, trace, 오류 메시지에 남기지 않는다.
- Gemini는 `spring-ai-google-genai` 라이브러리만 추가한다. starter는 `spring.ai.model.chat`이 없으면 자동으로 Bean을 만들므로 넣지 않는다. 전체 backend에 추가했을 때의 의존성 충돌은 04-D에서 확인한다.
- 답변 근거는 기존 JSON 구성을 유지한다. 미추적 `AnswerEvidence`의 `Document` 매핑은 [05](05-spring-ai-rag-and-tools.md)의 작업이므로 04에서 연결하지 않는다.

## 보존할 호출 계약

| 기능 | 온도 | 요청 timeout | 최대 HTTP 호출 | 최종 실패 처리 |
| --- | --- | --- | --- | --- |
| 계획 | 0.1 | 45초 | 1 | 원 질의 하나로 만든 계획 |
| 답변, OpenAI | 0.1 | 60초 | 1 | `IllegalStateException`, 기존 메시지와 HTTP 500 |
| 답변, Gemini | 0.1 | 60초 | 503일 때만 2, 그 외 1 | 두 번 모두 503이면 `GeminiServiceUnavailableException`과 HTTP 503 |
| 재작성, 온라인 | 0.2 | 45초 | 1 | 휴리스틱 후보 |
| 재작성, 공식 평가 | 0.2 | 45초 | 1 | 원 질의 유지와 실패 사유 기록 |

모든 기능의 연결 timeout은 10초다. 두 SDK의 기본 연결 timeout이 10초와 다를 수 있어 `SpringAiChatClient`가 10초를 직접 지정한다. 출력 상한, 단계별 모델 우선순위, 자격 증명 순서는 [01의 유효값](01-runtime-and-api-contracts.md#배포와-모델)을 따른다. 답변의 Gemini 재시도는 답변 기능이 맡고, gateway는 한 번만 보낸다.

### 요청이 같다는 기준

기존 경로와 Spring AI 경로의 요청 본문을 JSON으로 파싱해 비교한다. 키 순서와 공백은 무시한다. 다음 차이만 허용한다.

- `User-Agent`를 비롯한 SDK 헤더, Gemini 키의 위치
- Gemini `systemInstruction`의 `role`
- Gemini `topP`. 대상 모델의 기본값을 명시해 보낸다. 기본값은 `GET /v1beta/models/{model}` 응답의 `topP`로 확인하고 값과 확인 날짜를 진행 기록에 남긴다. 확인한 값은 `QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P`에 적는다. 확인하지 못한 모델은 `http` 경로를 유지한다.

그 밖의 차이가 필요하면 전환을 멈추고 별도 변경으로 다룬다.

공급자가 3xx를 돌려주면 두 구현의 동작이 다르다. 직접 HTTP는 리다이렉트를 따라가지 않고 본문을 응답으로 읽는다. OpenAI SDK는 302를 따라가 호출이 늘어나며 공개 설정으로 끌 수 없다. 그 밖의 3xx는 HTTP 오류로 분류한다. 정상 endpoint에서는 생기지 않으므로 base URL을 최종 주소로 적는다.

### 스위치

| 키 | 값 | 미설정일 때 |
| --- | --- | --- |
| `QUERY_FORGE_LLM_PLANNER_CLIENT` | `http`, `spring_ai` | `QUERY_FORGE_LLM_CLIENT` |
| `QUERY_FORGE_LLM_ANSWER_CLIENT` | `http`, `spring_ai` | `QUERY_FORGE_LLM_CLIENT` |
| `QUERY_FORGE_LLM_REWRITE_CLIENT` | `http`, `spring_ai` | `QUERY_FORGE_LLM_CLIENT` |
| `QUERY_FORGE_LLM_CLIENT` | 기존 키. `spring_ai`와 `spring-ai`를 모두 받는다. | `spring_ai`(04-E 전에는 `http`) |

04-B 전에는 스위치가 없고 provider가 `openai`로 시작하면 Spring AI를 먼저 시도했다. 이 자동 선택은 없앴다. 기본 설정에서는 예외가 나거나 실패한 뒤 직접 HTTP로 가던 경로이므로, 04-D까지는 기준 동작과 같은 `http`를 기본값으로 두었고 04-E에서 `spring_ai`로 바꿨다. 새 키에 지원하지 않는 값이 있으면 설정 오류로 알린다. `QUERY_FORGE_LLM_CLIENT`의 그 밖의 값은 이전처럼 직접 HTTP로 처리한다.

재작성 스위치는 온라인, 미리보기, Agentic, 평가에 함께 적용한다. 온라인과 공식 평가가 다른 전송 경로를 쓰지 않게 하기 위해서다. 평가 실행 중에는 스위치를 바꾸지 않는다.

## 실행 단계

한 세션에 한 단계만 진행한다. 각 단계는 따로 커밋하고 되돌릴 수 있어야 한다.

### 04-A. 기준 테스트 보강

운영 코드를 바꾸지 않는다. 지금 있는 [ProviderRequestContractTest.java](../../../backend/src/test/java/io/queryforge/backend/rag/provider/springai/integration/ProviderRequestContractTest.java)는 OpenAI 직접 호출만 다루고 Spring AI gateway를 mock으로 바꾼다.

1. 세 기능의 Gemini 요청 URL, 본문, 호출 횟수를 가짜 서버로 고정한다.
2. 두 공급자의 401, 429, 503, 빈 응답, 후보 없음, 잘못된 JSON, 키 미설정, timeout에서 결과와 호출 횟수를 고정한다. timeout은 테스트에서 짧게 바꿀 수 있어야 하며, 방법이 없으면 04-B에서 추가한다.
3. 위 "현재 Spring AI 경로의 결함"을 실제 `ChatClient`로 재현해 기록한다. 고치면 결과가 바뀔 테스트이므로 기준 계약과 구분한다.

완료: 보존할 호출 계약 표의 각 행을 확인하는 테스트가 있다.

### 04-B. gateway 계약과 직접 HTTP 통합

1. gateway 요청·결과 타입과 `http` 구현을 만든다. 세 서비스에 중복된 OpenAI·Gemini 요청 조립과 응답 추출을 옮긴다.
2. 각 서비스에는 프롬프트 구성, 파싱, fallback을 남긴다. 프롬프트 구성과 파싱은 기능별 클래스로 나눈다. 세 파서의 허용 범위가 다르므로 하나로 합치지 않는다.
3. 기능별 스위치를 넣고, 기존 Spring AI 시도와 실패 후 직접 HTTP 재호출을 제거한다. 04-D 전까지 `spring_ai`를 지정하면 지원하지 않는 설정으로 처리한다.
4. 재작성 프롬프트의 파일 선택 순서와 프롬프트 ID를 유지한다.

완료: 04-A의 기준 테스트가 검증 내용을 바꾸지 않고 통과하며, 세 서비스에 HTTP 전송 코드가 없다. provider가 `openai`이고 나머지가 기본값일 때도 직접 HTTP로 동작한다. 여기까지만 적용해도 중복 제거와 결함 해소의 효과가 있다.

### 04-C. 설정 정리

1. [application.yml](../../../backend/src/main/resources/application.yml)의 Spring OpenAI 기본 주소를 `https://api.openai.com/v1`로 고친다. 이 값은 Spring AI 임베딩도 사용하므로 [DenseEmbeddingService.java](../../../backend/src/main/java/io/queryforge/backend/rag/embedding/service/DenseEmbeddingService.java)의 선택 조건과 요청 경로를 함께 확인한다.
2. 채팅 경로에서 더 쓰지 않는 `spring.ai.openai.chat.*` 설정을 정리하고, `.env.example`에 스위치를 추가한다. `spring.ai.model.chat`의 기본값 `none`은 유지한다.
3. [01의 유효값 표](01-runtime-and-api-contracts.md#배포와-모델)를 새 선택 규칙으로 고친다.

완료: 설정 파일, `.env.example`, 01 문서의 키와 기본값이 코드와 같다. Spring AI 임베딩을 켰을 때 `/v1/embeddings`로 요청한다.

### 04-D. Spring AI 구현

1. OpenAI와 Gemini의 `spring_ai` 구현을 "재현하는 조건" 표대로 만든다. 기본 스위치는 `http`로 둔다.
2. 같은 입력을 두 구현에 보내 요청 본문, 호출 횟수, 결과 분류를 비교한다. 기능 3개와 공급자 2개의 조합을 모두 확인한다.
3. 서버 기본값과 다른 모델을 지정한 평가 요청을 확인한다. 서버 기본이 Gemini일 때 OpenAI 모델을 지정하는 경우와 그 반대를 포함한다.
4. 의존성 추가 후 애플리케이션 context가 뜨고, 채팅 Bean이 자동으로 생기지 않는지 확인한다.

완료: 여섯 조합에서 허용한 차이만 남는다. 운영 동작은 아직 바뀌지 않는다.

### 04-E. 기능별 전환

계획, 답변, 재작성 순으로 한 기능씩 기본 스위치를 `spring_ai`로 바꾼다. 기능마다 다음을 마친 뒤 다음 기능으로 간다.

1. 대상 테스트를 `http`와 `spring_ai` 양쪽에서 통과시킨다.
2. 실제 공급자에 소규모로 호출해 성공 여부, 지연, 토큰, 응답 모델을 기록한다. 비용이 드므로 호출 수와 모델을 알리고 승인을 받는다.
3. 전환한 값과 되돌리는 값을 진행 기록에 적는다.

2026-12-27에 세 기능의 기본값을 `spring_ai`로 바꿨다. 2번은 마치지 못했다. 계획 기능의 실제 호출 4회가 두 경로 모두 HTTP 402로 거절됐고, 소유자가 실제 확인 없이 전환하기로 결정했다. 근거는 가짜 서버로 요청과 결과를 비교한 테스트다. 결과와 남은 일은 [진행 기록](progress.md)에 있다.

공식 평가는 재작성 진단(`trace.retrievalTrace.generation`)의 선택 필드 `transport`에 실제로 쓴 전송 경로를 `http` 또는 `spring_ai`로 남긴다. 모델을 호출하지 않았으면 null이다. `topP`를 확인하지 않은 Gemini 모델은 스위치가 `spring_ai`여도 `http`로 남는다. 비교할 실험 행은 모두 같은 전송 경로로 실행하고, 이 값이 섞이지 않았는지 확인한다.

## 실제 모델 확인의 한계

- 같은 요청이라도 모델 응답은 달라진다. 구현이 같은지는 기록된 요청·응답으로 판정하고, 실제 호출은 연결과 지연을 확인하는 데만 쓴다. 검색 지표의 작은 변화로 동등성을 판정하지 않는다.
- 03의 공식 v2 실측과 Anchor on/off 결과는 아직 없다. 이 결과를 04의 시작이나 완료 조건으로 삼지 않는다. 다만 재작성을 전환한 뒤 실측하면 이전 이력과 전송 경로가 다르므로 결과에 표시한다.
- 요청한 모델과 응답한 모델을 둘 다 기록한다. Gemini API는 2026-12-01부터 `gemini-2.5-flash` 요청을 `gemini-3.5-flash-lite`로 보낸다. 이 모델은 카탈로그에 있으므로 그 이전 결과와 같은 모델로 비교하지 않는다. 기본 모델 `gemini-2.5-flash-lite`는 종료일이 공지되지 않았다. 다만 확인한 공식 문서는 2026-10-22 판이다. 실제 확인에는 이 모델을 쓰고, 호출 직전에 공지를 다시 확인한다. 카탈로그 변경은 별도 작업이다. [Google 담당자 답변](https://discuss.ai.google.dev/t/does-existing-gemini-2-5-flash-access-survive-a-billing-account-change/201155) · [Gemini 모델 종료 일정](https://ai.google.dev/gemini-api/docs/deprecations)

## 완료 기준

- 세 기능과 두 공급자의 여섯 조합이 `spring_ai`로 동작하고, 기능별 스위치로 `http`에 되돌릴 수 있다. 되돌린 상태의 테스트도 통과한다.
- 기록된 응답을 재생하면 후보, 계획, 답변 DTO와 HTTP 오류가 기준과 같다. 최대 호출 횟수가 계약 표를 넘지 않고, 진단의 횟수가 실제 호출 횟수와 같다.
- `ProviderRequestContractTest`, `ChatModelSettingsTest`, `ChatAnswerServiceTest`, `AgenticQueryPlannerServiceTest`, `RewriteGenerationDiagnosticsTest`, `RagServiceTest`, `RagControllerWebTest`가 통과한다. 재작성을 바꾼 단계에서는 `RagRetrievalExecutionServiceTest`, `RagRetrievalEvalServiceTest`, `AgenticRetrievalServiceTest`도 실행한다.
- 직접 HTTP 구현을 없앨지는 04 완료 후 별도로 정한다.

## 참고

[Spring AI 2.0.0 릴리스](https://github.com/spring-projects/spring-ai/releases/tag/v2.0.0) · [ChatClient 문서](https://docs.spring.io/spring-ai/reference/2.0/api/chatclient.html) · [OpenAI 모델·retry 설정](https://docs.spring.io/spring-ai/reference/2.0/api/chat/openai-chat.html) · [평가 API](../../api/rag_api.md#9-post-apiragevalretrieval)
