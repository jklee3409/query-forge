# Pipeline

`pipeline/`은 Query-Forge의 연구 실행 본체입니다. Spring Boot backend가 control plane이라면, 이 디렉터리는 문서 수집, 정제, chunking, glossary/anchor 추출, corpus import, synthetic query generation, quality gating, memory build, eval dataset import/build, retrieval eval, answer eval을 실제로 수행합니다.

Pipeline은 AGENTS에 정의된 고정 순서를 지켜야 합니다. 기본 흐름은 `collect -> preprocess -> chunk -> glossary -> import -> generate-queries -> gate-queries -> build-memory -> build-eval-dataset -> eval-retrieval -> eval-answer`입니다. 각 단계는 experiment YAML이나 CLI 인자로 실행 조건을 받고, DB와 `data/` artifact를 함께 사용합니다.

## CLI 명령

| 명령 | 역할 |
| --- | --- |
| `collect-docs` | `configs/app/sources`의 source preset과 `data/sources`에 등록된 사이트를 읽어 HTML JSONL을 `data/raw/`에 저장합니다. |
| `preprocess` | raw HTML을 section JSONL로 정제하고 본문 구조를 보존합니다. |
| `chunk-docs` | section을 retrieval chunk, glossary, neighbor relation SQL, visualization으로 변환합니다. |
| `glossary-docs` | section 입력에서 glossary만 다시 추출합니다. |
| `extract-anchor-candidates` | chunk JSONL에서 anchor 후보를 추출하며 backend anchor re-extraction API와 같은 로직을 공유합니다. |
| `import-corpus` | raw/section/chunk/glossary artifact를 PostgreSQL corpus table에 upsert하고 domain propagation을 지원합니다. |
| `generate-queries` | A/B/C/D/E/F/G synthetic query를 strategy-specific raw table에 저장합니다. |
| `gate-queries` | rule, LLM self-eval, retrieval utility, diversity 기반 quality gating을 실행합니다. |
| `materialize-chunk-embeddings` | DB ANN 평가를 위한 `chunk_embeddings`를 materialize합니다. |
| `build-memory` | accepted synthetic query를 snapshot-aware `memory_entries`로 구성합니다. |
| `build-eval-dataset` | 평가 문항을 만들거나 지우지 않고 안내만 출력합니다. 데이터셋은 `scripts/`의 스크립트로 만들거나 `import-eval-jsonl`로 등록합니다. |
| `import-eval-jsonl` | retrieval-aware JSONL eval dataset을 DB에 등록합니다. 같은 ID의 문항이 다른 내용으로 이미 있으면 아무것도 바꾸지 않고 멈춥니다. 이전 결과가 그 문항을 가리키므로 새 ID로 등록하고, 꼭 덮어써야 할 때만 `--update-existing`을 줍니다. 파일에 없는 문항은 그대로 둡니다. `--keep-existing`은 이전 명령과의 호환용이며 효과가 없습니다. |
| `register-question-set` | 고정한 문항(`data/eval/*_ko_grounded_360_v1`)을 등록합니다. 파일 해시와 정답 청크의 본문이 고정할 때와 다르면 멈춥니다. |
| `eval-retrieval` | raw/query rewrite/memory condition별 retrieval metric과 detail report를 생성합니다. |
| `compare-conditions` | `eval-retrieval`이 남긴 순위 파일(`eval_rankings_*`)로 두 조건을 짝지어 비교하고 `configs/eval/`의 기준으로 판정합니다. DB와 LLM을 쓰지 않습니다. |
| `search-baseline` | LLM 없이 원 질문으로 검색해 검색 방식, 임베딩 모델, 색인 길이를 비교합니다. 연습용 문항만 쓰고 설정은 `configs/eval/search_baseline_v1.yaml`에 있습니다. 모델은 이 PC에 이미 있는 것만 엽니다. |
| `export-unjudged`, `merge-labels` | 상위에 나왔지만 채점하지 않은 청크를 조건 이름 없이 내보내고, 채점한 결과를 새 정답 버전으로 만듭니다. 질문은 바뀌지 않습니다. |
| `eval-answer` | answer-level correctness, grounding, hallucination, latency payload를 평가합니다. |

등록한 문항으로 평가하면 연습용(`dev`)만 실행합니다. 시험용은 `eval-retrieval --split test --criteria <확정한 기준 파일>`로만 실행되고, 첫 검색 전에 `data/reports/test_split_runs.jsonl`에 기록됩니다. 두 번째 실행에는 `--repeat-reason`이 필요합니다. 비교에 쓰는 `success@5`는 상위 5개에 정답이 하나라도 있는 문항의 비율이고, 예전 보고서의 `recall@5`는 정답 청크 가운데 찾은 비율이라 서로 비교할 수 없습니다.

공식 v2 `eval-answer`는 `--retrieval-run-id`로 지정한 파일과 실행 정보를 검증하고, Java가 반환한 순서대로 청크 본문을 읽어 추출형 답변을 채점합니다. 파일 유실이나 형식 손상은 `retrieval_context_unavailable`, 실행 조건 불일치는 `retrieval_context_mismatch`로 출력합니다. 관리 작업은 이 오류와 설정 해시로 검색 재실행 여부를 결정합니다.

## 소스 구조

```text
collectors/     HTML collector와 주소 검사, robots 확인
preprocess/     normalize, chunking, glossary, anchor candidate extraction
loaders/        corpus document/section/chunk/glossary/relation import
common/         experiment config, prompt assets, LLM client, retriever, embedding, anchor utilities
generation/     A-G synthetic query generation and raw-table writes
gating/         dynamic quality gating pipeline
memory/         memory snapshot build and chunk embedding materialization
datasets/       eval dataset builder and JSONL importer
eval/           retrieval eval, answer eval, runtime rewrite/retrieval logic, LLM stability runner
tests/          stage-level regression tests
```

## Synthetic, Gating, Memory

`generation/synthetic_query_generator.py`는 A-G 전략을 모두 지원합니다. A-E는 영어 기술 문서 core strategy family이고, F/G는 한국어 원문 corpus 확장 전략입니다. Raw write table은 `synthetic_queries_raw_a`부터 `synthetic_queries_raw_g`까지 분리되며, read path는 DB view `synthetic_queries_raw_all`을 사용합니다.

`gating/quality_gating.py`는 generation strategy와 generation batch를 기준으로 대상을 좁힌 뒤 rule threshold, LLM self-eval, retrieval utility, diversity score, final score를 계산합니다. `memory/build_memory.py`는 accepted query를 snapshot 단위로 materialize합니다. 기본 RAG 평가에서 memory는 최종 검색어가 아니라 selective rewrite의 few-shot example과 anchor hint로 쓰입니다.

전략 C와 게이팅은 `llm_call_unit`으로 LLM을 부르는 단위를 고릅니다. 기본값 `query`는 질문마다 한 번씩 부르고, `chunk`는 한 청크의 질문을 한 번에 만들고 한 번에 채점합니다. 응답은 질문 번호로 맞추며, 번호가 맞지 않으면 한 번 더 묻고 그래도 맞지 않으면 쓰지 않습니다. 채점의 통과 점수는 `self_eval_min_scores`, 짧은 길이 제한을 받는 질문 유형은 `rule_short_query_types`, 이미 통과한 질문과의 중복 검사 범위는 `dedup_scope`(`batch` 또는 `domain`)로 바꿉니다.

## 실행 예시

```powershell
python .\pipeline\cli.py collect-docs --source-id spring-framework-reference --limit 10
python .\pipeline\cli.py preprocess --input data/raw/spring_docs_raw.jsonl --output data/processed/spring_docs_sections.jsonl
python .\pipeline\cli.py chunk-docs --input data/processed/spring_docs_sections.jsonl
python .\pipeline\cli.py import-corpus --raw-input data/raw/spring_docs_raw.jsonl --sections-input data/processed/spring_docs_sections.jsonl
python .\pipeline\cli.py generate-queries --experiment gen_c
python .\pipeline\cli.py gate-queries --experiment full_gating
python .\pipeline\cli.py materialize-chunk-embeddings --experiment admin_materialize_33e62928c20e
python .\pipeline\cli.py build-memory --experiment e2e_eval_c
python .\pipeline\cli.py eval-retrieval --experiment e2e_eval_c
python .\pipeline\cli.py eval-answer --experiment e2e_eval_c
```

## 의존성

`pipeline/pyproject.toml`은 Python 3.12 이상을 요구합니다. 주요 dependency는 `psycopg`, `PyYAML`, `requests`, `beautifulsoup4`, `sentence-transformers`, `kiwipiepy`, `spaCy`, `Stanza`, `YAKE`, `langfuse`, `testcontainers`입니다. 저사양 노트북에서는 전체 pipeline이나 embedding materialization을 한 번에 실행하지 말고, source, document, dataset, experiment를 명확히 좁혀 실행해야 합니다.
