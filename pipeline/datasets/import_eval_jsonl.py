from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from psycopg.types.json import Jsonb

try:
    from loaders.common import connect, default_database_args
except ModuleNotFoundError:  # pragma: no cover - direct module execution fallback
    from pipeline.loaders.common import connect, default_database_args


REQUIRED_FIELDS = (
    "sample_id",
    "split",
    "user_query_ko",
    "dialog_context",
    "expected_doc_ids",
    "expected_chunk_ids",
    "expected_answer_key_points",
    "query_category",
    "difficulty",
    "single_or_multi_chunk",
    "source_product",
    "source_version_if_available",
)


def _load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as source:
        for line_no, line in enumerate(source, start=1):
            raw = line.strip()
            if not raw:
                continue
            row = json.loads(raw)
            if not isinstance(row, dict):
                raise ValueError(f"{path}:{line_no} row must be an object")
            _validate_row(row, path=path, line_no=line_no)
            rows.append(row)
    return rows


def _validate_row(row: dict[str, Any], *, path: Path, line_no: int) -> None:
    missing = [field for field in REQUIRED_FIELDS if field not in row]
    if missing:
        raise ValueError(f"{path}:{line_no} missing required fields: {', '.join(missing)}")

    if row["split"] not in {"dev", "test", "train"}:
        raise ValueError(f"{path}:{line_no} invalid split: {row['split']}")

    for key in ("expected_doc_ids", "expected_chunk_ids", "expected_answer_key_points"):
        if not isinstance(row[key], list):
            raise ValueError(f"{path}:{line_no} field `{key}` must be an array")
    if not isinstance(row["dialog_context"], dict):
        raise ValueError(f"{path}:{line_no} field `dialog_context` must be an object")


# The stored columns of a sample, in insert order.
_COLUMNS = (
    "split",
    "user_query_ko",
    "dialog_context",
    "expected_doc_ids",
    "expected_chunk_ids",
    "expected_answer_key_points",
    "query_category",
    "difficulty",
    "single_or_multi_chunk",
    "source_product",
    "source_version_if_available",
    "metadata",
)


def _stored_values(row: dict[str, Any]) -> dict[str, Any]:
    return {column: _build_metadata(row) if column == "metadata" else row.get(column) for column in _COLUMNS}


def samples_by_id(rows: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    samples: dict[str, dict[str, Any]] = {}
    for row in rows:
        sample_id = str(row["sample_id"])
        values = _stored_values(row)
        if samples.setdefault(sample_id, values) != values:
            raise ValueError(f"The files contain two versions of sample {sample_id}.")
    return samples


def _build_metadata(row: dict[str, Any]) -> dict[str, Any]:
    metadata = row.get("metadata", {})
    if not isinstance(metadata, dict):
        metadata = {}

    if "target_method" in row:
        metadata["target_method"] = row["target_method"]
    if "evaluation_focus" in row:
        metadata["evaluation_focus"] = row["evaluation_focus"]
    return metadata


def store_samples(
    cursor: Any, samples: dict[str, dict[str, Any]], *, update_existing: bool = False,
) -> dict[str, int]:
    """Adds samples in the caller's transaction and refuses to change a stored one unless asked."""
    columns = ", ".join(_COLUMNS)
    cursor.execute(
        f"SELECT sample_id, {columns} FROM eval_samples WHERE sample_id = ANY(%s) FOR UPDATE",
        (list(samples),),
    )
    existing = {
        str(row["sample_id"]): {column: row[column] for column in _COLUMNS} for row in cursor.fetchall()
    }
    added = [sample_id for sample_id in samples if sample_id not in existing]
    changed = [sample_id for sample_id, stored in existing.items() if stored != samples[sample_id]]
    if changed and not update_existing:
        raise ValueError(
            f"{len(changed)} samples already exist with other content: {', '.join(sorted(changed)[:5])}. "
            "Give the new version its own sample IDs, or pass --update-existing to overwrite them."
        )
    assignments = ", ".join(f"{column} = EXCLUDED.{column}" for column in _COLUMNS)
    for sample_id in [*added, *changed]:
        cursor.execute(
            f"INSERT INTO eval_samples (sample_id, {columns}) "
            f"VALUES ({', '.join(['%s'] * (len(_COLUMNS) + 1))}) "
            f"ON CONFLICT (sample_id) DO UPDATE SET {assignments}",
            (sample_id, *(
                Jsonb(value) if isinstance(value, (dict, list)) else value
                for value in samples[sample_id].values()
            )),
        )
    return {
        "inserted_count": len(added),
        "updated_count": len(changed),
        "unchanged_count": len(existing) - len(changed),
    }


def run_eval_jsonl_import(
    *,
    eval_dev_path: Path,
    eval_test_path: Path,
    database_url: str | None = None,
    db_host: str = "localhost",
    db_port: int = 5432,
    db_name: str = "query_forge",
    db_user: str = "query_forge",
    db_password: str = "query_forge",
    update_existing: bool = False,
) -> dict[str, Any]:
    """Adds samples. Results refer to a sample by ID, so a changed one is refused unless ``update_existing`` is set."""
    rows: list[dict[str, Any]] = []
    source_paths: list[str] = []

    if eval_dev_path.exists():
        rows.extend(_load_jsonl(eval_dev_path))
        source_paths.append(str(eval_dev_path))
    if eval_test_path.exists():
        rows.extend(_load_jsonl(eval_test_path))
        source_paths.append(str(eval_test_path))

    if not rows:
        raise FileNotFoundError("No eval JSONL file found (checked dev/test paths).")

    samples = samples_by_id(rows)
    splits = sorted({str(row["split"]) for row in rows})

    options = type(
        "DbOptions",
        (),
        {
            "database_url": database_url,
            "host": db_host,
            "port": db_port,
            "database": db_name,
            "user": db_user,
            "password": db_password,
        },
    )()
    connection = connect(options, autocommit=False)

    try:
        with connection.cursor() as cursor:
            stored = store_samples(cursor, samples, update_existing=update_existing)
        connection.commit()
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()

    return {
        "source_paths": source_paths,
        "imported_rows": len(rows),
        "unique_sample_ids": len(samples),
        "splits": splits,
        **stored,
    }


def run_eval_jsonl_import_from_env(
    *,
    eval_dev_path: Path,
    eval_test_path: Path,
) -> dict[str, Any]:
    defaults = default_database_args()
    return run_eval_jsonl_import(
        eval_dev_path=eval_dev_path,
        eval_test_path=eval_test_path,
        database_url=defaults["database_url"],
        db_host=defaults["db_host"],
        db_port=defaults["db_port"],
        db_name=defaults["db_name"],
        db_user=defaults["db_user"],
        db_password=defaults["db_password"],
    )
