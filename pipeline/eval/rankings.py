"""The full ranking of every evaluated row of a registered question set.

Comparisons read these files, so they need no database and no second search. Each run writes its own file.
"""

from __future__ import annotations

import json
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


def registered_question_set(connection: Any, dataset_id: str | None) -> dict[str, Any] | None:
    """The identity of a dataset added by ``register-question-set``. None for every other dataset."""
    if not dataset_id:
        return None
    with connection.cursor() as cursor:
        cursor.execute("SELECT dataset_key, version, metadata FROM eval_dataset WHERE dataset_id = %s", (dataset_id,))
        row = cursor.fetchone()
    if row is None or row["metadata"].get("protected_test_split") is not True:
        return None
    return {"key": row["dataset_key"], "version": row["version"], "file_sha256": row["metadata"]["file_sha256"]}


def memory_covered_samples(connection: Any, samples: list[Any], source_gating_run_id: str | None) -> list[str] | None:
    """Questions with an answer chunk that some synthetic query of the snapshot was made from. None without a snapshot."""
    if not source_gating_run_id:
        return None
    with connection.cursor() as cursor:
        cursor.execute(
            """
            SELECT DISTINCT jsonb_array_elements_text(target_chunk_ids) AS chunk_id
            FROM memory_entries
            WHERE metadata ->> 'source_gate_run_id' = %s
            """,
            (source_gating_run_id,),
        )
        covered = {row["chunk_id"] for row in cursor.fetchall()}
    return [sample.sample_id for sample in samples if covered & set(sample.expected_chunk_ids)]


def write_rankings(
    output_root: Path,
    *,
    config: Any,
    run_id: str,
    dataset: dict[str, Any],
    split: str,
    rewrite_rule: Any,
    eval_concurrency: int,
    memory_covered: list[str] | None,
    evaluated: list[dict[str, Any]],
) -> Path:
    path = output_root / f"eval_rankings_{config.experiment_key}_{run_id}.json"
    path.write_text(json.dumps({
        "schema": "eval-rankings-v1",
        "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "experiment_key": config.experiment_key,
        "experiment_run_id": run_id,
        "config_hash": config.config_hash,
        "dataset": dataset,
        "split": split,
        "depth": config.retrieval_top_k,
        "rewrite_rule": rewrite_rule,
        "eval_concurrency": eval_concurrency,
        "memory_covered": memory_covered,
        "rows": [_row(row) for row in evaluated],
    }, ensure_ascii=False), encoding="utf-8")
    return path


def _row(row: dict[str, Any]) -> dict[str, Any]:
    rewrite = row["rewrite_info"]
    return {
        "sample_id": row["sample"].sample_id,
        "mode": row["mode"],
        "condition": rewrite.get("condition"),
        "chunk_ids": [item.chunk_id for item in row["retrieval"]],
        "candidate_chunk_ids": [
            item["retrievedChunkIds"] for item in rewrite.get("candidates") or [] if item.get("retrievedChunkIds")
        ],
        "final_query": rewrite["final_query"],
        "rewrite_applied": bool(rewrite["rewrite_applied"]),
        "rewrite_failed": bool(rewrite.get("rewrite_llm_attempted")) and not rewrite.get("rewrite_llm_succeeded"),
        "latency_ms": float(row["elapsed_ms"]),
        "llm_calls": int(rewrite.get("llm_call_count") or 0),
    }
