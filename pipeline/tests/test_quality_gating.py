from __future__ import annotations

import json
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from pipeline.gating.quality_gating import (
    AcceptedQueries,
    ChunkItem,
    RawQueryRow,
    _llm_pass,
    _llm_self_eval_group,
    _load_accepted_of_domain,
    _load_chunk_items,
    _load_raw_queries,
    _pending_raw_queries,
    _resolve_generation_batch_ids,
    _resolve_generation_run_ids,
    _retrieval_utility,
    _rule_pass,
    _self_eval_min_scores,
    _utility_domain_id,
)


class _FakeCursor:
    def __init__(self) -> None:
        self.sql = ""
        self.parameters = None

    def __enter__(self) -> "_FakeCursor":
        return self

    def __exit__(self, exc_type, exc, traceback) -> None:  # noqa: ANN001
        return None

    def execute(self, sql, parameters) -> None:  # noqa: ANN001
        self.sql = sql
        self.parameters = parameters

    def fetchall(self) -> list[dict[str, object]]:
        return []


class _FakeConnection:
    def __init__(self) -> None:
        self.cursor_instance = _FakeCursor()

    def cursor(self) -> _FakeCursor:
        return self.cursor_instance


def _row(query_id: str) -> RawQueryRow:
    return RawQueryRow(
        synthetic_query_id=query_id,
        chunk_id_source="chunk-1",
        target_doc_id="doc-1",
        target_chunk_ids=["chunk-1"],
        answerability_type="single",
        query_text="query",
        query_language="ko",
        language_profile="ko",
        query_type="definition",
        generation_strategy="B",
        source_summary="",
        metadata={},
    )


def _chunk_item() -> ChunkItem:
    return ChunkItem("chunk-1", "doc-1", "Title", "Text of the chunk.", [])


def _grade(number: int, *, duplicate_of: int = 0, **scores: int) -> dict[str, object]:
    return {
        "no": number,
        "answer_quote": "Text",
        "problems": [],
        "scores": {"grounded": 5, "answerable": 5, "user_like": 5, "naturalness": 5, "copy_control": 5, **scores},
        "duplicate_of": duplicate_of,
    }


class QualityGatingConfigTests(unittest.TestCase):
    def test_requires_explicit_source_generation_identity(self) -> None:
        with self.assertRaisesRegex(ValueError, "source_generation_batch_ids"):
            _resolve_generation_run_ids({})

    def test_batch_identity_satisfies_required_source_identity(self) -> None:
        resolved = _resolve_generation_run_ids({"source_generation_batch_ids": ["batch-a"]})
        self.assertEqual(resolved, [])

    def test_accepts_source_generation_run_ids_list(self) -> None:
        resolved = _resolve_generation_run_ids(
            {
                "source_generation_run_ids": [
                    "run-a",
                    " run-b ",
                    "",
                    "run-a",
                ]
            }
        )
        self.assertEqual(resolved, ["run-a", "run-b"])

    def test_falls_back_to_single_source_generation_run_id(self) -> None:
        resolved = _resolve_generation_run_ids({"source_generation_run_id": " run-single "})
        self.assertEqual(resolved, ["run-single"])

    def test_list_has_priority_over_single_value(self) -> None:
        resolved = _resolve_generation_run_ids(
            {
                "source_generation_run_ids": ["run-list"],
                "source_generation_run_id": "run-single",
            }
        )
        self.assertEqual(resolved, ["run-list"])

    def test_accepts_source_generation_batch_ids_list(self) -> None:
        resolved = _resolve_generation_batch_ids(
            {
                "source_generation_batch_ids": [
                    "batch-a",
                    " batch-b ",
                    "",
                    "batch-a",
                ]
            }
        )
        self.assertEqual(resolved, ["batch-a", "batch-b"])

    def test_falls_back_to_single_source_generation_batch_id(self) -> None:
        resolved = _resolve_generation_batch_ids({"source_generation_batch_id": " batch-single "})
        self.assertEqual(resolved, ["batch-single"])

    def test_raw_query_loading_prefers_batch_identity_over_run_identity(self) -> None:
        connection = _FakeConnection()

        _load_raw_queries(
            connection,
            strategies=["B"],
            generation_batch_ids=["batch-a"],
            generation_run_ids=["run-a"],
        )

        self.assertIn("generation_batch_id = ANY", connection.cursor_instance.sql)
        self.assertNotIn("experiment_run_id = ANY", connection.cursor_instance.sql)
        self.assertEqual(connection.cursor_instance.parameters, [["B"], ["batch-a"]])

    def test_utility_ranks_all_domains_unless_the_run_asks_for_its_own(self) -> None:
        self.assertIsNone(_utility_domain_id({"domain_id": "domain-1"}))
        self.assertEqual(
            _utility_domain_id({"utility_chunk_scope": "domain", "domain_id": "domain-1"}), "domain-1"
        )
        for raw_config in ({"utility_chunk_scope": "domain"}, {"utility_chunk_scope": "other", "domain_id": "d"}):
            with self.assertRaises(ValueError):
                _utility_domain_id(raw_config)

        connection = _FakeConnection()
        _load_chunk_items(connection, domain_id="domain-1")
        self.assertIn("c.domain_id = %(domain_id)s", connection.cursor_instance.sql)
        self.assertEqual(connection.cursor_instance.parameters, {"domain_id": "domain-1"})

    def test_raw_query_loading_uses_run_identity_without_batch_identity(self) -> None:
        connection = _FakeConnection()

        _load_raw_queries(
            connection,
            strategies=["B"],
            generation_batch_ids=[],
            generation_run_ids=["run-a"],
        )

        self.assertIn("experiment_run_id = ANY", connection.cursor_instance.sql)
        self.assertEqual(connection.cursor_instance.parameters, [["B"], ["run-a"]])

    def test_which_question_types_are_short_comes_from_the_run(self) -> None:
        query = _row("follow-up")
        query.query_type = "follow_up"
        query.query_text = "PUT 요청에서 tax 값이 기본값으로 덮어써지는데, 요청에 담지 않은 필드의 값은 그대로 두려면 어떻게 해야 하나요?"
        chunk = ChunkItem("chunk-1", "doc-1", "Body", "English text", [])
        raw = {"rule_max_len_short": 60, "rule_max_len_long": 100, "rule_max_tokens": 30, "rule_min_korean_ratio": 0.2}
        self.assertEqual(_rule_pass(query, chunk, SimpleNamespace(raw=raw)), (False, ["length_out_of_range"]))
        raw["rule_short_query_types"] = ["short_user"]
        self.assertEqual(_rule_pass(query, chunk, SimpleNamespace(raw=raw)), (True, []))
        query.query_type = "short_user"
        self.assertFalse(_rule_pass(query, chunk, SimpleNamespace(raw=raw))[0])

    def test_the_lowest_scores_that_pass_come_from_the_run(self) -> None:
        scores = {"grounded": 4, "answerable": 3, "user_like": 3, "naturalness": 3, "copy_control": 3}
        self.assertTrue(_llm_pass(scores, _self_eval_min_scores({})))
        strict = _self_eval_min_scores({"self_eval_min_scores": {"answerable": 4}})
        self.assertFalse(_llm_pass(scores, strict))
        self.assertTrue(_llm_pass({**scores, "answerable": 4}, strict))
        for wrong in ({"fluency": 4}, {"grounded": 6}, {"grounded": 0}):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(ValueError, "self_eval_min_scores"):
                _self_eval_min_scores({"self_eval_min_scores": wrong})

    def test_group_grades_are_matched_by_number(self) -> None:
        client = MagicMock()
        client.chat_json.return_value = {"results": [_grade(2, grounded=1), _grade(1, duplicate_of=2)]}
        grades = _llm_self_eval_group([_row("a"), _row("b")], _chunk_item(), client=client, prompt_text="prompt")
        self.assertEqual((grades["a"].scores["grounded"], grades["b"].scores["grounded"]), (5, 1))
        self.assertEqual((grades["a"].duplicate_of, grades["b"].duplicate_of), ("b", None))
        client.chat_json.assert_called_once()
        sent = json.loads(client.chat_json.call_args.kwargs["user_prompt"])
        self.assertEqual([question["no"] for question in sent["questions"]], [1, 2])

    def test_group_grades_that_do_not_fit_are_asked_once_more_and_then_dropped(self) -> None:
        good, part = {"results": [_grade(1), _grade(2)]}, {"results": [_grade(1)]}
        too_high = {"results": [_grade(1), _grade(2, grounded=7)]}
        for responses, expected in (([part, good], 2), ([too_high, good], 2), ([part, part], 0)):
            with self.subTest(responses=responses):
                client = MagicMock()
                client.chat_json.side_effect = responses
                grades = _llm_self_eval_group([_row("a"), _row("b")], _chunk_item(), client=client, prompt_text="prompt")
                self.assertEqual((len(grades), client.chat_json.call_count), (expected, 2))

    def test_the_second_of_two_equal_questions_is_a_duplicate(self) -> None:
        accepted = AcceptedQueries()
        first, second, third = _row("a"), _row("b"), _row("c")
        first.query_text, second.query_text, third.query_text = "Pod를 다시 띄우는 방법은?", "pod를  다시 띄우는 방법은?", "Pod 재시작"
        self.assertFalse(accepted.has_duplicate(first, {"c"}))
        accepted.add(first.chunk_id_source, first.target_doc_id, first.query_text, first.synthetic_query_id)
        self.assertTrue(accepted.has_duplicate(second, set()))
        self.assertFalse(accepted.has_duplicate(third, set()))
        # The grader named the other question. It counts in both directions, whichever comes first.
        self.assertTrue(accepted.has_duplicate(third, {"a"}))

    def test_earlier_questions_of_the_domain_count_only_when_the_run_asks_for_them(self) -> None:
        connection = _FakeConnection()
        self.assertEqual(_load_accepted_of_domain(connection, {}, strategies=["C"], gated_query_ids=["a"]), [])
        _load_accepted_of_domain(
            connection, {"dedup_scope": "domain", "domain_id": "domain"}, strategies=["C"], gated_query_ids=["a"]
        )
        self.assertIn("c.domain_id = %(domain_id)s::uuid", connection.cursor_instance.sql)
        # Gating the same generation batch again must not refuse its own questions.
        self.assertIn("r.synthetic_query_id <> ALL(%(gated_query_ids)s)", connection.cursor_instance.sql)
        self.assertEqual(connection.cursor_instance.parameters["gated_query_ids"], ["a"])
        with self.assertRaisesRegex(ValueError, "domain_id"):
            _load_accepted_of_domain(connection, {"dedup_scope": "domain"}, strategies=["C"], gated_query_ids=["a"])

        # Without a list all questions of the domain count. An empty list is not the same: none does.
        self.assertIsNone(connection.cursor_instance.parameters["batch_ids"])
        for batch_ids in ([], ["batch"]):
            _load_accepted_of_domain(
                connection,
                {"dedup_scope": "domain", "domain_id": "domain", "dedup_generation_batch_ids": batch_ids},
                strategies=["C"],
                gated_query_ids=["a"],
            )
            self.assertEqual(connection.cursor_instance.parameters["batch_ids"], batch_ids)

    def test_search_rank_is_kept_for_a_question_that_does_not_find_its_chunk(self) -> None:
        def chunk(number: int, document: str) -> ChunkItem:
            return ChunkItem(chunk_id=f"chunk-{number}", document_id=document, title="", chunk_text="", embedding=[])

        query = _row("a")
        ranked = [(chunk(number, query.target_doc_id if number == 3 else "other"), 0.5) for number in range(1, 21)]
        weights = {"target_top1": 1.0, "target_top3": 0.85, "target_top5": 0.7, "target_top10": 0.6, "outside_top5": 0.0}
        for target, score, rank in (("chunk-1", 1.0, 1), ("chunk-12", 0.0, 12), ("chunk-99", 0.0, None)):
            with self.subTest(target=target), patch("pipeline.gating.quality_gating._rank_chunks", return_value=ranked):
                query.target_chunk_ids = [target]
                utility, search_rank = _retrieval_utility(
                    query_embedding=[], query=query, chunks=[], utility_weights=weights, reranker=MagicMock(),
                    candidate_pool_k=20, retriever_config=MagicMock(rerank_enabled=False),
                )
                self.assertEqual((utility, search_rank["target"]), (score, rank))
                self.assertEqual((search_rank["same_document"], search_rank["searched"]), (3, 20))
                self.assertEqual(search_rank["top_chunk_ids"], [f"chunk-{number}" for number in range(1, 6)])

    def test_pending_queries_uses_last_processed_checkpoint_when_prefix_is_complete(self) -> None:
        pending = _pending_raw_queries(
            [_row("a"), _row("b"), _row("c")],
            processed_query_ids={"a", "b"},
            last_processed_query_id="b",
        )

        self.assertEqual([row.synthetic_query_id for row in pending], ["c"])

    def test_pending_queries_keeps_unprocessed_prefix_when_source_scope_expands(self) -> None:
        pending = _pending_raw_queries(
            [_row("old-a"), _row("old-b"), _row("last-retry-row")],
            processed_query_ids={"last-retry-row"},
            last_processed_query_id="last-retry-row",
        )

        self.assertEqual([row.synthetic_query_id for row in pending], ["old-a", "old-b"])


if __name__ == "__main__":
    unittest.main()
