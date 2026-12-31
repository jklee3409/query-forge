from __future__ import annotations

import math
import unittest

from pipeline.eval.graded_metrics import score
from pipeline.eval.question_set import Passage, Question

from .test_question_set import passage


def asked(*passages: dict, not_relevant: tuple[str, ...] = ()) -> Question:
    return Question("q", "dev", "질문", tuple(Passage.read(item) for item in passages), {}, frozenset(not_relevant))


class GradedMetricsTest(unittest.TestCase):
    def test_success_needs_an_answer_in_the_first_five(self) -> None:
        question = asked(passage("full", 2), passage("part", 1))

        self.assertEqual(score(question, ["x", "full"])["success@5"], 1.0)
        self.assertEqual(score(question, ["a", "b", "c", "d", "e", "full"])["success@5"], 0.0)
        self.assertEqual(score(question, ["part"])["success@5"], 0.0)

    def test_several_answers_do_not_lower_success(self) -> None:
        question = asked(*(passage(f"c{index}", 2) for index in range(8)))

        self.assertEqual(score(question, ["c3"])["success@5"], 1.0)

    def test_a_question_with_only_partial_answers_can_succeed(self) -> None:
        self.assertEqual(score(asked(passage("p1", 1), passage("p2", 1)), ["p2"])["success@5"], 1.0)

    def test_reciprocal_rank_uses_the_first_answer(self) -> None:
        question = asked(passage("full", 2), passage("part", 1))

        self.assertEqual(score(question, ["part", "x", "x2", "full"])["mrr@10"], 0.25)
        self.assertEqual(score(question, [*(f"x{i}" for i in range(10)), "full"])["mrr@10"], 0.0)

    def test_ndcg_uses_both_grades(self) -> None:
        question = asked(passage("full", 2), passage("part", 1))
        ideal = 2 + 1 / math.log2(3)

        self.assertEqual(score(question, ["full", "part"])["ndcg@10"], 1.0)
        self.assertAlmostEqual(score(question, ["part", "full"])["ndcg@10"], (1 + 2 / math.log2(3)) / ideal)
        self.assertAlmostEqual(score(question, ["full"])["ndcg@10"], 2 / ideal)

    def test_copies_of_one_quote_count_once(self) -> None:
        copies = asked(*(passage(f"copy{index}", 2, quote="the same words") for index in range(4)))
        single = asked(passage("copy0", 2, quote="the same words"))

        # Finding one copy is a full answer, and finding all four is not a better one.
        self.assertEqual(score(copies, ["copy2"]), score(single, ["copy0"]))
        self.assertEqual(score(copies, ["copy2", "copy0", "copy1", "copy3"])["ndcg@10"], 1.0)

    def test_a_copy_takes_a_rank_from_the_next_passage(self) -> None:
        question = asked(passage("a1", 2, quote="A"), passage("a2", 2, quote="A"), passage("b", 1, quote="B"))

        self.assertGreater(score(question, ["a1", "b", "a2"])["ndcg@10"], score(question, ["a1", "a2", "b"])["ndcg@10"])
        self.assertEqual(score(question, ["a1", "b", "a2"])["ndcg@10"], 1.0)

    def test_a_chunk_with_two_quotes_earns_both(self) -> None:
        question = asked(
            passage("both", 2, quote="A"), passage("both", 1, quote="B"), passage("a", 2, quote="A"), passage("b", 1, quote="B"))

        self.assertEqual(score(question, ["both"])["ndcg@10"], 1.0)
        self.assertLess(score(question, ["a", "b"])["ndcg@10"], 1.0)

    def test_reports_how_much_of_the_top_five_was_judged(self) -> None:
        question = asked(passage("full", 2), not_relevant=("bad",))

        self.assertEqual(score(question, ["full", "bad", "x", "y"])["judged@5"], 0.5)
        self.assertEqual(score(question, [])["judged@5"], 1.0)


if __name__ == "__main__":
    unittest.main()
