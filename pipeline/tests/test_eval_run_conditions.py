from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from pipeline.eval import retrieval_eval
from pipeline.eval.java_retrieval_client import JavaRetrievalEvalClient, java_retrieval_settings_from_config

from .test_java_retrieval_client import _condition, _evaluate_java_row, _FakeResponse, _rewrite_rule, _sample


ID = "11111111-1111-1111-1111-111111111111"


class _Backend:
    """Finds the expected chunk only for the original question, and adopts every rewrite."""

    def __init__(self, **condition) -> None:
        self.condition = condition
        self.calls: list[dict] = []

    def post(self, url: str, *, json: dict, headers: dict, timeout: float) -> _FakeResponse:
        self.calls.append(json)
        mode = json["forcedMode"]
        raw = mode == "raw_only"
        chunks = ["chunk-1"] if raw else ["other"]
        runtime = json["runtimeConfig"]
        memory = [] if raw or runtime.get("rewrite_memory_enabled") is False else [ID]
        trace = {
            "evalPolicyVersion": 2,
            "rewriteApplied": not raw,
            "decisionReason": "raw_only" if raw else "delta_above_threshold",
            "rawConfidence": 0.4,
            "rawRetrievedChunkIds": ["chunk-1"],
            "rewriteCandidates": [] if raw else [
                {"query": "worse", "confidence": 0.5, "retrievedChunkIds": ["worse"]},
                {"query": "rewritten", "confidence": 0.7, "retrievedChunkIds": ["other"]},
            ],
            "generation": None if raw else {"attempted": True, "succeeded": True, "heuristicFallback": False},
            "snapshot": {"sourceGatingBatchIds": memory, "sourceGatingRunIds": memory},
        }
        return _FakeResponse(status_code=200, body={
            "forcedMode": mode,
            "selectedMode": mode,
            "finalQuery": json["query"] if raw else "rewritten",
            "retrievedChunkIds": chunks,
            "retrievedDocs": [{"chunkId": chunk, "documentId": chunk, "score": 0.5} for chunk in chunks],
            "llmCallCount": {"rewriteCalls": 0 if raw else 1, "totalCalls": 0 if raw else 1},
            "rewriteRule": _rewrite_rule(mode),
            "condition": {**_condition(mode, runtime), **self.condition},
            "trace": {"retrievalTrace": trace} if json["includeTrace"] else None,
        })


def _config(modes: list[str], **overrides):
    raw = {
        "java_backend_domain_id": ID,
        "retrieval_modes": modes,
        "run_discipline": "exploratory",
        "mode": modes[-1],
        "forced_retrieval_mode": modes[-1],
        "source_gating_batch_id": ID,
        "source_gating_run_id": ID,
        "rewrite_anchor_injection_enabled": False,
        **overrides,
    }
    return SimpleNamespace(
        raw=raw, retrieval_top_k=10, experiment_key="conditions", category="test", description="",
        config_path=Path("conditions.yaml"), config_hash="fixture",
        retriever_config=SimpleNamespace(to_metadata=dict),
    )


OFFICIAL = {"run_discipline": "official", "eval_policy_version": 2, "answer_eval_mode": "raw_only"}
ALL_CONDITIONS = ["raw_only", "rewrite_without_memory", "selective_rewrite", "anchor_aware_rewrite"]


class EvalRunConditionTests(unittest.TestCase):
    def test_each_row_asks_java_for_its_own_condition(self) -> None:
        for official in ({}, OFFICIAL):
            with self.subTest(official=bool(official)):
                backend = _Backend()
                summary, _ = self._run(_config(ALL_CONDITIONS, **official), backend)

                self.assertEqual(
                    [(call["forcedMode"], call["runtimeConfig"]["mode"],
                      call["runtimeConfig"].get("rewrite_memory_enabled", True)) for call in backend.calls],
                    [("raw_only", "raw_only", True), ("selective_rewrite", "selective_rewrite", False),
                     ("selective_rewrite", "selective_rewrite", True),
                     ("anchor_aware_rewrite", "anchor_aware_rewrite", True)],
                )
                conditions = summary["conditions"]
                self.assertEqual(
                    {mode: [(item["rewrite"], item["memory"], item["anchors"], item["sample_count"]) for item in found]
                     for mode, found in conditions.items()},
                    {"raw_only": [(False, False, False, 1)], "rewrite_without_memory": [(True, False, False, 1)],
                     "selective_rewrite": [(True, True, False, 1)], "anchor_aware_rewrite": [(True, True, True, 1)]},
                )
                self.assertEqual(conditions["selective_rewrite"][0]["embeddingModel"], "e5")
                self.assertEqual(conditions["selective_rewrite"][0]["rewriteModel"], "gemini:flash")

    def test_a_row_keeps_what_java_did_and_the_results_that_were_not_adopted(self) -> None:
        _, rows = self._run(_config(["raw_only", "selective_rewrite"]), _Backend())
        raw, rewrite = rows

        self.assertFalse(raw["rewrite_applied"])
        self.assertTrue(rewrite["rewrite_applied"])
        self.assertEqual(rewrite["condition"]["memoryCount"], 3)
        self.assertEqual((rewrite["raw_confidence"], rewrite["best_candidate_confidence"]), (0.4, 0.7))
        self.assertAlmostEqual(rewrite["confidence_delta"], 0.3)
        self.assertEqual(rewrite["raw_retrieved_chunk_ids"], ["chunk-1"])
        self.assertEqual([item["retrievedChunkIds"] for item in rewrite["rewrite_candidates"]], [["worse"], ["other"]])
        self.assertEqual(rewrite["selected_rewrite"]["query"], "rewritten")
        self.assertTrue(rewrite["rewrite_llm_succeeded"])

    def test_the_baseline_is_the_java_search_even_without_a_raw_row(self) -> None:
        backend = _Backend()
        summary, rows = self._run(_config(["selective_rewrite"]), backend)

        self.assertEqual([call["forcedMode"] for call in backend.calls], ["selective_rewrite", "raw_only"])
        self.assertEqual([row["mode"] for row in rows], ["selective_rewrite"])
        self.assertEqual((rows[0]["raw_mrr"], rows[0]["raw_rank"]), (1.0, 1))
        self.assertEqual(summary["summary"][0]["rewrite_gain_mrr"], -1.0)
        self.assertEqual(list(summary["conditions"]), ["selective_rewrite"])

    def test_a_row_that_ran_under_another_condition_is_not_scored(self) -> None:
        for mode, reported in (
            ("raw_only", {"rewrite": True}),
            ("rewrite_without_memory", {"memory": True}),
            ("selective_rewrite", {"anchors": True}),
            ("anchor_aware_rewrite", {"anchors": False}),
        ):
            with self.subTest(mode=mode):
                config = _config([mode])
                with self.assertRaises(retrieval_eval.JavaRetrievalClientError) as rejected:
                    _evaluate_java_row(mode, config, java_retrieval_settings_from_config(config.raw), _Backend(**reported))
                self.assertEqual(rejected.exception.code, "eval_condition_mismatch")

    def test_a_run_that_cannot_tell_its_rows_apart_stops_before_the_database(self) -> None:
        for modes, overrides, message in (
            (["selective_rewrite", "anchor_aware_rewrite"], {"rewrite_anchor_injection_enabled": True}, "same condition"),
            (["raw_only", "selective_rewrite"], {"java_forced_mode": "raw_only"}, "java_forced_mode"),
            (["raw_only", "raw_only"], {}, "more than once"),
            (["raw_only", "selective_rewrit"], {}, "selective_rewrit"),
            (["rewrite_without_memory"], {"rewrite_rule": "legacy_best_candidate"}, "legacy_best_candidate"),
        ):
            with self.subTest(modes=modes), \
                    patch.object(retrieval_eval, "load_experiment_config", return_value=_config(modes, **overrides)), \
                    patch.object(retrieval_eval, "connect") as connect, \
                    self.assertRaisesRegex((ValueError, RuntimeError), message):
                retrieval_eval.run_retrieval_eval(experiment="conditions")
            connect.assert_not_called()

    def test_a_registered_question_set_keeps_the_full_ranking_of_every_row(self) -> None:
        dataset = {"key": "docs", "version": "v1", "file_sha256": "abc"}
        with patch.object(retrieval_eval, "registered_question_set", return_value=dataset), \
                patch.object(retrieval_eval, "memory_covered_samples", return_value=["sample-1"]):
            summary, _ = self._run(_config(["raw_only", "selective_rewrite"]), _Backend(), files="eval_rankings_*.json")

        written = self.files[0]
        self.assertEqual((written["dataset"], written["split"], written["depth"]), (dataset, "dev", 10))
        self.assertEqual(written["memory_covered"], ["sample-1"])
        raw, rewrite = written["rows"]
        self.assertEqual((raw["mode"], raw["chunk_ids"], raw["candidate_chunk_ids"]), ("raw_only", ["chunk-1"], []))
        self.assertEqual((rewrite["chunk_ids"], rewrite["candidate_chunk_ids"]), (["other"], [["worse"], ["other"]]))
        self.assertEqual((rewrite["rewrite_applied"], rewrite["rewrite_failed"], rewrite["llm_calls"]), (True, False, 1))
        self.assertEqual(rewrite["condition"]["embeddingModel"], "e5")
        self.assertIn("eval_rankings_conditions_", summary["rankings_path"])

    def test_other_datasets_write_no_rankings(self) -> None:
        summary, _ = self._run(_config(["raw_only"]), _Backend(), files="eval_rankings_*.json")

        self.assertEqual(self.files, [])
        self.assertIsNone(summary["rankings_path"])

    def test_the_test_split_is_refused_before_the_first_search(self) -> None:
        backend = _Backend()
        with self.assertRaisesRegex(ValueError, "registered"):
            self._run(_config(["raw_only"]), backend, split="test")
        self.assertEqual(backend.calls, [])

    def _run(self, config, backend: _Backend, files: str = "none", **options) -> tuple[dict, list[dict]]:
        config.raw["eval_concurrency"] = 1
        recorder = MagicMock()
        recorder.return_value.start_run.return_value.experiment_run_id = ID
        with tempfile.TemporaryDirectory() as temporary, \
                patch.object(retrieval_eval, "load_experiment_config", return_value=config), \
                patch.object(retrieval_eval, "connect", return_value=MagicMock()), \
                patch.object(retrieval_eval, "ExperimentRunRecorder", recorder), \
                patch.object(retrieval_eval, "load_eval_samples", return_value=[_sample()]), \
                patch.object(retrieval_eval, "_precompute_raw_retrieval", side_effect=AssertionError("Python search")):
            root = Path(temporary)
            summary = retrieval_eval.run_retrieval_eval(
                experiment="conditions", output_root=root, docs_root=root,
                java_client=JavaRetrievalEvalClient("http://java", session=backend), **options,
            )
            rows = json.loads((root / "rewrite_cases_conditions.json").read_text(encoding="utf-8"))
            self.files = [json.loads(path.read_text(encoding="utf-8")) for path in root.glob(files)]
        return summary, rows


if __name__ == "__main__":
    unittest.main()
