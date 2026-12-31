"""Finds answers that the frozen labels missed.

Every chunk that some condition ranked high but nobody judged is exported without telling which condition found it.
The graded file becomes a new label version. The questions stay as they are.
"""

from __future__ import annotations

import hashlib
import json
import random
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .question_set import PASSAGE_FIELDS, QuestionSet, load_question_set, with_labels

try:
    from loaders.common import connect
except ModuleNotFoundError:  # pragma: no cover - direct module execution fallback
    from pipeline.loaders.common import connect


def export_unjudged(
    *, manifest_path: Path, rankings_paths: list[Path], labels_path: Path | None, output_path: Path, depth: int,
    seed: int, database: dict[str, Any],
) -> dict[str, Any]:
    question_set = load_question_set(manifest_path, labels_path)
    rankings = [json.loads(path.read_text(encoding="utf-8")) for path in rankings_paths]
    chunk_ids = sorted({chunk_id for _, chunk_id in unjudged_pairs(question_set, rankings, depth)})
    pool = build_pool(question_set, rankings, _load_chunks(chunk_ids, database), depth=depth, seed=seed)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("x", encoding="utf-8") as output:
        json.dump(pool, output, ensure_ascii=False, indent=2)
    return {"output": str(output_path), "items": len(pool["items"]), "conditions": pool["conditions"]}


def merge_label_file(
    *, manifest_path: Path, labels_path: Path | None, judgments_path: Path, version: str, output_path: Path,
) -> dict[str, Any]:
    question_set = load_question_set(manifest_path, labels_path)
    previous = json.loads(labels_path.read_text(encoding="utf-8")) if labels_path else None
    pool = json.loads(judgments_path.read_text(encoding="utf-8"))
    labels = merge_judgments(question_set, pool, version=version, previous=previous)
    write_labels(labels, output_path)
    grades = [item["grade"] for item in pool["items"]]
    return {"output": str(output_path), "version": version, "judged": {str(grade): grades.count(grade) for grade in (0, 1, 2)}}


def unjudged_pairs(question_set: QuestionSet, rankings: list[dict[str, Any]], depth: int) -> list[tuple[str, str]]:
    pairs = set()
    for ranking in rankings:
        if ranking["dataset"]["file_sha256"] != question_set.file_sha256:
            raise ValueError(f"A run used another file than {question_set.key}.")
        for row in ranking["rows"]:
            judged = question_set.questions[row["sample_id"]].judged
            pairs.update((row["sample_id"], chunk_id) for chunk_id in row["chunk_ids"][:depth] if chunk_id not in judged)
    return sorted(pairs)


def build_pool(
    question_set: QuestionSet, rankings: list[dict[str, Any]], chunks: dict[str, dict[str, Any]], *, depth: int, seed: int,
) -> dict[str, Any]:
    items = []
    for sample_id, chunk_id in unjudged_pairs(question_set, rankings, depth):
        chunk = chunks[chunk_id]
        items.append({
            "sample_id": sample_id, "question": question_set.questions[sample_id].text, "chunk_id": chunk_id,
            "chunk_sha256": _sha256(chunk["text"]), "document_id": chunk["document_id"],
            "document_url": chunk["document_url"], "section": chunk["section"], "text": chunk["text"],
            "grade": None, "quote": "",
        })
    random.Random(seed).shuffle(items)
    return {
        "schema": "eval-unjudged-v1",
        "how_to": "grade: 2 그 구절만으로 답이 된다, 1 일부만 답한다, 0 답이 아니다. 1과 2는 quote에 원문 구절을 그대로 적는다.",
        "question_set": question_set.key, "questions_sha256": question_set.file_sha256,
        "label_version": question_set.label_version, "depth": depth,
        # Only the number. The names would tell the judge which side a chunk helps.
        "conditions": len({row["mode"] for ranking in rankings for row in ranking["rows"]}),
        "item_count": len(items), "items": items,
    }


def merge_judgments(
    question_set: QuestionSet, pool: dict[str, Any], *, version: str, previous: dict[str, Any] | None = None,
) -> dict[str, Any]:
    if version == question_set.label_version:
        raise ValueError(f"Label version {version} already exists. Choose a new version.")
    if (pool["question_set"], pool["questions_sha256"], pool["label_version"]) != (
            question_set.key, question_set.file_sha256, question_set.label_version):
        raise ValueError(
            f"The judgments belong to {pool['question_set']} with labels {pool['label_version']}, "
            f"not to {question_set.key} with labels {question_set.label_version}.")
    if len(pool["items"]) != pool["item_count"]:
        raise ValueError(f"The export had {pool['item_count']} items, but {len(pool['items'])} are left.")
    judgments = json.loads(json.dumps(previous["judgments"])) if previous else {}
    for item in pool["items"]:
        where = f"{item['sample_id']} {item['chunk_id']}"
        if item["question"] != question_set.questions[item["sample_id"]].text:
            raise ValueError(f"{where}: the question was changed.")
        if _sha256(item["text"]) != item["chunk_sha256"]:
            raise ValueError(f"{where}: the text was changed.")
        if item["grade"] not in (0, 1, 2):
            raise ValueError(f"{where}: grade must be 0, 1 or 2.")
        entry = judgments.setdefault(item["sample_id"], {"passages": [], "not_relevant": []})
        if item["grade"] == 0:
            entry["not_relevant"] = sorted({*entry["not_relevant"], item["chunk_id"]})
            continue
        if not item["quote"].strip() or item["quote"] not in item["text"]:
            raise ValueError(f"{where}: an answer needs a quote copied from the text.")
        entry["passages"].append({name: item[name] for name in PASSAGE_FIELDS})
    labels = {
        "schema": "eval-labels-v1", "question_set": question_set.key, "questions_sha256": question_set.file_sha256,
        "version": version, "based_on": question_set.label_version,
        "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "judgments": dict(sorted(judgments.items())),
    }
    with_labels(question_set, labels)
    return labels


def write_labels(labels: dict[str, Any], path: Path) -> Path:
    """Refuses to replace a file, because reports refer to a label version by name."""
    with path.open("x", encoding="utf-8") as output:
        json.dump(labels, output, ensure_ascii=False, indent=2)
    return path


def _load_chunks(chunk_ids: list[str], database: dict[str, Any]) -> dict[str, dict[str, Any]]:
    connection = connect(type("DbOptions", (), database)(), autocommit=False)
    try:
        with connection.cursor() as cursor:
            cursor.execute(
                """
                SELECT c.chunk_id, c.document_id, c.section_path_text, c.chunk_text, d.canonical_url
                FROM corpus_chunks c JOIN corpus_documents d USING (document_id)
                WHERE c.chunk_id = ANY(%s)
                """,
                (chunk_ids,),
            )
            return {
                row["chunk_id"]: {
                    "text": row["chunk_text"], "document_id": row["document_id"],
                    "document_url": row["canonical_url"], "section": row["section_path_text"],
                }
                for row in cursor.fetchall()
            }
    finally:
        connection.close()


def _sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()
