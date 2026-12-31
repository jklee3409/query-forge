from __future__ import annotations

import json
import math
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Any
from uuid import UUID

from .official_retrieval_eval import GATING_COMPARISON_MODES
from .run_conditions import REWRITE_WITHOUT_MEMORY


POLICY_VERSION = 2
_REWRITE_FIELDS = {
    "rewrite_applied",
    "rewrite_reason",
    "rewrite_rule",
    "condition",
    "raw_confidence",
    "best_candidate_confidence",
    "rewrite_llm_attempted",
    "rewrite_llm_succeeded",
    "rewrite_heuristic_fallback_used",
    "final_rewrite_latency_ms",
    "pure_rewrite_latency_ms",
}


class RetrievalContextError(ValueError):
    def __init__(self, message: str, *, recovery_config_hash: str | None = None) -> None:
        super().__init__(message)
        self.recovery_config_hash = recovery_config_hash


def resolve_answer_mode(config: dict[str, Any]) -> str:
    """The evaluated mode whose search results the answers are scored on."""
    mode = str(config.get("answer_eval_mode") or "").strip()
    if mode or config.get("eval_policy_version") == POLICY_VERSION:
        return mode
    if config.get("synthetic_free_baseline"):
        return "raw_only"
    modes = [str(item).strip() for item in config.get("retrieval_modes") or [] if str(item).strip()]
    return modes[-1] if modes else "selective_rewrite"


def answer_snapshot(config: dict[str, Any], mode: str) -> str | None:
    # Java reports the snapshot it used only under the evaluation policy. config_hash still covers the configured one.
    if mode in ("raw_only", REWRITE_WITHOUT_MEMORY) or config.get("eval_policy_version") != POLICY_VERSION:
        return None
    preset = GATING_COMPARISON_MODES.get(mode)
    if preset is not None:
        snapshots = config.get("comparison_snapshots") or {}
        return (snapshots.get(preset) or {}).get("gating_batch_id")
    return config.get("sourceGatingBatchId") or config.get("source_gating_batch_id") or config.get("snapshot_id")


def _context_path(output_root: Path, retrieval_run_id: str) -> Path:
    return output_root / "retrieval_context" / f"{retrieval_run_id}.json"


def _identity(
    retrieval_run_id: str,
    experiment_key: str,
    config_hash: str,
    dataset_id: str | None,
    mode: str,
    snapshot: str | None,
    policy_version: int | None,
) -> dict[str, Any]:
    if not experiment_key or not config_hash or not mode:
        raise RetrievalContextError("Retrieval context requires experiment key, configuration hash and answer mode.")
    try:
        canonical_run_id = str(UUID(retrieval_run_id))
    except ValueError as exception:
        raise RetrievalContextError(f"Invalid retrieval run ID: {retrieval_run_id}.") from exception
    return {
        "eval_policy_version": policy_version,
        "retrieval_run_id": canonical_run_id,
        "experiment_key": experiment_key,
        "config_hash": config_hash,
        "dataset_id": dataset_id,
        "mode": mode,
        "snapshot": snapshot,
    }


def write_retrieval_context(
    output_root: Path,
    *,
    retrieval_run_id: str,
    experiment_key: str,
    config_hash: str,
    dataset_id: str | None,
    mode: str,
    snapshot: str | None,
    rows: list[dict[str, Any]],
    policy_version: int | None = POLICY_VERSION,
) -> Path:
    identity = _identity(retrieval_run_id, experiment_key, config_hash, dataset_id, mode, snapshot, policy_version)
    path = _context_path(output_root, identity["retrieval_run_id"])
    projected_rows = [
        {
            "sample_id": row["sample_id"],
            "query": row["query"],
            "final_query": row["final_query"],
            "snapshot": row.get("snapshot"),
            "retrieved": [
                {"chunk_id": item["chunk_id"], "score": item["score"]} for item in row["retrieved"]
            ],
            "rewrite": {key: value for key, value in row.get("rewrite", {}).items() if key in _REWRITE_FIELDS},
        }
        for row in rows
    ]
    _index_rows(projected_rows, snapshot)
    path.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=path.parent) as temporary:
        pending_path = Path(temporary) / path.name
        pending_path.write_text(
            json.dumps({**identity, "rows": projected_rows}, ensure_ascii=False, allow_nan=False),
            encoding="utf-8",
        )
        pending_path.replace(path)
    return path


def load_retrieval_context(
    output_root: Path,
    *,
    retrieval_run_id: str,
    experiment_key: str,
    config_hash: str,
    dataset_id: str | None,
    mode: str,
    snapshot: str | None,
    sample_queries: dict[str, str],
    policy_version: int | None = POLICY_VERSION,
) -> dict[str, dict[str, Any]]:
    identity = _identity(retrieval_run_id, experiment_key, config_hash, dataset_id, mode, snapshot, policy_version)
    path = _context_path(output_root, identity["retrieval_run_id"])
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError as exception:
        raise RetrievalContextError(f"Retrieval context missing for run {retrieval_run_id}.",
                                    recovery_config_hash=config_hash) from exception
    except OSError as exception:
        raise RetrievalContextError(f"Cannot read retrieval context for run {retrieval_run_id}: {exception}") from exception
    except (ValueError, RecursionError) as exception:
        raise RetrievalContextError(f"Invalid retrieval context for run {retrieval_run_id}: {exception}",
                                    recovery_config_hash=config_hash) from exception
    if not isinstance(payload, dict) or not identity.keys() <= payload.keys():
        raise RetrievalContextError(f"Invalid retrieval context identity for run {retrieval_run_id}.",
                                    recovery_config_hash=config_hash)
    for key, value in identity.items():
        if payload[key] != value:
            raise RetrievalContextError(f"Retrieval context {key} mismatch for run {retrieval_run_id}.")
    try:
        rows = _index_rows(payload.get("rows"), snapshot)
    except RetrievalContextError:
        raise
    except (ValueError, OverflowError) as exception:
        raise RetrievalContextError(f"Retrieval context for run {retrieval_run_id}: {exception}",
                                    recovery_config_hash=config_hash) from exception
    if {sample_id: row["query"] for sample_id, row in rows.items()} != sample_queries:
        raise RetrievalContextError(f"Retrieval context samples mismatch for run {retrieval_run_id}.")
    return rows


def _index_rows(rows: Any, snapshot: str | None) -> dict[str, dict[str, Any]]:
    if not isinstance(rows, list):
        raise ValueError("Retrieval context rows must be an array.")
    indexed = {}
    for row in rows:
        if not isinstance(row, dict) or any(
            not isinstance(row.get(key), str) or not row[key].strip()
            for key in ("sample_id", "query", "final_query")
        ):
            raise ValueError("Invalid retrieval context sample.")
        sample_id = row["sample_id"]
        if sample_id in indexed:
            raise ValueError(f"Duplicate retrieval context sample {sample_id}.")
        effective_snapshot = row.get("snapshot")
        if snapshot is not None and (
            not isinstance(effective_snapshot, dict)
            or effective_snapshot.get("sourceGatingBatchIds") != [snapshot]
        ):
            raise RetrievalContextError(f"Retrieval context snapshot mismatch for sample {sample_id}.")
        if not isinstance(row.get("retrieved"), list) or not isinstance(row.get("rewrite"), dict):
            raise ValueError(f"Invalid retrieval context result for sample {sample_id}.")
        for item in row["retrieved"]:
            if not isinstance(item, dict) or not isinstance(item.get("chunk_id"), str) or not item["chunk_id"].strip():
                raise ValueError(f"Invalid retrieved chunk for sample {sample_id}.")
            score = item.get("score")
            if type(score) not in (float, int) or not math.isfinite(score):
                raise ValueError(f"Invalid retrieved score for sample {sample_id}.")
        indexed[sample_id] = row
    return indexed
