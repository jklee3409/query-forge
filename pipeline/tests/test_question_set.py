from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from pipeline.eval.question_set import load_question_set


REPO_ROOT = Path(__file__).resolve().parents[2]


def sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def passage(chunk: str, grade: int, quote: str = "", document: str | None = None, text: str | None = None) -> dict:
    return {
        "document_id": document or f"doc-{chunk}", "document_url": f"https://docs.example/{document or chunk}",
        "section": "Section", "quote": quote or f"quote of {chunk}", "chunk_id": chunk,
        "chunk_sha256": sha(text if text is not None else f"text of {chunk}"), "grade": grade,
    }


def question(sample_id: str, passages: list[dict], split: str = "dev", **facets: str) -> dict:
    best = max(item["grade"] for item in passages)
    return {
        "sample_id": sample_id, "split": split, "query_language": "ko", "user_query_ko": f"{sample_id} 질문",
        "dialog_context": {}, "expected_doc_ids": sorted({item["document_id"] for item in passages}),
        "expected_chunk_ids": sorted({item["chunk_id"] for item in passages if item["grade"] == best}),
        "expected_answer_key_points": ["요점"], "target_method": "A/B/C/D/E", "query_category": "how_to",
        "difficulty": "unrated", "single_or_multi_chunk": "single", "source_product": "docs",
        "source_version_if_available": None,
        "metadata": {
            "question_type": "how_to", "answer_shape": "single_fact", "query_style": "keywords",
            "origin": "document_topic", **facets, "relevance": passages,
        },
    }


def write_question_set(
    directory: Path, rows: list[dict], key: str = "docs_ko_grounded_v1", near: list[str] | None = None,
) -> Path:
    """A frozen file and its manifest, in the layout of data/eval."""
    data = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows).encode("utf-8")
    (directory / f"{key}.jsonl").write_bytes(data)
    manifest = directory / f"{key}.manifest.json"
    manifest.write_text(json.dumps({
        "version": "v1", "frozen_on": "2026-12-31",
        "files": {
            f"{key}.jsonl": {"sha256": hashlib.sha256(data).hexdigest(), "rows": len(rows)},
            "docs_ko_no_answer_v1.jsonl": {"sha256": "0" * 64, "rows": 20},
        },
        "corpus": {"domain": "docs", "active_chunks": 3, "sha256": "0" * 64},
        "near_duplicates_of_memory": {"sample_ids": []},
        "near_duplicates_of_existing_eval_sets": {"sample_ids": near or []},
    }), encoding="utf-8")
    return manifest


class QuestionSetTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_keeps_the_grades_quotes_and_hashes(self) -> None:
        manifest = write_question_set(
            self.root, [question("q1", [passage("c1", 2), passage("c2", 1)])], near=["q1"])

        loaded = load_question_set(manifest)

        self.assertEqual((loaded.key, loaded.version, loaded.domain), ("docs_ko_grounded_v1", "v1", "docs"))
        self.assertEqual(loaded.near_duplicates, {"q1"})
        first, second = loaded.questions["q1"].passages
        self.assertEqual((first.chunk_id, first.grade, first.quote), ("c1", 2, "quote of c1"))
        self.assertEqual((second.grade, second.document_url), (1, "https://docs.example/c2"))
        self.assertEqual(first.chunk_sha256, sha("text of c1"))

    def test_a_file_changed_after_the_freeze_is_refused(self) -> None:
        manifest = write_question_set(self.root, [question("q1", [passage("c1", 2)])])
        path = self.root / "docs_ko_grounded_v1.jsonl"
        path.write_bytes(path.read_bytes().replace("질문".encode(), "문의".encode()))

        with self.assertRaisesRegex(ValueError, "frozen"):
            load_question_set(manifest)

    def test_the_two_frozen_sets_of_the_repository_load(self) -> None:
        for name in ("kubernetes", "spring"):
            loaded = load_question_set(REPO_ROOT / "data" / "eval" / f"{name}_ko_grounded_360_v1.manifest.json")
            splits = [item.split for item in loaded.questions.values()]
            self.assertEqual((splits.count("dev"), splits.count("test")), (60, 300))
            self.assertTrue(all(item.answers for item in loaded.questions.values()))


if __name__ == "__main__":
    unittest.main()
