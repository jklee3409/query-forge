"""Keeps the test questions for the final comparison.

Settings chosen while looking at test results fit those questions, and the score stops meaning anything for new ones.
A test run therefore needs criteria that were confirmed beforehand, and leaves a record before the first search.
"""

from __future__ import annotations

import getpass
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import yaml


LOG_NAME = "test_split_runs.jsonl"


def start_test_run(
    *, dataset: dict[str, Any] | None, config: Any, criteria_path: Path | None, repeat_reason: str | None,
    log_path: Path,
) -> dict[str, Any]:
    if dataset is None:
        raise ValueError("Only a registered question set has a protected test split. Set dataset_id to one.")
    if criteria_path is None:
        raise ValueError("The test split needs --criteria with the confirmed decision criteria.")
    content = criteria_path.read_bytes()
    criteria = yaml.safe_load(content)
    if criteria["status"] != "confirmed":
        raise ValueError(f"{criteria_path.name} is still {criteria['status']}. Confirm the criteria before the test split.")
    if dataset["file_sha256"] not in {item["file_sha256"] for item in criteria["question_sets"]}:
        raise ValueError(f"{criteria_path.name} does not name this version of {dataset['key']}.")
    earlier = [
        item for item in _records(log_path)
        if item["status"] == "completed" and item["dataset"]["file_sha256"] == dataset["file_sha256"]
    ]
    if earlier and not (repeat_reason or "").strip():
        raise ValueError(
            f"The test split of {dataset['key']} was already run at {earlier[-1]['at']} ({earlier[-1]['experiment_key']}). "
            "Pass --repeat-reason to run it again. The reason is recorded."
        )
    record = {
        "status": "started",
        "at": _now(),
        "by": getpass.getuser(),
        "dataset": dataset,
        "experiment_key": config.experiment_key,
        "config_hash": config.config_hash,
        "criteria": str(criteria_path),
        "criteria_sha256": hashlib.sha256(content).hexdigest(),
        "repeat_reason": repeat_reason,
    }
    _append(log_path, record)
    return record


def finish_test_run(record: dict[str, Any], *, experiment_run_id: str, log_path: Path) -> None:
    _append(log_path, {**record, "status": "completed", "at": _now(), "experiment_run_id": experiment_run_id})


def _records(log_path: Path) -> list[dict[str, Any]]:
    if not log_path.exists():
        return []
    return [json.loads(line) for line in log_path.read_text(encoding="utf-8").splitlines() if line.strip()]


def _append(log_path: Path, record: dict[str, Any]) -> None:
    log_path.parent.mkdir(parents=True, exist_ok=True)
    with log_path.open("a", encoding="utf-8") as output:
        output.write(json.dumps(record, ensure_ascii=False) + "\n")


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")
