# index.md

## Directory Overview
Focused Python unit tests for pipeline runtime helpers, evaluation logic, LLM client behavior, corpus import safeguards, and synthetic generation utilities.

## Key Notes
- Tests are designed to stay lightweight and avoid full pipeline, full corpus, or unbounded DB workloads.
- `test_corpus_import.py` covers glossary and chunk imports, including the removal of leftover chunks of registered sites.
- `test_llm_usage.py` covers the daily cost limit, the call limit of a job, missing prices, and the recorded usage with a fake database connection.
- `test_java_retrieval_client.py` covers the opt-in Java retrieval eval client request/response/error contract without starting a Java server.
- Java client coverage includes the runtime override payload and the existing official raw-row mode reproduction for work item 03-A.
- `test_retrieval_eval_compare.py` covers the Phase 8C/8D legacy vs Java-backed comparison runner, report schema contract, metric deltas, mismatch rows, mode validation, Phase 9 readiness note, and fake Java client injection.
- `test_strategy_router_eval.py` covers the opt-in retrieval-eval `strategy_router` decision rules and sample trace fallback behavior.
- `test_eval_run_conditions.py` checks that each row runs and records its own condition, and that a row under another condition is not scored.
- `test_eval_dataset_commands.py` checks that `build-eval-dataset` and `import-eval-jsonl` delete no evaluation samples and that an existing sample changes only on request. The import cases run against a PostgreSQL container.
- `test_question_set.py`, `test_graded_metrics.py`, `test_paired_stats.py` cover the frozen question files, the metrics with hand-calculated values, and the statistics, including the false alarm rate on data without a difference.
- `test_search_baseline.py` covers rank fusion, cutting chunks into pieces, finding answers again by quote, and keeping the current setting when a difference is uncertain.
- `test_condition_comparison.py`, `test_label_pool.py`, `test_split_guard.py` cover comparing two conditions, adding missed answers, and the protection of the test questions.
- `test_document_collection.py` runs the collector against a local HTTP site: blocked addresses, redirects, robots.txt, sitemap, page limit, and URL handling.
- `test_general_html.py` covers main-content extraction for registered sites and checks that existing HTML shapes keep their sections and chunks.
- `test_repeated_text.py` covers removal of site-wide repeated text and checks that existing sources are not touched.
- `test_domain_chunk_embedding.py` covers embedding only missing or changed chunks of one domain and continuing after an interruption.
- `test_embedding_worker.py` runs the query embedding process with a fake model: responses, errors, idle exit, and exit on closed stdin.
- `test_answer_retrieval_context.py` covers exact run reuse, Java chunk ordering, missing and malformed artifacts, identity mismatches, and the answer CLI failure payload.
