from __future__ import annotations

import copy
import datetime
import json
import tempfile
import unittest
from pathlib import Path

import yaml

from pipeline.eval.condition_comparison import compare_conditions, render_report, run_condition_comparison
from pipeline.eval.question_set import load_question_set

from .test_question_set import passage, question, write_question_set


BEFORE, AFTER = "raw_only", "anchor_aware_rewrite"


def condition(mode: str, **changed) -> dict:
    rewrite = mode != "raw_only"
    return {
        "rewrite": rewrite, "memory": rewrite, "memoryCount": 3 if rewrite else 0, "anchors": rewrite,
        "retrieverMode": "hybrid", "embeddingModel": "e5", "rerankerModel": "local",
        "rewriteModel": "gemini:flash" if rewrite else None,
        "sourceGatingRunIds": ["run"] if rewrite else [], **changed,
    }


def row(sample_id: str, mode: str, found: bool, **changed) -> dict:
    return {
        "sample_id": sample_id, "mode": mode, "condition": condition(mode),
        "chunk_ids": [f"{sample_id}-answer"] if found else ["elsewhere"], "candidate_chunk_ids": [],
        "rewrite_applied": mode != "raw_only", "rewrite_failed": False, "latency_ms": 10.0, "llm_calls": 0, **changed,
    }


class ConditionComparisonTest(unittest.TestCase):
    """Two sets of 200 questions. The second condition finds 40 more answers and loses 10 in each set."""

    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.manifests, self.sets, self.rankings = [], {}, []
        for key in ("one", "two"):
            ids = [f"{key}-{index}" for index in range(200)]
            rows = [
                question(sample_id, [passage(f"{sample_id}-answer", 2)], split="test",
                         query_style="keywords" if index % 2 else "plain_korean")
                for index, sample_id in enumerate(ids)
            ]
            (self.root / key).mkdir()
            manifest = write_question_set(self.root / key, rows, key=key, near=[f"{key}-0"])
            loaded = load_question_set(manifest)
            self.manifests.append(manifest)
            self.sets[key] = loaded
            self.rankings.append({
                "schema": "eval-rankings-v1", "experiment_key": f"exp-{key}", "experiment_run_id": "run",
                "dataset": {"key": key, "file_sha256": loaded.file_sha256}, "split": "test", "depth": 10,
                "rewrite_rule": "raw_vs_best_delta", "eval_concurrency": 1, "memory_covered": ids[:50],
                "rows": [
                    *(row(sample_id, BEFORE, found=index < 110) for index, sample_id in enumerate(ids)),
                    *(row(sample_id, AFTER, found=10 <= index < 150) for index, sample_id in enumerate(ids)),
                ],
            })
        self.criteria = {
            "version": 1, "status": "confirmed", "confirmed_on": datetime.date(2026, 12, 31),
            "primary_metric": "success@5", "minimum_difference": 0.03,
            "confidence": 0.95, "resamples": 2000, "seed": 1,
            "question_sets": [
                {"manifest": str(path), "file_sha256": item.file_sha256}
                for path, item in zip(self.manifests, self.sets.values(), strict=True)
            ],
            "primary_comparisons": [{"name": "main", "before": BEFORE, "after": AFTER}],
            "reference_comparisons": [],
        }

    def test_reports_the_paired_numbers_for_each_set_and_for_both(self) -> None:
        result = self._compare()["comparisons"][0]
        both = result["metrics"]["success@5"]["both"]

        self.assertEqual((both["questions"], both["better"], both["worse"]), (400, 80, 20))
        self.assertEqual((both["before"], both["after"]), (0.55, 0.7))
        self.assertAlmostEqual(both["difference"], 0.15)
        self.assertLess(both["p_value"], 0.01)
        self.assertEqual(set(result["metrics"]["success@5"]["sets"]), {"one", "two"})
        self.assertEqual(result["verdict"]["result"], "효과 있음")

    def test_the_verdict_follows_the_interval(self) -> None:
        for better, worse, expected in (
            (10, 40, "나빠짐"), (12, 10, "판단할 수 없음"), (1, 1, "의미 있는 차이 없음"),
        ):
            with self.subTest(expected):
                for ranking in self.rankings:
                    for index, item in enumerate(ranking["rows"][200:]):
                        found = worse <= index < 110 + better
                        item["chunk_ids"] = [f"{item['sample_id']}-answer"] if found else ["elsewhere"]
                self.assertEqual(self._compare()["comparisons"][0]["verdict"]["result"], expected)

    def test_opposite_directions_in_the_two_sets_are_not_an_effect(self) -> None:
        for index, item in enumerate(self.rankings[1]["rows"][200:]):
            item["chunk_ids"] = [f"{item['sample_id']}-answer"] if index < 105 else ["elsewhere"]
        for index, item in enumerate(self.rankings[0]["rows"][200:]):
            item["chunk_ids"] = [f"{item['sample_id']}-answer"] if index < 180 else ["elsewhere"]

        verdict = self._compare()["comparisons"][0]["verdict"]

        self.assertEqual(verdict["result"], "판단할 수 없음")
        self.assertIn("two", verdict["reason"])

    def test_development_questions_give_no_verdict(self) -> None:
        for ranking in self.rankings:
            ranking["split"] = "dev"
        for item in self.sets.values():
            for asked in item.questions.values():
                object.__setattr__(asked, "split", "dev")

        self.assertIsNone(self._compare()["comparisons"][0]["verdict"]["result"])

    def test_draft_criteria_cannot_judge_the_test_questions(self) -> None:
        self.criteria["status"] = "draft"

        with self.assertRaisesRegex(ValueError, "draft"):
            self._compare()

    def test_two_primary_comparisons_are_corrected(self) -> None:
        self.criteria["primary_comparisons"].append({"name": "again", "before": AFTER, "after": BEFORE})

        main = self._compare()["comparisons"][0]["metrics"]["success@5"]["both"]

        self.assertAlmostEqual(main["p_holm"], 2 * main["p_value"])

    def test_stops_with_the_number_of_questions_that_do_not_line_up(self) -> None:
        def missing(ranking): del ranking["rows"][-3:]
        def extra(ranking): ranking["rows"].append(row("other", BEFORE, True))
        def repeated(ranking): ranking["rows"].append(ranking["rows"][0])
        def mixed(ranking): ranking["rows"][0]["condition"] = condition(BEFORE, embeddingModel="bge")
        def other_model(ranking):
            for item in ranking["rows"][200:]:
                item["condition"] = condition(AFTER, embeddingModel="bge")
        def shallow(ranking): ranking["depth"] = 5
        def other_file(ranking): ranking["dataset"]["file_sha256"] = "0"
        def other_split(ranking): ranking["split"] = "dev"
        def no_mode(ranking): del ranking["rows"][200:]

        original = self.rankings[1]
        for change, message in (
            (missing, "3 missing"), (extra, "1 unknown"), (repeated, "1 repeated"), (mixed, "2 conditions"),
            (other_model, "embeddingModel"), (shallow, "10 results"), (other_file, "another file"),
            (other_split, "split"), (no_mode, AFTER),
        ):
            with self.subTest(change.__name__):
                changed = copy.deepcopy(original)
                change(changed)
                self.rankings[1] = changed
                with self.assertRaisesRegex(ValueError, message):
                    self._compare()

    def test_failed_rewrites_stay_in_the_score_and_are_counted(self) -> None:
        for item in self.rankings[0]["rows"][200:207]:
            item["rewrite_failed"] = True

        report = self._compare()

        self.assertEqual(report["conditions"][AFTER]["rewrite_failed"], 7)
        self.assertEqual(report["comparisons"][0]["metrics"]["success@5"]["both"]["questions"], 400)

    def test_slices_are_marked_as_exploratory(self) -> None:
        slices = {(item["facet"], item["value"]): item for item in self._compare()["comparisons"][0]["slices"]}

        self.assertEqual(slices["query_style", "keywords"]["questions"], 200)
        self.assertEqual(slices["memory", "covered"]["questions"], 100)
        self.assertEqual(slices["near_duplicates", "removed"]["questions"], 398)
        self.assertNotIn("p_value", slices["query_style", "keywords"])
        self.assertIn("탐색용", render_report(self._compare()))

    def test_the_best_possible_choice_uses_the_rejected_candidates(self) -> None:
        for item in self.rankings[0]["rows"][200:]:
            item["candidate_chunk_ids"] = [[f"{item['sample_id']}-answer"]]

        self.assertAlmostEqual(self._compare()["comparisons"][0]["best_choice"], (200 + 150) / 400)

    def test_writes_both_reports_from_files(self) -> None:
        criteria = self.root / "criteria.yaml"
        criteria.write_text(yaml.safe_dump(self.criteria, allow_unicode=True), encoding="utf-8")
        paths = []
        for ranking in self.rankings:
            paths.append(self.root / f"{ranking['experiment_key']}.json")
            paths[-1].write_text(json.dumps(ranking), encoding="utf-8")

        written = run_condition_comparison(
            criteria_path=criteria, rankings_paths=paths, labels_paths=[], output_dir=self.root / "out")

        self.assertEqual(json.loads(Path(written["json"]).read_text(encoding="utf-8"))["split"], "test")
        self.assertIn("| main |", Path(written["markdown"]).read_text(encoding="utf-8"))
        self.assertEqual(written["verdicts"], {"main": "효과 있음"})

    def _compare(self) -> dict:
        return compare_conditions(self.criteria, self.sets, self.rankings)


if __name__ == "__main__":
    unittest.main()
