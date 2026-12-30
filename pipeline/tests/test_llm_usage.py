from __future__ import annotations

import os
import unittest
from decimal import Decimal
from unittest.mock import MagicMock, patch

import psycopg

from pipeline.common.llm_usage import (
    JOB_ID_ENV,
    LIMIT_ENV,
    LlmCallBlockedError,
    LlmUsage,
    LlmUsageLedger,
    LlmUsagePolicy,
    ModelPrice,
    Reservation,
    estimate_tokens,
)


class LlmUsageTest(unittest.TestCase):
    def setUp(self) -> None:
        self.connection = MagicMock()
        self.cursor = self.connection.__enter__.return_value.cursor.return_value.__enter__.return_value
        self.cursor.fetchone.return_value = {"llm_usage_id": "usage-1"}

    def _ledger(self, *, limit: str | None = "1") -> LlmUsageLedger:
        policy = LlmUsagePolicy(
            daily_limit_usd=None if limit is None else Decimal(limit),
            timezone="Asia/Seoul",
            prices={"priced-model": ModelPrice(Decimal("1"), Decimal("2"))},
        )
        return LlmUsageLedger(connect=lambda: self.connection, load_policy=lambda: policy)

    def _reserve(self, ledger: LlmUsageLedger, model: str = "priced-model") -> Reservation:
        return ledger.reserve(
            purpose="generate_query", provider="openai", model=model, input_tokens=1_000, output_tokens=500
        )

    def test_repository_policy_has_a_limit_and_the_default_model_price(self) -> None:
        with patch.dict(os.environ, {LIMIT_ENV: ""}):
            policy = LlmUsagePolicy.load()

        self.assertEqual(policy.daily_limit_usd, Decimal("1.0"))
        self.assertIsNotNone(policy.price("models/Gemini-2.5-Flash-Lite"))
        self.assertIsNone(policy.price("unknown-model"))

    def test_environment_variable_replaces_the_limit(self) -> None:
        with patch.dict(os.environ, {LIMIT_ENV: "0.25"}):
            self.assertEqual(LlmUsagePolicy.load().daily_limit_usd, Decimal("0.25"))
        with patch.dict(os.environ, {LIMIT_ENV: "-1"}), self.assertRaises(ValueError):
            LlmUsagePolicy.load()

    def test_reads_tokens_of_both_providers_including_thinking_tokens(self) -> None:
        self.assertEqual(
            LlmUsage.from_response({"usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}}),
            LlmUsage(10, 4),
        )
        self.assertEqual(
            LlmUsage.from_response(
                {"usageMetadata": {"promptTokenCount": 10, "candidatesTokenCount": 4, "totalTokenCount": 20}}
            ),
            LlmUsage(10, 10),
        )
        for body in ({}, None, {"usage": None}, {"usageMetadata": {}}):
            self.assertIsNone(LlmUsage.from_response(body))

    def test_estimate_is_higher_for_korean_text_of_the_same_length(self) -> None:
        self.assertEqual(estimate_tokens("abcdef"), 3)
        self.assertEqual(estimate_tokens("가나다라마바"), 7)

    def test_reserves_the_highest_cost_and_settles_the_reported_one(self) -> None:
        ledger = self._ledger()

        reservation = self._reserve(ledger)
        self.assertEqual(self.cursor.execute.call_args.args[1]["cost"], Decimal("0.00200000"))

        ledger.settle(reservation, succeeded=True, usage=LlmUsage(100, 50))
        statement, values = self.cursor.execute.call_args.args
        self.assertIn("estimated = FALSE", statement)
        self.assertEqual((values["status"], values["cost"]), ("succeeded", Decimal("0.00020000")))

    def test_failed_call_keeps_the_reserved_cost_unless_it_was_not_billed(self) -> None:
        ledger = self._ledger()
        reservation = self._reserve(ledger)

        ledger.settle(reservation, succeeded=False)
        self.assertNotIn("cost_usd", self.cursor.execute.call_args.args[0])

        ledger.settle(reservation, succeeded=False, http_status=402, billed=False)
        values = self.cursor.execute.call_args.args[1]
        self.assertEqual((values["http_status"], values["cost"]), (402, Decimal("0")))

    def test_blocks_and_records_the_reason(self) -> None:
        cases = {
            "llm_daily_limit_not_configured": (self._ledger(limit=None), "priced-model"),
            "llm_price_not_configured": (self._ledger(), "unknown-model"),
            "llm_daily_limit_reached": (self._ledger(), "priced-model"),
        }
        self.cursor.fetchone.return_value = None
        for category, (ledger, model) in cases.items():
            with self.subTest(category=category):
                with self.assertRaises(LlmCallBlockedError) as raised:
                    self._reserve(ledger, model)
                self.assertEqual(raised.exception.category, category)
                self.assertIn(f"[category={category}]", str(raised.exception))
                self.assertEqual(self.cursor.execute.call_args.args[1]["category"], category)

    def test_blocks_a_job_that_used_its_approved_calls(self) -> None:
        usage = {"llm_usage_id": "usage-1"}
        with patch.dict(os.environ, {JOB_ID_ENV: "job-1"}):
            for job in ({"max_calls": 5, "used_calls": 4}, {"max_calls": None, "used_calls": 9}, None):
                self.cursor.fetchone.side_effect = [job, usage]
                self.assertEqual(self._reserve(self._ledger()).usage_id, "usage-1")

            self.cursor.fetchone.side_effect = [{"max_calls": 5, "used_calls": 5}]
            with self.assertRaises(LlmCallBlockedError) as raised:
                self._reserve(self._ledger())
        self.assertEqual(raised.exception.category, "llm_job_call_limit_reached")
        self.assertEqual(self.cursor.execute.call_args.args[1]["category"], "llm_job_call_limit_reached")

    def test_blocks_when_the_usage_cannot_be_stored(self) -> None:
        ledger = LlmUsageLedger(connect=MagicMock(side_effect=psycopg.OperationalError("down")))
        with self.assertRaises(LlmCallBlockedError) as raised:
            self._reserve(ledger, "gemini-2.5-flash-lite")
        self.assertEqual(raised.exception.category, "llm_usage_store_unavailable")


if __name__ == "__main__":
    unittest.main()
