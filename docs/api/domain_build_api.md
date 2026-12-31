# 문서 사이트 구축 API

등록한 문서 사이트를 수집하고, 한국어 합성 질의를 만들어 재작성에 쓸 메모리까지 한 번에 구축합니다. 비용이 드는 단계는 관리자가 화면에서 승인해야 시작합니다. 구현은 `backend/src/main/java/io/queryforge/backend/agent/domainbuild/`에 있습니다.

## 진행 순서

| 상태 | 하는 일 | LLM 비용 |
| --- | --- | --- |
| `collecting` | 문서 수집, 본문 정리, 청크 분할, 저장, 색인. 이미 색인된 도메인은 건너뛴다 | 없음 |
| `waiting_approval` | 예상 호출 수와 비용을 보여 주고 승인을 기다린다. 24시간이 지나면 `expired` | 없음 |
| `generating` | 승인한 청크에서 합성 질의를 만든다. 영어 문서와 한국어 질의이므로 전략 C만 쓴다 | 있음 |
| `gating` | 이 구축이 만든 질의만 게이팅한다 | 있음 |
| `building_memory` | 통과한 질의로 메모리를 만들고, 재작성에 쓸 수 있는 상태인지 확인한다 | 없음 |

끝난 상태는 `ready`, `failed`, `cancelled`, `expired`입니다. 도메인 하나에서는 구축을 한 번에 하나만 실행합니다. 각 단계는 기존 수집 파이프라인과 LLM 작업을 그대로 쓰므로 실행 이력과 작업 목록에도 나타납니다.

저장소에 설정이 있는 연구용 문서(Kubernetes, Spring 등)는 모든 청크가 색인된 도메인만 구축합니다. 평가 문항이 이 청크를 정답으로 가리키므로 다시 수집하지 않습니다.

첫 구축은 청크 100개까지로 결과를 확인하고, 완료된 구축이 있으면 1,000개까지 늘릴 수 있습니다. 같은 전략의 질의가 이미 있는 청크는 다시 고르지 않습니다. 구축을 마치지 못하고 끝난 청크만 다시 고릅니다. 제외한 문서 폴더는 다음 구축에도 이어집니다.

## 엔드포인트

모두 관리자 로그인과 CSRF 토큰이 필요합니다. MCP 토큰과 파이프라인 토큰으로는 열 수 없습니다.

| 요청 | 동작 |
| --- | --- |
| `GET /api/admin/domains/{domainRef}/builds` | 최근 구축 20개. `domainRef`는 도메인 키 또는 UUID |
| `POST /api/admin/domains/{domainRef}/builds` | `requestKey`로 구축을 시작한다. 같은 키로 다시 부르면 기존 구축을 돌려준다 |
| `GET /api/admin/builds/{buildId}` | 단계별 상태, 호출 수, 비용, 승인할 내용 |
| `POST /api/admin/builds/{buildId}/plan` | `chunkCount`, `queriesPerChunk`, `llmModel`, `utilityThreshold`, `finalScoreThreshold`, `excludedPaths`, `redoOldQuestions`를 바꾸고 다시 계산한다. 생략한 값은 유지한다. `excludedPaths`는 질문을 만들지 않을 문서 주소의 폴더(`/docs/reference/`) 목록이고, 빈 목록이면 아무것도 빼지 않는다. 해당하는 문서가 없는 폴더는 400. `redoOldQuestions`가 `true`면 도메인 구축 전에 만든 질문이 있는 청크도 고른다. 예전 질문은 지우지 않고, 새 메모리와 중복 검사에는 넣지 않는다 |
| `POST /api/admin/builds/{buildId}/approve` | 화면에서 본 내용의 `planHash`를 보낸다. 그 사이 내용이 바뀌었으면 409 |
| `POST /api/admin/builds/{buildId}/cancel` | 진행 중인 단계를 멈춘다. 만든 질의와 색인은 남는다 |
| `POST /api/admin/builds/{buildId}/retry` | 실패한 단계부터 이어서 한다. 기한이 지난 승인은 새로 계산한다 |

오류는 `ProblemDetail`이며 `code`는 `not_found`, `invalid_argument`, `conflict`, `step_not_started`입니다.

## 예상 비용

호출 수는 청크마다 요약 2회, 생성 1회, 게이팅 최대 1회로 셉니다. `query-forge.build.llm-call-unit`이 `query`면 생성과 게이팅을 질의마다 셉니다. 규칙에서 탈락한 질의는 LLM으로 채점하지 않으므로 실제 게이팅 호출은 이보다 적을 수 있습니다. 비용은 청크 길이와 `configs/app/llm_usage_policy.yml`의 단가로 계산한 추정이며 실제 청구 금액과 다를 수 있습니다. 작업마다 예상 호출 수에 20%를 더한 최대 호출 수를 넘으면 `llm_job_call_limit_reached`로 멈춥니다.

하루 한도에서 남은 금액보다 예상 비용이 크면 `budget.expectedCostOverRemaining`이 `true`입니다. 승인은 할 수 있지만 한도에 닿으면 `llm_daily_limit_reached`로 멈추고, 자정이 지난 뒤 이어서 할 수 있습니다. 이어서 할 때는 저장된 질의를 다시 만들지 않습니다.

## 한계

- 등록한 사이트의 용어는 저장하지 않으므로 생성 프롬프트에 용어 목록이 비어 들어갑니다.
- 완료된 구축의 메모리가 채팅에 자동으로 적용되지는 않습니다. 채팅 설정은 관리자가 바꿉니다.
