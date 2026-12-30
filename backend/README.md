# Backend

`backend/`는 Query-Forge의 Spring Boot control plane입니다. Python pipeline을 다시 구현하지 않고, PostgreSQL 스키마와 pipeline command를 운영 API로 연결합니다. Admin Console, Corpus Admin, Domain Workspace, Prompt Studio, RAG API, LLM job orchestration, Flyway migration이 모두 이 디렉터리에서 제공됩니다.

Backend의 핵심 책임은 재현 가능한 실험 조건을 강제하는 것입니다. Synthetic query는 A/B/C/D/E/F/G 전략별 raw table로 분리해 저장하고, gating과 RAG test는 선택된 generation batch, gating snapshot, eval dataset, retriever/rewrite config를 명시적으로 검증합니다. Runtime 선택지는 `configs/app/model_catalog.yml`을 읽어 allowlist 기반으로 제공하며, catalog 밖의 model, retriever mode, retrieval backend, rewrite policy는 요청 단계에서 거부합니다.

## 구현 범위

| 영역 | 현재 역할 |
| --- | --- |
| Admin Console API | synthetic generation batch, quality gating batch, RAG test run, runtime option, chunk embedding materialization, LLM job 상태 제어를 제공합니다. |
| Corpus Admin API | source/document/section/chunk/glossary 조회, preview, anchor extraction, anchor normalization review, multi-source anchor relation build, anchor eval을 제공합니다. |
| Pipeline Admin API | collect, normalize, chunk, glossary, import, full-ingest를 backend-managed subprocess로 실행하고 run/step/log 상태를 기록합니다. |
| Domain Admin API | `tech_doc_domain` 기반 workspace를 생성하고 source membership, domain summary, domain-scoped 실행 필터링을 지원합니다. |
| Prompt Admin API | prompt asset 조회, DB-backed revision 생성, active binding 변경, binding validation을 제공합니다. |
| Online RAG API | `/api/chat/ask`, `/api/rewrite/preview`, `/api/queries/{id}/trace`, eval report 조회, reindex/experiment command endpoint를 제공합니다. |
| DB Migration | Flyway `V1`부터 `V43`까지 schema, seed, prompt catalog, domain, anchor, DB ANN, RAG eval persistence를 관리합니다. |
| React Static Serving | `frontend` production bundle을 `src/main/resources/static/react/`에 두고 `/admin/*` 경로로 서빙합니다. |

## 디렉터리 구조

먼저 기능으로 묶고, 그 안에서 HTTP 진입점은 `controller`, 유스케이스 로직은 `service`, JDBC 저장소는 `repository`, 클래스 간에 공유하는 요청·응답은 `dto`에 배치합니다. 실행 정책과 내부 데이터는 용도에 맞게 `model` 등으로 구분합니다. 단위·MVC 테스트는 검증하는 역할의 패키지 경로를 따릅니다. 여러 역할을 연결하는 테스트는 기능의 `integration`에 둡니다.

```text
src/main/java/io/queryforge/backend/
  QueryForgeApplication.java
  admin/
    web/advice/      관리자 API 공통 오류 응답
    console/
      synthetic/     합성 질의 메서드, 배치, 결과
      gating/        품질 게이팅 배치와 결과
      evaluation/    dataset/ 및 lifecycle/, run/, anchor/, debug/
      embedding/     청크 임베딩 관리
      dashboard/     콘솔 집계
      jobs/          LLM 작업 큐, 실행, 결과 처리
      configuration/, runtime/, scope/, persistence/
    corpus/
      source/, run/, document/, glossary/
      anchor/        query/, extraction/, normalization/, relation/, evaluation/
      persistence/
    domain/
      identity/      도메인 정보와 식별자 조회
      source/        소스 멤버십 조회와 변경
      policy/        도메인별 생성 메서드 정책 조회
      workspace/     관리자 API와 상세 응답 조합
      dashboard/     도메인 운영 집계
    pipeline/        configuration/, dashboard/, artifact/, execution/, source/
    prompt/          asset/, binding/
  common/        호출 로깅
  rag/
    chat/        온라인 질의 조정, answer/, routing/
    runtime/     configuration/, promotion/, readiness/, snapshot/
    retrieval/
      candidate/   도메인 후보 검색과 점수 조합
      execution/   일반 검색·재작성 실행
      agentic/     하위 질의 검색, planning/, fusion/
      memory/      합성 질의 메모리 검색
      rerank/      재순위화
      rewrite/     재작성 후보와 점수, preview/
      routing/     검색 전략 선택
    eval/        retrieval/, report/
    experiment/  command/, summary/
    trace/       query/, write/ 및 agentic/
    embedding/   dense/hash 임베딩, reindex/
    provider/    springai/, environment/
    persistence/ RAG 저장소 공통 JDBC 처리
    web/advice/  RAG API 공통 오류 응답
  ui/controller/ React Admin route forwarding

src/main/resources/
  application.yml
  db/migration/  PostgreSQL/Flyway schema history
  static/react/  Admin Console production bundle
```

파이프라인 실행은 `admin.pipeline.execution.controller`, `.service`, `.repository`, `.dto`에 배치했습니다. `rag.retrieval.execution`에는 검색 실행의 `service`, `dto`, `model`이 있습니다. RAG의 HTTP 진입점과 검색 후보 저장소는 각각 `rag.chat.controller`, `rag.eval.retrieval.controller`, `rag.retrieval.candidate.repository`에 있습니다.

기능별 실행 흐름과 최종 운영·테스트 클래스의 경로 및 의존 관계를 문서에서 확인할 수 있습니다. [백엔드 기능 경계](../docs/architecture/backend_feature_boundaries.md) · [전체 소스 인벤토리](../docs/architecture/backend_source_inventory.md)

## 주요 API 경로

`/api/admin/pipeline/*`는 corpus ingest 단계를 실행하고, `/api/admin/corpus/*`는 import된 corpus와 anchor를 검수합니다. `/api/admin/console/*`는 synthetic query, quality gating, RAG test, runtime options, LLM job을 다룹니다. `/api/admin/domains/*`는 domain workspace를 관리하고, `/api/admin/prompt-assets`와 `/api/admin/prompt-bindings`는 Prompt Studio의 저장소 역할을 합니다. 온라인 질의 표면은 `/api/chat/ask`와 `/api/rewrite/preview`를 중심으로 동작합니다.

Admin RAG 실행은 synthetic-backed 조건에서 explicit `sourceGatingBatchId`를 요구합니다. 기본 평가는 synthetic memory를 최종 검색어로 쓰지 않고, rewrite prompt의 예시와 anchor hint로만 사용합니다. `raw_only`와 selective rewrite candidate retrieval을 같은 dataset/snapshot/retriever 조건에서 비교하고, 선택적 rewrite 결과와 latency payload를 DB와 `data/reports/` 산출물에 남깁니다.

공식 v2 답변 단계는 완료된 검색 run의 산출물을 사용합니다. 검색 파일이 유실되거나 손상됐고 같은 실행 설정을 확인할 수 있으면, 작업 행 잠금 아래 `eval-retrieval`을 다시 열고 기존 자동 재시도 한도와 backoff를 적용합니다. 한도에 도달하면 수동 재시도에서 검색부터 재개할 수 있습니다. 완료된 메모리 단계와 이전 검색 run은 보존되며, 다음 답변에는 새 run ID를 전달합니다. 실행 조건이 일치하지 않으면 실패 원인을 기록합니다.

## 실행

루트 디렉터리에서 실행할 때는 다음 명령을 사용합니다.

```powershell
.\backend\gradlew.bat -p .\backend bootRun
```

`backend/` 디렉터리 안에서는 다음처럼 실행할 수 있습니다.

```powershell
.\gradlew.bat bootRun
```

기본 서버 포트는 `8080`이며, datasource와 config root는 `application.yml`의 `POSTGRES_*`, `QUERY_FORGE_*`, `PROMPT_ROOT`, `EXPERIMENT_ROOT` 환경 변수로 조정합니다.

질문 임베딩은 저장된 청크와 메모리 벡터를 만든 Python 모델만 사용합니다. 다른 모델의 벡터와는 비교할 수 없으므로, 실패하면 다른 모델로 바꾸지 않고 오류로 끝냅니다.

## 테스트

```powershell
.\backend\gradlew.bat -p .\backend test
```

테스트는 JUnit 5, Spring Boot Test, Testcontainers PostgreSQL을 사용합니다. PostgreSQL 통합 테스트에는 Docker가 필요합니다. 코퍼스 앵커 재추출 테스트는 Python pipeline을 실행하므로 파이프라인 의존성이 설치된 Python을 사용합니다. 가상 환경을 사용하는 경우 `QUERY_FORGE_PYTHON`에 해당 실행 파일 경로를 지정합니다.

## 로그와 지표

요청마다 추적 번호가 하나 있습니다. 응답의 `X-Trace-Id` 헤더, 그 요청의 모든 로그 줄, 채팅이면 `online_queries.metadata`의 `trace_id`에도 같은 번호가 남으므로, 받은 번호를 로그에서 검색하면 됩니다. 답변하지 못한 질문에는 `failure_type`도 남습니다. 예외의 스택은 가장 바깥 호출에서 한 번만 기록하며, 메서드의 인자와 결과는 로그에 남기지 않습니다. 백그라운드 작업과 Python 프로세스의 로그에는 요청의 번호가 이어지지 않습니다.

지표는 관리자로 로그인한 뒤 `/actuator/metrics/{이름}`에서 봅니다. `?tag=stage:ANSWER`처럼 태그로 좁힐 수 있습니다. 앱을 다시 시작하면 0부터 셉니다. 비용은 지표가 아니라 `llm_usage` 테이블을 기준으로 봅니다.

| 이름 | 내용 |
| --- | --- |
| `http.server.requests` | API별 요청 수, 시간, 상태 |
| `queryforge.chat.step` | 채팅의 단계별 시간(`step`). `agenticRetrieval`은 `agenticPlanning`을 포함합니다 |
| `queryforge.llm.call` | 모델 호출의 시간과 결과(`stage`, `provider`, `outcome`) |
| `queryforge.llm.tokens` | 공급자가 알려 준 토큰 수(`stage`, `provider`, `direction`) |
| `queryforge.planner.plan` | 계획기의 결과(`result`). `PLANNED`가 아니면 원 질문으로 검색한 이유입니다 |

## 운영 메모

Backend persistence는 Spring Data JPA가 아니라 Spring JDBC, `NamedParameterJdbcTemplate`, Flyway 중심입니다. `synthetic_queries_raw_all`은 전략별 raw table을 읽기 위한 union view이고, write path는 반드시 A-G 전략 table allowlist를 거칩니다. DB ANN 평가에서는 `chunk_embeddings`의 `halfvec(384)`와 HNSW index를 사용하며, online RAG의 hash memory embedding path와 Admin dense/DB-ANN evaluation path는 분리되어 있습니다.
