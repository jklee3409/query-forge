# progress.md

## Overview
High-level progress tracking for the `docs` directory.

## [2026-12-31] 메모리 전체 제작 순서

- [제작 순서](domain_build_runbook.md)에 백업, V49~V52 적용, 앱이 켜질 때 다시 시작하는 작업 확인, 비용 한도, 이어서 하는 방법을 적었다. DB 사본과 가짜 LLM 서버로 백업부터 메모리 완성까지 연습했고, 한도에서 멈춘 뒤와 앱을 끈 뒤에 이어지는 것을 확인했다.

## [2026-12-30] 인증 문서

- `api/authentication.md`에 로그인, 접근 토큰, 오류 코드를 정리하고 MCP와 RAG API 문서를 맞췄다. 문서의 `curl` 로그인 예시를 실행해 확인했다.

## [2026-12-27] 작업용 설계 문서 추적 제외

- 특정 변경을 위한 설계 문서를 저장소 추적에서 빼고, 문서 목차와 읽는 순서를 현재 구조를 설명하는 문서 기준으로 맞췄다.

## [2026-12-27] RAG 04-E 기능별 전환

- 기본 전송 경로가 `spring_ai`로 바뀐 것을 01 유효값 표, 04 스위치 표, backend 기능 경계 문서에 반영했다. 실제 공급자 확인이 보류된 사실과 되돌리는 값을 진행 기록에 적었다. [RAG 작업 진행표](architecture/rag-work-plan/progress.md)

## [2026-12-27] RAG 04 설계 개정

- Spring AI 2.0.0에서 확인한 결함과 요청 재현 조건을 반영하고 실행 단계를 04-A–E로 나눴다. 작업 계획 index의 04 설명과 회귀 기준도 맞췄다. [04 작업 문서](architecture/rag-work-plan/04-spring-ai-provider-and-prompts.md)

## [2026-11-26] 공식 평가 스냅샷과 실행 설정

- 평가 API에 스냅샷 readiness 오류, 등록한 재작성 모델의 공급자 선택, Agentic 실행 제한의 우선순위를 기록했다. [RAG API](api/rag_api.md#9-post-apiragevalretrieval)

## [2026-11-26] 공식 RAG 평가 v2

- 게이팅 비교 행, 원 질의 fallback, 답변 평가 산출물과 Anchor 비교 조건을 기록했다. [공식 평가 작업 문서](architecture/rag-work-plan/03-research-evaluation.md)

## [2026-11-26] RAG 01 계약 확인

- 배포·모델·실행 설정의 출처와 우선순위, HTTP 계약, 단계별 기존 차이, 03의 스냅샷·대조군 재현을 문서화했다. [설정과 API 계약](architecture/rag-work-plan/01-runtime-and-api-contracts.md)

## [2026-11-26] RAG 공통 실행과 Spring AI 작업 설계

- 설정과 API 계약, Java 검색 공통화, 연구 평가, Spring AI 모델 호출과 프롬프트, RAG와 Tool을 다섯 작업으로 설계했다. [작업 인덱스](architecture/rag-work-plan/index.md)

## [2026-11-25] Session Summary (Backend Role Packages)
- Updated the package guidance, test commands, and full source inventory for the feature-first, role-second layout.

## [2026-11-25] Session Summary (Backend Source Inventory)
- Added a file-by-file inventory of current Java production and test types, named nested types, and direct references.
- Updated the feature map, build validation commands, and package documentation to match the final RAG and admin package paths.
- [Backend source inventory](architecture/backend_source_inventory.md)

## [2026-11-25] Session Summary (Backend Feature Boundaries)
- Documented backend API, transaction, dependency, and execution paths. The class appendix lists 84 production and 26 test types from the baseline and the 47 production packages after the refactor.
- Updated backend package guidance and the current status of Java agentic retrieval eval. Retained the migration and design notes as phase records.
- [Backend feature boundaries and type dependencies](architecture/backend_feature_boundaries.md)

## [2026-06-25] Session Summary (Phase 11A Agentic No-Write Retrieval Eval Design)
- What was done: Added `rag-agentic-no-write-eval-design.md` and linked it from `docs/index.md`.
- Design result: The document records current Java/Python blockers, compares Option A vs Option B, selects the minimal-change `AgenticRetrievalService` no-write mode with strict eval boundary, and defines transient subquery/candidate/retrieval/RRF identities.
- Contract result: Future agentic eval must remain retrieval-only with `persistPolicy=NONE`, no `createOnlineQuery`, no answer generation, no `insertAnswer`, no DB trace writes, and ordered final `retrievedChunkIds`.
- Python/comparison result: Java client fail-fast should be lifted only after backend support; Python legacy agentic eval remains the comparison/fallback baseline.
- Validation: Requested backend tests and Python Java client/comparison tests passed; `git diff --check` passed.
- Next recommended phase: Phase 11B backend no-write agentic eval support.

## [2026-06-25] Session Summary (RAG Java Source-of-Truth Migration Phase 11-0 Audit)
- What was done: Recorded the Phase 11-0 current structure/state audit for later AGENTS.md review input.
- Audit result: Current documentation and code agree that Java live chat is the online serving path, Java retrieval eval is non-agentic/no-write, Python legacy remains fallback/comparison, and Admin GUI exposes router/agentic runtime flags.
- Agentic eval blocker: No-write agentic eval remains blocked by missing `persistPolicy=NONE` propagation through agentic execution and unresolved transient candidate/trace identity without online query writes.
- Validation: Requested backend, Python, frontend, and `git diff --check` commands passed; `git diff --check` reported only line-ending warnings for tracked static React assets.
- Next recommended phase: Phase 11A should produce the no-write agentic eval design before code implementation.

## [2026-06-25] Session Summary (RAG Java Source-of-Truth Migration Phase 10D)
- What was done: Recorded the final acceptance / handoff audit for the RAG Java source-of-truth migration.
- Acceptance result: Admin GUI router/agentic settings, Live Chat config visibility, StrategyRouter agentic enhancement, Java retrieval-only eval endpoint, Python Java-backed eval policy, and legacy fallback/comparison paths were checked against code and tests.
- Scope: No production logic, frontend source, backend service/controller/DTO, Python eval, DB schema, Java endpoint contract, or StrategyRouter rule changes were made.
- Validation: Java compile, requested backend regression tests, requested router/eval tests, requested Python eval tests, frontend build, and `git diff --check` passed.
- Remaining risks: No live browser click-through or real DB runtime save/load smoke was run.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 7E)
- What was done: Recorded the Java retrieval eval endpoint smoke/contract audit after backend controller-test hardening.
- Contract note: `POST /api/rag/eval/retrieval` is available for non-agentic retrieval eval; success responses are centered on ordered `retrievedChunkIds`, include `retrievedDocs` with 1-based ranks, keep `persisted=false` and `persistPolicy=NONE`, and do not include an `answer` field. Eval rejection responses use 400 `ProblemDetail` with `title=Retrieval eval request rejected` and `code`.
- Supported/blocked modes: `raw_only`, `selective_rewrite`, `anchor_aware_rewrite`, and current `strategy_router` are supported; `agentic_multi_query`, `ONLINE_QUERY`, `TRACE_ONLY`, and `answerGeneration=true` remain blocked.
- Python readiness: Python should rely primarily on `retrievedChunkIds`, omit or send `persistPolicy=NONE`, omit or send `answerGeneration=false`, and must not request `agentic_multi_query` yet; Java supports non-agentic modes only.
- Scope/validation: No guide structure, Python eval, `/ask`, answer generation, DB schema, or Phase 8 work changed. Backend compile, focused eval tests, the requested RAG regression command, and `git diff --check` passed.
- Next steps: Phase 8 may wire a Python Java client only after keeping this contract stable and leaving agentic eval blocked.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 7D)
- What was done: Recorded the backend Phase 7D retrieval-only eval controller exposure.
- Key decisions: The HTTP endpoint is `POST /api/rag/eval/retrieval`; controller success bodies reuse `RagRetrievalEvalResponse`; eval service rejections are returned as 400 `ProblemDetail` with a top-level `code` property.
- Scope: The guide and docs structure were not changed; no `/ask` behavior, answer generation, online persistence, DB schema, Python eval, router enum/rule, or agentic no-write implementation was introduced.
- Validation: Backend compile, focused eval service/controller tests, and the requested targeted RAG regression command passed.
- Next steps: Phase 7E/Python-client work should start only after keeping the Java endpoint contract stable and agentic eval blocked.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 7C)
- What was done: Recorded the controller-readiness policy for the backend retrieval-only eval service after the Phase 7C contract hardening.
- Key decisions: Phase 7D should map `RagRetrievalEvalException` code/message to 400 `ProblemDetail`, use `/api/rag/eval/retrieval` as the candidate path, keep default `persistPolicy=NONE`, reject `answerGeneration=true`, and keep `agentic_multi_query` rejected until agentic no-write is designed.
- Response contract note: The service response remains answer-free and centered on ordered `retrievedChunkIds`; duplicate chunk IDs are preserved, ranks are 1-based, previews are bounded, scores can be nulled by `includeScores=false`, and metadata remains reserved with a warning.
- Scope: No guide rewrite, controller, endpoint, DB schema, Python eval, `/ask` behavior, answer generation, `createOnlineQuery`, `insertAnswer`, or `AgenticRetrievalService` change was introduced in this docs record.
- Validation: Backend compile, focused eval service tests, and the requested targeted RAG regression command passed.
- Next steps: Phase 7D can add only the HTTP controller/error mapping layer if it preserves the service contract and no-write defaults.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 7A)
- What was done: Added Phase 7A retrieval-only eval endpoint boundary design to `rag-java-source-of-truth-migration-guide.md`.
- Key decisions: The design defines eval request/response DTO fields, keeps default `persistPolicy=NONE`, makes `answerGeneration=false` mandatory, and requires the eval boundary to skip `createOnlineQuery`, `ChatAnswerService.generateAnswer`, `buildAnswer`, and `insertAnswer`.
- Agentic blocker: The guide records that `AgenticRetrievalService` still hardcodes `RagPersistPolicy.ONLINE_QUERY`, so `agentic_multi_query` should be explicitly blocked in the first Phase 7B eval slice.
- Phase 7B slice: Add Java DTOs and a non-agentic eval orchestration service skeleton for raw/selective/anchor/current-router modes only, with no endpoint exposure until no-write tests pass.
- Validation: `.\gradlew.bat compileJava` passed; `git diff --check` passed.
- Issues encountered: The guide remains untracked in the current working tree and was modified as the Phase 7A design artifact; pre-existing `docs/index.md` changes were left untouched.
- Next steps: Implement the Phase 7B non-agentic no-write service slice and tests without changing `/api/chat/ask`.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 6F)
- What was done: Recorded that Phase 6F used `rag-java-source-of-truth-migration-guide.md` for the persistence boundary audit and retrieval-only eval readiness check.
- Key decisions: The guide document itself was not changed; no eval endpoint, DB schema, Python eval path, `/ask` response behavior, answer generation movement, `createOnlineQuery` movement, or `insertAnswer` movement was introduced.
- Validation: Backend compile, focused adapter/service tests, agentic boundary test, requested targeted RAG regression command, and final diff whitespace check passed.
- Issues encountered: The guide remains untracked in the current working tree and was left untouched as instructed.
- Next steps: Phase 7A can design the retrieval-only endpoint boundary around execution services plus `persistPolicy.NONE`, with explicit handling for skipping online root and answer persistence.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 6E)
- What was done: Recorded that Phase 6E used `rag-java-source-of-truth-migration-guide.md` as the boundary document while moving only backend agentic decision/metadata writes behind the persistence adapter.
- Key decisions: The guide document itself was not changed; no `/ask` response behavior, answer generation, answer storage, online query root creation, eval endpoint, DB schema, or Python eval path change was introduced.
- Validation: Backend compile, focused adapter/service tests, and requested targeted RAG regression command passed.
- Issues encountered: The guide remains untracked in the current working tree and was left untouched as instructed.
- Next steps: Continue later phases without broadening `TRACE_ONLY`, generic `ONLINE_QUERY`, or eval endpoint work into Phase 6E.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 6D)
- What was done: Recorded that Phase 6D used `rag-java-source-of-truth-migration-guide.md` as the boundary document while moving only backend agentic rewrite/memory/candidate log writes behind the persistence adapter.
- Key decisions: The guide document itself was not changed; no eval endpoint, DB schema, Python eval path, or `/ask` response behavior change was introduced.
- Validation: Backend compile, focused adapter/service tests, requested targeted RAG regression command, and `git diff --check` passed.
- Issues encountered: The guide remains untracked in the current working tree and was left untouched as instructed.
- Next steps: Continue Phase 6 with the remaining allowed agentic side-effect work without moving answer generation, answer storage, or decision/metadata writes prematurely.

## [2026-06-24] Session Summary (RAG Java Source-of-Truth Migration Phase 5G)
- What was done: Recorded that Phase 5G used the migration guide as the boundary document and completed a backend read-only coverage audit plus test-only agentic boundary reinforcement.
- Key decisions: The guide document itself was not changed; no eval endpoint, DB schema, Python eval path, or production RAG execution behavior was introduced.
- Issues encountered: The guide remains untracked in the current working tree and was left untouched as instructed.
- Next steps: Use the audit inventory to begin Phase 6 agentic side-effect control without moving non-agentic `createOnlineQuery` or `insertAnswer`.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Phase 1 Follow-up)
- What was done: Recorded that Phase 1 proceeded as backend `/ask` characterization tests against the existing migration guide.
- Key decisions: The guide document itself was not changed; no eval endpoint, DB schema, or production runtime behavior was introduced.
- Issues encountered: Remaining test limitations are documented in backend/root progress and final task output.
- Next steps: Continue using `rag-java-source-of-truth-migration-guide.md` as the phase boundary document for Phase 2.

## [2026-06-23] Session Summary (RAG Java Source-of-Truth Migration Guide)
- What was done: Added `rag-java-source-of-truth-migration-guide.md` and linked it from `docs/index.md`.
- Key decisions: Captured Phase 0-10 migration rules, Java/Python responsibility split, persistPolicy semantics, forcedMode semantics, test gates, and the required prompt header for future Codex migration tasks.
- Issues encountered: Documentation-only change; no production code, endpoint, DB schema, or Python eval path was changed.
- Next steps: Use the guide as the required starting document for Phase 1 `/ask` characterization tests.

## [2026-05-20] Session Summary (Domain Scoped Admin Runtime Wiring)
- What was done: Recorded the implementation phase that threads selected domain IDs through existing Admin runtime APIs and domain workspace GUI calls.
- Key decisions: Kept prompt assets global above domains; only execution/list artifacts are domain scoped in this phase.
- Issues encountered: Backend compile, frontend targeted ESLint, and frontend build passed.
- Next steps: Document deeper pipeline domain propagation once import/materialization jobs are wired.

## [2026-05-20] Session Summary (Domain Workspace and Prompt Studio UI)
- What was done: Added frontend Domain Atlas, domain workspace routing, selected-domain banner, and Prompt Studio UI for global prompt bindings.
- Key decisions: Reused existing operation pages inside the new domain route first, leaving strict domain-scoped API calls for the next implementation phase.
- Issues encountered: Targeted frontend ESLint and `npm run build` passed. Backend-served React assets were regenerated.
- Next steps: Wire domain IDs through existing Pipeline/Synthetic/Gating/RAG API calls and backend runtime requests.

## [2026-05-20] Session Summary (Domain and Prompt Admin APIs)
- What was done: Implemented backend Admin APIs for technical document domains and global prompt asset/binding management.
- Key decisions: Kept API implementation separate from existing Synthetic/Gating/RAG runtime wiring to preserve small reviewable phases.
- Issues encountered: Backend `compileJava` passed; DB migration execution was skipped by instruction to avoid unnecessary local DB work.
- Next steps: Build the frontend Domain Home/Workspace and Prompt Studio shells.

## [2026-05-20] Session Summary (Domain and Prompt Schema Implementation)
- What was done: Added the first implementation migration for the domain pipeline integration design: domain tables, prompt bindings, seed mappings, nullable `domain_id` columns, and deterministic backfill SQL.
- Key decisions: Kept this phase additive and nullable so backend/API/frontend migration can proceed before strict enforcement.
- Issues encountered: No DB migration was executed in this step to avoid unnecessary local DB load.
- Next steps: Implement backend Domain and Prompt admin APIs against the new schema.

## [2026-05-20] Session Summary (Global Prompt Management Design)
- What was done: Updated `docs/architecture/domain_pipeline_integration_design.md` to explicitly model shared prompt assets and bindings above technical document domains.
- Key decisions: Kept A/B/C/D/E/F/G query-generation prompts and RAG rewrite prompts as global assets, added a `prompt_asset_binding` concept, and scoped prompt editing to a domain-independent Admin Prompt Studio.
- Issues encountered: None. This was a documentation/design-only change.
- Next steps: When implementation starts, seed prompt bindings before domain workspace migration so Synthetic/RAG pages can show active global prompt versions.

## [2026-05-20] Session Summary (Domain Pipeline Integration Design)
- What was done: Added `docs/architecture/domain_pipeline_integration_design.md` covering current backend/frontend/pipeline structure, current DB entity relationships, live Spring/Python source distribution, and the proposed domain-first Admin/DB/pipeline integration design.
- Key decisions: Kept synthetic generation methods global and preserved split raw tables while proposing domain ownership for batches, corpus artifacts, anchors, datasets, memory snapshots, and RAG runs.
- Issues encountered: None. This was a documentation/design-only change.
- Next steps: Implement the design in phases: domain schema/backfill, backend validation/filtering, pipeline domain config, Admin domain home/workspace UI, then strict DB enforcement.

## [2026-05-19] Session Summary (Canonical Anchor Backfill Dry-Run Policy)
- What was done: Added `docs/experiments/canonical_anchor_backfill_dry_run.md` and linked it from the experiment/docs indexes.
- Key decisions: Documented dry-run-only report scope, version pins, manual review flow, snapshot/source identity requirements, and no-overwrite/no-DB-write rules without adding a pipeline tool.
- Issues encountered: No tests were run because this was a documentation-only change.
- Next steps: Add a read-only report writer only after the report schema and review policy are accepted.

## [2026-05-04] Session Summary (Docs Structure/API/UI Sync with Current Runtime)
- What was done: Updated docs across `docs/ui`, `docs/architecture`, `docs/api`, and `docs/experiments` to replace legacy route/structure assumptions with current runtime behavior (React admin routes, strategy `E`, anchor admin APIs, warning-aware orchestration model).
- Key decisions: Prioritized implementation-aligned corrections over broad editorial rewrites so the docs can be used as operational references immediately.
- Issues encountered: None.
- Next steps: Keep `docs/api/*` and `docs/ui/*` aligned whenever controller endpoints or admin routes change.

## [2026-04-18] Session Summary (Langfuse Dashboard Template + RAG Performance Guidance)
- What was done: Added `docs/experiments/langfuse_dashboard_template.md` and linked it from experiment/docs indexes for practical quality+performance monitoring setup.
- Key decisions: Focused the template on Query Forge field conventions (`purpose/stage/status` tags and metadata usage) plus rewrite-overhead watch.
- Issues encountered: None.
- Next steps: Validate dashboard panels against one real RAG test run after Langfuse tracing is enabled in staging.

## [2026-04-18] Session Summary (Langfuse Event Schema Documentation)
- What was done: Added [`docs/experiments/langfuse_event_schema.md`](/E:/dev_factory/univ/query-forge/docs/experiments/langfuse_event_schema.md) and linked it from `docs/experiments/README.md`.
- Key decisions: Standardized required tags/metadata, payload truncation policy, sampling defaults, and free-tier event caps.
- Issues encountered: Existing docs had mixed-encoding text in some files, so updates were kept narrowly scoped.
- Next steps: Add operational dashboard/query examples for error-rate, fallback-rate, and latency-by-purpose.

## [2026-04-15] Session Summary (A/C RAG Comparison Report for Short User Dataset)
- What was done: Added `docs/report/rag_quality_ac_comparison_short_user_2026-04-15.md` with baseline vs short-user run comparison and raw metric snapshot JSON.
- Key decisions: Organized report by AGENTS 3.6 discipline (single-variable isolation, snapshot-aware interpretation, reproducibility).
- Issues encountered: `human_eval_default` auto-sync changed totals after sample insertion, so the report separates current totals from run-time sample size.
- Next steps: Extend reporting to ungated/rule_only/full_gating comparison under the same short-user dataset.

## [2026-04-13] Session Summary
- What was done: Consolidated API/architecture/UI/experiments documentation and created docs indexing/progress files.
- Key decisions: Split implementation docs and experiment docs for maintainability.
- Issues encountered: None.
- Next steps: Keep `docs/index.md` structure list synchronized with newly added documentation files.

## Notes
- Keep this file concise.
- Record only major documentation changes.
