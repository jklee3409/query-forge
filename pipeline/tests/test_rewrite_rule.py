from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from pipeline.eval import answer_eval, retrieval_eval
from pipeline.eval.java_retrieval_client import (
    JavaRetrievalClientError,
    JavaRetrievalEvalClient,
    java_retrieval_settings_from_config,
)
from pipeline.eval.retrieval_context import RetrievalContextError
from pipeline.eval.rewrite_rule import resolve_rewrite_rule

from .test_java_retrieval_client import _evaluate_java_row, _FakeResponse, _sample


DOMAIN_ID = "11111111-1111-1111-1111-111111111111"
RUN_ID = "33333333-3333-3333-3333-333333333333"
SHARED = {"name": "confidence_delta", "version": 1, "threshold": 0.05}


class _Session:
    """Answers like the Java backend: a rewrite mode reports the rule that decided."""

    def __init__(self, rule: dict | None = SHARED) -> None:
        self.rule = rule
        self.calls: list[dict] = []

    def post(self, url: str, *, json: dict, headers: dict, timeout: float) -> _FakeResponse:
        self.calls.append(json)
        mode = json["forcedMode"]
        return _FakeResponse(status_code=200, body={
            "forcedMode": mode,
            "selectedMode": mode,
            "finalQuery": json["query"],
            "retrievedChunkIds": ["chunk-1"],
            "retrievedDocs": [{"chunkId": "chunk-1", "documentId": "doc-1", "score": 0.5}],
            "rewriteRule": None if mode == "raw_only" else self.rule,
        })


def _config(**overrides):
    raw = {
        "java_backend_domain_id": DOMAIN_ID,
        "retrieval_modes": ["raw_only", "selective_rewrite"],
        "run_discipline": "exploratory",
        "source_gating_batch_id": RUN_ID,
        **overrides,
    }
    return SimpleNamespace(
        raw=raw, retrieval_top_k=10, rerank_top_n=5, rewrite_threshold=0.05,
        experiment_key="exploratory", category="test", description="",
        config_path=Path("exploratory.yaml"), config_hash="fixture",
        retriever_config=SimpleNamespace(to_metadata=dict),
    )


class RewriteRuleTests(unittest.TestCase):
    def test_new_evaluations_use_the_rule_of_the_chat(self) -> None:
        for raw in ({}, {"rewrite_rule": None}, {"retrieval_eval_backend": "java", "rewrite_rule": "confidence_delta"}):
            with self.subTest(raw=raw):
                self.assertEqual(resolve_rewrite_rule(raw), "confidence_delta")

    def test_old_rules_run_only_when_the_config_names_them(self) -> None:
        self.assertEqual(resolve_rewrite_rule({"rewrite_rule": "legacy_best_candidate"}), "legacy_best_candidate")
        self.assertEqual(
            resolve_rewrite_rule({"retrieval_eval_backend": "legacy", "rewrite_rule": "legacy_python_score"}),
            "legacy_python_score",
        )
        for raw in (
            {"retrieval_eval_backend": "legacy"},
            {"retrieval_eval_backend": "legacy", "rewrite_rule": "confidence_delta"},
            {"rewrite_rule": "legacy_python_score"},
            {"rewrite_rule": "legacy_best_candidate", "eval_policy_version": 2},
            {"rewrite_rule": "typo"},
        ):
            with self.subTest(raw=raw), self.assertRaisesRegex(ValueError, "rewrite_rule"):
                resolve_rewrite_rule(raw)

    def test_a_run_with_the_python_rule_stops_before_the_database(self) -> None:
        config = _config(retrieval_eval_backend="legacy")
        for module, run in (
            (retrieval_eval, retrieval_eval.run_retrieval_eval),
            (answer_eval, answer_eval.run_answer_eval),
        ):
            with self.subTest(module=module.__name__), \
                    patch.object(module, "load_experiment_config", return_value=config), \
                    patch.object(module, "connect") as connect, \
                    self.assertRaisesRegex(ValueError, "legacy_python_score"):
                run(experiment="fixture")
            connect.assert_not_called()

    def test_a_row_keeps_the_rule_that_java_reports(self) -> None:
        config = _config()
        settings = java_retrieval_settings_from_config(config.raw)

        _, rewritten, _ = _evaluate_java_row("selective_rewrite", config, settings, _Session())
        _, raw, _ = _evaluate_java_row("raw_only", config, settings, _Session())

        self.assertEqual(rewritten["rewrite_rule"], SHARED)
        self.assertIsNone(raw["rewrite_rule"])

    def test_a_row_without_the_requested_rule_is_not_scored(self) -> None:
        config = _config(rewrite_rule="confidence_delta")
        settings = java_retrieval_settings_from_config(config.raw)
        for rule in (None, {"name": "legacy_best_candidate", "version": 1, "threshold": None}):
            with self.subTest(rule=rule), self.assertRaises(JavaRetrievalClientError) as rejected:
                _evaluate_java_row("selective_rewrite", config, settings, _Session(rule))
            self.assertEqual(rejected.exception.code, "rewrite_rule_mismatch")

    def test_the_old_java_rule_is_sent_and_recorded(self) -> None:
        config = _config(rewrite_rule="legacy_best_candidate")
        rule = {"name": "legacy_best_candidate", "version": 1, "threshold": None}
        session = _Session(rule)

        _, info, _ = _evaluate_java_row(
            "selective_rewrite", config, java_retrieval_settings_from_config(config.raw), session,
        )

        self.assertEqual(session.calls[0]["runtimeConfig"]["rewrite_rule"], "legacy_best_candidate")
        self.assertEqual(info["rewrite_rule"], rule)

    def test_answers_reuse_the_search_results_and_the_rule_of_an_exploratory_run(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            config = _config()
            recorder = MagicMock()
            recorder.return_value.start_run.return_value.experiment_run_id = RUN_ID
            with patch.object(retrieval_eval, "load_experiment_config", return_value=config), \
                    patch.object(retrieval_eval, "connect", return_value=MagicMock()), \
                    patch.object(retrieval_eval, "ExperimentRunRecorder", recorder), \
                    patch.object(retrieval_eval, "load_eval_samples", return_value=[_sample()]), \
                    patch.object(retrieval_eval, "load_chunk_items", return_value=[]), \
                    patch.object(retrieval_eval, "load_memory_items", return_value=[]), \
                    patch.object(retrieval_eval, "runtime_retriever_metadata", return_value={}), \
                    patch.object(retrieval_eval, "_precompute_raw_retrieval", return_value=({}, [])):
                summary = retrieval_eval.run_retrieval_eval(
                    experiment="fixture", output_root=root, docs_root=root,
                    java_client=JavaRetrievalEvalClient("http://java", session=_Session()),
                )
            self.assertEqual(summary["rewrite_rule"], SHARED)
            self.assertEqual(summary["config_hash"], "fixture")
            self.assertNotIn("eval_policy_version", summary)
            self.assertTrue(Path(summary["java_retrieval_context_path"]).is_file())
            cases = json.loads((root / "rewrite_cases_exploratory.json").read_text(encoding="utf-8"))
            self.assertEqual([row["rewrite_rule"] for row in cases], [None, SHARED])

            connection = MagicMock()
            cursor = connection.cursor.return_value.__enter__.return_value
            cursor.fetchone.return_value = {"ok": 1}
            cursor.fetchall.return_value = [
                {"chunk_id": "chunk-1", "document_id": "doc-1", "chunk_text": "FilterChainProxy runs first."},
            ]
            with patch.object(answer_eval, "load_experiment_config", return_value=config), \
                    patch.object(answer_eval, "connect", return_value=connection), \
                    patch.object(answer_eval, "ExperimentRunRecorder", recorder), \
                    patch.object(answer_eval, "load_eval_samples", return_value=[_sample()]), \
                    patch.object(answer_eval, "run_selective_rewrite") as python_rule, \
                    patch.object(answer_eval, "_resolve_raw_retrieval_cache") as python_search:
                answers = answer_eval.run_answer_eval(
                    experiment="fixture", output_root=root, docs_root=root, retrieval_run_id=RUN_ID,
                )
            python_rule.assert_not_called()
            python_search.assert_not_called()
            self.assertEqual(answers["retrieval_mode"], "selective_rewrite")
            self.assertEqual(answers["rewrite_rule"], SHARED)
            self.assertEqual(answers["summary"]["context_recall"], 1.0)

    def test_answers_need_the_retrieval_run(self) -> None:
        with patch.object(answer_eval, "load_experiment_config", return_value=_config()), \
                patch.object(answer_eval, "connect") as connect, \
                self.assertRaisesRegex(RetrievalContextError, "--retrieval-run-id"):
            answer_eval.run_answer_eval(experiment="fixture")
        connect.assert_not_called()


if __name__ == "__main__":
    unittest.main()
