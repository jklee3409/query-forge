# progress.md

## [2026-12-31] 예전 질문이 있는 청크도 새로 만드는 선택

- 계획에 `redoOldQuestions`를 추가했다. 도메인 구축 전에 만든 질문(생성 배치에 구축이 없음)이 있는 청크도 고른다. 예전 질문은 지우지 않고, 새 메모리와 중복 검사에는 구축으로 만든 질문만 들어간다. 스키마 변경은 없다.
- 게이팅이 끝나면 backend가 결과 행을 다시 쓰면서 `search_rank`를 버리던 것을 이어 받게 했다. 구축 연습에서 찾았고 테스트를 추가했다.
- `DomainBuildIntegrationTest` 15건과 MCP 테스트 7건을 통과했다. V48인 DB 사본에서 V49~V52 적용, 비용 한도에서 멈춤, 이어서 하기, Spring의 예전 질문 분리를 확인했다. [제작 순서](../docs/domain_build_runbook.md)

## [2026-12-31] 이미 수집한 연구용 문서도 도메인 구축에서 받음

- Kubernetes와 Spring처럼 저장소에 설정이 있는 문서도 모든 청크가 색인돼 있으면 구축한다. 평가 문항이 이 청크를 정답으로 가리키므로 다시 수집하지 않고, 색인이 빠져 있으면 멈춘다.
- 계획에 `excludedPaths`를 추가했다. 이 폴더의 문서로는 질문을 만들지 않고, 다음 구축에도 이어진다. 해당하는 문서가 없는 폴더는 오타로 보고 거부한다. 승인, 호출 상한, 이어서 하기는 그대로이고 스키마 변경은 없다.
- 관련 테스트 17건을 통과했다. DB 사본에서 Kubernetes와 Spring이 승인 대기까지 가고, 고른 100개에 뺀 폴더의 문서가 없는 것을 확인했다.

## [2026-12-31] 도메인 구축이 청크 단위로 질문을 만들고 채점

- `query-forge.build.llm-call-unit`의 기본값을 `chunk`로 두고 승인하는 계획에 담는다. 예상 호출 수와 금액도 이 단위로 계산한다. 이 값이 없는 이전 계획은 질문마다 부른다. 스키마 변경은 없다.
- 채점의 통과 점수, 짧은 길이 제한을 받는 유형, 도메인 안의 중복 검사를 게이팅 작업에 넘긴다. Admin에서 따로 실행하는 생성과 게이팅의 기본값은 그대로다.
- `DomainBuildIntegrationTest` 11건을 통과했다.

## [2026-12-31] 평가 API가 실제로 실행한 조건을 응답에 기록

- 응답의 `condition`에 재작성, 메모리, Anchor, 모델 등 실제 실행 조건을 담고, Admin 결과의 `metric_contribution.condition`에 남긴다. 버전이 없는 평가도 재작성 진단과 채택하지 않은 쪽의 검색 결과를 trace로 준다. 스키마 변경은 없다.
- `rewrite_memory_enabled=false`로 메모리 없는 재작성을 실행할 수 있다. 평가의 `selective_rewrite`도 채팅처럼 Anchor 설정을 따른다. 전에는 버전이 없는 평가가 이 설정을 무시했고, 공식 평가의 `anchor_aware_rewrite`는 설정이 꺼져 있으면 Anchor 없이 돌았다. 채팅의 동작은 그대로다.
- 남은 문제: 채팅에서 `anchor_aware_rewrite`를 골라도 Anchor 설정이 꺼져 있으면 Anchor를 쓰지 않는다.
- 평가 API, 채팅, Admin 결과 저장의 관련 테스트를 통과했다. 전체 테스트와 실제 모델 호출은 하지 않았다.

## [2026-12-31] 평가 API의 재작성 채택 규칙을 채팅과 통일

- `eval_policy_version`이 없는 검색 평가도 `RewriteDecisionPolicy.decide`로 채택을 정한다. 전에는 원 질문보다 나쁜 후보도 그대로 썼다. 예전 동작은 `rewrite_rule=legacy_best_candidate`를 적은 요청에만 남겼다. 임계값과 계산식, 채팅의 동작은 그대로다.
- 응답의 `rewriteRule`, Admin 결과의 `metric_contribution.rewrite_rule`, 실행 설정에 규칙을 남기고, 실험 비교가 설정 차이로 보여 준다. Admin 작업은 버전이 없는 평가에서도 검색 실행 ID를 `eval-answer`에 넘긴다. 스키마 변경은 없다.
- 남은 문제: 원 질문과 재작성 질문의 confidence는 각 질문의 단어로 계산해서 엄밀히 비교할 수 없다. 버전이 없는 Admin 실행은 `forced_retrieval_mode`가 모든 행에 적용돼 `raw_only` 행도 재작성으로 실행된다.
- 같은 질문을 채팅과 평가 API에 보내 결론을 비교하는 테스트를 추가했고 관련 테스트를 통과했다. 전체 테스트와 실제 모델 호출은 하지 않았다.

## [2026-12-30] 요청 추적 번호와 채팅 지표

- 요청마다 추적 번호 하나를 만들어 로그, 응답의 `X-Trace-Id`, `online_queries.metadata`에 남긴다. Micrometer Tracing을 쓰고 외부로 보내지 않는다. 예외의 스택은 한 번만 찍고 인자와 결과는 기록하지 않는다. 모든 컨트롤러와 서비스의 로그 모양이 바뀐다.
- 답변하지 못한 질문에 `failure_type`을 저장한다. 공급자의 오류 문구가 스택에 붙어 API 키가 로그에 남을 수 있던 문제를 고쳤다. 스키마 변경은 없다.
- 채팅 단계, 모델 호출, 토큰, 계획기 결과를 지표로 잰다. `/actuator/metrics`는 로그인한 관리자만 본다.
- 관련 단위·통합 테스트를 통과했고, 임시 DB와 가짜 모델 서버로 앱을 띄워 로그와 지표를 확인했다. 실제 모델 호출과 전체 테스트는 하지 않았다.

## [2026-12-30] 계획기 응답을 record로 읽고 실패 원인 기록

- Agentic 계획기의 응답을 `BeanOutputConverter`로 `PlannerResponse`에 담는다. 코드 블록이나 앞뒤의 글은 전처럼 무시한다. 프롬프트에 없던 `queries` 필드와 문자열 항목은 더는 받지 않는다. 읽지 못하면 다시 부르지 않고 원 질문으로 검색한다.
- 읽지 못한 원인을 `INVALID_FORMAT`과 `NO_USABLE_SUBQUERY`로 나눠 로그와 계획의 `failure_type`에 남긴다. 전에는 흔적이 없었다. 계획에는 시스템 프롬프트의 식별값 `planner_prompt_hash`도 저장한다. 스키마 변경은 없다.
- `QUERY_FORGE_LLM_STRUCTURED_OUTPUT_MODELS`에 적은 모델에는 응답의 JSON 스키마를 함께 보낸다. 기본값은 비어 있어 모델에 보내는 요청은 전과 같다. 실제 모델에서 스키마를 받는지는 확인하지 않았다.
- 관련 단위 테스트와 통합 테스트를 통과했다. HTTP와 Spring AI가 같은 본문을 보내는 것을 가짜 서버로 확인했다. 전체 테스트는 돌리지 않았다.

## [2026-12-30] 결정에 쓰지 않는 재작성 후보를 만들지 않음

- 채팅 모드가 `raw_only`(라우터 꺼짐)나 `memory_only_*`이면 재작성 LLM을 부르지 않는다. 전에는 후보를 만들고 검색해 저장한 뒤 결정에는 쓰지 않았다. 이 모드의 응답과 `rewrite_candidates`, `rewrite_candidate_log`에는 이제 후보가 없다. Agentic 하위 질의도 같다.
- `selective_rewrite*`와 `rewrite_always`의 응답, 저장된 행, LLM 호출은 전과 같은 것을 비교해 확인했다. 검색 평가 API는 이 모드로 하위 질의를 실행하지 않아 영향이 없다. 관련 테스트를 통과했다.

## [2026-12-30] RagService.ask를 단계별 클래스로 분리

- 400줄이던 `ask`를 54줄로 줄이고 처리 순서만 남겼다. 요청 준비는 `ChatRequestPreparer`, 라우터 호출은 `ChatRouting`, 재작성은 `ChatRewriteFlow`, 온라인 기록은 `ChatTraceRecorder`, 단계별 시간은 `ChatTimings`가 맡는다. 응답, 저장되는 행, LLM 호출의 수와 순서는 그대로다. `AgenticChatService`의 긴 메서드는 나누지 않았다.
- 먼저 `ChatAskTraceIntegrationTest`로 모드별 저장 기록을 고정했다. 옮길 때마다 31가지 요청의 응답, 추적 테이블의 행, LLM 호출을 분리 전과 비교해 모두 같았다. 관련 단위 테스트와 통합 테스트도 통과했다. 실제 LLM은 부르지 않았고, 전체 테스트는 돌리지 않았다.
- 답변 생성이 실패하면 검색 기록까지 남고 `online_queries`의 결정 항목은 비어 있다. 전과 같은 동작이며 테스트로 고정했다.

## [2026-12-30] 채팅 API의 입력 검증과 오류 응답

- `/api/chat/ask`의 요청을 `@Valid`로 검사하고, 틀린 필드와 이유를 `errors`로 알린다. 질문은 1,000자까지 받는다. 임베딩 모델이 읽는 512토큰에 맞춘 값이며, 평가 데이터에서 가장 긴 질문은 237자다.
- 오류 응답에 예외 메시지를 넣지 않고 `code`로 원인을 구분한다. 없는 도메인은 400에서 404로, 채팅 설정 문제는 400에서 409로, 답변 모델의 실패는 500에서 502로 바뀌었다. 서버 안에서 난 `IllegalArgumentException`은 400이 아니라 500이다. Gemini 503과 비용 한도 응답은 그대로다.
- 평가 API와 관리 API의 오류 형식은 그대로다. Python 평가가 `detail`을 진단에 쓴다.
- 관련 단위 테스트와 통합 테스트를 통과했다. 답변 모델 호출은 가짜로 바꿔 실제 LLM을 부르지 않았다. 전체 테스트는 돌리지 않았다.

## [2026-12-30] 숨은 대체 동작과 쓰지 않는 값 정리

- Spring AI 질문 임베딩과 vector store 연동을 제거했다. `QUERY_FORGE_DENSE_EMBEDDING_CLIENT=spring_ai`면 질문만 다른 모델로 임베딩해 Python 모델로 저장한 벡터와 비교했고, 호출이 실패하면 로그 없이 Python 모델로 바뀌었다. 그 모델로 청크나 메모리를 저장하는 경로가 없어 맞는 결과가 나올 수 없었다. 예전 설정이 남아 있으면 시작할 때 경고하고 무시한다. 기본 설정의 동작은 같다.
- 계획기에 하위 질의의 `weight`를 요청하지 않는다. 받아도 결과 병합에 쓰지 않았다. 응답과 저장 기록의 필드는 1.0으로 남긴다. 계획 프롬프트가 바뀌어 Agentic 실행의 하위 질의는 전과 다를 수 있다. Python 평가의 계획기는 그대로다.
- 라우터가 판단에 쓰지 않던 검색 점수 인자를 없앴다. `rawRetrievalConfidence` 기록은 그대로다. 파이프라인 중복 실행 오류의 깨진 문구도 고쳤다.
- 단위 테스트 10개 클래스 104건과 앱을 띄우는 통합 테스트 3개 클래스 20건을 통과했다. LLM은 부르지 않았다.

## [2026-12-30] 두 검색의 순위로 최종 순서 결정

- 글자 검색을 고친 뒤 줄었던 `hybrid`의 최종 5개를 되돌렸다. 순서는 의미 검색과 글자 검색의 순위를 가중 RRF(k=60)로 합쳐 정한다. 의미 검색에는 dense 가중치를, 글자 검색에는 bm25와 technical 가중치의 합을 쓴다. 문서의 점수는 재작성 채택에 쓰여 전과 같은 값을 남기므로, 순서와 점수의 크기가 다를 수 있다.
- Cohere 없이 대체 재정렬까지 거친 320문항의 최종 5개다. 글자 검색 수정 전, 수정 후, 이번 순으로 `db_ann` `hybrid`는 180, 172, 182개, `local` `hybrid`는 83, 91, 93개, `local` `bm25_only`는 8, 71, 131개다. `hybrid`는 처음보다 나빠지지 않은 정도다.
- `local` `hybrid`에서 재정렬에 넘기는 10개에 정답이 든 질문은 102, 125, 106개다. 글자 검색에만 있는 청크는 기본 가중치에서 앞쪽에 오르기 어렵다.
- 저장된 Kubernetes 재작성 560건으로 채택을 다시 계산했다. 채택 수는 430, 429, 428건, 최종 5개에 정답이 든 건수는 295, 291, 308건이다. 대체 재정렬도 순서를 유지하게 바꾸면 292건으로 줄어 그대로 두었다.
- 메모리 순서는 바꾸지 않았다. 대상 Java 9개 클래스 103건을 통과했다. LLM과 Cohere는 부르지 않았다.

## [2026-12-30] 글자 검색 후보의 정렬

- 글자 검색이 단어 하나라도 걸린 행을 ID 순으로 50개까지 잘라 정답이 빠졌다. 청크는 전문 검색 점수 순으로 먼저 찾고, 50개가 안 되면 LIKE로 채운다. 메모리는 LIKE 조건을 그대로 두고 전문 검색 점수, 일치한 패턴 수, ID 순으로 정렬한다.
- 질의 안에서 `tsvector`를 만들면 질문당 약 1초가 걸려 V52로 `corpus_chunks.search_vector`와 GIN 색인을 추가했다. 기존 컬럼과 행은 그대로다. 되돌릴 때는 코드를 먼저 되돌리고 새 마이그레이션에서 `ALTER TABLE corpus_chunks DROP COLUMN search_vector;`를 실행한다.
- 임시 DB에 Kubernetes 청크 3,013개를 넣고 영어 160문항을 `db_ann`으로 쟀다. 후보 50개에 정답이 든 질문은 14개에서 148개, `bm25_only`의 최종 5개는 7개에서 63개로 늘었다.
- 기본값인 `hybrid`의 최종 5개는 126개에서 119개로 줄었고, 한국어 160문항은 55개에서 54개가 됐다. 최종 점수가 흔한 단어도 똑같이 세어 의미 검색으로 찾은 정답을 밀어낸다. 최종 점수는 재작성 채택에도 쓰여 이번에 바꾸지 않았다.
- 대상 Java 10개 클래스 77건과 Python 8건을 통과했다. 실제 DB에는 적용하지 않았다.

## [2026-12-30] 문서 사이트 구축 작업과 승인

- 수집, 색인, 질의 생성, 게이팅, 메모리 구축을 구축 작업 하나로 이었다. 단계는 DB에 저장해 backend를 다시 시작해도 이어지고, 실패한 단계부터 다시 할 수 있다. V51은 새 테이블 3개만 추가한다.
- 유료 단계 앞에서 멈추고 예상 호출 수와 비용을 보여 준다. 로그인한 관리자만 승인할 수 있다. MCP 도구 4개는 등록, 시작, 상태, 취소만 한다.
- 메모리까지 실행해 보니 질의와 게이팅 결과에 도메인이 비어 있어 재작성에 쓸 수 없었다. 구축이 만든 행에 도메인을 채워 고쳤다. 기존 행은 바꾸지 않는다.
- `DomainBuildIntegrationTest`, `McpServerIntegrationTest`, `SecurityIntegrationTest`를 통과했다. DB 사본과 가짜 LLM 서버로 등록부터 메모리까지 실행하고 402, 하루 한도, 취소, 강제 종료 뒤 이어하기를 확인했다. 기존 데이터는 그대로다. 실제 LLM은 부르지 않았다.

## [2026-12-30] LLM 사용량 기록, 하루 한도, 로그인

- 재작성, 플래너, 답변의 LLM 호출을 `llm_usage`에 남긴다. 부르기 전에 최대 비용을 예약하므로 동시에 불러도 하루 한도를 넘지 않는다. 한도나 단가가 없으면 부르지 않는다. V50은 새 테이블만 추가한다.
- 생성 작업이 402 같은 거절에도 끝없이 재시도하던 문제를 고쳤다. 거절, 한도, 단가 누락은 한 번에 실패로 끝내고 만든 질의는 남긴다. 응답 형식 오류는 전처럼 재시도하지만 하루 한도에서 멈춘다.
- Spring Security로 로그인을 추가했다. `/mcp`와 검색 평가 API는 각각 정해진 토큰으로만 연다. 비밀번호가 없으면 잠근 채 시작한다. CORS는 열지 않았다.
- URL과 메서드 인자, 오류 메시지를 통해 로그에 남던 API 키를 제거했다.
- 인증을 바꾼 뒤 대상 15개 클래스 128건을 통과했다. DB 사본과 가짜 LLM 서버에서 채팅, 한도 초과, 402, 생성 작업, 검색·답변 평가를 실행했고 기존 데이터는 그대로다. 실제 LLM은 부르지 않았다.

## [2026-12-28] 등록한 사이트의 색인과 한국어 검색

- 등록한 사이트는 적재한 뒤 그 도메인의 청크만 바로 색인하고, 채팅 설정이 없으면 의미 검색(`db_ann`, hybrid)을 켠다. 이미 있는 설정은 바꾸지 않는다. 다시 시도한 실행은 받아 둔 페이지부터 이어받고 사이트 전체를 처리한다.
- 색인이 끝났는지를 도메인별로 센다. 전체 청크로 세던 탓에 새 도메인을 등록하면 색인이 끝난 기존 도메인의 실험까지 거절됐다. 통합 테스트로 재현한 뒤 고쳤다. `chunk-embeddings/status`에 선택 값 `domain_id`를 추가했다.
- 질문 임베딩 프로세스를 계속 띄워 재사용한다. 10분 동안 쓰지 않거나 앱이 끝나면 같이 끝난다. 질문 20개의 벡터가 이전 방식과 같고, 첫 질문 뒤에는 평균 19ms가 걸린다. 메모리는 약 800MB를 쓴다. 마이그레이션은 없다.
- 실제 DB 백업을 복원한 임시 DB에서 FastAPI 문서 151쪽을 화면으로 등록해 청크 642개를 색인했다. 한국어 질문 14개 중 정답 문서가 5위 안에 든 것은 12개이고, 해시 임베딩은 1개다. 동작 확인용이며 성능 수치로 쓰지 않는다. 기존 도메인 4개의 문서, 청크, 용어, 벡터와 질문 12개의 검색 결과는 전과 같다.

## [2026-12-28] 문서 사이트 등록과 도메인 목록 도구

- 사이트를 등록할 때 내부망 주소, 0.5초 미만의 요청 간격, 300을 넘는 페이지 상한, 사용 조건을 확인하지 않은 요청을 거부한다. 허용 범위는 시작 주소와 같은 사이트로 제한한다. 등록 정보는 git에서 제외한 `data/sources/`에 저장하고 `configs/app/sources/`의 ID는 덮어쓸 수 없다.
- 도메인을 만들 때 문서 언어에 맞는 생성 방식을 등록한다. 영어는 A–E, 한국어는 F·G이고 그 밖의 언어는 거부한다. 이미 있는 도메인은 바뀌지 않는다.
- MCP 기본 목록에 `list_domains`를 추가해 3개가 됐다. 마이그레이션은 없다.
- 대상 13개 클래스 106건을 통과했다. 실제 DB에 앱을 붙여 실행하지 않았다.
- FastAPI 문서 153쪽을 임시 DB에 등록, 수집, 저장해 청크 652개를 만들고 MCP 도구로 검색했다. 임시 DB는 지웠다.

## [2026-12-27] 평가 문항 삭제 차단과 실험 비교 보완

- V49가 `eval_samples`를 참조하는 외래키 6개를 `ON DELETE CASCADE`에서 `RESTRICT`로 바꾼다. 문항을 지울 때 과거 실험의 질의별 결과가 함께 지워지던 경로를 막는다. 실험 삭제와 데이터셋 삭제는 그대로 동작한다. 실험 실행 API에서 `build-eval-dataset`을 뺐다.
- MCP 기본 목록은 문서 도구 2개다. 실험 조회 도구 4개는 `QUERY_FORGE_MCP_EXPERIMENT_TOOLS_ENABLED=true`로 추가한다. 실험 비교는 실행 당시 질문이 다른 문항을 빼고 개수를 알리며, 모두 다르면 거절한다.
- 대상 10개 클래스 68건을 통과했다. 실제 DB의 사본에 V49를 적용해 76개 테이블의 행 수가 그대로이고, 참조된 문항의 삭제는 거부되고 참조되지 않은 문항은 지워지는 것을 확인했다. 사본의 비교 가능한 실험 쌍 687개 중 103개가 거절 대상, 49개가 일부 제외 대상이다.
- V49를 되돌리려면 새 마이그레이션에서 아래를 실행한다. 사본에서 확인했다.

```sql
ALTER TABLE eval_dataset_item DROP CONSTRAINT eval_dataset_item_sample_id_fkey, ADD CONSTRAINT eval_dataset_item_sample_id_fkey FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
ALTER TABLE rag_test_result_detail DROP CONSTRAINT rag_test_result_detail_sample_id_fkey, ADD CONSTRAINT rag_test_result_detail_sample_id_fkey FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
ALTER TABLE rag_rewrite_anchor_eval DROP CONSTRAINT rag_rewrite_anchor_eval_sample_id_fkey, ADD CONSTRAINT rag_rewrite_anchor_eval_sample_id_fkey FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
ALTER TABLE eval_judgments DROP CONSTRAINT eval_judgments_sample_id_fkey, ADD CONSTRAINT eval_judgments_sample_id_fkey FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
ALTER TABLE retrieval_results DROP CONSTRAINT retrieval_results_eval_sample_id_fkey, ADD CONSTRAINT retrieval_results_eval_sample_id_fkey FOREIGN KEY (eval_sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
ALTER TABLE rerank_results DROP CONSTRAINT rerank_results_eval_sample_id_fkey, ADD CONSTRAINT rerank_results_eval_sample_id_fkey FOREIGN KEY (eval_sample_id) REFERENCES eval_samples (sample_id) ON DELETE CASCADE;
```

## [2026-12-27] 실험 비교와 문서 조회를 제공하는 읽기 전용 MCP 서버

- `agent.analysis`가 두 실험의 점수와 설정 차이, 나빠진 질의를 계산하고 `agent.mcp`가 이를 도구 6개로 `/mcp`에서 제공한다. `QUERY_FORGE_MCP_ENABLED`의 기본값은 꺼짐이며, 다른 웹페이지의 Origin과 로컬이 아닌 Host를 거부한다. 조회는 읽기 전용 트랜잭션에서 실행한다.
- 실험 결과의 `metric_contribution`에 재작성에 실제로 쓴 모델과 전송 경로(`rewrite_generation`)를 함께 저장한다. 이전 실험은 `unknown`이다.
- 대상 17개 클래스 129건을 통과했다. 실제 DB의 사본에서 도구 6개를 HTTP로 호출해 비교, 질의 조회, 비교 거절을 확인했고 도구 호출로 늘어난 쓰기는 없었다. 로컬 임베딩 설정에서 새 질의의 검색은 32~68초가 걸린다.

## [2026-12-27] LLM 실패 원인 기록과 실험 유효성 표시

- 모델 호출이 실패하면 종류, 상태 코드와 키를 가린 공급자 오류 앞부분을 로그에 남기고, 재작성 진단과 계획 metadata에 종류와 상태 코드를 넣는다. 실험 응답에는 `rewriteValidity`(`clean`, `degraded`, `not_applicable`, `unknown`)를 추가했다. 공식 실험이 아니면 성공 여부를 알 수 없어 `unknown`이다.
- 리랭커는 실제로 순서를 정한 방식의 이름을 기록한다. 서버는 기본적으로 `127.0.0.1`에서만 받고 `SERVER_ADDRESS`로 바꾼다.
- 대상 18개 클래스 315건을 통과했다. Docker가 꺼져 있어 전체 앱 기동과 PostgreSQL 통합 테스트는 실행하지 못했다.

## [2026-12-27] 기본 전송 경로를 Spring AI로 전환

- 계획, 답변, 재작성의 기본 전송 경로를 `spring_ai`로 바꿨다. `QUERY_FORGE_LLM_<PLANNER|ANSWER|REWRITE>_CLIENT=http`로 기능별로 되돌린다. `topP`를 확인하지 않은 Gemini 모델은 `http`를 유지한다.
- 근거는 가짜 서버 비교 테스트다. 실제 공급자의 성공 응답으로는 확인하지 못했다.
- 대상 15개 클래스 284건을 통과했다. Docker가 꺼져 있어 PostgreSQL 통합 테스트는 실행하지 못했다.

## [2026-12-27] Gemini topP 기본값과 실제 호출 확인 시도

- 모델 정보 API에서 확인한 `gemini-2.5-flash-lite=0.95`를 topP 기본값으로 넣고, 환경변수를 켜야만 실행되는 `RealProviderCheckTest`를 추가했다.
- 계획 기능의 실제 호출 4회가 두 전송 경로 모두 HTTP 402로 거절돼 기본 경로는 `http`로 유지했다. 원인은 확인하지 못했다.
- 대상 15개 클래스 277건을 통과했다. Docker가 꺼져 있어 PostgreSQL 통합 테스트는 실행하지 못했다.

## [2026-12-27] 재작성 진단에 전송 경로 추가

- 공식 평가 trace의 재작성 생성 진단에 `transport`(`http`, `spring_ai`, 호출하지 않았으면 null)를 추가했다. 기존 필드는 바꾸지 않았다.
- 대상 8개 클래스 221건을 통과했다.

## [2026-12-27] Spring AI 모델 호출 구현

- `spring-ai-google-genai`와 `SpringAiChatClient`를 추가하고 `ChatModelGateway`가 스위치에 따라 직접 HTTP나 Spring AI로 한 번 보내게 했다. 기본값은 `http`다. `QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P`에 없는 Gemini 모델은 `http`로 보낸다.
- `ChatTransportEquivalenceTest`로 두 구현의 요청 본문, 결과, 실패 처리, 호출 횟수를 비교했다. 대상 14개 클래스 262건과 PostgreSQL 통합 테스트 `AdminConsoleRagIntegrationTest` 12건을 통과했다. 외부 공급자는 호출하지 않았다.

## [2026-12-27] Spring AI 설정 정리와 재작성 스위치 검증 시점 변경

- `application.yml`의 Spring OpenAI 기본 주소에 `/v1`을 붙이고 쓰지 않는 `spring.ai.openai.chat.*`를 지웠다. 재작성은 프롬프트 파일을 찾기 전에 전송 경로 설정을 확인한다.
- `SpringAiOpenAiConfigurationTest`를 추가해 임베딩 요청 경로 `/v1/embeddings`와 채팅 모델 Bean 미생성을 확인했다. 대상 8개 클래스 107건과 PostgreSQL 통합 테스트 `AdminConsoleRagIntegrationTest` 12건을 통과했다.

## [2026-12-27] 모델 호출 gateway와 직접 HTTP 통합

- 재작성·계획·답변의 공급자 호출을 `rag.provider.chat`의 `ChatModelGateway`와 `HttpChatClient`로 모으고 프롬프트 구성과 파싱을 기능별 `prompt` 패키지로 나눴다. Spring AI 선행 시도와 `SpringAiChatGateway`를 제거하고 기능별 전송 경로 스위치를 추가했다. `spring_ai`는 04-D 전까지 설정 오류다.
- 요청 timeout 처리와 스위치 우선순위 테스트를 추가했다. 대상 12개 클래스 176건과 PostgreSQL 통합 테스트 `AdminConsoleRagIntegrationTest` 12건을 통과했다. 외부 공급자는 호출하지 않았다.

## [2026-12-27] 모델 호출 기준 테스트 보강

- `ProviderRequestContractTest`에 재작성·계획·답변의 Gemini 요청과 두 공급자의 401·429·503, 빈 응답, 결과 없음, 잘못된 JSON, 키 미설정 처리를 추가했다. `CurrentSpringAiPathTest`는 실제 `ChatClient`로 현재 Spring AI 경로의 결함을 재현하며, 04-B에서 기대값이 바뀐다. 운영 코드는 바꾸지 않았다.
- 두 클래스 61건과 기존 답변·Planner·재작성 진단·모델 설정 테스트 10건을 통과했다. 외부 공급자는 호출하지 않았다.

## [2026-11-26] 공식 평가 검색 산출물 복구

- 같은 설정의 파일 유실·손상은 행 잠금 아래 완료된 검색 항목을 다시 열고 기존 backoff와 재시도 한도를 적용한다. 수동 재시도는 `failed`에서 실제로 `queued`로 바뀐 작업만 준비한다. 검색 재개 후 새 run ID를 답변에 전달하며 완료된 메모리와 이전 검색 이력을 보존한다.
- `LlmJobFinalizationIntegrationTest` 12건에서 자동·수동 복구, 설정 불일치, 일반 답변 실패와 최종화·중지 회귀를 검증했다. `RagRetrievalEvalServiceTest` 41건을 통과했다.

## [2026-11-26] 공식 검색 평가 스냅샷과 등록 설정 적용

- 공식 재작성 평가의 명시적 batch·run ID와 서버 readiness를 강제했다. 등록 모델은 카탈로그 공급자의 직접 HTTP에 적용하고, Agentic 실행은 요청 최상위 제한을 우선한다.
- 대상 Java 102건을 통과했다. PostgreSQL에서 메모리가 없는 스냅샷의 HTTP 400을, 가짜 OpenAI 서버에서 선택 모델과 호출 수를 확인했다.

## [2026-11-26] 공식 RAG 검색 평가 v2와 작업 재개

- 공식 선택적 재작성에 공통 채택 규칙을 적용하고, 공급자 미호출과 실패를 구분해 원 질의로 진행한다. 원 질의 행은 활성 채팅 스냅샷을 상속하지 않는다.
- 관리자 등록에 고정 스냅샷 세 조건과 `skip_to_raw`를 기록하고, 작업 재시도에서 완료된 retrieval run ID를 답변 단계에 전달한다. PostgreSQL 테스트의 대기 시각은 실제 스키마 제약을 만족하는 과거 값으로 고정했다.
- Java 대상 79건을 통과했다. Anchor 스위치에 따른 실제 프롬프트 입력과 PostgreSQL 작업 재개를 확인했다.

## [2026-11-26] Spring AI 이관 기준 테스트

- 가짜 provider로 재작성·Planner·답변의 직접 OpenAI 요청과 fallback을 검증했다. 신규 4건과 기존 답변·Planner 5건 통과.

## [2026-11-26] RAG 01 Runtime and API Contracts

- Reused `RagExecutionSettings` parameter names for recorded runs and promotion. Shared retriever defaults and write-time ranges, Agentic limit handling, singular snapshot fallback, and direct model selection by stage.
- Kept Admin catalog checks, readiness queries, evaluation overrides, Spring bean selection, and answer/rewrite/planner fallback behavior at their respective boundaries.
- Passed 102 targeted MVC, service and PostgreSQL integration tests. The promotion fixture leaves omitted fields and JSON null in the recorded config, checks explicit false and zero, and uses a stub executor.

## [2026-11-25] Session Summary (Chat Ask Orchestration)
- Grouped rewrite, memory, and candidate logs after the answer. Preserved the earlier retrieval and rerank writes so they remain available when answer generation fails.
- Shared original-query search and reranking with Java evaluation. Separated memory-query retrieval from the rewrite decision and covered threshold equality, tied candidates, and empty memory.
- Reused the loaded runtime config for readiness and the route context across live routing phases. Passed `RagExecutionSettings` through the existing Agentic request for chat and retrieval-only evaluation.
- Verified all 198 backend cases across the suite and a targeted rerun. The two corpus extraction cases passed with `QUERY_FORGE_PYTHON` set to a virtual environment containing `psycopg`. All 36 Python Java retrieval client and comparison cases passed.

## [2026-11-25] Session Summary (Shared Rewrite Candidate Execution)
- Unified selective and anchor-aware requests and results. Use `ExecutedRewriteCandidate` through chat selection and map candidate indexes to persisted IDs for trace writes and responses.
- Covered threshold adoption, stored candidate IDs, and the first candidate trace writes when a later candidate fails. Passed 119 targeted backend tests and 36 Python Java retrieval client and comparison tests.

## [2026-11-25] Session Summary (Shared RAG Execution Settings)
- Added `RagExecutionSettings` for the five numeric retrieval and rewrite parameters. Use catalog defaults and ranges for administrator settings and enforce shared execution bounds.
- Java evaluation preserves the rerank limit supplied by the experiment while supporting the existing Top-K-only request. Keep evaluation answer-free with `persistPolicy=NONE`.
- Passed 72 targeted backend tests, including PostgreSQL integration tests, and 36 Python Java retrieval client and comparison tests.

## [2026-11-25] Session Summary (Atomic LLM Worker Results)
- Prepare RAG report details and anchor rows once, then persist related results and batch, run, and job completion together. Keep subprocess execution and progress updates outside the result transaction.
- Lock the job row during finalization and during failure recording. Retain completed items and synthetic raw output for retry.
- Passed 53 targeted tests. PostgreSQL cases cover rollback on anchor insert or job completion failure, successful retry without running Python again, report validation, and pause or cancel requests.

## [2026-11-25] Session Summary (Package Roles Within Features)
- Added feature-local controller, service, repository, DTO, and other applicable role packages, and aligned unit, MVC, and integration test packages.
- Preserved the 133 existing HTTP mappings and 227 record declarations. Docker PostgreSQL-backed Gradle clean tests passed all 181 cases. The Java-backed Python checks passed 36 cases.

## [2026-11-25] Session Summary (RAG and Admin Source Packages)
- Separated RAG candidate selection, retrieval execution, agentic planning and fusion, runtime configuration and promotion, and trace queries and writes. Moved evaluation request overrides into the retrieval-only evaluation package.
- Separated admin evaluation dataset lifecycle, run history, anchor evaluation, and rewrite diagnostics. Moved corpus anchor lookup, extraction, normalization, and relation builds to the corresponding feature packages.
- Verified all 217 production and 27 test source types against their declared packages. All 181 Gradle clean tests and 36 Java-backed Python evaluation tests passed.

## [2026-11-25] Session Summary (Admin Domain Workspace)
- Moved domain identity, source membership, and method-policy persistence into their feature packages. The workspace assembles responses in the same transaction as each mutation. Corpus registration calls the source membership operation directly.
- Fixed JSONB type inference for a domain PATCH with omitted metadata. Added a PostgreSQL integration test for all seven domain routes and the persisted source association.
- Passed all 16 targeted domain workspace, corpus, and pipeline tests with Docker PostgreSQL.

## [2026-11-25] Session Summary (Feature Implementations and Contracts)
- Split console, corpus, domain, prompt, pipeline, and RAG implementations at their feature boundaries. Kept Spring/JDBC transactions, run and trace persistence rules, and the existing backend-managed Python commands.
- Shared domain-scoped retrieval between the ordinary and agentic paths. Located answer assembly in online chat and kept retrieval evaluation on the no-write path.
- Passed all 180 backend tests with Testcontainers and 36 targeted Python Java client and comparison tests. Verified 131 HTTP routes and 132 used DTO declarations against the previous version.

## [2026-11-24] Session Summary (Feature Package Refactor)
- Grouped RAG code and tests by chat, runtime, retrieval, eval, experiment, trace, embedding, provider, and persistence. Grouped admin code by console evaluation, jobs, scope, synthetic methods, corpus anchors, pipeline artifacts, execution, and source configuration.
- Kept the existing API and Spring wiring. Updated logging pointcuts and widened access for the existing methods used across feature packages.
- Restored Flyway initialization with the Spring Boot 4 starter. Spring AI PGVector is selected explicitly through `QUERY_FORGE_SPRING_AI_VECTORSTORE_TYPE=pgvector`. Test overrides load alongside production configuration defaults.
- Declared the optional corpus domain ID as a UUID for PostgreSQL. Updated SQL and pipeline fixtures, isolated test-generated source configurations, and verified React routes and the static bundle separately.
- Ran `gradlew.bat clean test --max-workers=2` with Docker and a Python environment containing the anchor extraction dependencies. Passed all 180 backend tests, including 41 Docker-backed tests. Passed 36 targeted Python Java retrieval client and comparison tests.

## [2026-07-06] Session Summary (Boot 4 + Spring AI Adapter Migration)
- What was done: Migrated backend Gradle/Spring dependencies to Spring Boot `4.1.0`, Gradle `8.14.3`, Spring AI `2.0.0`, Boot 4 MVC/AspectJ starters, explicit Testcontainers BOM, and Boot 4 Jackson2 compatibility.
- Spring AI result: Added `SpringAiChatGateway`, `SpringAiEmbeddingGateway`, and `SpringAiVectorStoreGateway`. Answer generation, rewrite candidate generation, and agentic query planning can now use Spring AI chat when configured; dense query embeddings can use Spring AI embeddings when explicitly configured and dimension-compatible; all paths fall back to the existing implementation unless Spring AI is available and selected.
- Boundary: Existing online chat, StrategyRouter, agentic retrieval, retrieval eval, trace persistence, and repository-backed PGVector SQL behavior remain unchanged as the Java source-of-truth pipeline. Spring AI PGVector/VectorStore is present for integration readiness, not yet the default retrieval engine.
- Test migration: Updated Boot 4 MVC test imports and replaced `@MockBean` with `@MockitoBean` where needed; added tests for Spring AI answer/planner/embedding adapter behavior.
- Validation: `.\gradlew.bat compileJava compileTestJava` passed; focused RAG/Spring AI adapter tests passed; full `.\gradlew.bat test` passed.

## [2026-06-30] Session Summary (Retrieval Eval Rewrite Defaults)
- What was done: Set Retrieval Eval Lab rewrite-strategy defaults to the current Java runtime/research defaults: threshold `0.05`, retrieval Top-K `10`, rerank Top-N `5`, memory Top-N `5`, rewrite candidates `2`, agentic max subqueries `4`, and RRF K `60`.
- Runtime catalog result: `configs/app/model_catalog.yml` now publishes the missing memory/rewrite/agentic default ranges, and `AdminConsoleService` merges catalog ranges over Java fallback ranges so omitted catalog keys no longer erase runtime defaults.
- Validation: `AdminConsoleRagIntegrationTest` passed; `npm run build` passed and refreshed the backend-served React bundle; `git diff --check` reported only LF-to-CRLF warnings.

## [2026-06-25] Session Summary (Admin GUI Runtime Parameter Parity)
- What was done: Extended Admin RAG test run requests so GUI-provided `memoryTopN`, `rewriteCandidateCount`, `agenticMaxSubqueries`, and `agenticRrfK` are persisted into the Java retrieval eval runtime config.
- Admin/apply result: `AdminConsoleService` now exposes default ranges for those parameters, records them in run config and initial retrieval/rewrite config, and `ChatRuntimeConfigService.applyRagRunConfig` promotes the same agentic planner/RRF values into online chat metadata.
- Boundary: Retrieval execution, query rewrite, router, agentic retrieval, and RRF behavior remain Java source-of-truth; this change only wires GUI-supplied runtime parameters through existing Java services.
- Validation: Focused AdminConsole/RAG eval/RagService/ChatRuntimeConfig tests passed; `npm run build` refreshed the backend-served React bundle; `git diff --check` reported only existing LF-to-CRLF warnings.

## [2026-06-25] Session Summary (Admin RAG Router Eval Java Runtime Integration)
- What was done: Added backend support for GUI-driven retrieval eval execution settings and no-write Java agentic retrieval eval.
- Eval endpoint result: `RagRetrievalEvalRequest` accepts `runtimeConfig`; `RagRetrievalEvalService` overlays request-local runtime settings on chat config, supports forced `agentic_multi_query`, and routes `strategy_router` decisions including `AGENTIC_MULTI_QUERY` through `AgenticRetrievalService` with `RagPersistPolicy.NONE`.
- Agentic no-write result: `AgenticRetrievalService.AgenticExecutionRequest` now carries `persistPolicy`; no-write eval uses transient candidate keys when DB candidate IDs are absent and still returns final RRF merged docs.
- Admin/apply result: `AdminConsoleService` records Java backend, router/forced mode, and agentic flags from GUI request values; `ChatRuntimeConfigService.applyRagRunConfig` promotes successful runs to online chat without leaking agentic enablement into non-agentic forced modes.
- Online chat result: `/api/chat/ask` now enters agentic execution only when mode is forced `agentic_multi_query` or the Java router selects `AGENTIC_MULTI_QUERY`; a mere metadata flag no longer forces all non-agentic modes into agentic execution.
- Validation: `.\gradlew.bat compileJava`, `.\gradlew.bat testClasses`, focused `RagRetrievalEvalServiceTest`, `RagRetrievalEvalControllerTest`, `RagServiceTest`, `AgenticRetrievalServiceTest`, `QueryStrategyRouterTest`, `RagRetrievalExecutionModelTest`, and `AdminConsoleRagIntegrationTest` passed.

## [2026-06-25] Session Summary (Phase 11A Agentic No-Write Retrieval Eval Design)
- What was done: Completed the backend-facing Phase 11A design audit and documented the no-write agentic eval plan without modifying production Java code.
- Current blocker recorded: `AgenticRetrievalService` request/result records are inner records, the service hardcodes `RagPersistPolicy.ONLINE_QUERY` for adapter calls, and eval still blocks forced/router-selected agentic modes.
- Design decision: Phase 11B should use Option A, adding `persistPolicy` to `AgenticExecutionRequest`, allowing `onlineQueryId=null` only for `NONE`, threading no-write policy through adapter calls, and using transient candidate identities.
- Eval endpoint contract: `/api/rag/eval/retrieval` should later allow forced and router-selected agentic only as retrieval-only `persistPolicy=NONE`, while keeping `answerGeneration=true`, `ONLINE_QUERY`, and `TRACE_ONLY` blocked.
- Not implemented: No backend service/controller/DTO behavior change, no `/api/chat/ask` behavior change, no StrategyRouter rule change, no DB schema/migration.
- Validation: `.\gradlew.bat test --tests io.queryforge.backend.rag.service.AgenticRetrievalServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagRetrievalEvalServiceTest --tests io.queryforge.backend.rag.controller.RagRetrievalEvalControllerTest` passed; `git diff --check` passed.
- Next recommended phase: Phase 11B backend no-write agentic eval implementation and tests.

## [2026-06-25] Session Summary (RAG Java Source-of-Truth Migration Phase 11-0 Audit)
- What was done: Completed the backend Phase 11-0 structure/state audit without production Java changes.
- Audit result: Confirmed `/api/chat/ask` supports explicit and router-selected `AGENTIC_MULTI_QUERY` through `AgenticRetrievalService`, while `POST /api/rag/eval/retrieval` supports only `raw_only`, `selective_rewrite`, `anchor_aware_rewrite`, and `strategy_router` when the router stays non-agentic.
- Agentic eval blocker: Eval blocks forced agentic with `unsupported_agentic_eval` and router-selected agentic with `unsupported_router_agentic_eval`; `AgenticRetrievalService` still calls persistence adapters with `RagPersistPolicy.ONLINE_QUERY` and requires online-query/candidate identity for current traces.
- Validation: `QueryStrategyRouterTest`, `RagRetrievalEvalServiceTest`, and `RagRetrievalEvalControllerTest` passed.
- Next recommended phase: Phase 11A should design no-write agentic eval before changing backend execution or endpoint behavior.

## [2026-06-25] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 10D)
- What was done: Completed a read-only backend final acceptance audit for the Java source-of-truth migration and changed only progress documentation.
- Router result: Confirmed `QueryStrategy.AGENTIC_MULTI_QUERY`, conservative router selection gated by `metadata_json.agenticMultiQueryEnabled`, `/api/chat/ask` dispatch through `AgenticRetrievalService`, and subquery recursion guard metadata.
- Eval result: Confirmed `POST /api/rag/eval/retrieval` stays retrieval-only, defaults `persistPolicy=NONE`, rejects `answerGeneration=true`, and blocks both forced and router-selected agentic eval.
- Validation: `.\gradlew.bat compileJava`, requested `/api/chat/ask` regression tests, requested router/eval tests, Python policy tests, frontend build, and `git diff --check` passed.
- Remaining risks: No DB schema or migration changed; no live browser/DB runtime smoke was run.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 10C)
- What was done: Refreshed the backend-served React bundle after Chat Settings and Live Chat frontend changes for router/agentic runtime visibility.
- Runtime/API result: No Java DTO/service/repository/controller contract was changed. `routerEnabled` remains explicit; `agenticMultiQueryEnabled` is controlled through existing `metadata_json.agenticMultiQueryEnabled` and existing backend readers.
- Eval result: Java retrieval eval endpoint behavior was unchanged; forced `agentic_multi_query` and router-selected agentic eval remain blocked, preserving the Java-backed non-agentic source-of-truth contract.
- Static bundle: `npm run build` updated `src/main/resources/static/react/index.html` and replaced the hashed JS asset.
- Validation: Requested `/api/chat/ask` regression command and router/eval command passed; Python Java-backed eval policy tests passed.
- Remaining risks: No DB schema/migration change; no Java endpoint contract change; live browser smoke was not run.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 10B)
- What was done: Added backend router-selected agentic strategy support and tests while preserving existing `/api/chat/ask` and retrieval eval endpoint contracts.
- Strategy/router result: `QueryStrategy.AGENTIC_MULTI_QUERY` was added. The router selects it only for conservative multi-intent queries when router and agentic metadata are enabled, readiness is good, memory fallback is not active, and anchor/specific raw rules do not win.
- `/ask` result: `RagService.ask` connects router-selected agentic to `AgenticRetrievalService`; existing explicit `agenticMultiQueryEnabled` execution remains unchanged. Route metadata records agentic eligibility/candidate signals.
- Recursion/eval result: `AgenticRetrievalService` marks internal subquery routing with an `agenticSubquery` guard, preventing router-selected agentic recursion. `RagRetrievalEvalService` blocks router-selected agentic with `unsupported_router_agentic_eval`, while forced `agentic_multi_query` stays blocked.
- Admin GUI impact: None; no frontend/admin files, build, DB schema, migration, Python eval, endpoint path, or large controller contract changes were introduced. Phase 10C still owns GUI exposure/regression.
- Validation: `.\gradlew.bat compileJava`, `.\gradlew.bat test --tests io.queryforge.backend.rag.service.QueryStrategyRouterTest`, `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest`, `.\gradlew.bat test --tests io.queryforge.backend.rag.service.AgenticRetrievalServiceTest`, `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagRetrievalEvalServiceTest --tests io.queryforge.backend.rag.controller.RagRetrievalEvalControllerTest`, requested controller regression, Python policy tests, and `git diff --check` passed.
- Remaining risks: Agentic eval is still intentionally blocked because no-write agentic execution/persistence identity is unresolved; explicit live agentic enablement still has the existing online-query semantics.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 10A)
- What was done: Completed the backend-side StrategyRouter agentic enhancement audit without changing Java runtime behavior.
- Router/config result: `QueryStrategy` remains raw/selective/anchor only; `QueryRouteDecision` carries strategy/reason/router/fallback/metadata but no agentic-specific field; `routerEnabled` is read from `chat_runtime_config.metadata_json` and exposed through Chat runtime DTOs.
- `/ask` result: Current `/api/chat/ask` calls the router, records router metadata, and dispatches to `AgenticRetrievalService` only when `metadata_json.agenticMultiQueryEnabled` is true, not when the router chooses a strategy.
- Admin GUI impact: Backend request/response already carries `routerEnabled`; no backend DTO/schema change is required just to keep existing Chat Settings router toggle working. Agentic router controls would need a later explicit design if exposed.
- Eval risk: `RagRetrievalEvalService` currently switches over router strategies for `strategy_router` and blocks only forced `agentic_multi_query`; Phase 10B must add an explicit router-selected-agentic blocked/warning branch before enabling router agentic selection.
- Phase 10B/10C proposal: Phase 10B should cover enum/rule/tests and `/ask` agentic dispatch policy plus eval blocking; Phase 10C should cover GUI exposure/regression and frontend build/smoke.
- Validation: `.\gradlew.bat test --tests io.queryforge.backend.rag.service.QueryStrategyRouterTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest --tests io.queryforge.backend.rag.controller.RagRetrievalEvalControllerTest` passed; `python -m unittest pipeline.tests.test_java_retrieval_client pipeline.tests.test_retrieval_eval_compare -q` passed; `git diff --check` passed.
- Remaining risks: Agentic path still uses online-query persistence semantics; eval no-write support must remain blocked unless a separate persistPolicy design is implemented.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 7E)
- What was done: Strengthened `RagRetrievalEvalControllerTest` as the Java retrieval eval endpoint smoke/contract audit; no production code was changed.
- Endpoint contract audit: `POST /api/rag/eval/retrieval` success remains 200 with ordered `retrievedChunkIds`, `retrievedDocs` and 1-based ranks, `query`, `finalQuery`, `forcedMode`, `selectedMode`, `persisted=false`, `persistPolicy=NONE`, warnings array, and no `answer` field. 400 `ProblemDetail` coverage now includes missing `domainId`, blank `query`, `answerGeneration=true`, `ONLINE_QUERY`, `TRACE_ONLY`, `agentic_multi_query`, and unknown `forcedMode`.
- Boundary/result: Controller depends only on `RagRetrievalEvalService`; controller/service do not depend on `RagService`, `ChatAnswerService`, or `RagRepository`; existing `/api/chat/ask` regression tests passed.
- Supported/blocked modes: `raw_only`, `selective_rewrite`, `anchor_aware_rewrite`, and current `strategy_router` are supported; `agentic_multi_query`, `ONLINE_QUERY`, `TRACE_ONLY`, and `answerGeneration=true` remain blocked.
- Python readiness: Java endpoint path is available at `POST /api/rag/eval/retrieval`; Python should rely primarily on `retrievedChunkIds`, omit or send `persistPolicy=NONE`, omit or send `answerGeneration=false`, and must not request `agentic_multi_query` yet. Java supports non-agentic modes only in this phase.
- Validation: `.\gradlew.bat compileJava`, focused controller/service eval tests, the requested multi-`--tests` RAG regression command, and `git diff --check` passed.
- Remaining risks: Java-backed Python client wiring, agentic no-write eval, and eval `ONLINE_QUERY`/`TRACE_ONLY` remain future-phase work.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 7D)
- What was done: Added the retrieval-only eval HTTP controller `POST /api/rag/eval/retrieval` and exposed the existing eval service contract as the response body.
- Controller/error mapping: `RagRetrievalEvalController` delegates only to `RagRetrievalEvalService`; `RagRetrievalEvalException` now maps to 400 `ProblemDetail` with title `Retrieval eval request rejected` and `code`.
- Supported/blocked modes: Non-agentic `raw_only`, `selective_rewrite`, `anchor_aware_rewrite`, and current `strategy_router` remain service-supported; `agentic_multi_query`, `answerGeneration=true`, `ONLINE_QUERY`, and `TRACE_ONLY` remain rejected by the service and surface as 400.
- Scope: Existing `/ask` response shape and behavior were not changed; no answer generation, `createOnlineQuery`, `insertAnswer`, `AgenticRetrievalService`, DB schema, Python eval, router rule/enum, or Phase 7E work was added.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagRetrievalEvalServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.controller.RagRetrievalEvalControllerTest` passed; requested targeted RAG regression command passed.
- Remaining risks: Eval still supports no-write `persistPolicy=NONE` only; agentic no-write eval, `TRACE_ONLY`, and Python Java-client migration remain later phases.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 7C)
- What was done: Fixed the retrieval-only eval service error contract with `RagRetrievalEvalException` codes/messages and strengthened response mapping edge-case tests.
- Error/validation contract: `domainId_required`, `query_required`, `unsupported_persist_policy`, `unsupported_answer_generation`, `unsupported_forced_mode`, and `unsupported_agentic_eval` are now service-level codes; `persistPolicy` defaults to `NONE`, `answerGeneration` defaults to `false`, and `agentic_multi_query` remains blocked.
- Response contract: `retrievedChunkIds` preserves result order and duplicates, `retrievedDocs.rank` is 1-based, `contentPreview` is capped at 240 chars, `finalQuery` falls back to the original query, warnings default to an empty list, `includeTrace=true` returns minimal trace, `includeScores=false` nulls doc scores, and `includeMetadata=true` is reserved with a warning.
- Controller readiness: Phase 7D should map `RagRetrievalEvalException` to 400 `ProblemDetail`, use `/api/rag/eval/retrieval` as the candidate path, keep default `persistPolicy=NONE`, reject `answerGeneration=true`, reject or 422 `agentic_multi_query`, and return answer-free `retrievedChunkIds`-centered responses.
- Scope: No controller, endpoint, `/ask` response shape change, answer generation change, `createOnlineQuery`, `insertAnswer`, `AgenticRetrievalService` change, DB schema, Python eval, router enum/rule change, or Phase 7D implementation was added.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagRetrievalEvalServiceTest` passed; requested targeted RAG regression command passed.
- Remaining risks: `TRACE_ONLY`, `ONLINE_QUERY`, full metadata payloads, and agentic no-write eval remain unsupported for later phases.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 7B)
- What was done: Added retrieval-only eval DTOs and a `RagRetrievalEvalService` for the Phase 7B non-agentic minimum slice.
- DTO/service result: Added request/response/doc/trace DTOs with `persistPolicy=NONE`, `answerGeneration=false`, `retrievedChunkIds`, preview-only docs, and no answer text; the service validates requests, calls `RagRetrievalExecutionService` for raw/selective/anchor/current-router paths, and returns `persisted=false`.
- Mode coverage: `raw_only`, `selective_rewrite`, `anchor_aware_rewrite`, and current Java `strategy_router` are supported; `agentic_multi_query` is explicitly blocked because agentic no-write still needs the Phase 7A blocker resolved.
- Scope: No controller, endpoint, `RagService.ask()` call, `ChatAnswerService.generateAnswer`, `buildAnswer`, `createOnlineQuery`, `insertAnswer`, `AgenticRetrievalService` change, DB schema, Python eval, router enum/rule change, or Phase 7C work was added.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagRetrievalEvalServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `TRACE_ONLY` and `ONLINE_QUERY` remain unsupported for eval; Phase 7C should expose the service only after deciding controller error shape and keeping agentic blocked.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 7A)
- What was done: Completed a read-only backend boundary audit for retrieval-only eval and documented the Phase 7A service/DTO/no-write design in the migration guide.
- Design result: Non-agentic eval should bypass `RagService.ask()` and call `RagRetrievalExecutionService.executeRawOnly(...)`, `executeSelectiveRewrite(...)`, or `executeAnchorAwareRewrite(...)` through a future eval orchestration service.
- Persistence/answer policy: Eval defaults to `persistPolicy=NONE`, uses no `onlineQueryId`, returns `persisted=false`, and keeps `answerGeneration=false`; `ChatAnswerService.generateAnswer`, `buildAnswer`, `insertAnswer`, and `createOnlineQuery` must be skipped.
- Agentic blocker: `AgenticRetrievalService` currently hardcodes `RagPersistPolicy.ONLINE_QUERY`; Phase 7B should leave `agentic_multi_query` unsupported until no-write agentic identity/persistPolicy handling is implemented.
- Phase 7B slice: DTOs plus non-agentic `RagRetrievalEvalService` skeleton and service tests only; no endpoint exposure until no-write assertions pass.
- `/ask` impact: No production code, response shape, answer generation location, `insertAnswer`, `createOnlineQuery`, DB schema, Python eval, router enum/rules, or characterization tests were changed.
- Validation: `.\gradlew.bat compileJava` passed; `git diff --check` passed.
- Remaining risks: Legacy direct-write branches in `RagService` must stay out of eval orchestration; `TRACE_ONLY` remains unsupported.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6F)
- What was done: Audited backend non-agentic and agentic persistence boundaries for Phase 6F and strengthened `AgenticRetrievalServiceTest` with a no-direct-online-root/answer/decision/log-write assertion.
- Persistence boundary audit: Target non-agentic raw/selective/router-selected selective/anchor-aware writes are adapter-owned where the Phase 4 execution-service path is used, and target agentic subquery/final/log/decision/metadata writes are adapter-owned. `RagService` still directly owns `createOnlineQuery` and `insertAnswer`; legacy non-agentic fallback direct branches remain in code and should be kept out of the retrieval-only eval path.
- Retrieval-only eval readiness: `RagRetrievalExecutionService` returns docs without answer generation for non-agentic execution; `AgenticRetrievalService` returns merged docs without answer generation. `RagTracePersistenceService` keeps `NONE` as no-write and `TRACE_ONLY` / generic `ONLINE_QUERY` unsupported, but current `/ask` orchestration always creates an online root and stores an answer.
- `/ask` impact: No production execution logic, response shape, answer generation location, `insertAnswer`, `createOnlineQuery`, persistence movement, DB schema, eval endpoint, Python eval, router rule, or Phase 7 change was made.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.AgenticRetrievalServiceTest` passed; requested targeted RAG regression command passed.
- Remaining risks: Phase 7A needs an eval-specific orchestration boundary to skip `createOnlineQuery`, `ChatAnswerService.generateAnswer`, and `insertAnswer`, and should avoid legacy direct persistence branches by calling execution services plus `persistPolicy.NONE` explicitly.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6E)
- What was done: Added agentic-only online query decision and metadata merge persistence methods to `RagTracePersistenceService` and wired only `RagService.askAgentic` decision/metadata writes through them.
- Adapter connection: `ONLINE_QUERY + AGENTIC_MULTI_QUERY` now delegates agentic `upsertOnlineQueryDecision` and `mergeOnlineQueryMetadata` while preserving the existing online query ID, final query, decision reason, latency, and metadata envelope.
- `/ask` impact: Existing `/ask` response shape, `ChatAnswerService.generateAnswer`, `insertAnswer`, `createOnlineQuery`, Phase 6A/6B/6C/6D adapters, non-agentic adapters, `AgenticRetrievalService`, DB schema, eval endpoints, and Python eval code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest` passed; requested targeted RAG regression command passed.
- Remaining risks: `TRACE_ONLY` and generic `ONLINE_QUERY` remain unsupported; retrieval-only Java eval endpoint work remains for later phases.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6D)
- What was done: Added agentic-only rewrite log, memory retrieval log, and rewrite candidate log persistence methods to `RagTracePersistenceService` and wired only `RagService.askAgentic` log writes through them.
- Adapter connection: `ONLINE_QUERY + AGENTIC_MULTI_QUERY` now delegates agentic `createOnlineRewriteLog`, planner `insertMemoryRetrievalLog`, and persisted-candidate `insertRewriteCandidateLog`; adapter-returned `rewriteLogId` is passed to memory/candidate log requests.
- `/ask` impact: Existing `/ask` response shape, `ChatAnswerService.generateAnswer`, `insertAnswer`, `createOnlineQuery`, decision/metadata writes, final RRF adapter, Phase 6A/6B adapters, non-agentic adapters, DB schema, eval endpoints, and Python eval code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `TRACE_ONLY` and generic `ONLINE_QUERY` remain unsupported; agentic answer/decision/metadata writes remain direct by design for later phases.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6C)
- What was done: Added agentic final RRF rerank trace persistence to `RagTracePersistenceService` and wired only `RagService.askAgentic` final merged docs `agentic-rrf` rerank write through it.
- Adapter connection: `ONLINE_QUERY + AGENTIC_MULTI_QUERY` now delegates only the final `insertRerankResults` trace for `agentic-rrf`; Phase 6A subquery retrieval, Phase 6B candidate root/adoption, and non-agentic adapters stayed unchanged.
- `/ask` impact: Existing `/ask` response shape, `ChatAnswerService.generateAnswer`, `createOnlineQuery`, `insertAnswer`, decision/metadata/log writes, DB schema, eval endpoints, and Python eval code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `RagService.askAgentic` still owns answer, decision, metadata, rewrite/memory/candidate log persistence for later phases; `TRACE_ONLY` and generic `ONLINE_QUERY` remain unsupported.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6B)
- What was done: Added agentic-only candidate root/adoption persistence methods to `RagTracePersistenceService` and wired `AgenticRetrievalService` per-subquery rewrite candidate creation/adoption through them.
- Adapter connection: `ONLINE_QUERY + AGENTIC_MULTI_QUERY` now delegates only agentic candidate `createRewriteCandidate` / `markRewriteCandidateAdopted`; the Phase 6A subquery retrieval trace adapter remains unchanged.
- `/ask` impact: Existing `/ask` response shape, answer generation, `createOnlineQuery`, `insertAnswer`, `RagService.askAgentic` final RRF/decision/metadata/log persistence, non-agentic adapters, DB schema, eval endpoints, and Python eval code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.AgenticRetrievalServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `RagService.askAgentic` still owns final agentic persistence and answer flow for later phases; `TRACE_ONLY` and generic `ONLINE_QUERY` remain unsupported.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 6A)
- What was done: Added a Phase 6A agentic subquery retrieval trace request/scope to `RagTracePersistenceService` and wired `AgenticRetrievalService` subquery raw/candidate retrieval trace writes through it.
- Adapter connection: `ONLINE_QUERY + AGENTIC_MULTI_QUERY` now delegates only subquery `insertRetrievalResults` for raw and candidate retrieval traces; existing agentic candidate root/adoption repository writes remain in `AgenticRetrievalService`.
- `/ask` impact: Existing `/ask` response shape, answer generation, `createOnlineQuery`, `insertAnswer`, final agentic RRF write, decision/metadata/log persistence, non-agentic adapter behavior, DB schema, eval endpoints, and Python eval code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.AgenticRetrievalServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: Phase 6A intentionally leaves agentic candidate root/adoption and `RagService.askAgentic` direct writes for later phases; `TRACE_ONLY` and generic `ONLINE_QUERY` remain unsupported.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5G)
- What was done: Audited non-agentic persistence adapter coverage before Phase 6 and strengthened `RagServiceTest` agentic boundary coverage for direct writes that intentionally remain outside `RagTracePersistenceService`.
- Coverage result: raw_only retrieval/rerank/decision/metadata writes are adapter-owned; selective/router-selected selective/anchor-aware candidate root/adoption, candidate retrieval/rerank, rewrite/memory/candidate logs, decision, and metadata writes are adapter-owned. Rewrite-path raw baseline retrieval and legacy fallback direct writes remain in `RagService` by current code.
- Agentic inventory: Confirmed agentic direct writes remain in `AgenticRetrievalService` and `RagService.askAgentic`; no agentic persistence was moved.
- Scope: No production execution logic, `/ask` response shape, answer generation location, `createOnlineQuery`, `insertAnswer`, DB schema, eval endpoint, Python code, or Phase 6 work was changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `TRACE_ONLY` and generic `ONLINE_QUERY` remain intentionally unsupported; Phase 6 still needs agentic side-effect control, including direct writes in `AgenticRetrievalService` and `RagService.askAgentic`.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5F)
- What was done: Moved non-agentic online query decision and metadata merge persistence for raw_only, selective, router-selected selective, and anchor-aware live chat paths behind `RagTracePersistenceService`.
- Scope: `ONLINE_QUERY` now covers `upsertOnlineQueryDecision` / `mergeOnlineQueryMetadata` for the target non-agentic paths only. Existing `/ask` response shape, answer generation, `insertAnswer`, `createOnlineQuery`, raw_only trace adapter behavior, candidate adapters, rewrite/memory/candidate log adapters, agentic persistence, DB schema, eval endpoints, and Python code stayed unchanged.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `TRACE_ONLY` and generic `ONLINE_QUERY` remain intentionally unsupported; agentic side-effect control and Java eval endpoint work remain later phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5E)
- What was done: Extended `RagTracePersistenceService` to own non-agentic online rewrite log, memory retrieval log, and rewrite candidate log persistence, then wired selective/router-selected selective/anchor-aware `/ask` paths to delegate those writes.
- Scope: `ONLINE_QUERY` now covers only those non-agentic log writes. `/ask` response shape, answer generation, `insertAnswer`, `createOnlineQuery`, decision/metadata writes, raw_only adapter behavior, candidate root/adoption adapter behavior, candidate retrieval/rerank adapter behavior, agentic persistence, DB schema, eval endpoints, and Python code stayed unchanged.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: `TRACE_ONLY` remains unsupported; generic `ONLINE_QUERY`, agentic side-effect control, and eval endpoint work remain later phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5D)
- What was done: Extended `RagTracePersistenceService` to own non-agentic rewrite candidate root creation and adoption marking, and wired selective/router-selected selective/anchor-aware `/ask` paths to use it.
- Scope: `ONLINE_QUERY` now covers `createRewriteCandidate` / `markRewriteCandidateAdopted` only for the target non-agentic rewrite candidate paths. Existing `/ask` response shape, answer generation, `insertAnswer`, `createOnlineQuery`, decision/metadata writes, rewrite/memory/candidate logs, raw_only trace behavior, candidate retrieval/rerank trace behavior, agentic persistence, DB schema, eval endpoints, and Python code stayed unchanged.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed.
- Remaining risks: `TRACE_ONLY` remains unsupported; generic `ONLINE_QUERY`, rewrite/memory/candidate log migration, and agentic side-effect control remain later phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5C)
- What was done: Added rewrite candidate trace persistence support to `RagTracePersistenceService` and delegated selective/router-selected selective/anchor-aware candidate retrieval and adopted-candidate rerank trace writes from `RagService`.
- Scope: Candidate `insertRetrievalResults` / `insertRerankResults` writes now pass through the adapter for the non-agentic rewrite paths only. Candidate creation/adoption, answer generation, `insertAnswer`, online query decision/metadata updates, raw_only adapter behavior, agentic persistence, DB schema, eval endpoints, and Python code stayed unchanged.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed.
- Remaining risks: `TRACE_ONLY` remains unsupported and generic `ONLINE_QUERY` is still intentionally not implemented; rewrite/memory/candidate logs and agentic side effects remain later-phase migration work.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5B)
- What was done: Connected raw_only online trace persistence to `RagTracePersistenceService` for the existing retrieval/rerank trace writes while preserving `/ask` answer generation, response shape, and remaining persistence locations.
- Scope: `ONLINE_QUERY` is implemented only for raw_only retrieval/rerank write phases; `NONE` remains no-write and `TRACE_ONLY` remains unsupported. `createOnlineQuery`, `upsertOnlineQueryDecision`, `mergeOnlineQueryMetadata`, `insertAnswer`, selective/anchor/agentic persistence, DB schema, eval endpoints, and Python code were not moved or changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: The adapter now owns only the raw_only retrieval/rerank rows; later phases must avoid broadening `ONLINE_QUERY` or `TRACE_ONLY` without first defining online query root and non-raw trace semantics.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 5A)
- What was done: Added `RagTracePersistenceService` skeleton with a small persistence request/result contract and explicit `persistPolicy` handling.
- Scope: Implemented `NONE` as no DB write; left `TRACE_ONLY` and `ONLINE_QUERY` explicitly unsupported for Phase 5A. `RagService.ask`, answer generation, existing online persistence write locations, agentic logic, DB schema, eval endpoints, and Python code were not changed.
- Validation: `.\gradlew.bat compileJava` passed; `.\gradlew.bat test --tests io.queryforge.backend.rag.service.RagTracePersistenceServiceTest` passed; requested targeted RAG regression command passed; `git diff --check` passed.
- Remaining risks: Phase 5B must map existing online trace material into this adapter without changing write timing; `TRACE_ONLY` may still require careful online query root semantics because current trace tables are centered on `online_query_id`.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 4E)
- What was done: Organized `RagRetrievalExecutionService` non-agentic results behind a shared `NonAgenticExecutionResult` contract and `RetrievalMaterial`, and enriched rewrite candidate material with candidate index, metadata, retriever/reranker metadata, chunk id helpers, confidence, and latency.
- Scope: Result/material contract cleanup only; raw_only, non-anchor selective, anchor-aware execution behavior, `/ask` response shape, answer generation, online persistence write locations/policy, agentic path, DB schema, eval endpoint, Python code, and Phase 2 public models were left unchanged.
- Validation: `.\gradlew.bat compileJava` passed; requested targeted RAG regression command including `io.queryforge.backend.rag.service.RagRetrievalExecutionServiceTest` passed; `git diff --check` passed.
- Remaining risks: Candidate-based final-query/adoption trace is still decided in `RagService`; Phase 5 must map this material into a persistence adapter without moving writes or changing `/ask`.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 4D)
- What was done: Added anchor-aware rewrite candidate execution to `RagRetrievalExecutionService` through `executeAnchorAwareRewrite(...)` and wired Java `/ask` anchor-aware routes to use it.
- Scope: Moved only anchor-aware candidate generation/retrieval/rerank/confidence material creation; `/ask` response shape, selective adoption logic, answer generation, online persistence writes, raw_only, non-anchor selective, agentic, DB schema, eval endpoint, and Python code were left unchanged.
- Validation: `.\gradlew.bat compileJava` passed; requested targeted RAG regression command including `io.queryforge.backend.rag.service.RagRetrievalExecutionServiceTest` passed; `git diff --check` passed.
- Remaining risks: Trace persistence, eval retrieval endpoint, agentic side-effect control, and broader Phase 2 model wiring remain future phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 4C)
- What was done: Extended backend `RagService` so router-selected non-anchor `SYNTHETIC_SELECTIVE_REWRITE` reuses `RagRetrievalExecutionService.executeSelectiveRewrite(...)`, while forced non-anchor selective remains on the same service path.
- Scope: Preserved raw_only Phase 4A wiring, `/ask` response shape, answer generation, online persistence writes, selective adoption logic, router rules/metadata, anchor-aware path, agentic production logic, DB schema, eval endpoint surface, and Python pipeline code.
- Validation: `.\gradlew.bat compileJava` passed; requested targeted RAG test command including `io.queryforge.backend.rag.service.RagRetrievalExecutionServiceTest` passed after correcting the new test input to avoid the existing router raw-only heuristic; `git diff --check` passed.
- Remaining risks: Anchor-aware/router broader extraction, trace persistence, eval endpoint, persistence policy application, and Phase 2 model wiring remain later-phase work.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 4B)
- What was done: Extended `RagRetrievalExecutionService` with a non-anchor selective rewrite execution slice and wired only forced `selective_rewrite` candidate generation/retrieval/rerank through it.
- Scope: selective_rewrite execution service slice only; raw_only Phase 4A path was preserved, anchor-aware/router/agentic branches stayed on the existing `RagService` flow, and all `/ask` answer/persistence writes remained in `RagService`.
- Validation: `.\gradlew.bat compileJava` passed; targeted RAG regression command including `io.queryforge.backend.rag.service.RagRetrievalExecutionServiceTest` passed; `git diff --check` passed.
- Remaining risks: The service still does not own anchor-aware, router-selected selective, persistence policy, trace persistence, eval endpoint wiring, or Phase 2 model integration.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 4A)
- What was done: Added `RagRetrievalExecutionService` as a raw-only execution slice and wired only the existing `RagService.ask` rawOnlyRoute retrieval/rerank block through it.
- Scope: raw_only execution service slice only; selective rewrite, anchor-aware rewrite, strategy router semantics, agentic execution, answer generation, persistence writes, DB schema, eval endpoint, and Python code were left unchanged.
- Validation: `.\gradlew.bat compileJava` passed; targeted RAG regression command including `io.queryforge.backend.rag.service.RagRetrievalExecutionServiceTest` passed; `git diff --check` passed.
- Remaining risks: The service intentionally supports only raw_only; Phase 2 models, trace persistence policy, eval endpoint wiring, and selective/anchor/router migration remain for later phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 3A)
- What was done: Extracted RagService's general non-agentic low-level retrieval helpers into `DomainScopedRetrievalService` while leaving `/ask` orchestration, answer generation, persistence writes, router decisions, and agentic execution wiring unchanged.
- Extracted helper/service: `DomainScopedRetrievalService` owns retrieval runtime option parsing, embedding literal creation, domain-scoped chunk/memory retrieval, candidate pool merge/ranking, and fused-score calculation.
- Validation: `.\gradlew.bat compileJava` passed; targeted RAG regression command including `io.queryforge.backend.rag.service.DomainScopedRetrievalServiceTest` passed; `git diff --check` passed.
- Remaining risks: Agentic helper duplication remains intentionally untouched for Phase 3B/6; Phase 4 still needs a separate non-agentic retrieval execution service without wiring Phase 2 models into `/ask`.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 2)
- What was done: Added RAG retrieval execution model types for request, result, trace, retrieved docs, persist policy, forced retrieval mode, and LLM call counts without wiring them into `RagService.ask`.
- Added models: `RagPersistPolicy`, `ForcedRetrievalMode`, `RagRetrievalExecutionRequest`, `RagRetrievalExecutionResult`, `RagRetrievedDoc`, `RagExecutionTrace`, `RagLlmCallCount`.
- Key decisions: Used `io.queryforge.backend.rag.model` because existing RAG API DTOs and router model contracts already live there; kept `ForcedRetrievalMode` separate from `QueryStrategy` and did not add `AGENTIC_MULTI_QUERY` to the router enum.
- Validation: `.\gradlew.bat compileJava` passed; requested targeted RAG tests plus `io.queryforge.backend.rag.model.RagRetrievalExecutionModelTest` passed; `git diff --check` passed.
- Remaining risks: The new models are not execution logic; Phase 3+ must still decide how to map router decisions, persistence policy, and trace JSON into services/endpoints.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 1)
- What was done: Expanded `RagServiceTest` with `/ask` characterization for raw-only, selective rewrite, anchor-aware rewrite, and agentic metadata paths; added `AgenticRetrievalServiceTest` for domain-scoped agentic subquery retrieval; extended `QueryStrategyRouterTest` for missing router fallback/selection metadata cases.
- Key decisions: Test-only backend change; no production Java logic, Python pipeline, DB migration, API response shape, router enum, eval endpoint, DomainRouter, or cross-domain retrieval changes were made.
- Issues encountered: Internal side-effect verification is intentionally mock-based and brittle by design because Phase 1 is pre-refactor characterization; no DB-backed trace integration test was added.
- Validation: `.\gradlew.bat compileJava` passed; requested targeted test set plus `io.queryforge.backend.rag.service.AgenticRetrievalServiceTest` passed.
- Next steps: Keep these tests as guards before extracting retrieval execution/persistence responsibilities in later phases.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide Phase 0)
- What was done: Recorded the backend-facing guidance for the Java source-of-truth migration in `../docs/rag-java-source-of-truth-migration-guide.md`.
- Key decisions: No backend production code changed; the guide requires Phase 1 `/ask` characterization tests before extracting retrieval execution from `RagService.ask`.
- Issues encountered: Documentation/progress only.
- Next steps: Add `/ask` regression tests covering raw/selective/anchor/agentic behavior before service extraction.

## [2026-06-22] Session Summary (Live Chat Agentic Multi-Query MVP)
- What was done: Added `AgenticQueryPlannerService`, `AgenticRetrievalService`, and `SearchResultMerger`, extended `RagDtos.AskResponse` with optional agentic metadata, and wired `RagService.ask` to use the new path only when `chat_runtime_config.metadata_json.agenticMultiQueryEnabled=true`.
- Key decisions: Preserved mandatory single-domain `domainId`, reused existing `QueryStrategyRouter` / `RewriteCandidateService` / domain-filtered retrieval for each subquery, executed subqueries sequentially, and stored plan/trace data in existing JSON metadata without a migration.
- Issues encountered: The agentic path intentionally records merged RRF output as the final rerank result (`agentic-rrf`) rather than adding a second external rerank stage, so score semantics differ from Cohere rerank rows.
- Next steps: Add Admin Chat Settings controls and snapshot-pinned retrieval evaluation mode after live MVP behavior is manually smoke-tested.

## [2026-06-22] Session Summary (Live Chat Gemini 503 Retry)
- What was done: Added a `GeminiServiceUnavailableException`, Gemini 503 one-shot retry in `ChatAnswerService`, and a RAG API ProblemDetail response with `errorCode=GEMINI_SERVICE_UNAVAILABLE`, retry metadata, and the user-facing Gemini failure message.
- Key decisions: Limited retry behavior to Gemini answer generation 503 responses and preserved existing generic `IllegalStateException` handling for non-503 answer failures.
- Issues encountered: `RagService.ask` is non-transactional and commits online query/retrieval/rerank rows before answer generation succeeds, so answer-stage failures can leave incomplete chat traces; this was documented as a bug candidate and not fixed in this task.
- Next steps: Design an atomic chat trace finalization or explicit failed-query state before expanding answer-stage retry/reporting.

## [2026-06-16] Session Summary (Live Chat Real LLM Answer Path)
- What was done: Added `ChatAnswerService` so `RagService.ask` now generates the final chat answer through Gemini/OpenAI instead of the old extractive snippet concatenation, and extended `AskResponse` / `answers` persistence to include answer model plus cited document/chunk IDs.
- Key decisions: Reused the existing retrieval/rewrite flow and defaulted the answer-stage model to `gemini-2.5-flash-lite`. Added `RuntimeEnvService` so rewrite and answer stages can read model/provider credentials from process env or repo-root `.env`, which matches how the local backend is started.
- Issues encountered: The previous `bootRun` process was still serving the old code path until restart; after restart, live `/api/chat/ask` returned a Gemini answer with cited IDs and non-trivial answer latency.
- Next steps: Keep the answer prompt and citation filtering conservative so future UI detail changes do not require API contract churn.

## [2026-06-16] Session Summary (Live Chat Dense Embedding Windows Quoting Fix)
- What was done: Fixed `DenseEmbeddingService` so the inline Python script used for live-chat dense query embeddings survives Windows `python -c` argument parsing and no longer throws `NameError: name 'utf' is not defined`.
- Key decisions: Left the chat API/retrieval flow untouched and changed only the Python literal quoting inside the embedded script from double quotes to single quotes.
- Issues encountered: The same script worked when piped to Python stdin but failed when passed as a Windows native `-c` argument, which isolated the bug to command-line quote stripping rather than model loading or embedding logic.
- Next steps: Restart the active `bootRun` backend process and re-run `/api/chat/ask` for the affected domain.

## [2026-06-15] Session Summary (Admin React Bundle Refresh - Chat Settings Option Labels)
- What was done: Prepared a backend-served React bundle refresh for Chat Settings English option labels and accepted-count badge styling.
- Key decisions: No backend API, repository, readiness, or schema code changed; only static React assets will change after build.
- Issues encountered: None; backend `compileJava` and frontend production build passed.
- Next steps: Serve the refreshed bundle and smoke-test Chat Settings.

## [2026-06-15] Session Summary (Admin React Bundle Refresh - Chat Settings Labels)
- What was done: Prepared a backend-served React bundle refresh for the Chat Settings label/spacing fix.
- Key decisions: No backend API, repository, readiness, or schema code changed; the backend impact is limited to static React assets after the frontend build.
- Issues encountered: None; backend `compileJava` and the frontend production build passed.
- Next steps: Serve the refreshed static bundle and smoke-test the Chat Settings page.

## [2026-06-15] Session Summary (Admin React Bundle Refresh - Chat Settings UX)
- What was done: Rebuilt the backend-served React bundle after Chat Settings UX polish and Admin sidebar scroll styling.
- Key decisions: No backend API/schema changes were made in this polish pass; the bundle update carries the frontend presentation changes.
- Issues encountered: None; frontend production build passed.
- Next steps: Serve `/admin/domains/{domainKey}/chat-settings` and smoke-test long sidebar navigation.

## [2026-06-15] Session Summary (Chat Multi-Snapshot Runtime)
- What was done: Added Flyway V48 array fields for Chat runtime source gating batch/run IDs, extended Chat config DTOs/provenance snapshots/readiness, and changed live synthetic-memory repository filters to accept multiple selected snapshot IDs.
- Key decisions: Manual Chat config validation still resolves each selected batch through the existing completed/domain/preset/strategy/source-run checks; Apply-to-Chat remains a single-run promotion path and stores that run's snapshot as a one-item selected set.
- Issues encountered: None; `compileJava` passed after the DTO/repository/service changes.
- Next steps: Apply Flyway V48 in the active DB, then save a multi-snapshot Chat Settings config and verify `online_queries.metadata` records the selected arrays.

## [2026-06-15] Session Summary (Chat Domain Readiness API)
- What was done: Added `GET /api/chat/readiness` and `GET /api/admin/chat/readiness` with DTOs for active config presence, snapshot/source-run health, mismatch flags, domain chunk-embedding status, memory count, accepted gated query count, prompt binding, retrieval summary, and blocking reasons.
- Key decisions: Repository checks stay bounded by `domain_id`, selected `source_gating_batch_id` / `source_gating_run_id`, and strategy filters; V47 adds supporting lookup indexes without changing data semantics.
- Issues encountered: `RagService.ask` now uses the readiness result to reject rewrite-backed chat requests server-side when readiness is blocked.
- Next steps: Build version/rollback operations on top of the existing config provenance table.

## [2026-06-15] Session Summary (Chat Retrieval Backend Parity)
- What was done: Added Flyway V46 retrieval columns to `chat_runtime_config`, extended Chat config DTO/repository/service validation, copied completed RAG run retrieval settings through Apply-to-Chat, and routed live chat chunk/memory retrieval through the saved backend/model/mode/fusion tuple.
- Key decisions: `db_ann` chat requires materialized chunk embeddings and uses the existing pipeline Python dense query embedding path for the configured model; local chat keeps the existing hash path. Runtime catalog options remain the allowlist for selectable backend/model/mode values.
- Issues encountered: The prior live chat path could only use `hash-embedding-v1`, so Admin FINAL `db_ann + intfloat/multilingual-e5-small + hybrid` runs were not reproducible in chat before this change.
- Next steps: Surface these readiness checks in the upcoming domain health screen.

## [2026-06-15] Session Summary (Chat Runtime Provenance)
- What was done: Added Flyway V45 `chat_runtime_config_provenance`, repository/service insertion and listing, and `GET /api/admin/chat/config/provenance` for per-domain config history.
- Key decisions: Both manual `PUT /api/admin/chat/config` saves and `apply-rag-run` writes now insert provenance after the active config is updated, recording previous/applied snapshots, JSON diff, change source, source RAG run ID, and operator.
- Issues encountered: Provenance is intentionally append-only and does not implement rollback yet.
- Next steps: Add explicit version labels and rollback-from-provenance in a later task.

## [2026-06-15] Session Summary (Apply RAG Run to Chat Config)
- What was done: Added `POST /api/admin/chat/config/apply-rag-run`, a RAG-run apply snapshot query, and service mapping that converts a completed Admin RAG test run into the per-domain `chat_runtime_config`.
- Key decisions: The endpoint copies only the currently supported chat runtime fields and then calls the existing `updateConfig` validation path, so domain ownership, enabled strategies, completed gating snapshot, preset, and source gating run consistency are enforced exactly like manual saves.
- Issues encountered: Historical/global RAG runs without `domain_id` cannot safely target a multi-domain chat config, so the endpoint rejects them with a rerun-in-domain message.
- Next steps: Use a domain-scoped completed RAG run from the Admin UI and verify the resulting live chat rewrite trace.

## [2026-06-15] Session Summary (Domain-Pinned Online Chat Runtime)
- What was done: Added Flyway V44 `chat_runtime_config`, chat runtime config DTO/repository/service/controller APIs, and wired `RagService.ask` to load stored per-domain chat settings.
- Key decisions: Live chat now filters chunk retrieval by `corpus_chunks.domain_id` and synthetic memory by `memory_entries.domain_id`, selected generation strategies, `gating_preset`, `metadata.source_gate_run_id`, and `metadata.source_gating_batch_id`. Rewrite prompts now support `compact_anchor` vs `detailed_intent` profile selection and include canonical/glossary anchor hints only when anchor injection is enabled.
- Issues encountered: The former online memory lookup could mix full-gating memory across domains because it only used `gatingPreset`.
- Next steps: Run Flyway on the active DB, select completed domain snapshots in Admin Chat Settings, and browser-smoke `/` chat for Spring/PostgreSQL/Python/Kubernetes.

## [2026-06-02] Session Summary (Admin FINAL Rewrite Policy Alignment)
- What was done: Aligned Admin-generated compact rewrite adoption policy with the promoted FINAL rewrite-challenge settings and made request `threshold` propagate into policy `min_improvement`.
- Key decisions: Kept the Admin RAG pipeline structure unchanged; only config generation weights/guards were tuned so GUI/API-created runs can reproduce the FINAL C compact rewrite condition. The raw-loss overlap guard follows the Spring/Kubernetes promoted FINAL value (`0.5`) to avoid over-adopting weak rewrites.
- Issues encountered: Earlier Admin API FINAL runs were visible in history but underperformed because generated `admin_eval_*` configs still used stricter default short-user adoption thresholds.
- Next steps: Restart the active backend process and rerun FINAL KR C compact rewrite runs through `/api/admin/console/rag/tests/run`.

## [2026-05-29] Session Summary (RAG Rewrite Profile Controls)
- What was done: Extended Admin RAG run requests/config generation with `rewriteQueryProfile`, `rewriteLlmModel`, runtime catalog profile allowlisting, detailed-intent adoption policy, and rewrite experiment-record metadata.
- Key decisions: `compact_anchor` remains the default profile; `detailed_intent` uses a separate verbosity-tolerant adoption policy and optional rewrite-only LLM model override through `llm_rewrite_model`.
- Issues encountered: `.\gradlew.bat compileJava` passed.
- Next steps: Use a small snapshot-pinned RAG run to verify persisted config values and sample rewrite details from the running Admin UI.

## [2026-05-29] Session Summary (JDBC Repository Consolidation)
- What was done: Converted `PipelineAdminRepository` from JPA/native `EntityManager` to `NamedParameterJdbcTemplate`, removed unused JPA entities/repositories/config/dependency, and extracted Admin Console domain/scope, synthetic-method, and eval-dataset queries into dedicated JDBC repositories.
- Key decisions: Kept `AdminConsoleRepository` as the existing facade so service-layer call sites and business flow remain unchanged. Strategy raw-table writes still use the A-G allowlist and reads still use `synthetic_queries_raw_all`.
- Issues encountered: Targeted validation passed: `.\gradlew.bat compileJava`, Admin Console domain regression tests, `PipelineAdminIntegrationTest`, and `AdminConsoleRagIntegrationTest`.
- Next steps: Continue splitting the remaining Admin Console facade into synthetic batch, gating, eval dataset, and RAG run repositories without changing SQL semantics.

## [2026-05-29] Session Summary (Admin Console Nullable Domain SQL Fix)
- What was done: Changed Admin Console repository method and list queries to avoid nullable `domainId` SQL predicates in no-domain calls, including synthetic methods, generation batches, gating batches, eval datasets, and RAG test runs.
- Key decisions: `findGenerationMethods()` now uses a pure all-method query, while `findGenerationMethods(UUID)` delegates to it for null and applies domain-policy `EXISTS` only for non-null domain IDs.
- Issues encountered: Targeted regression tests passed: `AdminConsoleGatingIntegrationTest.adminConsoleListEndpointsAcceptMissingDomainId` and `generationMethodsCanBeFilteredByDomainPolicy`.
- Next steps: Restart the active backend process to load the repository fix.

## [2026-05-27] Session Summary (Domain-Language Synthetic Methods and RAG Detail Dedup)
- What was done: Changed Admin synthetic method listing/run validation to use `tech_doc_domain.source_language` for domain workspaces (`en` allows A/B/C/D/E, `ko` allows F/G), and changed RAG detail lookup to return one representative detail row per sample.
- Key decisions: Domain language now overrides legacy per-domain method policy for GUI run availability, while global unscoped runs keep the existing fixed source allowlists. RAG detail row selection prefers rows with rewrite/memory candidate payloads before falling back to older rows.
- Issues encountered: `.\gradlew.bat compileJava` passed.
- Next steps: Restart the backend before relying on the updated synthetic method API in a running Admin GUI.

## [2026-05-27] Session Summary (Admin React Bundle Refresh - RAG Detail Modal)
- What was done: Refreshed the backend-served React bundle after the RAG run detail modal started showing configured test names, using a custom query-analysis dropdown, and removing the scroll-to-top button.
- Key decisions: No backend Java/API/schema behavior changed; the static Admin bundle is the deployment artifact for the frontend-only modal update.
- Issues encountered: Frontend validation is recorded in the root/frontend progress summaries.
- Next steps: Serve the refreshed bundle and browser-smoke the RAG detail modal from the Spring Boot static route if needed.

## [2026-05-26] Session Summary (Selective Rewrite v3 Activation)
- What was done: Added Flyway `V42` to register `selective_rewrite_v3` v1 and bind `rag_rewrite.ko` to it, changed Admin-generated RAG configs to `rewrite_candidate_count=2`, and updated online rewrite prompt fallback order to prefer v3.
- Key decisions: Kept English `rag_rewrite.en` on the existing English prompt; v2/v1 remain fallbacks for Korean/code-mixed rewrite paths.
- Issues encountered: Targeted backend validation is recorded in the root session summary.
- Next steps: Restart backend so V42 applies before relying on Prompt Studio catalog binding.

## [2026-05-26] Session Summary (Selective Rewrite Final-Score Guard)
- What was done: Raised the Admin fallback/catalog rewrite threshold to `0.05`, changed new RAG run defaults so anchor injection is opt-in, removed `rewrite_always` from Admin-generated operational/final retrieval mode sets, added Flyway `V41` for cautious rewrite prompt versions, and refreshed the backend-served React bundle.
- Key decisions: Kept Gemini model defaults pinned to `gemini-2.5-flash-lite`; `rewrite_always` remains only as a legacy runtime/ablation mode outside Admin-generated final evaluation configs.
- Issues encountered: `.\gradlew.bat compileJava` passed.
- Next steps: Restart backend so V41 prompt bindings and the new Admin defaults are active.

## [2026-05-26] Session Summary (RAG Dataset Language Enforcement)
- What was done: Added `queryLanguage` / `metadataStrategyProfile` to Admin RAG dataset rows and made RAG run creation reject `eval_query_language` values that conflict with the selected dataset language.
- Key decisions: Dataset language now comes from dataset metadata or active sample rows, so PostgreSQL EN datasets are no longer treated as KO when the dataset key does not end with `_en`.
- Issues encountered: `.\gradlew.bat compileJava` passed.
- Next steps: Restart the backend process before relying on the new dataset row fields or backend mismatch guard in the running Admin GUI.

## [2026-05-26] Session Summary (PostgreSQL E Admin Pipeline Run)
- What was done: Used the Admin Console API path to run PostgreSQL Method E synthetic generation batch `9b0264e1-d615-4d6b-b015-f7731c433318` and `full_gating` batch `4d6b5c9f-b499-4666-9d3c-bb9eeb7f7c66` with `retrieverMode=bm25_only`.
- Key decisions: Preserved Admin GUI defaults for gating other than Retriever Mode; verified the persisted stage config kept `retriever_config.retriever_mode=bm25_only`, BM25 fusion weight `1.0`, dense weight `0.0`, dense required/fallback disabled, and rerank disabled.
- Issues encountered: Method E existed globally but was not enabled for the PostgreSQL domain, so the domain method policy was enabled before using the Admin API. The generation job had one Gemini 503 retry and completed; gating completed with zero retries.
- Next steps: Use source generation run `cc4f312a-c2bd-4e5c-ae55-2b5b2388cba4` and source gating run `070319a2-1242-4a2f-8ec2-65577c01e01d` for snapshot-pinned E evaluations.

## [2026-05-26] Session Summary (Domain-Scoped RAG Dataset Method Validation)
- What was done: Updated Admin RAG test validation so domain-owned technical-document datasets with unknown legacy Spring/Python scope can use generation methods enabled by the selected domain policy.
- Key decisions: Preserved strict legacy behavior when no `domain_id` is provided; PostgreSQL-domain datasets now validate against `tech_doc_domain_method_policy` instead of being rejected as unknown scope.
- Issues encountered: `.\gradlew.bat compileJava` passed.
- Next steps: Use the PostgreSQL KR short-user dataset with explicit A/C snapshots for a narrow RAG smoke when credentials and runtime cost are acceptable.

## [2026-05-26] Session Summary (Domain-Scoped A/C Synthetic Runs)
- What was done: Extended Admin synthetic source validation so domain-scoped A/C runs can use active sources attached to a domain when the domain method policy enables the method, while preserving legacy no-domain Spring/Python allowlists. Added A/C output-token defaults for summary, translation, and query stages to handle long English documentation chunks.
- Key decisions: Domain-scoped generation remains source-bound and method-policy-driven; the rejected `arahansa-github-io-docs-spring` guard and legacy allowlists remain for unscoped calls.
- Issues encountered: `.\gradlew.bat compileJava` passed. The live PostgreSQL A/C generation and BM25-only full-gating runs completed after earlier failed same-version attempts were deleted in the PostgreSQL domain scope.
- Next steps: Monitor future non-Spring English-domain A/C runs for long-chunk truncation before broadening the same path to other strategies.

## [2026-05-26] Session Summary (RAG Rewrite Anchor Eval Persistence)
- What was done: Added Flyway V40 for `rag_rewrite_anchor_eval`, created internal anchor evaluation row generation during RAG test finalization, added detail/run anchor lookup APIs, and enriched RAG run metrics with DB-derived anchor summaries.
- Key decisions: Anchor evaluation is normalized in its own table and calculated from rewrite artifacts, expected/retrieved chunk/doc evidence, memory, glossary, and canonical hints; `metric_contribution` is not the source of truth.
- Issues encountered: Initial compile exposed a repository patch placement error; after correction, `.\gradlew.bat compileJava` passed.
- Next steps: Run a narrow migrated-DB Admin RAG smoke to verify rows for `rewrite_applied=true` details and empty-state compatibility for old runs.

## [2026-05-26] Session Summary (Flyway History Verification)
- What was done: Queried `flyway_schema_history` for the latest applied migrations and V38/V39 specifically, confirmed no failed Flyway entries, checked active `rag_rewrite.ko`/`rag_rewrite.en` prompt bindings, and validated startup through non-web Spring Boot bootRun.
- Key decisions: Kept verification read-only and bounded to Flyway/prompt catalog state.
- Issues encountered: None; the local DB is at Flyway version 39 with V38 and V39 successful.
- Next steps: Commit the V38 immutability repair, V39 English prompt seed, and documentation updates.

## [2026-05-26] Session Summary (Flyway V38 Checksum Repair)
- What was done: Restored `V38__seed_selective_rewrite_v2_v4_prompt_asset.sql` to its already-applied checksum (`9452379`), added `V39__seed_selective_rewrite_en_v1_v2_prompt_asset.sql` for the English rewrite prompt v2 catalog seed and `rag_rewrite.en` binding, and verified backend startup.
- Key decisions: Kept Flyway validation enabled and did not add automatic repair. The local DB mismatch was resolved by making V38 immutable again and expressing the later catalog change as the next migration.
- Issues encountered: V38 had been applied before the English prompt seed was added to the same file; the original V38 content was recovered from Codex session history and verified with the Flyway CRC32 algorithm.
- Next steps: Use normal Flyway startup to apply V39 in other environments; no automatic repair path was added.

## [2026-05-25] Session Summary (RAG Runtime Catalog Defaults)
- What was done: Extended runtime options to expose `defaultRetrieverMode` and `retrieverModeDefaults` from `configs/app/model_catalog.yml`, and made RAG run creation use catalog defaults for omitted threshold/top-K/rerank/retriever values.
- Key decisions: Kept constants only as fallback when the catalog is unavailable or incomplete; final RAG experiment records now copy actual run config values instead of hardcoded fallback numbers.
- Issues encountered: No DB migration execution was performed.
- Next steps: Keep new Admin RAG parameters in `model_catalog.yml` first, then expose them through runtime options instead of adding frontend/backend defaults.

## [2026-05-25] Session Summary (Selective Rewrite Prompt Seed)
- What was done: Added Flyway migration `V38__seed_selective_rewrite_v2_v4_prompt_asset.sql` to register Korean/code-mixed `selective_rewrite_v2` metadata version `v4` and bind `rag_rewrite.ko`; the later English `selective_rewrite_en_v1` v2 seed was split into V39 after checksum repair.
- Key decisions: Migration is catalog metadata only; it does not alter rewrite runtime code, retrieval scoring, synthetic memory tables, or stored synthetic query text.
- Issues encountered: No DB migration execution was performed in this low-scope prompt edit.
- Next steps: Apply Flyway in the runtime DB when Prompt Studio/catalog metadata should show v4 as active.

## [2026-05-25] Session Summary (Admin Rewrite Threshold Alignment)
- What was done: Changed Admin RAG rewrite threshold fallback/base defaults to `0.02`, added `rewrite_memory_candidate_pool_n=20` to generated configs, and refreshed the backend-served React bundle from the frontend build.
- Key decisions: Reused one backend constant for request fallback, runtime option fallback, and generated experiment config to prevent GUI/backend/catalog drift.
- Issues encountered: `.\gradlew.bat compileJava` passed. Frontend `npm run build` passed and replaced the hashed React JS asset.
- Next steps: Use a fixed snapshot rerun to verify adoption rate and bad rewrite rate with the new threshold.

## [2026-05-25] Session Summary (Admin React Bundle Refresh - RAG History UI)
- What was done: Refreshed the backend-served React bundle after the RAG history UI change that puts method codes first and shows completed-run KST start time plus elapsed duration.
- Key decisions: No backend Java/API/schema behavior changed; the existing RAG run list already exposes `startedAt` and `finishedAt`.
- Issues encountered: Frontend `npm run build` passed and replaced the hashed React JS/CSS assets under `src/main/resources/static/react`.
- Next steps: Serve the refreshed bundle only if testing through the Spring Boot static route instead of the Vite dev server.

## [2026-05-25] Session Summary (Short-User Rewrite Policy Cap)
- What was done: Added `max_compact_query_chars=56` to the Admin-generated short-user rewrite adoption policy so very short compressed queries can accept compact anchor-expanded candidates without tripping the ratio-only verbosity gate.
- Key decisions: Left `rewrite_threshold`, snapshot validation, prompt-only memory usage, and retrieval mode generation unchanged.
- Issues encountered: Targeted `compileJava` passed.
- Next steps: Re-run the same RAG condition to confirm adoption improves without increasing bad rewrite rate.

## [2026-05-20] Session Summary (Admin RAG Prompt-Only Rewrite Config)
- What was done: Updated Admin-generated RAG configs so default rewrite runs no longer include `memory_only_gated`, no longer expose/store rewrite retrieval merge strategy, and set `rewrite_memory_hint_retrieval_enabled=false`.
- Key decisions: Kept memory_lookup config only as legacy/ablation support for explicit memory_only modes while default rewrite evaluation compares raw retrieval against rewritten-query retrieval directly.
- Issues encountered: No backend compile/build was run due the requested low-scope validation limit; static diff checks passed.
- Next steps: Add an API-level smoke later to confirm generated retrieval_modes are `raw_only` plus rewrite modes only.

## [2026-05-20] Session Summary (Selective Rewrite Prompt v3 Seed)
- What was done: Added Flyway migration `V37__seed_selective_rewrite_v2_v3_prompt_asset.sql` to register `selective_rewrite_v2` metadata version `v3` and bind `rag_rewrite.ko` to it while retaining v2/v1 fallbacks.
- Key decisions: Kept the prompt name/id and candidate labels stable for runtime/frontend compatibility; the migration is catalog metadata only and does not change rewrite execution code.
- Issues encountered: No DB migration execution was performed in this low-scope prompt edit.
- Next steps: Apply Flyway in the runtime DB when prompt catalog bindings need to reflect v3.

## [2026-05-20] Session Summary (Admin Root Forward)
- What was done: Changed backend `/admin` handling from a redirect to `/admin/pipeline` into a direct React app forward so the Domain Atlas entry route is preserved on direct backend-served access.
- Key decisions: Left legacy admin page redirects and concrete React routes unchanged.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed. Frontend `npm run build` refreshed the backend-served React bundle.
- Next steps: Smoke-test direct `/admin` access after serving the backend bundle.

## [2026-05-20] Session Summary (Pipeline CLI Domain Forwarding)
- What was done: Forwarded selected pipeline `domainId` into `pipeline/cli.py import-corpus --domain-id` from backend-managed import/full-ingest runs.
- Key decisions: Kept backend post-import domain propagation in place as the Admin-side guard while allowing the Python CLI to record the same domain context directly.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed.
- Next steps: Smoke-test a migrated backend import/full-ingest run when DB work is acceptable.

## [2026-05-20] Session Summary (Domain Source Membership Bundle)
- What was done: Refreshed the backend-served React static bundle after adding Domain Atlas source membership controls.
- Key decisions: No backend Java/API/schema behavior changed in this UI-only slice; the bundle consumes the existing domain source attach/detach endpoints.
- Issues encountered: Frontend build passed and regenerated static asset hashes under `src/main/resources/static/react`.
- Next steps: Browser-smoke the bundle against a migrated backend.

## [2026-05-20] Session Summary (Domain Scoped Pipeline Execution)
- What was done: Added `domainId` to pipeline run requests, persisted `corpus_runs.domain_id`, filtered pipeline dashboard/history by domain, attached newly upserted/auto-registered sources to the selected domain, and propagated imported run domains to corpus documents/sections/chunks/relations/glossary rows.
- Key decisions: Source selection is validated against `tech_doc_domain_source` when a domain is supplied. Empty-domain collect/full-ingest requests now fail fast instead of falling back to all configured sources.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed. No DB migration execution was performed.
- Next steps: Add GUI source membership editing and consider passing `domain_id` into standalone Python import CLI paths if direct CLI imports need first-class domain assignment.

## [2026-05-20] Session Summary (Domain Scoped Admin APIs)
- What was done: Added optional `domain_id` filters to existing AdminConsole and Corpus Admin list endpoints, persisted `domain_id` into synthetic generation batches, quality-gating batches, and RAG test runs, and wrote the selected domain into generated experiment configs.
- Key decisions: Kept the retrofit additive and backward compatible; unscoped legacy calls still work, while domain workspace calls are filtered by domain-owned rows and method policy.
- Issues encountered: Targeted backend `compileJava` passed. No DB migration execution was performed.
- Next steps: Carry domain context into lower-level pipeline import/materialization jobs before making `domain_id` columns non-null in a later enforcement phase.

## [2026-05-20] Session Summary (Prompt Asset File Fallback)
- What was done: Updated `PromptAdminService` so file-backed prompt assets return existing prompt file content when `content_body` is still null.
- Key decisions: Kept DB-backed revisions as the editable path while preserving read visibility for current `configs/prompts` assets.
- Issues encountered: Backend `compileJava` passed before the frontend shell build; no DB migration execution was performed.
- Next steps: Use Prompt Studio to create DB-backed revisions and switch prompt bindings without editing files directly.

## [2026-05-20] Session Summary (Domain and Prompt Admin APIs)
- What was done: Added `/api/admin/domains` APIs for domain list/detail/create/update/source attach/detach/summary and `/api/admin/prompt-assets` plus `/api/admin/prompt-bindings` APIs for global prompt catalog/binding management.
- Key decisions: Kept the new controllers/services/repositories isolated from existing AdminConsole execution paths so domain runtime filtering can be wired in a later commit.
- Issues encountered: No DB migration execution was performed. Targeted backend `compileJava` passed.
- Next steps: Add frontend Domain Home/Workspace and Prompt Studio surfaces against these APIs.

## [2026-05-20] Session Summary (Domain and Prompt Schema)
- What was done: Added Flyway migration `V35__add_domain_and_prompt_management.sql` for first-class technical document domains, domain-source/method policy seed data, global prompt asset bindings, and nullable `domain_id` columns across corpus/synthetic/gating/memory/eval/RAG/anchor/job tables.
- Key decisions: Kept prompt assets above domains, kept A-G raw strategy tables split, seeded Spring/Python domains without strict `NOT NULL` enforcement, and backfilled only deterministic same-domain mappings.
- Issues encountered: No DB migration was executed yet to avoid broad local DB work on the low-spec environment.
- Next steps: Add backend read APIs for domains and prompt bindings, then wire domain filters into Admin flows incrementally.

## [2026-05-20] Session Summary (Short-User Eval Dataset Restore)
- What was done: Restored the requested eval dataset rows in the local PostgreSQL DB: KR dataset `b2d47254-8655-4c9c-81ac-7615677ec5bd` now points to `v4-test-short-user-*` active samples with version `v4-2026-04-19`, and EN dataset `8f0d6e0f-6f9e-4d64-9b07-f4e8ce5ebec0` now uses committed v1 EN rows with version `v1-2026-04-28`.
- Key decisions: Limited DB reads/writes to the two dataset IDs, the preserved KR v4 sample prefix, and the Git-stored EN v1 JSONL source. No backend Java/API/schema changes were made.
- Issues encountered: Initial Python command quoting failed before any DB transaction; rerun completed and verification showed 80 active items per dataset with 0 KR/EN grounding mismatches.
- Next steps: Run only targeted RAG comparisons if these restored baselines need metric validation.

## [2026-05-20] Session Summary (Admin RAG Hint Defaults)
- What was done: Updated Admin RAG config generation so `rewrite_threshold` defaults to `0.05`, generated configs include intent-preserving memory lookup and rewrite memory-hint retrieval, and `short_user` rewrite adoption is relaxed through explicit config metadata.
- Key decisions: Kept multi-source anchor expansion behind the existing toggle and kept direct synthetic-query replacement out of the default path.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed.
- Next steps: Run a new Admin RAG test from the GUI and inspect the persisted rewrite config for `memory_hint_query` observability.

## [2026-05-20] Session Summary (Anchor Normalization Full-Scope Dry-Run)
- What was done: Changed `AnchorNormalizationService.createDryRun` so an omitted/non-positive target `limit` no longer defaults to 500 and instead scans all matching anchors. List pagination still keeps its bounded page limit. Added integration coverage for unbounded active-anchor dry-run scope.
- Key decisions: Kept explicit positive create limits available for scoped/testing calls, capped explicit limits at 100,000, and left review/approval semantics unchanged.
- Issues encountered: `anchor-normalize-471d787c` was verified as partial (500/6,481). After backend restart, `anchor-normalize-7d079b88` covered all 6,481 active anchors with 0 missing candidates and now shows approved with 48 applied updates plus 5 skipped conflicts.
- Next steps: Investigate the 5 skipped conflicts separately if they need canonical cleanup beyond the approved safe updates.

## [2026-05-19] Session Summary (Multi-source Anchor Tracker Static Bundle)
- What was done: Refreshed the backend-served React static bundle after adding the `/admin/pipeline` multi-source anchor tracker UI.
- Key decisions: No backend Java API, service, repository, migration, or relation-build behavior changed.
- Issues encountered: Frontend build passed and produced new static asset hashes under `src/main/resources/static/react`.
- Next steps: Serve the refreshed admin bundle and smoke-test the tracker against the completed multi-source anchor run.

## Overview
High-level backend progress tracking.

## [2026-05-19] Session Summary (Anchor Normalization History Delete API)
- What was done: Added `DELETE /api/admin/corpus/anchors/normalization-runs/{runId}` and `AnchorNormalizationService.deleteRun`, deleting candidate review rows before deleting the run history row.
- Key decisions: The delete operation is history-only and does not reverse canonical values already applied by approved runs. Current dry-run generation remains synchronous and transaction-scoped; restart-time resume would need a separate checkpointed job model.
- Issues encountered: Targeted `.\gradlew.bat test --tests io.queryforge.backend.admin.corpus.CorpusAdminMutationIntegrationTest.anchorNormalizationRunDeleteRemovesHistoryAndCandidates` passed.
- Next steps: Smoke-test the endpoint against the intended development DB after confirming V32/V34 are applied.

## [2026-05-19] Session Summary (Multi-source Anchor Relation API)
- What was done: Added Flyway `V33` for `canonical_anchor_relation_run` / `canonical_anchor_relation` plus the `rag_test_run.multi_source_anchor_expansion_enabled` flag. Added `MultiSourceAnchorService` and Admin corpus endpoints to build/list/get relation-index runs, and wired Admin RAG config/records to persist multi-source anchor settings.
- Key decisions: The build writes only additive relation tables, marks older active relation rows superseded by version, and never mutates synthetic raw tables or existing query text. Default relation sources are approved canonical mappings, synthetic-query anchor co-occurrence, and chunk evidence co-occurrence.
- Issues encountered: `.\gradlew.bat compileJava` initially caught unsafe Java text-block interpolation; named SQL parameters fixed it and compile passed.
- Next steps: Apply V33 only to the target DB, trigger the Admin build once, and inspect relation counts/source distribution before enabling in larger RAG runs.

## [2026-05-19] Session Summary (Admin RAG Query-Language Guard)
- What was done: Added Admin RAG validation that requires English synthetic methods (`E/F`) to run only with `eval_query_language=en` and Korean/code-mixed methods (`A/B/C/D/G`) only with `eval_query_language=ko`. Generated RAG configs and experiment records now include `rewrite_prompt_profile`.
- Key decisions: Kept source/dataset scope validation and snapshot identity rules unchanged; language compatibility is enforced before job/config creation.
- Issues encountered: Targeted `.\gradlew.bat test --tests io.queryforge.backend.admin.console.AdminConsoleRagIntegrationTest` passed.
- Next steps: Smoke-test one accepted E/en request through the running Admin API after selecting a completed E snapshot.

## [2026-05-19] Session Summary (Anchor Normalization Dry-Run SQL Fix)
- What was done: Fixed `AnchorNormalizationService.findTargets` SQL assembly so optional `activeOnly` and `keyword` predicates remain separated from the following `ORDER BY`, resolving the Admin anchor normalization dry-run 500.
- Key decisions: Kept the endpoint contract and review-table schema unchanged and added a targeted `CorpusAdminMutationIntegrationTest` case for `POST /api/admin/corpus/anchors/normalization-runs`.
- Issues encountered: PostgreSQL logged `syntax error at or near "BY"` from `gt.is_active = TRUEORDER BY ...`; targeted integration test passed and live 8080 smoke succeeded after backend restart.
- Next steps: Browser-smoke the Anchors normalization history/detail/approve/reject UI with real operator filters.

## [2026-05-19] Session Summary (Anchor Normalization Review APIs)
- What was done: Added `V32__add_anchor_normalization_review_tables.sql`, `AnchorNormalizationService`, and Admin corpus endpoints for anchor normalization dry-run history, detail, approve, and reject.
- Key decisions: Approval updates only `corpus_glossary_terms.canonical_form` and `normalized_form` for conflict-free candidates. It does not update evidence, synthetic links, synthetic raw data, memory entries, or mapping rows. Migration was added but not applied.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed.
- Next steps: Apply V32 only after explicit DB approval, then smoke dry-run/approve/reject against a small scoped anchor set.

## [2026-05-19] Session Summary (Canonical Anchor Version Pins for RAG Records)
- What was done: Added canonical anchor version metadata to Admin RAG generated config, initial/final `rag_eval_experiment_record` configs, and completed RAG `metrics_json`. RAG experiment-record upsert now merges final config JSON with existing config JSON so completion does not drop richer server-created fields.
- Key decisions: Used additive JSON/config metadata only; no migration was added or applied, and RAG runtime options remain server-driven through the existing catalog path.
- Issues encountered: Targeted `.\gradlew.bat compileJava` passed.
- Next steps: Keep future RAG finalization changes merge/additive so reproducibility metadata is not overwritten by smaller completion payloads.

## [2026-05-19] Session Summary (Canonical Anchor Mapping Migration Review)
- What was done: Reviewed Flyway `V31__create_canonical_anchor_mapping.sql` for FK compatibility with `corpus_glossary_terms(term_id)`, approved-active unique indexing, pending candidate allowance, alias-language checks, and canonical self-row rejection.
- Key decisions: Left V31 unchanged and did not apply it. Read-only inspection of the local development DB showed Flyway latest `V30`, no `V31` history row, and no `canonical_anchor_mapping` table.
- Issues encountered: `psql` was unavailable locally, so catalog inspection used a read-only Python PostgreSQL connection.
- Next steps: With explicit approval, apply V31 only to the intended development DB and inspect the created table, indexes, constraints, trigger, and function before any mapping-row insert/backfill work.

## [2026-05-19] Session Summary (Canonical Anchor Mapping Migration Draft)
- What was done: Added Flyway `V31__create_canonical_anchor_mapping.sql` for the additive alias-to-canonical mapping table with FK links to `corpus_glossary_terms`, approved-active deterministic uniqueness, pending multi-candidate support, and a self-row rejection trigger.
- Key decisions: Stored mapping status as `mapping_status`, kept `term_type` out of the mapping row, and left normalized alias calculation to application code.
- Issues encountered: Migration SQL was written only; it was not applied to any database in this session.
- Next steps: Session 6 should review/apply `V31` only after approval and inspect constraints/indexes before any data writes.

## [2026-05-19] Session Summary (Synthetic Batch Completion Recovery)
- What was done: Operationally completed generation batch `c122d7c2-3bc5-4442-94d1-90c9cd1a31fa` and its `GENERATE_SYNTHETIC_QUERY` job/item without using cancel/fail paths, preserving 1465 generated Strategy B raw rows.
- Key decisions: Stopped the active backend worker and child `generate-queries` process before DB finalization to avoid `deleteSyntheticQueriesByGenerationBatch` failure/cancel cleanup, then restarted the backend on port 8080.
- Issues encountered: Repeated retry runs left 13 `experiment_runs` in `running`; these were marked `completed` with per-run raw-row counts and batch completion metadata.
- Next steps: Patch `pipeline/generation/synthetic_query_generator.py` so retry/resume target accounting counts existing/reused rows for the generation batch, not only newly inserted rows in the current process attempt.

## [2026-05-18] Session Summary (MAX_TOKENS Retry Guard)
- What was done: Changed `LlmJobService` retry policy so `failure_category=max_tokens_truncated` retries only once, even when synthetic generation jobs use `max_retries=-1`, and terminal failures include `failure_policy=failed_needs_config` plus category-specific retry metadata.
- Key decisions: Kept `llm_job.job_status` and generation batch status as `failed` for DB compatibility while recording the new policy in JSON observability payloads.
- Issues encountered: The active Strategy B batch was failing in the translation stage with Gemini `finish_reason=MAX_TOKENS`, not in query generation.
- Next steps: Implement a non-compressive full translation design for Strategy B if large all-source batches must be robust under provider token limits.

## [2026-05-18] Session Summary (Strategy B Gemini Batch Opt-In)
- What was done: Added optional Admin synthetic request fields `llmExecutionMode` and `geminiBatchInputMode`, writing `llm_execution_mode=gemini_batch` and `gemini_batch_input_mode` only when explicitly requested.
- Key decisions: Restricted Gemini Batch mode to Strategy B and left Admin-generated configs online by default; B safe defaults and split raw tables were unchanged.
- Issues encountered: None in backend validation.
- Next steps: Use the opt-in fields only for a tiny live B batch smoke after fake/unit coverage.

## [2026-05-18] Session Summary (Gemini Flash-Lite Fallback Pin)
- What was done: Pinned Admin-generated LLM fallback configs to `gemini-2.5-flash-lite` so Strategy B scale-up batches do not silently use the higher-cost `gemini-2.5-flash` fallback path.
- Key decisions: Kept the primary default model unchanged and scoped the change to fallback model selection; Strategy B safe defaults, split raw tables, and fixed pipeline order were unchanged.
- Issues encountered: None during implementation.
- Next steps: Verify the generated Admin experiment YAML contains `llm_fallback_models: gemini-2.5-flash-lite` before larger B runs.

## [2026-05-15] Session Summary (Strategy B Admin Runtime Smoke)
- What was done: Verified Strategy B Admin generation from the live API. A stale 8080 backend produced an Admin config without the B-only defaults and hit translation `max_tokens_truncated`; after starting a current-code backend on 8081, a one-source smoke completed with one B row and an all-allowed-sources smoke completed with two B rows.
- Key decisions: Confirmed current Admin configs include `llm_translation_max_output_tokens=2048`, `b_summary_max_chars=900`, and B query payload bounds; all-allowed-sources creates one batch/job with `source_ids` for the five Spring reference sources.
- Issues encountered: The existing 8080 process should be restarted before relying on Admin UI results, because it is stale relative to the checked-out code.
- Next steps: Scale B from the completed two-query all-source baseline with low increments and monitor job retry/failure categories.

## [2026-05-15] Session Summary (Strategy B Admin Safe Defaults)
- What was done: Updated Admin synthetic generation config writing so Strategy B batches explicitly persist `llm_translation_max_output_tokens=2048` plus B query/summary bounds, and extended the B all-allowed-sources integration test to assert those keys.
- Key decisions: Scoped defaults to Strategy B generation only; no Admin defaults for A/C/D/E/F/G, raw-table structure, or pipeline stage order were changed.
- Issues encountered: Controlled B smoke showed the previous inherited 384-token translation cap could fail before query generation with `category=max_tokens_truncated`.
- Next steps: Run an Admin-triggered B smoke and confirm the generated config uses these B-only defaults with one batch/job.

## [2026-05-15] Session Summary (Synthetic Generation Failure Observability)
- What was done: Preserved `GENERATE_SYNTHETIC_QUERY` failure observations across retry/cancel transitions by appending snapshots with stderr/stdout, summary, exit code, retry counts, and parsed failure category into `llm_job.result_json`/`last_checkpoint`, and by moving failed item payloads into `llm_job_item.checkpoint_json` before retry reset.
- Key decisions: Kept DB schema, pipeline command semantics, synthetic raw table structure, and retry/cancel state transitions unchanged; used additive JSON payloads (`last_failure`, `previous_failures`) instead of migrations.
- Issues encountered: Targeted `AdminConsoleGatingIntegrationTest` passed, including new retry/cancel observability cases.
- Next steps: Reproduce a small failing/cancelled B generation and confirm Admin job detail exposes `previous_failures` with the surfaced LLM failure category.

## [2026-05-15] Session Summary (Synthetic All-Allowed Source IDs Config)
- What was done: Updated `AdminConsoleService.runSyntheticGeneration` so a source-unselected synthetic run is valid again and writes the method allowlist as `source_ids` into the experiment YAML. Added an integration test that verifies B/all-sources creates exactly one generation batch and one LLM job with the five Spring source IDs.
- Key decisions: Kept explicit source/document validation for narrowed runs and retained disallowed-source enforcement. Source allowlists were converted to ordered lists so generated configs are deterministic.
- Issues encountered: `./gradlew test --tests io.queryforge.backend.admin.console.AdminConsoleGatingIntegrationTest` and the targeted new test passed. Frontend build refreshed backend-served React static assets.
- Next steps: Smoke the active backend UI after deploy and verify batch history no longer shows one row per Spring source for a single all-sources request.

## [2026-05-13] Session Summary (RAG Compare Static UI Bundle Refresh)
- What was done: Refreshed the backend-served React static bundle after the frontend `/admin/rag-tests` comparison summary/table readability changes.
- Key decisions: No backend Java API, DTO, service, repository, migration, or RAG evaluation behavior changed.
- Issues encountered: Frontend `npm run build` passed and produced new static asset hashes under `src/main/resources/static/react`.
- Next steps: Serve the refreshed admin bundle and visually verify the RAG compare workspace in the active backend environment.

## [2026-05-13] Session Summary (Pipeline Monitor Static UI Bundle Refresh)
- What was done: Refreshed the backend-served React static bundle after the frontend `/admin/pipeline` execution toolbar spacing and 전체 실행 button color adjustment.
- Key decisions: No backend Java API, DTO, service, repository, migration, or pipeline execution behavior changed.
- Issues encountered: Frontend `npm run build` passed and produced new static asset hashes under `src/main/resources/static/react`.
- Next steps: Serve the refreshed admin bundle and visually verify `/admin/pipeline` in the active backend environment.

## [2026-05-13] Session Summary (LLM Job Type Constraint Hotfix for Chunk Embedding Materialization)
- What was done: Added Flyway `V30__allow_materialize_chunk_embeddings_llm_job_type.sql` to recreate `llm_job_job_type_check` with `MATERIALIZE_CHUNK_EMBEDDINGS` included, and centralized Java-side job type definitions in `LlmJobType` so `LlmJobService` no longer hardcodes the new materialization type ad hoc.
- Key decisions: Fixed the production failure with an additive migration instead of editing old applied migration `V16`, so existing databases can migrate forward cleanly without document/pipeline rework.
- Issues encountered: The new admin chunk-embedding materialization path could enqueue a valid backend command but failed on insert because DB constraint and Java job-type additions were out of sync.
- Next steps: Apply Flyway migration in the running DB and re-run `/api/admin/console/rag/chunk-embeddings/materialize` to confirm job creation succeeds.

## [2026-05-13] Session Summary (Admin RAG DB-ANN Backend + Chunk Embedding Materialization)
- What was done: Added Flyway `V29__add_chunk_embeddings_for_db_ann_eval.sql`, admin chunk-embedding status/materialization APIs, runtime-option support for `retrieval_backend=local|db_ann`, and RAG-run preflight validation that blocks `db-ann` execution until the selected dense model has fully materialized chunk vectors. Added backend job wiring for `materialize-chunk-embeddings`.
- Key decisions: Kept online `ask` hash retrieval isolated from admin dense evaluation by using `chunk_embeddings` for evaluation chunk ANN and switching online memory lookup to `query_embeddings(hash-embedding-v1)`, leaving `memory_entries.query_embedding` dedicated to dense eval memory ANN.
- Issues encountered: None during compile-only validation.
- Next steps: Smoke the new admin endpoints against a running DB with real dense model availability and verify `status -> materialize -> run` operator flow.

## [2026-05-13] Session Summary (RAG Performance Payload Redesign)
- What was done: Updated `LlmJobService` RAG finalization so `metrics_json.performance` now exposes only the new latency trio (`avg_query_eval_total_latency_ms`, `avg_final_rewrite_latency_ms`, `avg_pure_rewrite_latency_ms`) and sample counts. Deprecated retrieval-side latency payloads are sanitized out of stored retrieval summaries, and legacy summary response payloads no longer expose removed performance fields.
- Key decisions: Deprecated acceptance/rejection/confidence-delta summary columns are no longer populated for new RAG summary writes; no fallback recomputation from representative mode or rewrite-overhead math was added.
- Issues encountered: None.
- Next steps: When a backend-side RAG summary DTO cleanup or migration is scheduled, the deprecated DB columns can be formally dropped instead of left null-populated.

## [2026-05-11] Session Summary (RAG Run Preflight Ordering: No Planned Run on 400)
- What was done: Moved `runRagTest` rewrite-stage preflight validation ahead of `rag_test_run` row creation so `400 Bad Request` cases (e.g., missing rewrite API key) no longer leave `planned` run residue.
- Key decisions: Kept request-validation semantics unchanged and limited the change to operation ordering (`validateRewriteStageLlmConfig` before `createRagTestRun`).
- Issues encountered: None.
- Next steps: Verify Admin GUI repeatedly rejects invalid rewrite requests without accumulating planned run rows.

## [2026-05-11] Session Summary (RAG Rewrite Preflight Gemini Key Resolution + `.env` Fallback)
- What was done: Enhanced `AdminConsoleService` rewrite-stage API-key preflight resolution so Gemini paths accept `QUERY_FORGE_GEMINI_API_KEY`, `QUERY_FORGE_LLM_GEMINI_API_KEY`, `GEMINI_API_KEY`, and `GOOGLE_API_KEY`, and added `.env` fallback lookup when process env is absent. Updated integration-test expected error message accordingly.
- Key decisions: Preserved existing fail-fast contract (`rewrite_enabled=true` still rejects missing keys) and limited changes to key discovery/diagnostic text only.
- Issues encountered: None.
- Next steps: Restart running backend and validate Admin RAG run creation under `.env`-defined `GEMINI_API_KEY`.

## [2026-05-11] Session Summary (Synthetic Batch Delete + Generation Cancel/Purge + ETA + Unlimited Retry)
- What was done: Added `DELETE /api/admin/console/synthetic/batches/{batchId}` and backend deletion flow (`AdminConsoleService` + `AdminConsoleRepository`) to remove generation-batch-linked `llm_job` rows, raw synthetic rows (`synthetic_queries_raw_a..g` by `generation_batch_id`), then delete the batch row while nulling `quality_gating_batch.generation_batch_id` references.
- Key decisions: Removed generation retry cap only for `GENERATE_SYNTHETIC_QUERY` by using `max_retries=-1` sentinel and treating negative retries as unlimited in failure backoff logic; other job types keep existing retry behavior.
- Issues encountered: None.
- Next steps: Validate DB runtime behavior for active-cancel and delete flows against real F/G generation batches.

## [2026-05-11] Session Summary (Synthetic Batch Live Count Query Reflection)
- What was done: Updated `AdminConsoleRepository.findGenerationBatches` and `findGenerationBatch` to return `total_generated_count` as the max of persisted batch count and live raw-row count (`synthetic_queries_raw_all` by `generation_batch_id`).
- Key decisions: Kept generation job lifecycle/status update flow unchanged and avoided schema/API contract changes by reusing the existing `totalGeneratedCount` field.
- Issues encountered: None.
- Next steps: Verify running batch rows in `/api/admin/console/synthetic/batches` increase during `GENERATE_SYNTHETIC_QUERY` execution before batch completion.

## [2026-05-10] Session Summary (Source/Dataset Method Restriction + Synthetic Stats Method-Zero Stability)
- What was done: Added source/dataset strategy-scope guards in `AdminConsoleService` to enforce `Spring -> A~E`, `Python KR -> F/G` for synthetic generation and dataset-bound RAG requests. Extended `AdminConsoleController` synthetic methods API to accept optional context params (`source_id`, `source_document_id`, `dataset_id`) and return filtered methods. Added repository scope resolvers (`findSourceIdByDocumentId`, `findSourceStrategyContext`, `findDatasetStrategyContext`) and fixed synthetic stats `byMethod` aggregation to keep method metadata rows even when count is `0`.
- Key decisions: Prevented ambiguous cross-domain generation by requiring `source_id` or `source_document_id` on synthetic run creation, while keeping context-less method listing available for full inventory view (`A~G`).
- Issues encountered: Runtime DB currently has Spring-family eval datasets only; Python KR dataset-level RAG allow-path validation remains pending until KR eval dataset registration exists.
- Next steps: Register KR Python eval dataset metadata scope (`strategy_profile=python_kr`) and verify RAG dataset-level allow/block matrix (`G allow`, `B block`) through the same backend validation path.

## [2026-05-10] Session Summary (Synthetic F/G Physical Split Migration + Backend Raw Table Registry)
- What was done: Added Flyway `V28__add_kr_source_strategies_f_g.sql` to extend `synthetic_query_generation_method`/`synthetic_query_registry` strategy checks to `A~G`, create `synthetic_queries_raw_f/g`, register F/G sync triggers, seed `method_code` `F/G`, and extend `synthetic_queries_raw_all` union view with `raw_f/raw_g`. Updated `AdminConsoleRepository.STRATEGY_RAW_TABLES` to include `synthetic_queries_raw_f/g`.
- Key decisions: Enforced physical split identity for KR-source strategies (`F/G`) and explicitly avoided any routing/reuse of `C/E` raw tables.
- Issues encountered: None.
- Next steps: Apply Flyway `V28` in the target DB and verify Admin synthetic/gating flows list and cleanup behavior for `F/G`.

## [2026-05-09] Session Summary (Runtime Options 500 NPE Fix)
- What was done: Fixed `GET /api/admin/console/runtime/options` server error by replacing null-unsafe environment candidate construction (`List.of(readEnv(...))`) with a null-tolerant candidate list helper in `AdminConsoleService`.
- Key decisions: Scoped the change to runtime-option candidate collection paths only (`getRuntimeOptions` + fallback catalog builder), preserving catalog parsing, allowlist validation, and response schema.
- Issues encountered: Endpoint failure reproduced as `NullPointerException` at `AdminConsoleService.getRuntimeOptions` when one or more environment variables were unset.
- Next steps: Restart any currently running backend process to load the patched service class.

## [2026-05-08] Session Summary (RAG Run Validation Regression Tests + Docker/Testcontainers Execution Probe)
- What was done: Added Admin Console RAG integration regression cases in `src/test/java/io/queryforge/backend/admin/console/AdminConsoleRagIntegrationTest.java` for (1) catalog allowlist rejection on `llmModel`, (2) catalog allowlist rejection on dense retriever model in RAG request, and (3) `rewrite_enabled=true` rewrite-stage API key preflight rejection.
- Key decisions: Reused existing Testcontainers-based `AdminConsoleRagIntegrationTest` class and added only minimal DB fixture helpers (`eval_dataset`, `quality_gating_batch` + `source_gating_run_id`) to hit validation paths without unrelated refactors.
- Issues encountered: Docker daemon itself was reachable (`docker version` OK), but Testcontainers provider detection failed with `BadRequestException (Status 400)` and empty Docker server fields (label points to `docker_cli` proxy), so Docker-gated integration tests remained skipped (`@Testcontainers(disabledWithoutDocker = true)`).
- Next steps: Resolve local Docker/Testcontainers transport compatibility (or pin supported versions), then rerun `AdminConsoleGatingIntegrationTest` and `AdminConsoleRagIntegrationTest` to confirm newly added assertions execute (not skipped).

## [2026-05-08] Session Summary (Runtime Options Catalog Allowlist + Backend Selection Validation)
- What was done: Switched Admin runtime options source to `configs/app/model_catalog.yml` allowlist and extended `/api/admin/console/runtime/options` response with option metadata (`status`, `availability`, `reason`) and `defaultParameterRanges`. Added service-level validation to reject out-of-catalog `llm_model`, `retriever_mode`, `dense_embedding_model`, and `rewrite_failure_policy` selections before run creation.
- Key decisions: Kept legacy list fields (`llmModels`, `denseEmbeddingModels`, `retrieverModes`, `rewriteFailurePolicies`) for frontend compatibility while adding richer metadata fields.
- Issues encountered: None.
- Next steps: Add RAG-run request integration assertions for catalog validation paths in Docker-enabled backend integration environments.

## [2026-05-08] Session Summary (Rewrite Stage Preflight Validation for RAG Runs)
- What was done: Added preflight validation in `AdminConsoleService.runRagTest` so when `rewrite_enabled=true`, stage `rewrite` requires provider/model/api-key resolution before job enqueue (`llm_rewrite_*`/`llm_*` config + environment fallbacks by provider).
- Key decisions: Enforced fail-fast validation at backend service layer to avoid delayed runtime-stage failures after run creation.
- Issues encountered: None.
- Next steps: Add request-level integration coverage for rewrite-enabled missing API-key rejection path in Docker-enabled backend test environments.

## [2026-05-08] Session Summary (Admin Console Runtime Options + Deterministic Snapshot Enforcement)
- What was done: Added `GET /api/admin/console/runtime/options` and exposed runtime-selectable model/policy options (`llmModels`, `denseEmbeddingModels`, `retrieverModes`, `rewriteFailurePolicies`). Extended gating run request handling for multi-batch/multi-strategy inputs (`generationBatchIds`, `methodCodes`) and LLM override propagation. Updated RAG run request handling with `llmModel` and `rewriteFailurePolicy` persistence into experiment config and experiment record metadata.
- Key decisions: Removed auto-latest snapshot fallback and required explicit `source_gating_batch_id` for non-baseline/non-gating-effect RAG paths to preserve snapshot reproducibility.
- Issues encountered: None after integration; targeted Admin Console integration tests passed.
- Next steps: End-to-end Admin smoke validation on explicit snapshot workflows and mixed-strategy gating inputs.

## [2026-05-04] Session Summary (Anchor Re-extraction Scope Precedence Fix)
- What was done: Updated `AnchorExtractionService.findTargetChunks(...)` so `documentIds` takes precedence over `chunkIds` in `POST /api/admin/corpus/anchors/extract`. Added integration test `anchorReExtractionWithDocumentScopeRemovesDocumentAnchorsFirst` to verify document-wide evidence deletion even when a chunk filter is also present.
- Key decisions: Preserved existing chunk-only scoped re-extraction (`chunkIds` only) and changed only mixed-scope behavior to prevent stale document anchors after re-extraction.
- Issues encountered: Previous mixed-scope behavior used `documentIds AND chunkIds` intersection, which could leave old anchors in non-selected chunks of the same document.
- Next steps: Keep API usage explicit: use `documentIds` for document-level reset/re-extract and `chunkIds` for chunk-only re-extract.

## [2026-05-04] Session Summary (Backend Index: Anchor Injection Purpose Documentation)
- What was done: Updated `backend/index.md` Key Notes to explicitly document that anchor extraction/injection is a rewrite-grounding control for preserving technical intent when Korean rewrite over English technical-doc memory drops anchor terms.
- Key decisions: Kept this as documentation-only clarification tied to existing `rewrite_anchor_injection_enabled` runtime/config path.
- Issues encountered: None.
- Next steps: Apply extraction-quality hardening in pipeline glossary path so injected anchors stay technical (exclude polite/functional phrases).

## [2026-05-04] Session Summary (Backend Documentation Realignment)
- What was done: Updated `backend/README.md` and `backend/index.md` to reflect current backend scope: Admin Console APIs, corpus/pipeline orchestration APIs, online RAG APIs, React admin static serving, warning status model, and anchor extraction delegation to `pipeline/cli.py extract-anchor-candidates`.
- Key decisions: Removed legacy wording that implied Thymeleaf-admin 중심/미구현 RAG 상태, and aligned docs with current controllers/services/migrations already in repository.
- Issues encountered: None.
- Next steps: Keep backend docs synchronized with future API surface changes (`admin/console`, `admin/corpus`, `admin/pipeline`, `rag`).

## [2026-05-04] Session Summary (Anchor Re-extraction -> Pipeline Glossary Delegation)
- What was done: Refactored `AnchorExtractionService` so `POST /api/admin/corpus/anchors/extract` no longer runs backend-local anchor heuristics; it now writes scoped chunk JSONL, calls `python pipeline/cli.py extract-anchor-candidates`, reads returned candidate JSONL, then continues existing glossary evidence replace/term refresh/synthetic remap flow.
- Key decisions: Chose pipeline-logic delegation as the primary path to remove duplicate anchor extraction implementations and keep glossary/anchor candidate semantics aligned between ingest pipeline and backend re-extraction API.
- Issues encountered: The new pipeline command initially failed on UTF-8 BOM JSONL inputs; fixed by reading input with `utf-8-sig` in `pipeline/preprocess/extract_anchor_candidates.py`.
- Next steps: Evaluate extraction precision/coverage deltas on non-Spring sources through existing Anchor Eval runs and tune only in pipeline extractor path when needed.

## [2026-05-04] Session Summary (Anchor Re-extraction Hybrid Candidate Scoring)
- What was done: Upgraded `AnchorExtractionService` keyphrase extraction for `POST /api/admin/corpus/anchors/extract` from simple n-gram accumulation to a hybrid scorer that combines regex-derived technical candidates, phrase normalization, stopword/all-stopword rejection, token rarity bonus (`1/sqrt(freq)`), and technical-marker bonuses (camelCase, symbol separators, alpha+digit patterns). Added integration coverage in `CorpusAdminMutationIntegrationTest` for scoped chunk re-extraction.
- Key decisions: Kept existing extraction pipeline contract and DB flow intact (target chunk resolution -> evidence replacement -> glossary refresh -> synthetic anchor remap) and only strengthened candidate ranking/filtering inside the existing service to minimize churn.
- Issues encountered: None.
- Next steps: Compare anchor precision/coverage on non-Spring technical sources via existing Anchor Eval run flow and tune score weights only if false positives remain high.

## [2026-05-02] Session Summary (Corpus Anchor List API for Pipeline UI)
- What was done: Added `GET /api/admin/corpus/anchors` in `CorpusAdminController/Service/Repository`, with new DTO `AnchorSummary`. The API supports `document_id`, `chunk_id`, `keyword`, `active_only`, `limit`, `offset` and returns paginated anchor rows ordered by scoped evidence density.
- Key decisions: Introduced a dedicated anchor listing path instead of extending existing glossary list responses, so document/chunk evidence scope can be handled as a first-class filter contract.
- Issues encountered: None.
- Next steps: If anchor volume grows significantly, consider adding index tuning around `corpus_glossary_evidence(term_id, document_id, chunk_id)` for scoped query acceleration.

## [2026-05-02] Session Summary (Pipeline Warning Status Model + History Backfill)
- What was done: Added Flyway `V27__add_pipeline_warning_status_and_backfill.sql` to extend `corpus_runs.run_status` and `corpus_run_steps.step_status` with `warning`, then backfilled existing pipeline history to warning where steps were skipped or produced zero-effective outputs. Updated pipeline dashboard issue query to include warning steps in recent problematic-step list.
- Key decisions: Warning was implemented as first-class status (not metadata-only flag) so admin run history and API consumers can distinguish partial-success from full-success consistently.
- Issues encountered: Initial backfill cast failed on heterogeneous `metrics_json` shapes; migration predicates were rewritten with safe text checks/regex-gated numeric parsing.
- Next steps: Restart backend process to activate updated `PipelineAdminService` runtime warning aggregation logic for newly generated runs.

## [2026-05-02] Session Summary (Pipeline full_ingest Failure Debug + Retry)
- What was done: Investigated failed Admin Pipeline run `e28f9bce-37a1-4569-96bb-12dbd62e83ec` (`full_ingest`) and confirmed collect-stage crash on `requests.exceptions.HTTPError` (`404`) for templated URL `https://arahansa.github.io/docs_spring/{spring-framework-docs}/beans.html`. Triggered backend retry API and verified rerun `7be03cad-094c-424c-8852-e164f269b17d` completed with `success`.
- Key decisions: Applied operational recovery only, because collector-side invalid URL/fetch-failure handling was already present in the current workspace at debug time.
- Issues encountered: Rerun succeeded but marked `normalize/chunk/glossary/import` as skipped (`no_documents_pending`) after collect persistence.
- Next steps: If this source needs broader ingestion coverage, tighten source crawling scope configuration to avoid placeholder/template links and improve valid-page discovery.

## [2026-05-01] Session Summary (Anchor Re-extraction API + Active Anchor Mapping)
- What was done: Added Flyway `V25__add_anchor_reextract_and_query_anchor_links.sql` to create `synthetic_query_anchor_link` and backfill link rows from synthetic query source chunks to active glossary evidence. Added corpus API `POST /api/admin/corpus/anchors/extract` and implemented `AnchorExtractionService` to: resolve selected document/chunk scope, replace chunk-level glossary evidence, refresh glossary term active/evidence state, and remap affected synthetic queries to valid active anchors.
- Key decisions: Scoped replacement deletes to selected chunk evidence only, preserving all existing corpus document/chunk rows. Kept legacy raw `glossary_terms` snapshot unchanged for backward compatibility while adding `mappedAnchors` in synthetic query detail as the active-anchor source.
- Issues encountered: None in backend test path; full backend tests passed.
- Next steps: Extend admin GUI trigger for anchor extraction and evaluate adopting mapped active anchors in downstream memory/rewrite runtime paths.

## [2026-04-28] Session Summary (Gating Dense/Hybrid Failure Guard + Retriever Mode Exposure)
- What was done: Updated gating retriever config default so `dense_fallback_enabled` is enabled by default (unless fixed-mode preset flow), preventing whole-batch failure when sentence-transformers/torch dense backend is unavailable. Extended `GatingBatchRow` mapping to expose `retrieverMode` from `stage_config_json.retriever_config.retriever_mode`.
- Key decisions: Kept explicit user override behavior; if operators set fallback false intentionally, strict failure semantics stay available. Added retriever mode exposure in DTO/repository only (no schema change).
- Issues encountered: Existing E-method specific fallback path (`forceBm25RetrieverConfig`) remains in service and is orthogonal to this generic Dense/Hybrid failure guard.
- Next steps: Run one gating batch each with `dense_only` and `hybrid` under no-sentence-transformers environment and verify batch completes with fallback backend.

## [2026-04-28] Session Summary (RAG Rewrite Retrieval Strategy Request/Config Wiring)
- What was done: Extended `RagTestRunRequest` with `rewriteRetrievalStrategy`, added backend normalization/validation (`replace`, `interleave`, `max_score`), and persisted the strategy into generated experiment config plus `rag_eval_experiment_record.rewrite_config`.
- Key decisions: Default strategy remains `replace` when omitted so existing clients and historical run semantics are unchanged.
- Issues encountered: None.
- Next steps: Add API-level integration coverage for invalid strategy rejection and default/explicit strategy config persistence.

## [2026-04-28] Session Summary (E Gating Dense Dependency Fallback)
- What was done: Investigated failed gating batch `15660322-b3a9-4391-a88a-464fc6e5e11a` and confirmed the failure came from retrieval utility dense backend bootstrap (`sentence-transformers` unavailable), then updated `AdminConsoleService.runGating` to force BM25-only retriever config by default for method `E` when retriever config is omitted.
- Key decisions: Kept user-provided retriever config untouched; applied fallback only to default E-path to unblock English strategy gating without changing the overall gating pipeline flow.
- Issues encountered: Existing batch was already persisted with hybrid+dense-required config and cannot be auto-healed; rerun is required.
- Next steps: Re-run quality gating for method `E` (same generation batch) and verify `stage_config_json.retriever_config.retriever_mode = bm25_only` plus successful completion.

## [2026-04-28] Session Summary (Raw E Constraint Hotfix)
- What was done: Added Flyway `V22` to normalize `synthetic_queries_raw_e` after live `E` generation failure, removing copied `D`-only strategy checks, widening the generic strategy check to include `E`, forcing `query_language` default to `en`, and restoring missing FK constraints for `generation_method_id` / `generation_batch_id`.
- Key decisions: Fixed the live DB bug with a follow-up migration instead of rewriting applied `V21`; the fix is idempotent enough to be applied manually first and later picked up by Flyway startup without changing generation/runtime code paths.
- Issues encountered: `V21` created `synthetic_queries_raw_e` via `LIKE synthetic_queries_raw_d INCLUDING CONSTRAINTS`, so `D`-only checks and `A-D` generic checks were copied into the new table and blocked the first real `E` insert.
- Next steps: Apply `V22` in the target DB, retry failed generation job `2b0ed910-8e2f-4186-8424-436b3c9b8148`, and confirm `synthetic_queries_raw_e` rows are written for batch `ca64cad2-27d4-4510-b251-a4037bbd8dfd`.

## [2026-04-28] Session Summary (English Strategy E + Eval Query Language Wiring)
- What was done: Added Flyway `V21` for `synthetic_queries_raw_e`, expanded method/registry constraints to include `E`, added `eval_samples.user_query_en/query_language`, and wired Admin Console DTO/service/repository paths to persist `eval_query_language` and expose English dataset preview fields.
- Key decisions: Admin synthetic remains DB-driven for strategy listing, so backend changes focused on schema/default config normalization and language-aware defaults (`E` => `query_language=en`, Korean-ratio defaults `0.0`).
- Issues encountered: Existing runtime detail loaders assumed `user_query_ko`; `LlmJobService` now resolves display query text by sample language.
- Next steps: Apply the new migration in the target DB and run one Admin synthetic `E` batch plus one snapshot-bound English RAG test.

## [2026-04-21] Session Summary (RAG Test Run Names + Fixed Presets)
- What was done: Extended `RagTestRunRequest` with `runName`, persisted it as `rag_test_run.run_label` and experiment config `run_name`, added migration `V20` to rename legacy auto-labeled RAG runs, and made Admin RAG tests resolve retriever settings through fixed mode presets.
- Key decisions: RAG tests default `retrieval_top_k` to `10`; BM25/Dense/Hybrid now force server-side weights and flags (`candidate_pool_k=50`, Hybrid `0.60/0.32/0.08`, dense model fixed to `intfloat/multilingual-e5-small`, hash fallback off, Cohere rerank off) while leaving quality-gating's existing configurable resolver path intact.
- Issues encountered: None.
- Next steps: Add request-level integration coverage for `runName` persistence and fixed retriever preset normalization.

## [2026-04-21] Session Summary (Retriever Config API Wiring)
- What was done: Added Admin Console `RetrieverConfigRequest` and wired `runGating` / `runRagTest` to write explicit retriever mode, dense model, fallback, rerank, candidate-pool, and fusion-weight settings into stage config, experiment YAML, and RAG experiment records.
- Key decisions: Preserved existing RAG retrieval strategy mode bundling while treating BM25/Dense/Hybrid as a separate ranking-engine config. Default ranking mode is Hybrid with `intfloat/multilingual-e5-small`, dense required, hash fallback disabled, and Cohere rerank enabled.
- Issues encountered: Frontend build regenerated the backend static React JS asset hash.
- Next steps: Add request-level integration assertions for retriever config persistence and run mode-by-mode RAG evaluations through Admin.

## [2026-04-20] Session Summary (RAG Research Mode Bundle)
- What was done: Updated exploratory Admin RAG retrieval mode resolution so synthetic-backed runs include `memory_only_gated` and `rewrite_always` with `raw_only` and the selected selective rewrite mode.
- Key decisions: Kept synthetic-free baseline as `raw_only` only; synthetic-backed runs now satisfy the AGENTS query rewrite evaluation shape needed to distinguish memory quality, forced rewrite quality, and selective gate behavior.
- Issues encountered: None.
- Next steps: Add request-level integration assertions for the bundled exploratory mode list.

## [2026-04-20] Session Summary (RAG Raw Mode Pairing + Threshold Default)
- What was done: Updated `AdminConsoleService.runRagTest` so synthetic-backed RAG runs include `raw_only` with rewrite/memory modes, including official gating-effect runs; synthetic-free baseline still resolves to `raw_only` only.
- Key decisions: Changed backend fallback/default `rewrite_threshold` from `0.05` to `0.10` in request handling and generated experiment configs.
- Issues encountered: None.
- Next steps: Add request-level integration coverage for exploratory selective rewrite, rewrite-always, official gating-effect, and synthetic-free baseline mode resolution.

## [2026-04-19] Session Summary (Prompt-based Rewrite Candidate Generation in Ask Path)
- What was done: Added `RewriteCandidateService` and routed `RagService.ask`/`previewRewrite` candidate construction through prompt-driven LLM generation instead of hardcoded-only templates.
- Key decisions: Prompt loading resolves `selective_rewrite_v2` first (`v1` fallback), supports env-driven Gemini/OpenAI providers, and falls back to deterministic heuristic candidates on any LLM/prompt failure.
- Issues encountered: None.
- Next steps: Add integration coverage for prompt/LLM fallback matrix and monitor rewrite adoption deltas after v2 rollout.

## [2026-04-19] Session Summary (RAG Timezone Baseline + Run Label Time Shortening)
- What was done: Updated backend time baseline settings in `application.yml` to use `Asia/Seoul` for DB session initialization (`SET TIME ZONE 'Asia/Seoul'`) and app-level serialization/JDBC timezone configuration, and shortened newly created RAG run labels in `AdminConsoleService` to `yyyy-MM-dd HH:mm` KST format.
- Key decisions: Kept TIMESTAMPTZ schema and instant-based persistence model unchanged to avoid timestamp semantic breakage; applied timezone baseline at connection/session and presentation-label levels.
- Issues encountered: Existing historical rows remain valid instants; no destructive timestamp shift migration was introduced.
- Next steps: After backend restart, verify newly created run labels and timestamp display alignment in `/admin/rag-tests`.

## [2026-04-19] Session Summary (RAG Delete Full-Cascade Scope)
- What was done: Expanded `AdminConsoleRepository.deleteRagTestRun(...)` to delete run-linked `llm_job` rows before `rag_test_run` removal and then remove linked experiment artifacts by collected `experiment_run_id` set (`eval_judgments`, `retrieval_results`, `rerank_results`, `online_queries`, `experiment_runs`).
- Key decisions: Added run-existence pre-check to keep missing-run semantics stable, and collected experiment IDs from both direct FK (`source_experiment_run_id`) and persisted JSON payloads (`metrics_json`/`metrics`/`result_json`) to prevent orphaned eval history.
- Issues encountered: Retrieval/rerank eval rows may reference run lineage only through metadata JSON, so cleanup uses explicit `metadata ->> 'experiment_run_id'` matching.
- Next steps: Evaluate whether memory-build lineage cleanup (`memory_entries.metadata.memory_build_run_id`) should be included in the same delete boundary.

## [2026-04-19] Session Summary (Gating Pass-Stage Exact-Semantics Update)
- What was done: Updated quality-gating result `pass_stage` filtering semantics in backend so each stage option returns rows that passed up to that stage only and then failed at the immediate next stage (`passed_rule/llm/utility/diversity`), while `passed_all` remains final accepted rows.
- Key decisions: Introduced `failed_rule` as the primary reject filter token and kept backward compatibility by mapping legacy `rejected` to the same behavior in service-layer normalization.
- Issues encountered: None.
- Next steps: Keep API docs/examples aligned with `failed_rule` as canonical and preserve `rejected` only as compatibility alias.

## [2026-04-19] Session Summary (Gating Result Pass-Stage Full Filter Coverage)
- What was done: Extended gating result query filtering to support all quality-gating pass stages via `pass_stage` (`rejected`, `passed_rule`, `passed_llm`, `passed_utility`, `passed_diversity`, `passed_all`) across controller/service/repository layers.
- Key decisions: Preserved existing endpoint shape (`GET /api/admin/console/gating/batches/{gatingBatchId}/results`) and added strict service-layer value normalization with stage-specific SQL predicates in repository to avoid business-logic refactor.
- Issues encountered: None.
- Next steps: Keep API docs/examples aligned with the expanded `pass_stage` set and monitor operator usage for potential alias needs.

## [2026-04-18] Session Summary (RAG Performance Metrics Aggregation for Test Runs)
- What was done: Extended `LlmJobService` RAG finalization path to capture per-stage command duration (`build-memory`, `eval-retrieval`, `eval-answer`) and total run duration, then persisted these as `metrics_json.performance`.
- Key decisions: Added only additive observability fields (`total_duration_ms`, `orchestration_overhead_ms`, `stage_duration_ms`, representative latency, rewrite overhead) without changing retrieval/answer score computation or gating/rewrite decisions.
- Issues encountered: None.
- Next steps: Add backend integration coverage to assert `metrics_json.performance` presence on completed RAG runs and validate rewrite-overhead math against latency rows.

## [2026-04-18] Session Summary (Gating Top10 Score + Request DTO Nesting)
- What was done: Extended admin gating request flow to support `target_top10` utility score and refactored `GatingBatchRunRequest` to nested DTO structure (`GatingRunConfig`) instead of large flat payload fields.
- Key decisions: Kept service defaults/validation semantics intact and mapped nested config into both `stage_config_json` and generated experiment YAML so pipeline execution receives the same operator inputs.
- Issues encountered: None.
- Next steps: Maintain API docs/examples with nested gating request body and add compatibility adapter only if external flat-payload clients are confirmed.

## [2026-04-18] Session Summary (Failed Generation Cleanup Guard)
- What was done: Added failed-generation cleanup path in `LlmJobService.handleJobFailure` to purge synthetic raw rows by `generation_batch_id` when `GENERATE_SYNTHETIC_QUERY` job reaches final failed state (retry exhausted).
- Key decisions: Cleanup targets strategy-split raw tables (`synthetic_queries_raw_a/b/c/d`) via new repository method `deleteSyntheticQueriesByGenerationBatch`, relying on registry FK cascade to remove dependent synthetic-linked rows.
- Issues encountered: None.
- Next steps: Add integration coverage for failure-exhausted generation job ensuring raw rows are removed and batch remains `failed` with cleanup metadata.

## [2026-04-17] Session Summary (Synthetic Run Random Sampling Request Wiring)
- What was done: Extended admin synthetic run DTO (`SyntheticBatchRunRequest`) with `randomChunkSampling` and wrote it to experiment config as `random_chunk_sampling` in `AdminConsoleService.runSyntheticGeneration`.
- Key decisions: Preserved existing validation/ranges (`max_total_queries` up to `2000`) and kept `limit_chunks` optional so full-corpus generation remains available when omitted.
- Issues encountered: None.
- Next steps: Add integration coverage for `random_chunk_sampling=true` request payload to config persistence path.

## [2026-04-17] Session Summary (Stage-Cutoff Validation/Config Wiring)
- What was done: Extended `RagTestRunRequest` with `stageCutoffEnabled/stageCutoffLevel` and updated `AdminConsoleService.runRagTest` to support stage-cutoff memory-source mode from full-gating batches.
- Key decisions: Enforced strict guards (`exploratory` only, `gatingApplied=true`, explicit `sourceGatingBatchId`, source snapshot must be completed `full_gating`, method compatibility, non-null `source_gating_run_id`) and persisted `stage_cutoff_*` keys into run config/experiment record.
- Issues encountered: Existing service contained multiple ongoing feature edits, so stage-cutoff changes were merged without reverting unrelated in-flight changes.
- Next steps: Add/extend API integration test coverage for invalid stage-cutoff combinations and successful full-gating cutoff run creation.

## [2026-04-17] Session Summary (Backend Concurrency/Transaction Scope Hardening)
- What was done: Reduced long transaction windows in high-latency paths by changing `RagService.ask/reindex` to run without a surrounding service transaction, switched `AdminConsoleService.runRagTest` to non-transactional wrapper mode for file-write flow, and added DB-level advisory lock orchestration for pipeline run start in `PipelineAdminService` + `PipelineAdminRepository`.
- Key decisions: Preserved existing business flow/API DTO behavior while tightening only transaction boundaries and start-run concurrency control (`pg_advisory_xact_lock` + re-check active run inside locked transaction).
- Issues encountered: Existing source files include mixed-encoding localized strings, so lock/transaction changes were applied in narrow scoped edits to avoid unrelated churn.
- Next steps: Monitor production metrics for reduced lock-wait/transaction-time in `ask`, `reindex`, and pipeline start bursts.

## [2026-04-17] Session Summary (Synthetic-free Baseline Validation/Config)
- What was done: Extended `RagTestRunRequest` with `syntheticFreeBaseline` and updated `AdminConsoleService.runRagTest` to support exploratory synthetic-free baseline runs with method list empty (`[]`), forced `ungated + rewrite_off`, and baseline-specific retrieval mode config.
- Key decisions: Kept official run discipline unchanged (baseline blocked for official mode), rejected conflicting snapshot/batch inputs in baseline mode, and persisted `synthetic_free_baseline` into experiment config and retrieval metadata.
- Issues encountered: Existing service file already had unrelated pending edits (rule defaults/delete API wiring), so baseline changes were added without reverting external deltas.
- Next steps: Validate API-level rejection cases for baseline + official/snapshot payloads from Admin UI and external clients.

## [2026-04-15] Session Summary (RAG Detail Metric Contribution Enrichment)
- What was done: Updated `LlmJobService.loadRewriteCasesForRun` to persist extended rewrite contribution fields into `rag_test_result_detail.metric_contribution` (`raw_confidence`, `best_candidate_confidence`, `confidence_delta`, `rewrite_reason`).
- Key decisions: Kept existing detail-row schema intact and enriched JSON payload only, so UI/debug consumers can inspect rewrite decisions without DB schema changes.
- Issues encountered: Existing ingestion path only saved retrieval metric deltas (`raw_mrr/mode_mrr/raw_ndcg/mode_ndcg`), which obscured rewrite decision diagnostics.
- Next steps: Expose new contribution fields in run-detail UI if deeper per-sample rewrite analysis is needed.

## [2026-04-14] Session Summary (RAG Job Retry/Timeout Stabilization)
- What was done: Hardened LLM job execution to resume from completed job items on retry, reset non-completed items safely before retry, and clear stale timestamps/messages when rerunning items.
- Key decisions: Prevented repeated execution of already-completed RAG stages during retry and added experiment subprocess timeout control (`query-forge.admin.pipeline.experiment-command-timeout-seconds`).
- Issues encountered: Prior retry behavior could leave inconsistent item states (`running` with old `finished_at`) and allow indefinite command waits.
- Next steps: Monitor running jobs for cleaner state transitions and tune timeout via `QUERY_FORGE_EXPERIMENT_TIMEOUT_SECONDS` if needed.

## [2026-04-14] Session Summary (Eval Result FK Alignment Migration)
- What was done: Added `V18__align_eval_result_fks_to_corpus_storage.sql` to move eval-result FK targets from legacy `documents/chunks` to `corpus_chunks` and to restore missing corpus document FKs.
- Key decisions: Included orphan reference cleanup SQL before constraint re-attachment to avoid immediate `ForeignKeyViolation` during `eval-answer`.
- Issues encountered: Mixed-schema live environments can keep legacy FK definitions if tables predate corpus migrations.
- Next steps: Apply migration in runtime DB and verify RAG jobs complete with aligned corpus FK constraints.

## [2026-04-14] Session Summary (Official RAG Experiment Discipline + Normalized Logging)
- What was done: Extended `runRagTest` validation/config flow to enforce official comparison discipline (`officialRun`, `officialComparisonType`, `comparisonGatingBatchIds`), removed official auto-latest snapshot fallback, enforced bundled official modes, and added standardized experiment record persistence (`rag_eval_experiment_record`, `V19`).
- Key decisions: Official runs now reject conflicting variable combinations instead of silently overriding, and write explicit isolation metadata (`official_variable_axis`, `official_isolation_validated`).
- Issues encountered: Existing summary aggregation collapsed multi-mode retrieval; finalization now persists mode-wise payloads and selects representative mode by priority.
- Next steps: Run DB migration apply and verify official `gating_effect`/`rewrite_effect` requests fail fast on missing or incompatible snapshot identities.

---

## [2026-04-13] Session Summary (Synthetic Raw Split)
- What was done: Added `V17__split_strategy_raw_tables_and_drop_legacy_raw.sql` and switched backend synthetic raw reads from single-table `synthetic_queries_raw` to split-table union view `synthetic_queries_raw_all`.
- Key decisions: `AdminConsoleRepository` batch provenance sync now updates `synthetic_queries_raw_a/b/c/d` separately.
- Issues encountered: Existing workspace had unrelated changes; only split-table refactor paths were touched.
- Next steps: Apply migration in runtime DB and verify Admin Console synthetic/gating/RAG flows with split-table storage.

## [2026-04-13] Session Summary (Gating Re-run Cleanup)
- What was done: Added `AdminConsoleRepository.clearCompletedGatingResults(...)` and wired it into `AdminConsoleService.runGating(...)` to remove prior completed/failed/cancelled gating batches for the same method before starting a new run.
- Key decisions: Used method-scoped cleanup with status guard (`completed/failed/cancelled`) and set `synthetic_queries_gated.gating_batch_id` to `NULL` before deleting batch rows to keep FK consistency.
- Issues encountered: Required explicit coverage for deletion scope (target method only, running rows preserved), so integration test data setup was expanded.
- Next steps: Execute admin QA scenario (same method re-run) and monitor batch/result/history tables for non-accumulating behavior.

## [2026-04-13] Session Summary (Gating Results Filter + Pagination)
- What was done: Extended gating results API to accept `method_code` filter and updated admin gating UI to support method-specific result filtering with page-based navigation (`limit/offset`).
- Key decisions: Reused existing endpoint shape (`List<GatingResultRow>`) and implemented frontend pagination via `pageSize + 1` probing (`hasNext`) to avoid API contract break.
- Issues encountered: Existing UI file had mixed encoding text blocks; functional rewrite of `GatingPage.jsx` was applied while preserving API payload shape.
- Next steps: Run Admin GUI smoke test for A/B/C/D filter combinations and verify page transitions against large batches.

## [2026-04-13] Session Summary (Rule Korean Ratio + Funnel Method Filter)
- What was done: Extended `GatingBatchRunRequest`/`AdminConsoleService` to accept `ruleMinKoreanRatio`, inject it into experiment config, and added `method_code` support to gating funnel API.
- Key decisions: Added dual config keys (`rule_min_korean_ratio`, `rule_min_korean_ratio_code_mixed`) to preserve default behavior while enabling dynamic override from GUI.
- Issues encountered: Existing `quality_gating_stage_result` rows are batch-level aggregates only, so per-method funnel stats are computed from `synthetic_query_gating_result`.
- Next steps: Validate API responses for `GET /gating/batches/{id}/funnel?method_code=A|B|C|D` against real batch data.

## [2026-04-14] Session Summary (RAG Snapshot Batch Binding)
- What was done: Added optional `sourceGatingBatchId` to `RagTestRunRequest` and updated `AdminConsoleService.runRagTest` to bind RAG experiments to a validated gating snapshot (`source_gating_run_id`) when provided.
- Key decisions: Enforced snapshot safety checks (batch exists, completed status, preset/method compatibility, non-null source run) and kept fallback to latest matching gating run when snapshot is omitted.
- Issues encountered: RAG config originally only wrote `memory_generation_strategies`; updated to also emit `source_generation_strategies` for downstream memory builder compatibility.
- Next steps: Add/extend integration coverage for invalid snapshot selection and successful snapshot-bound run config generation.

## [2026-05-11] Session Summary (RAG/Gating ETA Exposure + LLM Job ETA Metrics)
- What was done: Extended Admin DTO/repository projections so ETA-related fields are returned for RAG test runs, gating batches, and LLM jobs (`estimated_seconds_per_*`, `estimated_remaining_seconds`, progress totals). Added SQL-side runtime/historical rate estimation using current run throughput (when available) with completed-history fallback.
- Key decisions: Kept schema unchanged and implemented ETA as read-time derived values; for gating, target query count now resolves from multi-source batch IDs (`stage_config_json.source_generation_batch_ids`) instead of single-batch assumptions.
- Issues encountered: Legacy UI/API payloads had no ETA primitives for RAG/gating, so mapping/query layers required additive field expansion while preserving existing contracts.
- Next steps: Monitor ETA stability against real workloads and tune historical sample windows if operator-observed variance is high.

## [2026-05-13] Session Summary (Admin React Static Bundle Refresh)
- What was done: Rebuilt the Admin React static bundle after RAG dataset-scoped strategy filtering changes, updating `src/main/resources/static/react/index.html` and hashed assets.
- Key decisions: Left backend Java validation unchanged because `AdminConsoleService` already enforces dataset method scope for RAG runs.
- Issues encountered: The frontend bundle hash changed as expected after the RAG form update.
- Next steps: Serve the backend app and smoke-test `/admin/rag-tests` dataset switching against the bundled static UI.

## [2026-05-13] Session Summary (Admin React Bundle Refresh - RAG Detail UI)
- What was done: Rebuilt the Admin React static bundle after RAG compare dock and run-detail readability updates, replacing the hashed JS/CSS assets referenced by `src/main/resources/static/react/index.html`.
- Key decisions: No backend API/DTO changes were needed because the existing RAG detail payload already contains the candidate, metric, and chunk JSON nodes.
- Issues encountered: Static asset hashes changed as expected after the frontend rebuild.
- Next steps: Serve the backend app and smoke-test `/admin/rag-tests` detail modal in dark mode.

## [2026-05-13] Session Summary (Synthetic Source Allowlist Guard)
- What was done: Added synthetic-generation source allowlist validation in `AdminConsoleService` so A/B/C/D/E accept only the five Spring reference sources, F/G accepts only `docs-python-org-ko-3-14`, and `arahansa-github-io-docs-spring` is rejected for method listing and run creation.
- Key decisions: Preserved the single-source request DTO and enforced the new policy at service validation rather than adding multi-source API shape.
- Issues encountered: None in backend compile; the frontend build refreshed the bundled React assets under `src/main/resources/static/react`.
- Next steps: Confirm real Admin GUI launch configs contain only the allowed `source_id` values for each strategy family.

---

## [2026-05-19] Session Summary (Anchor Normalization Candidate Review API)
- What was done: Added migration `V34` for anchor normalization candidate review decisions, exposed single/bulk candidate review endpoints, and changed run approval to apply only approved `would_update` candidates after all non-unchanged candidates are reviewed.
- Key decisions: Conflict/invalid candidates can be explicitly skipped instead of blocking the whole run forever; approving conflict/invalid candidates remains rejected server-side.
- Issues encountered: None; targeted corpus mutation integration tests pass.
- Next steps: Apply Flyway migration in the runtime DB and smoke-test skip-then-approve on `anchor-normalize-255d113f`.

---

## Notes
- Keep this file concise.
- Record only major backend changes.

---

## [2026-05-20] Session Summary (Domain Backfill Verification)
- What was done: Added `V36` domain repair migration and made source config sync attach canonical Spring/Python source IDs to their domains after `corpus_sources` upsert.
- Key decisions: Domain repair uses explicit canonical aliases plus expected document/chunk domain evidence for eval samples, then propagates to datasets, RAG runs, LLM jobs, and anchor artifacts.
- Issues encountered: `V35` handled product aliases but not all reference-style `source_product` values used by existing eval data.
- Next steps: Run Flyway on the runtime DB and spot-check that Spring/Python domain workspaces show the expected source and eval/RAG histories.

---

## [2026-05-20] Session Summary (V35/V36 Migration Repair)
- What was done: Repaired V35/V36 UUID aggregate SQL by replacing `MIN(domain_id)` with `MIN(domain_id::text)::uuid`.
- Key decisions: Kept the one-domain-only grouping checks unchanged to avoid changing backfill semantics or touching ambiguous rows.
- Issues encountered: PostgreSQL 16 rejects `MIN(uuid)`, causing V35 rollback at backend startup.
- Next steps: Restart backend normally; Flyway validation now reports schema version 36.

---

## [2026-05-20] Session Summary (Prompt Admin API 500 Fix)
- What was done: Added explicit SQL parameter casts to Prompt Admin list queries so null `family` filters no longer fail `/prompt-bindings` or `/prompt-assets`.
- Key decisions: Limited the fix to the two failing SELECT predicates and did not alter DTOs, controllers, or response shape.
- Issues encountered: PostgreSQL rejected `? IS NULL` for an untyped nullable bind parameter in prepared statements.
- Next steps: Reload the running backend and verify Prompt Studio loads both asset and binding lists.

---

## [2026-05-27] Session Summary (RAG Dataset Delete + Detail Ordering)
- What was done: Added `DELETE /api/admin/console/rag/datasets/{datasetId}`, wired service/repository cleanup, and changed RAG detail lookup ordering to dataset sample-number order.
- Key decisions: Auto-managed `human_eval_default` is not deletable; custom dataset deletion cascades through existing RAG run cleanup for linked terminal histories and blocks active RAG runs.
- Issues encountered: None; `AdminConsoleRagIntegrationTest` passed.
- Next steps: Verify deletion from the live Admin GUI against a non-default dataset after backend reload.

---

## [2026-06-01] Session Summary (RAG Eval Lab Full List Reads)
- What was done: Adjusted Admin RAG dataset-item and run-history repository reads so omitting `limit` returns the full relevant list, while positive `limit` values remain bounded.
- Key decisions: Kept controller DTO/API paths unchanged and limited the no-limit behavior to the two Retrieval Eval Lab views that need full-list UX.
- Issues encountered: None; `AdminConsoleRagIntegrationTest` passed.
- Next steps: Verify live DB response size remains reasonable for the Admin GUI history and dataset detail views.

---

## [2026-06-01] Session Summary (Admin React Bundle Refresh - RAG Modal Polish)
- What was done: Rebuilt the bundled Admin React assets after RAG detail dropdown badge spacing and eval dataset card header polish.
- Key decisions: No backend Java/API changes were needed for this polish pass.
- Issues encountered: None; frontend production build passed.
- Next steps: Serve the backend static UI and visually confirm the updated modal spacing.

---

## [2026-06-21] Session Summary (Live Chat Query Strategy Router)
- What was done: Added an opt-in rule-based QueryStrategyRouter for live chat, with RAW_ONLY short-circuiting, readiness fallback metadata, and targeted router/RagService tests.
- Key decisions: Router opt-in uses `chat_runtime_config.metadata.routerEnabled`; route decisions are stored in existing metadata JSON rather than a new table or migration.
- Issues encountered: None in targeted tests.
- Next steps: Expose/validate routerEnabled from Chat Settings UI before broad live rollout.

---

## [2026-06-21] Session Summary (Chat Router Toggle Exposure)
- What was done: Exposed `routerEnabled` through Chat runtime config DTOs and Chat Settings UI while keeping persistence in `metadata_json.routerEnabled`.
- Key decisions: No DB column/migration was added; omitted metadata in config updates now preserves current metadata, and explicit `routerEnabled` writes only that metadata flag.
- Issues encountered: Frontend lint still fails on the existing `vite.config.js` `process` global rule; production build passed.
- Next steps: Smoke-test toggling Query Strategy Router in Chat Settings and confirm `/api/chat/config` plus `/api/chat/ask` router metadata reflect the selected state.
