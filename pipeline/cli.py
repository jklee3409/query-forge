from __future__ import annotations

import argparse
import json
import logging
import sys
from pathlib import Path

from collectors.spring_docs_collector import collect_documents, source_directories
from datasets.import_eval_jsonl import run_eval_jsonl_import
from datasets.register_question_set import register_question_set
from eval.answer_eval import run_answer_eval_from_env
from eval.condition_comparison import run_condition_comparison
from eval.label_pool import export_unjudged, merge_label_file
from eval.retrieval_context import RetrievalContextError
from eval.retrieval_eval import run_retrieval_eval_from_env
from eval.search_baseline import run_search_baseline
from gating.quality_gating import run_quality_gating_from_env
from generation.synthetic_query_generator import run_generation_from_env
from loaders.import_corpus_to_postgres import run_import
from preprocess.chunk_docs import build_chunks_and_glossary
from preprocess.extract_anchor_candidates import extract_anchor_candidates_from_chunks
from preprocess.extract_glossary import build_glossary_only
from preprocess.normalize_docs import normalize_documents
from loaders.common import build_options
from memory.materialize_chunk_embeddings import (
    DEFAULT_BATCH_SIZE,
    run_chunk_embedding_materialization_from_env,
    run_domain_chunk_embedding,
)
from memory.build_memory import run_memory_build_from_env


COMMANDS = (
    "collect-docs",
    "preprocess",
    "chunk-docs",
    "glossary-docs",
    "extract-anchor-candidates",
    "import-corpus",
    "embed-domain-chunks",
    "generate-queries",
    "gate-queries",
    "materialize-chunk-embeddings",
    "build-memory",
    "build-eval-dataset",
    "import-eval-jsonl",
    "register-question-set",
    "compare-conditions",
    "export-unjudged",
    "merge-labels",
    "search-baseline",
    "eval-retrieval",
    "eval-answer",
)


LOGGER = logging.getLogger(__name__)


def configure_cli_logging(level: str, command: str) -> None:
    logging.basicConfig(
        level=getattr(logging, str(level).upper(), logging.INFO),
        format="%(asctime)s | %(levelname)s | %(name)s | %(message)s",
    )
    logging.getLogger("urllib3").setLevel(logging.WARNING)
    LOGGER.info("[pipeline] command=%s started", command)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Query Forge offline pipeline scaffold"
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    collect = subparsers.add_parser("collect-docs")
    collect.add_argument("--experiment", default="scaffold")
    collect.add_argument("--config-dir", action="append", default=None)
    collect.add_argument("--output", default="data/raw/spring_docs_raw.jsonl")
    collect.add_argument("--limit", type=int, default=None)
    collect.add_argument("--source-id", action="append", default=None)
    collect.add_argument("--resume-from", type=Path, default=None)
    collect.add_argument("--resume-max-age-hours", type=float, default=24.0)
    collect.add_argument("--show-examples", action="store_true")
    collect.add_argument("--log-level", default="INFO")
    collect.add_argument("--run-id", default=None)

    preprocess = subparsers.add_parser("preprocess")
    preprocess.add_argument("--experiment", default="scaffold")
    preprocess.add_argument("--input", default="data/raw/spring_docs_raw.jsonl")
    preprocess.add_argument("--output", default="data/processed/spring_docs_sections.jsonl")
    preprocess.add_argument("--limit", type=int, default=None)
    preprocess.add_argument("--repeated-min-pages", type=int, default=20)
    preprocess.add_argument("--repeated-page-ratio", type=float, default=0.8)
    preprocess.add_argument("--repeated-text-dir", type=Path, default=None)
    preprocess.add_argument("--show-examples", action="store_true")
    preprocess.add_argument("--log-level", default="INFO")
    preprocess.add_argument("--run-id", default=None)

    chunk_docs = subparsers.add_parser("chunk-docs")
    chunk_docs.add_argument("--experiment", default="scaffold")
    chunk_docs.add_argument("--input", default="data/processed/spring_docs_sections.jsonl")
    chunk_docs.add_argument("--output-chunks", default="data/processed/chunks.jsonl")
    chunk_docs.add_argument("--output-glossary", default="data/processed/glossary_terms.jsonl")
    chunk_docs.add_argument("--output-relations-sql", default="data/processed/chunk_neighbors.sql")
    chunk_docs.add_argument("--output-visualization", default="data/processed/chunking_visualization.md")
    chunk_docs.add_argument("--config", default="configs/app/chunking.yml")
    chunk_docs.add_argument("--limit-documents", type=int, default=None)
    chunk_docs.add_argument("--show-examples", action="store_true")
    chunk_docs.add_argument("--log-level", default="INFO")
    chunk_docs.add_argument("--run-id", default=None)

    glossary_docs = subparsers.add_parser("glossary-docs")
    glossary_docs.add_argument("--experiment", default="scaffold")
    glossary_docs.add_argument("--input", default="data/processed/spring_docs_sections.jsonl")
    glossary_docs.add_argument("--output-glossary", default="data/processed/glossary_terms.jsonl")
    glossary_docs.add_argument("--config", default="configs/app/chunking.yml")
    glossary_docs.add_argument("--limit-documents", type=int, default=None)
    glossary_docs.add_argument("--show-examples", action="store_true")
    glossary_docs.add_argument("--log-level", default="INFO")
    glossary_docs.add_argument("--run-id", default=None)

    anchor_candidates = subparsers.add_parser("extract-anchor-candidates")
    anchor_candidates.add_argument("--input-chunks", required=True)
    anchor_candidates.add_argument("--output-candidates", required=True)
    anchor_candidates.add_argument("--config", default="configs/app/chunking.yml")
    anchor_candidates.add_argument("--log-level", default="INFO")
    anchor_candidates.add_argument("--run-id", default=None)

    import_corpus = subparsers.add_parser("import-corpus")
    import_corpus.add_argument("--experiment", default="scaffold")
    import_corpus.add_argument("--database-url", default=None)
    import_corpus.add_argument("--db-host", default="localhost")
    import_corpus.add_argument("--db-port", type=int, default=5432)
    import_corpus.add_argument("--db-name", default="query_forge")
    import_corpus.add_argument("--db-user", default="query_forge")
    import_corpus.add_argument("--db-password", default="query_forge")
    import_corpus.add_argument("--source-config-dir", action="append", default=None)
    import_corpus.add_argument("--raw-input", default="data/raw/spring_docs_raw.jsonl")
    import_corpus.add_argument("--sections-input", default="data/processed/spring_docs_sections.jsonl")
    import_corpus.add_argument("--chunks-input", default="data/processed/chunks.jsonl")
    import_corpus.add_argument("--glossary-input", default="data/processed/glossary_terms.jsonl")
    import_corpus.add_argument("--dry-run", action="store_true")
    import_corpus.add_argument("--batch-size", type=int, default=200)
    import_corpus.add_argument("--trigger-type", default="manual")
    import_corpus.add_argument("--created-by", default=None)
    import_corpus.add_argument("--run-type", default="import")
    import_corpus.add_argument("--external-run-id", default=None)
    import_corpus.add_argument("--domain-id", default=None)
    import_corpus.add_argument("--source-id", action="append", default=None)
    import_corpus.add_argument("--document-id", action="append", default=None)
    import_corpus.add_argument("--log-level", default="INFO")
    import_corpus.add_argument("--run-id", default=None)

    embed_domain = subparsers.add_parser("embed-domain-chunks")
    embed_domain.add_argument("--domain-id", required=True)
    embed_domain.add_argument("--embedding-model", required=True)
    embed_domain.add_argument("--batch-size", type=int, default=DEFAULT_BATCH_SIZE)
    embed_domain.add_argument("--db-host", default="localhost")
    embed_domain.add_argument("--db-port", type=int, default=5432)
    embed_domain.add_argument("--db-name", default="query_forge")
    embed_domain.add_argument("--db-user", default="query_forge")
    embed_domain.add_argument("--db-password", default="query_forge")
    embed_domain.add_argument("--log-level", default="INFO")
    embed_domain.add_argument("--run-id", default=None)

    for command in (
        "generate-queries",
        "gate-queries",
        "materialize-chunk-embeddings",
        "build-memory",
        "build-eval-dataset",
        "eval-retrieval",
        "eval-answer",
    ):
        subparser = subparsers.add_parser(command)
        subparser.add_argument("--experiment", default="scaffold")
        subparser.add_argument("--log-level", default="INFO")
        if command == "eval-answer":
            subparser.add_argument("--retrieval-run-id")
        if command == "eval-retrieval":
            subparser.add_argument(
                "--split", choices=("dev", "test"), default="dev",
                help="questions of a registered question set. test needs confirmed --criteria and is recorded",
            )
            subparser.add_argument("--criteria", type=Path)
            subparser.add_argument("--repeat-reason", help="why the test split has to run again")

    import_eval = subparsers.add_parser("import-eval-jsonl")
    import_eval.add_argument("--eval-dev", default="data/eval/human_eval_dev.jsonl")
    import_eval.add_argument("--eval-test", default="data/eval/human_eval_test.jsonl")
    import_eval.add_argument(
        "--keep-existing", action="store_true",
        help="no effect; existing samples are always kept. Accepted so older commands still run",
    )
    import_eval.add_argument(
        "--update-existing", action="store_true",
        help="overwrite samples that already exist with other content. Results that refer to them change meaning",
    )
    import_eval.add_argument("--database-url", default=None)
    import_eval.add_argument("--db-host", default="localhost")
    import_eval.add_argument("--db-port", type=int, default=5432)
    import_eval.add_argument("--db-name", default="query_forge")
    import_eval.add_argument("--db-user", default="query_forge")
    import_eval.add_argument("--db-password", default="query_forge")
    import_eval.add_argument("--log-level", default="INFO")

    register = subparsers.add_parser(
        "register-question-set", help="register a frozen question set after checking its file and answer chunks")
    register.add_argument("--manifest", required=True)
    register.add_argument("--database-url", default=None)
    register.add_argument("--db-host", default="localhost")
    register.add_argument("--db-port", type=int, default=5432)
    register.add_argument("--db-name", default="query_forge")
    register.add_argument("--db-user", default="query_forge")
    register.add_argument("--db-password", default="query_forge")
    register.add_argument("--log-level", default="INFO")

    compare = subparsers.add_parser(
        "compare-conditions", help="compare conditions that answered the same frozen questions; reads files only")
    compare.add_argument("--criteria", default="configs/eval/decision_criteria_v1.yaml")
    compare.add_argument("--rankings", nargs="+", required=True, help="eval_rankings files written by eval-retrieval")
    compare.add_argument("--labels", nargs="*", default=[], help="label files that add answers found later")
    compare.add_argument("--output-dir", default="data/reports")
    compare.add_argument("--log-level", default="INFO")

    baseline = subparsers.add_parser(
        "search-baseline",
        help="search the dev questions without an LLM under several embedding models and index sizes")
    baseline.add_argument("--config", default="configs/eval/search_baseline_v1.yaml")
    baseline.add_argument("--model-dir", default=None, help="Hugging Face cache folder to look in before the default one")
    baseline.add_argument("--cache-dir", default="data/reports/search_baseline_vectors", help="keeps the computed vectors")
    baseline.add_argument("--output-dir", default="data/reports")
    baseline.add_argument("--db-host", default="localhost")
    baseline.add_argument("--db-port", type=int, default=5432)
    baseline.add_argument("--db-name", default="query_forge")
    baseline.add_argument("--db-user", default="query_forge")
    baseline.add_argument("--db-password", default="query_forge")
    baseline.add_argument("--log-level", default="INFO")

    export = subparsers.add_parser(
        "export-unjudged", help="write the high-ranked chunks nobody judged, without naming the condition that found them")
    export.add_argument("--manifest", required=True)
    export.add_argument("--rankings", nargs="+", required=True)
    export.add_argument("--labels", default=None, help="the label version to extend; omit for the frozen labels")
    export.add_argument("--output", required=True)
    export.add_argument("--depth", type=int, default=5)
    export.add_argument("--seed", type=int, default=20261231)
    export.add_argument("--database-url", default=None)
    export.add_argument("--db-host", default="localhost")
    export.add_argument("--db-port", type=int, default=5432)
    export.add_argument("--db-name", default="query_forge")
    export.add_argument("--db-user", default="query_forge")
    export.add_argument("--db-password", default="query_forge")
    export.add_argument("--log-level", default="INFO")

    merge = subparsers.add_parser("merge-labels", help="turn a graded export into a new label version")
    merge.add_argument("--manifest", required=True)
    merge.add_argument("--labels", default=None, help="the label version that was exported; omit for the frozen labels")
    merge.add_argument("--judgments", required=True)
    merge.add_argument("--version", required=True)
    merge.add_argument("--output", required=True)
    merge.add_argument("--log-level", default="INFO")

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    configure_cli_logging(getattr(args, "log_level", "INFO"), args.command)

    if args.command == "collect-docs":
        summary = collect_documents(
            config_dir=source_directories(args.config_dir),
            output_path=Path(args.output),
            limit=args.limit,
            source_ids=set(args.source_id) if args.source_id else None,
            show_examples=args.show_examples,
            resume_from=args.resume_from,
            resume_max_age_hours=args.resume_max_age_hours,
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "preprocess":
        summary = normalize_documents(
            input_path=Path(args.input),
            output_path=Path(args.output),
            limit=args.limit,
            show_examples=args.show_examples,
            repeated_min_pages=args.repeated_min_pages,
            repeated_page_ratio=args.repeated_page_ratio,
            repeated_text_dir=args.repeated_text_dir,
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "chunk-docs":
        summary = build_chunks_and_glossary(
            input_path=Path(args.input),
            output_chunks_path=Path(args.output_chunks),
            output_glossary_path=Path(args.output_glossary),
            output_relations_sql_path=Path(args.output_relations_sql),
            output_visualization_path=Path(args.output_visualization),
            config_path=Path(args.config),
            limit_documents=args.limit_documents,
            show_examples=args.show_examples,
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "glossary-docs":
        summary = build_glossary_only(
            input_path=Path(args.input),
            output_glossary_path=Path(args.output_glossary),
            config_path=Path(args.config),
            limit_documents=args.limit_documents,
            show_examples=args.show_examples,
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "extract-anchor-candidates":
        summary = extract_anchor_candidates_from_chunks(
            input_chunks_path=Path(args.input_chunks),
            output_candidates_path=Path(args.output_candidates),
            config_path=Path(args.config),
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "import-corpus":
        summary = run_import(build_options(args))
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "embed-domain-chunks":
        summary = run_domain_chunk_embedding(
            domain_id=args.domain_id,
            embedding_model=args.embedding_model,
            batch_size=args.batch_size,
            db_host=args.db_host,
            db_port=args.db_port,
            db_name=args.db_name,
            db_user=args.db_user,
            db_password=args.db_password,
        )
        if args.run_id:
            summary["run_id"] = args.run_id
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "generate-queries":
        summary = run_generation_from_env(args.experiment)
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "gate-queries":
        summary = run_quality_gating_from_env(args.experiment)
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "materialize-chunk-embeddings":
        summary = run_chunk_embedding_materialization_from_env(args.experiment)
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "build-memory":
        summary = run_memory_build_from_env(args.experiment)
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "build-eval-dataset":
        # Kept so the documented stage order still runs. It used to delete and rebuild every stored sample.
        print(json.dumps({
            "status": "skipped",
            "message": "이 명령은 평가 문항을 만들거나 지우지 않습니다. "
                       "scripts/의 데이터셋 스크립트를 쓰거나, 준비한 JSONL을 import-eval-jsonl로 등록하세요.",
        }, ensure_ascii=False, indent=2))
        return 0

    if args.command == "import-eval-jsonl":
        summary = run_eval_jsonl_import(
            eval_dev_path=Path(args.eval_dev),
            eval_test_path=Path(args.eval_test),
            database_url=args.database_url,
            db_host=args.db_host,
            db_port=args.db_port,
            db_name=args.db_name,
            db_user=args.db_user,
            db_password=args.db_password,
            update_existing=args.update_existing,
        )
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "register-question-set":
        summary = register_question_set(
            manifest_path=Path(args.manifest),
            database_url=args.database_url,
            db_host=args.db_host,
            db_port=args.db_port,
            db_name=args.db_name,
            db_user=args.db_user,
            db_password=args.db_password,
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "compare-conditions":
        summary = run_condition_comparison(
            criteria_path=Path(args.criteria),
            rankings_paths=[Path(path) for path in args.rankings],
            labels_paths=[Path(path) for path in args.labels],
            output_dir=Path(args.output_dir),
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "search-baseline":
        summary = run_search_baseline(
            config_path=Path(args.config),
            cache_dir=Path(args.cache_dir),
            output_dir=Path(args.output_dir),
            model_dir=Path(args.model_dir) if args.model_dir else None,
            database={
                "host": args.db_host, "port": args.db_port, "dbname": args.db_name,
                "user": args.db_user, "password": args.db_password,
            },
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "export-unjudged":
        summary = export_unjudged(
            manifest_path=Path(args.manifest),
            rankings_paths=[Path(path) for path in args.rankings],
            labels_path=Path(args.labels) if args.labels else None,
            output_path=Path(args.output),
            depth=args.depth,
            seed=args.seed,
            database={
                "database_url": args.database_url, "host": args.db_host, "port": args.db_port,
                "database": args.db_name, "user": args.db_user, "password": args.db_password,
            },
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "merge-labels":
        summary = merge_label_file(
            manifest_path=Path(args.manifest),
            labels_path=Path(args.labels) if args.labels else None,
            judgments_path=Path(args.judgments),
            version=args.version,
            output_path=Path(args.output),
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "eval-retrieval":
        summary = run_retrieval_eval_from_env(
            args.experiment, split=args.split, criteria_path=args.criteria, repeat_reason=args.repeat_reason,
        )
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    if args.command == "eval-answer":
        try:
            summary = run_answer_eval_from_env(args.experiment, retrieval_run_id=args.retrieval_run_id)
        except RetrievalContextError as exception:
            config_hash = exception.recovery_config_hash
            print(json.dumps({
                "failure_category": "retrieval_context_unavailable" if config_hash else "retrieval_context_mismatch",
                "error": str(exception),
                "recovery_config_hash": config_hash,
            }))
            return 1
        LOGGER.info("[pipeline] command=%s finished summary=%s", args.command, summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0

    print(f"Unknown command: {args.command}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
