from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import yaml

from pipeline.eval.split_guard import finish_test_run, start_test_run


DATASET = {"key": "docs", "version": "v1", "file_sha256": "abc"}
CONFIG = SimpleNamespace(experiment_key="final", config_hash="hash")


class SplitGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.log = Path(directory.name) / "test_split_runs.jsonl"
        self.criteria = Path(directory.name) / "criteria.yaml"
        self._write_criteria("confirmed")

    def test_needs_confirmed_criteria_that_name_the_questions(self) -> None:
        with self.assertRaisesRegex(ValueError, "--criteria"):
            self._start(criteria_path=None)
        self._write_criteria("draft")
        with self.assertRaisesRegex(ValueError, "draft"):
            self._start()
        self._write_criteria("confirmed", file_sha256="other")
        with self.assertRaisesRegex(ValueError, "docs"):
            self._start()
        self.assertFalse(self.log.exists())

    def test_needs_a_registered_question_set(self) -> None:
        with self.assertRaisesRegex(ValueError, "registered"):
            self._start(dataset=None)

    def test_records_who_ran_what_before_the_first_search(self) -> None:
        record = self._start()

        self.assertEqual(self._log(), [record])
        self.assertEqual(
            (record["status"], record["experiment_key"], record["config_hash"], record["dataset"]),
            ("started", "final", "hash", DATASET))
        self.assertTrue(record["by"] and record["at"] and record["criteria_sha256"])

        finish_test_run(record, experiment_run_id="run-1", log_path=self.log)
        self.assertEqual([item["status"] for item in self._log()], ["started", "completed"])
        self.assertEqual(self._log()[1]["experiment_run_id"], "run-1")

    def test_a_second_run_needs_a_reason_that_stays_in_the_record(self) -> None:
        finish_test_run(self._start(), experiment_run_id="run-1", log_path=self.log)

        with self.assertRaisesRegex(ValueError, "already"):
            self._start()
        self.assertEqual(self._start(repeat_reason="서버가 꺼짐")["repeat_reason"], "서버가 꺼짐")

    def test_a_run_that_stopped_before_its_results_can_start_again(self) -> None:
        self._start()
        self._start()

        self.assertEqual([item["status"] for item in self._log()], ["started", "started"])

    def _start(self, **changed) -> dict:
        return start_test_run(**{
            "dataset": DATASET, "config": CONFIG, "criteria_path": self.criteria, "repeat_reason": None,
            "log_path": self.log, **changed,
        })

    def _write_criteria(self, status: str, file_sha256: str = "abc") -> None:
        self.criteria.write_text(yaml.safe_dump({
            "version": 1, "status": status, "question_sets": [{"manifest": "docs.manifest.json", "file_sha256": file_sha256}],
        }), encoding="utf-8")

    def _log(self) -> list[dict]:
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines()]


if __name__ == "__main__":
    unittest.main()
