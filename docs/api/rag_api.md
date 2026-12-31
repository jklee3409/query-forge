# RAG API

## 1. POST `/api/chat/ask`

온라인 질의응답 엔드포인트. selective rewrite 포함 전체 흐름을 실행한다.

요청 예시:

```json
{
  "query": "Spring Security 인증 필터 체인 순서가 뭐야?",
  "domainId": "11111111-1111-1111-1111-111111111111",
  "sessionId": "session-1",
  "sessionContext": {
    "previous_user_question": "로그인 설정은 했어",
    "previous_assistant_summary": "기본 보안 설정은 완료됨"
  }
}
```

| 필드 | 필수 | 조건 |
| --- | --- | --- |
| `query` | 예 | 빈 값이 아니고 1,000자 이하 |
| `domainId` | 예 | 활성 도메인의 UUID |
| `sessionId` | 아니요 | 200자 이하 |
| `sessionContext` | 아니요 | 도메인 설정에서 이전 대화 사용을 켰을 때만 읽는다 |

검색 개수, 재작성 방식, 게이팅 조건은 요청이 아니라 도메인의 Chat Settings에서 정한다. 요청에 넣어도 쓰지 않는다. `rewriteQueryProfile`도 받지만 쓰지 않는다.

질문 길이는 임베딩 모델의 한도에 맞췄다. 모델은 512토큰까지만 읽고 나머지는 알리지 않고 버린다. 한국어 1,000자는 390토큰쯤이다.

응답 필수 필드:

- `answer`
- `finalQueryUsed`
- `rawQuery`
- `rewriteApplied`
- `rewriteCandidates`
- `retrievedDocs`
- `rerankedDocs`
- `latencyBreakdown`

요청을 처리하지 못하면 `ProblemDetail`(RFC 9457)로 답하고 `code`로 원인을 알린다. `detail`은 화면에 보여 줄 수 있는 고정된 안내이며, 서버 내부의 원인은 로그에만 남는다. 모든 응답의 `X-Trace-Id` 헤더에 있는 번호로 그 요청의 로그를 찾는다.

| 상태 | `code` | 뜻 |
| --- | --- | --- |
| 400 | `invalid_request` | 필드 값이 잘못됐다. `errors`에 `field`와 `message`가 있다 |
| 400 | `malformed_request` | 본문을 JSON으로 읽을 수 없다 |
| 404 | `chat_domain_not_found` | 활성 도메인이 아니다 |
| 409 | `chat_not_configured` | 저장된 채팅 설정이 없다 |
| 409 | `chat_disabled` | 채팅이 꺼져 있다 |
| 409 | `chat_not_ready` | 스냅샷이나 메모리가 준비되지 않았다. `blockingReasons`에 이유가 있다 |
| 502 | `answer_generation_failed` | 답변 모델이 오류를 냈거나, 시간을 넘겼거나, 쓸 수 없는 답을 보냈다 |
| 500 | `chat_failed` | 그 밖의 서버 오류 |

Gemini가 재시도 뒤에도 503이면 503과 `errorCode: GEMINI_SERVICE_UNAVAILABLE`로 답한다.

```json
{
  "title": "Invalid request",
  "status": 400,
  "detail": "요청 값을 확인해 주세요.",
  "instance": "/api/chat/ask",
  "code": "invalid_request",
  "errors": [{"field": "query", "message": "질문을 입력해 주세요."}]
}
```

LLM을 부르지 않고 막은 경우에도 `code`로 이유를 알린다. 재작성과 답변, 검색 평가 API에 똑같이 적용된다.

| 상태 | `code` | 뜻 |
| --- | --- | --- |
| 429 | `llm_daily_limit_reached` | 이번 호출의 최대 예상 비용을 더하면 하루 한도를 넘는다 |
| 503 | `llm_daily_limit_not_configured` | 하루 한도가 비어 있거나 읽을 수 없다 |
| 503 | `llm_price_not_configured` | 모델의 단가가 `configs/app/llm_usage_policy.yml`에 없다 |
| 503 | `llm_usage_store_unavailable` | 사용량을 DB에 기록할 수 없다 |

## 2. POST `/api/rewrite/preview`

실제 답변 생성 없이 rewrite 후보와 후보 confidence를 미리 확인한다.

## 3. GET `/api/queries/{id}/trace`

온라인 질의 1건의 full trace를 반환한다.

- raw/final query
- memory top-N
- rewrite candidates + 점수 + 채택 여부
- retrieval/rerank 결과
- latency breakdown

## 4. GET `/api/experiments/{runId}/summary`

특정 experiment run의 메타/지표 요약을 조회한다.

## 5. GET `/api/eval/retrieval`

최신 retrieval 평가 JSON 요약을 반환한다.

## 6. GET `/api/eval/answer`

최신 answer-level 평가 JSON 요약을 반환한다.

## 7. POST `/api/admin/reindex`

chunk/memory 임베딩 재색인.

요청:

```json
{
  "reindexChunks": true,
  "reindexMemory": true
}
```

## 8. POST `/api/admin/experiments/run`

관리자 GUI에서 파이프라인 단계를 실행한다.

요청:

```json
{
  "command": "generate-queries",
  "experiment": "gen_c"
}
```

허용 command:

- `generate-queries`
- `gate-queries`
- `build-memory`
- `eval-retrieval`
- `eval-answer`

## 9. POST `/api/rag/eval/retrieval`

검색 전용 평가 API는 `persistPolicy=NONE`, `answerGeneration=false`로 실행한다. 파이프라인은 접근 토큰으로 이 주소만 부를 수 있다([인증](authentication.md)). 공식 평가 v2는 `runtimeConfig.eval_policy_version=2`를 사용한다.

- 공식 `selective_rewrite`와 `anchor_aware_rewrite`는 `source_gating_batch_id`와 `source_gating_run_id` 또는 각 복수 필드에 명시된 UUID가 필요하다. 누락·형식 오류는 HTTP 400 `invalid_eval_snapshot`으로 응답한다. 지정 스냅샷이 현재 도메인·게이팅 preset·생성 전략과 일치하고 메모리 및 readiness 조건이 충족되어야 한다. 준비 실패는 검색 전에 HTTP 400 `eval_snapshot_not_ready`로 응답한다. 공식 `raw_only`는 스냅샷을 사용하지 않는다.
- 재작성 후보를 채택할지는 채팅과 같은 규칙으로 정한다. 후보의 confidence가 원 질문보다 `rewrite_threshold` 이상 높을 때만 바꾸고, 아니면 원 질문의 검색 결과를 돌려준다. 응답의 `rewriteRule`에 규칙의 `name`, `version`, `threshold`가 담긴다. 재작성을 하지 않는 검색에서는 `null`이다.
- 2026-12-31 이전에 `eval_policy_version` 없이 실행한 평가는 원 질문과 비교하지 않고 가장 좋은 후보를 썼다. 그 결과를 다시 만들 때만 `runtimeConfig.rewrite_rule=legacy_best_candidate`를 준다. 공식 평가 v2에서 쓰거나 모르는 이름을 주면 HTTP 400 `unsupported_rewrite_rule`로 응답한다.
- 응답의 `condition`은 요청이 아니라 서버가 실제로 실행한 조건이다. `rewrite`, `memory`, `memoryCount`, `anchors`, `gatingPreset`, `sourceGatingBatchIds`, `sourceGatingRunIds`, `retrieverMode`, `embeddingModel`, `rerankerModel`, `rewriteModel`이 담긴다. 재작성 모델을 부르지 않았으면 `rewriteModel`은 `null`이다.
- `runtimeConfig.rewrite_memory_enabled=false`를 주면 메모리 예시 없이 질문만 보고 재작성한다. 메모리의 효과를 잴 때 비교 기준으로 쓴다. `forcedMode=selective_rewrite`에서만 쓸 수 있고, 다른 재작성 모드나 `legacy_best_candidate`와 함께 주거나 불리언이 아니면 HTTP 400 `unsupported_rewrite_condition`으로 응답한다. 이때 공식 평가 v2는 스냅샷을 요구하지 않는다. 재작성 프롬프트나 청크 임베딩이 준비되지 않았으면 HTTP 400 `eval_rewrite_not_ready`로 응답한다.
- `anchor_aware_rewrite`는 항상 Anchor를 쓴다. `selective_rewrite`는 채팅처럼 `rewrite_anchor_injection_enabled`를 따르고, 요청에 없으면 도메인의 채팅 설정을 쓴다. Anchor는 메모리에서 나오므로 메모리를 끄면 함께 꺼진다.
- 재작성을 실행하는 평가 요청은 `runtimeConfig.llm_rewrite_model`, `llm_model` 순으로 모델을 지정할 수 있다. 활성화된 카탈로그 모델과 공급자를 사용하며, 비허용 모델은 HTTP 400 `invalid_eval_rewrite_model`로 응답한다. 명시한 모델은 해당 공급자 HTTP 요청에 적용된다. 접속 주소와 자격 증명은 서버 설정에서 읽는다.
- `includeTrace=true`를 주면 재작성 모드의 `trace.retrievalTrace`에 재작성 생성 진단(`generation`)과 원 질문의 검색 결과(`rawRetrievedChunkIds`)가 담긴다. 채택하지 않은 후보의 검색 결과는 `rewriteCandidates`에 있다. 선택 필드 `transport`는 모델 호출에 실제로 쓴 전송 경로로 `http` 또는 `spring_ai`이며, 모델을 호출하지 않았으면 `null`이다.
- Agentic 평가의 `agentic_max_subqueries`와 `agentic_rrf_k`는 요청의 최상위 `runtimeConfig`, 요청의 `metadata`, 활성 채팅 설정의 `metadata`, 실행 기본값 순으로 적용한다. camelCase 별칭도 지원한다.
