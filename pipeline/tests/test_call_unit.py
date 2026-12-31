from __future__ import annotations

import unittest

from pipeline.common.call_unit import load_call_unit, match_by_number


class CallUnitTests(unittest.TestCase):
    def test_one_call_per_query_is_the_default(self) -> None:
        self.assertEqual(load_call_unit({}), "query")
        self.assertEqual(load_call_unit({"llm_call_unit": "Chunk"}), "chunk")
        with self.assertRaisesRegex(ValueError, "llm_call_unit"):
            load_call_unit({"llm_call_unit": "document"})

    def test_answers_are_matched_by_number_and_not_by_order(self) -> None:
        matched = match_by_number([{"no": 2, "q": "b"}, {"no": 1, "q": "a"}], 2)
        self.assertEqual([matched[number]["q"] for number in (1, 2)], ["a", "b"])

    def test_an_answer_that_does_not_fit_the_questions_is_refused(self) -> None:
        for items, message in (
            ([{"no": 1}], "missing"),
            ([{"no": 1}, {"no": 1}], "twice"),
            ([{"no": 1}, {"no": 3}], "unknown"),
            ([{"no": 1}, {"no": "2"}], "unknown"),
            ([{"no": 1}, "text"], "unknown"),
            (None, "missing"),
        ):
            with self.subTest(items=items), self.assertRaisesRegex(ValueError, message):
                match_by_number(items, 2)


if __name__ == "__main__":
    unittest.main()
