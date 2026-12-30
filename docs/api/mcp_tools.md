# MCP 도구

MCP 클라이언트에서 기술 문서를 찾고, 새 문서 사이트를 등록해 구축을 시작하는 도구입니다. 비용이 드는 단계는 도구로 시작할 수 없습니다. 저장된 RAG 실험을 비교하는 도구는 설정으로 추가합니다. 점수 차이와 설정 차이는 서버가 계산하므로 모델이 직접 계산하지 않습니다. 구현은 `backend/src/main/java/io/queryforge/backend/agent/`에 있습니다.

## 켜는 방법

기본값은 꺼짐입니다. `QUERY_FORGE_MCP_ENABLED=true`와 접근 토큰 `QUERY_FORGE_MCP_TOKEN`을 지정해 backend를 실행한 뒤 MCP 클라이언트에 아래 주소와 헤더를 등록합니다. 토큰은 추측하기 어려운 긴 임의의 값으로 정합니다. 토큰이 없으면 모든 요청을 401로 거부합니다.

- 주소: `http://localhost:8080/mcp`
- 헤더: `Authorization: Bearer <QUERY_FORGE_MCP_TOKEN 값>`
- 전송 방식: Streamable HTTP. 세션을 유지하지 않는 stateless 서버입니다.

기본 목록은 문서 도구 3개와 구축 도구 4개입니다. `QUERY_FORGE_MCP_EXPERIMENT_TOOLS_ENABLED=true`를 함께 지정하면 실험 조회 도구 4개를 더해 11개가 됩니다.

MCP Inspector에서는 전송 방식으로 Streamable HTTP를 고르고 같은 주소와 헤더를 넣습니다. 토큰이 맞아도 `localhost`, `127.0.0.1`, `[::1]`로 온 요청만 받습니다. 다른 Host는 421, 다른 웹페이지의 Origin은 403으로 거부합니다. `SERVER_ADDRESS`를 바꿔도 이 제한은 그대로입니다. 인증 방식 전체는 [인증 문서](authentication.md)에 있습니다.

## 도구

문서 도구:

| 이름 | 입력 | 출력 |
| --- | --- | --- |
| `list_domains` | `limit`(기본 20, 최대 50, 생략 가능) | 등록된 문서 도메인의 ID, 이름, 문서 언어와 질문 언어, 문서와 청크 수 |
| `search_documents` | `domainId`, `query`(최대 1,000자), `topK`(기본 5, 최대 10) | 청크 ID, 문서 ID, 점수, 본문 앞 300자, 사용한 검색 방식 |
| `get_chunk` | `chunkId` | 본문(최대 4,000자), 문서 안의 위치, 앞뒤 청크 ID |

`domainId`는 `list_domains`에서 확인합니다.

구축 도구:

| 이름 | 입력 | 동작 |
| --- | --- | --- |
| `register_document_site` | `domainKey`, `displayName`, `url`, `collectionPermitted`, `allowPrefixes`(생략 가능), `maxPages`(기본이자 최대 300) | 문서 사이트를 새 도메인으로 등록한다. 수집이 허용된 사이트인지 사용자가 확인해야 한다 |
| `start_build` | `domainId`, `requestKey` | 수집과 색인까지 진행하고 승인 앞에서 멈춘다. 같은 `requestKey`는 한 번만 시작한다 |
| `get_build_status` | `buildId` | 단계별 상태, 예상 호출 수와 비용, 쓴 비용, 실패 원인, 다음에 할 일 |
| `cancel_build` | `buildId` | 진행 중인 구축을 멈춘다 |

질의 생성과 게이팅은 사용자가 `approvalUrl`의 관리 화면에 로그인해 승인해야 시작합니다. 승인하는 도구는 없고, MCP 토큰으로 승인 API를 부르면 401로 거부합니다. 구축의 단계와 비용 계산은 [구축 API 문서](domain_build_api.md)에 있습니다.

설정으로 추가하는 실험 조회 도구:

| 이름 | 입력 | 출력 |
| --- | --- | --- |
| `list_experiments` | `domainId`, `datasetId`, `limit`(기본 10, 최대 30). 모두 생략 가능 | 최신순 실험 목록. ID, 상태, 데이터셋, 스냅샷, 재작성 유효성, 모드별 점수 |
| `get_experiment` | `runId` | 실험 하나의 핵심 설정, 모드별 점수, 재작성 실패 건수 |
| `compare_experiments` | `baseRunId`, `targetRunId`, `mode`(생략 가능) | 모드별 점수 차이(target − base), 좋아진·나빠진·같은 질의 수, 설정 차이, 경고 |
| `list_regressed_queries` | `baseRunId`, `targetRunId`, `mode`(생략 가능), `limit`(기본 10, 최대 20) | 많이 나빠진 순서의 질의. 두 실험의 최종 질의, 순위, 점수, 정답 청크 ID, 관찰된 변화 |

목록은 `items`, `totalCount`, `truncated`로 줍니다. 응답 하나는 12,000자를 넘지 않습니다. 넘으면 뒤쪽 항목을 빼고 `truncated`를 `true`로 표시합니다. 그래서 `list_experiments`는 30개를 요청해도 15개 안팎만 돌아올 수 있습니다. 이때는 `datasetId`로 범위를 좁힙니다.

## 비교 결과 읽기

같은 데이터셋으로 실행한 실험만 비교합니다. 두 실험에 모두 있는 질의를 같은 모드끼리 비교하고, 질의 순서는 nDCG@10 차이로 정합니다. 차이가 같으면 MRR@10을 봅니다.

데이터셋이 같아도 실험 사이에 문항의 질문이 바뀌었을 수 있습니다. 문항 ID가 같고 실행 당시의 질문이 다르면 그 질의를 비교에서 빼고, 개수를 `questionChanged`와 경고 `question_changed`로 알립니다. 남는 질의가 없으면 `not_comparable`로 거절합니다.

`expectedChunkIds`는 현재 문항에서 읽습니다. 실험 뒤에 질문이 바뀐 문항은 `expectedChunksMayDiffer`가 `true`이고 경고 `expected_chunks_may_differ`가 붙습니다. 당시의 정답은 저장돼 있지 않으므로 추측해서 채우지 않습니다. 질문은 그대로이고 정답만 바뀐 경우는 알 수 없습니다.

`settings.singleVariable`이 `true`이면 연구 변수 하나만 다른 비교입니다. `false`이면 점수 차이를 설정 하나의 효과로 볼 수 없습니다. 한쪽 실험에만 기록된 설정이 있어 판단할 수 없으면 `null`입니다. 스냅샷이 다르거나, 재작성 실패가 섞였거나, 사용한 모델이 기록되지 않았으면 `warnings`에 표시합니다.

`observations`는 저장된 값에서 확인한 변화이며 원인을 증명하지 않습니다.

| 코드 | 뜻 |
| --- | --- |
| `rewrite_generation_failed` | 재작성 생성에 실패했다 |
| `rewrite_hurt` | 재작성 결과가 같은 실험의 원 질의보다 낮다 |
| `rewrite_not_applied` | base에서는 재작성을 적용했지만 target에서는 적용하지 않았다 |
| `raw_retrieval_changed` | 원 질의의 검색 점수부터 다르다 |
| `expected_chunk_missing` | 상위 10개에 정답 청크가 없다 |
| `rank_dropped` | 첫 정답 청크의 순위가 내려갔다 |
| `undetermined` | 저장된 값으로 설명할 수 없다 |

## 오류

도구가 처리한 오류는 `isError: true`와 함께 `{"error":{"code":"...","message":"..."}}` 형식으로 줍니다.

| 코드 | 뜻 |
| --- | --- |
| `not_found` | ID에 해당하는 실험, 도메인, 청크가 없다 |
| `invalid_argument` | 인자의 형식이나 범위가 맞지 않는다 |
| `conflict` | 같은 도메인에서 다른 구축이 진행 중이거나 지금 상태에서 할 수 없는 요청이다 |
| `not_comparable` | 데이터셋이 다르거나, 질문이 모두 다르거나, 완료되지 않은 실험이거나, 비교할 질의별 결과가 없다 |
| `unavailable` | 서버 문제로 조회하지 못했다. 원인은 서버 로그에만 남긴다 |

필수 인자가 없거나 자료형이 다르면 도구를 실행하기 전에 MCP 라이브러리가 거부합니다. 이때도 `isError: true`지만 본문은 JSON이 아닌 문장입니다.

## 읽기 전용 보장과 한계

- 문서 도구와 실험 조회 도구는 읽기 전용입니다. 조회는 PostgreSQL의 읽기 전용 트랜잭션에서 실행하므로 쓰기를 시도하면 DB가 거부합니다. 도구가 LLM 호출, 외부 리랭커, 실험 실행·삭제 서비스를 참조하지 않는지는 테스트로 검사합니다.
- `search_documents`는 원 질의로만 검색하고 재작성과 리랭크를 하지 않습니다. 채팅이나 평가의 순위와 다를 수 있습니다.
- 질의 임베딩을 로컬 Python 프로세스로 만드는 기본 설정에서는 첫 검색 때 모델을 읽습니다. 개발용 노트북에서 첫 검색은 33초, 그다음 새 질의는 0.2초 안에 끝났습니다. 10분 동안 검색하지 않으면 모델을 내리므로 다음 검색이 다시 느려집니다(`QUERY_FORGE_EMBEDDING_WORKER_IDLE_TIMEOUT`). 클라이언트의 제한 시간이 이보다 짧으면 제한 시간을 늘리거나 같은 질의를 다시 보냅니다.
- 임베딩을 외부 공급자로 설정했다면 검색할 문장이 그 공급자로 전송됩니다.
- 문서 본문은 외부에서 온 글입니다. 도구 설명에 본문의 지시를 따르지 말라고 적었지만, 클라이언트가 이를 지킨다는 보장은 없습니다.
- `topChunkIds`는 저장된 상위 5개까지입니다. 순위와 점수는 상위 10개를 기준으로 계산한 값입니다.
