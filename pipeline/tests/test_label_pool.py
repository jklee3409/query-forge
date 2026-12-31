from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from pipeline.eval.graded_metrics import score
from pipeline.eval.label_pool import build_pool, merge_judgments, unjudged_pairs, write_labels
from pipeline.eval.question_set import load_question_set

from .test_question_set import passage, question, sha, write_question_set


class LabelPoolTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.manifest = write_question_set(self.root, [
            question("q1", [passage("c1", 2)]), question("q2", [passage("c2", 1)])])
        self.questions = load_question_set(self.manifest)
        self.rankings = [{
            "dataset": {"key": self.questions.key, "file_sha256": self.questions.file_sha256}, "split": "dev",
            "rows": [
                {"sample_id": "q1", "mode": "raw_only", "chunk_ids": ["c1", "new1", "new2", "deep"]},
                {"sample_id": "q1", "mode": "anchor_aware_rewrite", "chunk_ids": ["new1", "c1"]},
                {"sample_id": "q2", "mode": "raw_only", "chunk_ids": ["c2"]},
                {"sample_id": "q2", "mode": "anchor_aware_rewrite", "chunk_ids": ["new1"]},
            ],
        }]
        self.chunks = {
            name: {"text": f"The words of {name}.", "document_id": f"doc-{name}", "document_url": f"https://docs/{name}",
                   "section": "Section"} for name in ("new1", "new2")}

    def test_collects_every_unjudged_chunk_once(self) -> None:
        self.assertEqual(
            unjudged_pairs(self.questions, self.rankings, depth=3), [("q1", "new1"), ("q1", "new2"), ("q2", "new1")])

    def test_the_pool_does_not_tell_which_condition_found_a_chunk(self) -> None:
        pool = self._pool()

        text = json.dumps(pool, ensure_ascii=False)
        self.assertNotIn("raw_only", text)
        self.assertNotIn("anchor_aware_rewrite", text)
        self.assertEqual(pool["conditions"], 2)
        self.assertEqual(
            set(pool["items"][0]),
            {"sample_id", "question", "chunk_id", "chunk_sha256", "document_id", "document_url", "section", "text",
             "grade", "quote"})
        orders = {tuple(item["chunk_id"] + item["sample_id"] for item in self._pool(seed=seed)["items"]) for seed in range(8)}
        self.assertGreater(len(orders), 1)

    def test_merging_adds_answers_in_a_new_version_and_keeps_the_questions(self) -> None:
        labels = self._merge({("q1", "new1"): (2, "words of new1"), ("q1", "new2"): (0, ""), ("q2", "new1"): (1, "words of new1")})
        path = write_labels(labels, self.root / "labels-v2.json")

        merged = load_question_set(self.manifest, path)

        self.assertEqual((merged.label_version, merged.version), ("v2", "v1"))
        self.assertEqual(merged.file_sha256, self.questions.file_sha256)
        self.assertEqual({key: item.text for key, item in merged.questions.items()},
                         {key: item.text for key, item in self.questions.questions.items()})
        self.assertEqual(score(self.questions.questions["q1"], ["new1"])["success@5"], 0.0)
        self.assertEqual(score(merged.questions["q1"], ["new1"])["success@5"], 1.0)
        self.assertEqual(score(merged.questions["q1"], ["new1", "new2"])["judged@5"], 1.0)
        self.assertEqual(unjudged_pairs(merged, self.rankings, depth=3), [])

    def test_a_later_version_keeps_the_earlier_judgments(self) -> None:
        second = write_labels(self._merge({key: (0, "") for key in self._keys()}), self.root / "labels-v2.json")
        merged = load_question_set(self.manifest, second)
        self.rankings[0]["rows"][2]["chunk_ids"] = ["later"]
        self.chunks["later"] = {**self.chunks["new1"], "text": "Later words."}
        pool = build_pool(merged, self.rankings, self.chunks, depth=3, seed=1)
        pool["items"][0].update(grade=2, quote="Later words.")

        third = merge_judgments(merged, pool, version="v3", previous=json.loads(second.read_text(encoding="utf-8")))

        self.assertEqual(third["based_on"], "v2")
        self.assertEqual(third["judgments"]["q1"]["not_relevant"], ["new1", "new2"])
        self.assertEqual([item["chunk_id"] for item in third["judgments"]["q2"]["passages"]], ["later"])

    def test_refuses_incomplete_or_changed_judgments(self) -> None:
        def ungraded(pool): pool["items"][0]["grade"] = None
        def no_quote(pool): pool["items"][0].update(grade=2, quote="")
        def foreign_quote(pool): pool["items"][0].update(grade=2, quote="not in the text")
        def dropped(pool): pool["items"].pop()
        def edited(pool): pool["items"][0]["question"] = "바꾼 질문"
        def other_text(pool): pool["items"][0]["text"] += " edited"
        def other_base(pool): pool["label_version"] = "v9"

        for change, message in (
            (ungraded, "grade"), (no_quote, "quote"), (foreign_quote, "quote"), (dropped, "3 items"),
            (edited, "question"), (other_text, "text"), (other_base, "v9"),
        ):
            with self.subTest(change.__name__):
                pool = self._pool()
                for item in pool["items"]:
                    item["grade"] = 0
                change(pool)
                with self.assertRaisesRegex(ValueError, message):
                    merge_judgments(self.questions, pool, version="v2")
        with self.assertRaisesRegex(ValueError, "version"):
            self._merge({key: (0, "") for key in self._keys()}, version="v1")

    def test_a_written_label_version_is_not_replaced(self) -> None:
        labels = self._merge({key: (0, "") for key in self._keys()})
        write_labels(labels, self.root / "labels-v2.json")

        with self.assertRaises(FileExistsError):
            write_labels(labels, self.root / "labels-v2.json")

    def _pool(self, seed: int = 1) -> dict:
        return build_pool(self.questions, self.rankings, self.chunks, depth=3, seed=seed)

    def _keys(self) -> list[tuple[str, str]]:
        return unjudged_pairs(self.questions, self.rankings, depth=3)

    def _merge(self, grades: dict[tuple[str, str], tuple[int, str]], version: str = "v2") -> dict:
        pool = self._pool()
        for item in pool["items"]:
            item["grade"], item["quote"] = grades[item["sample_id"], item["chunk_id"]]
            self.assertEqual(item["chunk_sha256"], sha(item["text"]))
        return merge_judgments(self.questions, pool, version=version)


if __name__ == "__main__":
    unittest.main()
