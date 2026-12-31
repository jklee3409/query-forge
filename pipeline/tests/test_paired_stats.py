from __future__ import annotations

import unittest

import numpy as np

from pipeline.eval.paired_stats import Stratum, clusters, holm, mcnemar_exact, paired_difference


class PairedStatsTest(unittest.TestCase):
    def test_questions_that_share_a_document_directly_or_through_another_are_one_cluster(self) -> None:
        found = clusters({"q1": {"a"}, "q2": {"a", "b"}, "q3": {"b"}, "q4": {"c"}})

        self.assertEqual(found["q1"], found["q3"])
        self.assertNotEqual(found["q1"], found["q4"])

    def test_mcnemar_matches_a_hand_calculation(self) -> None:
        # 8 better, 2 worse: 2 * (C(10,0) + C(10,1) + C(10,2)) / 2**10 = 112 / 1024
        self.assertAlmostEqual(mcnemar_exact(8, 2), 112 / 1024)
        self.assertEqual(mcnemar_exact(3, 3), 1.0)
        self.assertEqual(mcnemar_exact(0, 0), 1.0)

    def test_holm_matches_a_hand_calculation(self) -> None:
        for given, expected in (([0.01, 0.04], [0.02, 0.04]), ([0.04, 0.03], [0.06, 0.06]), ([0.9], [0.9])):
            for value, wanted in zip(holm(given), expected, strict=True):
                self.assertAlmostEqual(value, wanted)

    def test_permutation_test_matches_every_sign_pattern(self) -> None:
        # Five questions that all improve: only 2 of the 32 sign patterns are as extreme.
        result = paired_difference([Stratum([0.0] * 5, [1.0] * 5, list(range(5)))], resamples=20000, seed=1)

        self.assertEqual(result["difference"], 1.0)
        self.assertAlmostEqual(result["p_value"], 2 / 32, delta=0.006)

    def test_interval_matches_the_textbook_formula_for_independent_questions(self) -> None:
        before = [0.0] * 60 + [1.0] * 30 + [0.0] * 210
        after = [1.0] * 60 + [0.0] * 30 + [0.0] * 210
        difference = np.array(after) - np.array(before)
        margin = 1.96 * difference.std() / np.sqrt(300)

        result = paired_difference([Stratum(before, after, list(range(300)))], resamples=10000, seed=1)

        self.assertAlmostEqual(result["difference"], 0.1)
        self.assertAlmostEqual(result["low"], 0.1 - margin, delta=0.004)
        self.assertAlmostEqual(result["high"], 0.1 + margin, delta=0.004)

    def test_questions_that_always_move_together_widen_the_interval(self) -> None:
        before = [0.0] * 200
        after = [1.0, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0] * 25
        apart = paired_difference([Stratum(before, after, list(range(200)))], resamples=4000, seed=1)
        together = paired_difference([Stratum(before, after, [i // 4 for i in range(200)])], resamples=4000, seed=1)

        self.assertEqual(apart["difference"], together["difference"])
        self.assertAlmostEqual(
            (together["high"] - together["low"]) / (apart["high"] - apart["low"]), 2.0, delta=0.15)

    def test_same_seed_gives_the_same_numbers(self) -> None:
        strata = [Stratum([0.0, 1.0, 0.0, 0.0], [1.0, 1.0, 0.0, 1.0], [0, 1, 2, 3])]

        self.assertEqual(
            paired_difference(strata, resamples=500, seed=7), paired_difference(strata, resamples=500, seed=7))

    def test_no_difference_is_reported_as_one_about_five_percent_of_the_time(self) -> None:
        rng = np.random.default_rng(20261231)
        runs, outside, small_p = 500, 0, 0
        for _ in range(runs):
            strata = []
            for _ in range(2):
                # 220 documents for 300 questions, and answers that partly depend on the document.
                document = np.sort(np.concatenate([np.arange(220), rng.integers(0, 220, 80)]))
                moved = np.repeat(rng.random(220) < 0.15, np.bincount(document, minlength=220))
                direction = np.repeat(rng.integers(0, 2, 220), np.bincount(document, minlength=220))
                before = np.where(moved, direction, 1).astype(float)
                after = np.where(moved, 1 - direction, 1).astype(float)
                strata.append(Stratum(before, after, document))
            result = paired_difference(strata, resamples=400, seed=int(rng.integers(1 << 31)))
            outside += result["low"] > 0 or result["high"] < 0
            small_p += result["p_value"] < 0.05

        self.assertTrue(0.03 <= outside / runs <= 0.08, outside / runs)
        self.assertTrue(0.03 <= small_p / runs <= 0.08, small_p / runs)


if __name__ == "__main__":
    unittest.main()
