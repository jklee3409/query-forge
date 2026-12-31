"""Registers a frozen question set, once its files and its answer chunks are proven unchanged."""

from __future__ import annotations

import hashlib
from collections import Counter
from pathlib import Path
from typing import Any

from psycopg.types.json import Jsonb

try:
    from datasets.import_eval_jsonl import samples_by_id, store_samples
    from eval.question_set import QuestionSet, load_question_set
    from loaders.common import connect
except ModuleNotFoundError:  # pragma: no cover - direct module execution fallback
    from pipeline.datasets.import_eval_jsonl import samples_by_id, store_samples
    from pipeline.eval.question_set import QuestionSet, load_question_set
    from pipeline.loaders.common import connect


def register_question_set(
    *,
    manifest_path: Path,
    database_url: str | None = None,
    db_host: str = "localhost",
    db_port: int = 5432,
    db_name: str = "query_forge",
    db_user: str = "query_forge",
    db_password: str = "query_forge",
) -> dict[str, Any]:
    question_set = load_question_set(manifest_path)
    options = type("DbOptions", (), {
        "database_url": database_url, "host": db_host, "port": db_port,
        "database": db_name, "user": db_user, "password": db_password,
    })()
    connection = connect(options, autocommit=False)
    try:
        with connection.cursor() as cursor:
            domain_id = _domain_id(cursor, question_set.domain)
            checked = _check_answer_chunks(cursor, question_set, domain_id)
            corpus_unchanged = _corpus_sha256(cursor, domain_id) == question_set.corpus_sha256
            stored = store_samples(cursor, samples_by_id(question_set.rows))
            dataset_id = _store_dataset(cursor, question_set, domain_id)
        connection.commit()
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()
    return {
        "dataset_id": dataset_id,
        "dataset_key": question_set.key,
        "version": question_set.version,
        "file_sha256": question_set.file_sha256,
        "answer_chunks_checked": checked,
        # False means that other chunks changed. Answers are intact, but scores are not comparable with older runs.
        "corpus_unchanged": corpus_unchanged,
        **stored,
    }


def _domain_id(cursor: Any, domain_key: str) -> str:
    cursor.execute("SELECT domain_id FROM tech_doc_domain WHERE domain_key = %s", (domain_key,))
    row = cursor.fetchone()
    if row is None:
        raise ValueError(f"Domain {domain_key} is not in this database.")
    return str(row["domain_id"])


def _check_answer_chunks(cursor: Any, question_set: QuestionSet, domain_id: str) -> int:
    expected = {
        passage.chunk_id: passage.chunk_sha256
        for question in question_set.questions.values() for passage in question.passages
    }
    cursor.execute(
        """
        SELECT c.chunk_id, c.chunk_text
        FROM corpus_chunks c
        JOIN corpus_documents d USING (document_id)
        WHERE c.chunk_id = ANY(%s) AND c.domain_id = %s AND d.is_active
        """,
        (list(expected), domain_id),
    )
    found = {row["chunk_id"]: _sha256(row["chunk_text"]) for row in cursor.fetchall()}
    problems = {
        "missing": sorted(set(expected) - set(found)),
        "changed": sorted(chunk_id for chunk_id, digest in found.items() if digest != expected[chunk_id]),
    }
    if any(problems.values()):
        detail = "; ".join(
            f"{len(chunk_ids)} {name}: {', '.join(chunk_ids[:5])}" for name, chunk_ids in problems.items() if chunk_ids
        )
        raise ValueError(f"Answer chunks of {question_set.key} do not match this database ({detail}).")
    return len(expected)


def _corpus_sha256(cursor: Any, domain_id: str) -> str:
    cursor.execute(
        """
        SELECT c.chunk_id, encode(sha256(convert_to(c.chunk_text, 'UTF8')), 'hex') AS digest
        FROM corpus_chunks c
        JOIN corpus_documents d USING (document_id)
        WHERE c.domain_id = %s AND d.is_active
        """,
        (domain_id,),
    )
    rows = sorted((row["chunk_id"], row["digest"]) for row in cursor.fetchall())
    return _sha256("\n".join(f"{chunk_id} {digest}" for chunk_id, digest in rows))


def _store_dataset(cursor: Any, question_set: QuestionSet, domain_id: str) -> str:
    def distribution(column: str) -> Jsonb:
        return Jsonb(Counter(row[column] for row in question_set.rows))

    metadata = {
        "query_language": "ko",
        "file_sha256": question_set.file_sha256,
        "frozen_on": question_set.frozen_on,
        "protected_test_split": True,
    }
    cursor.execute(
        """
        INSERT INTO eval_dataset (
            dataset_key, dataset_name, version, split_strategy, total_items,
            category_distribution, single_multi_distribution, metadata, domain_id
        ) VALUES (%s, %s, %s, 'dev_test', %s, %s, %s, %s, %s)
        ON CONFLICT (dataset_key) DO UPDATE SET updated_at = NOW()
        RETURNING dataset_id, metadata ->> 'file_sha256' AS file_sha256
        """,
        (
            question_set.key, question_set.key, question_set.version, len(question_set.rows),
            distribution("query_category"), distribution("single_or_multi_chunk"), Jsonb(metadata), domain_id,
        ),
    )
    row = cursor.fetchone()
    if row["file_sha256"] != question_set.file_sha256:
        raise ValueError(f"Dataset {question_set.key} already holds another file. Register the new version under a new key.")
    sample_ids = list(question_set.questions)
    cursor.execute("UPDATE eval_samples SET domain_id = %s WHERE sample_id = ANY(%s)", (domain_id, sample_ids))
    cursor.execute(
        """
        INSERT INTO eval_dataset_item (dataset_id, sample_id, query_category, single_or_multi_chunk, domain_id)
        SELECT %s, sample_id, query_category, single_or_multi_chunk, domain_id
        FROM eval_samples WHERE sample_id = ANY(%s)
        ON CONFLICT (dataset_id, sample_id) DO NOTHING
        """,
        (row["dataset_id"], sample_ids),
    )
    return str(row["dataset_id"])


def _sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()
