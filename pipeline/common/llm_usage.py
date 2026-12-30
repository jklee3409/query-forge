"""Daily LLM cost limit shared with the backend.

Each call first reserves its highest possible cost in ``llm_usage`` and corrects it with the reported tokens afterwards.
``LlmUsageService`` in the backend follows the same steps with the same lock, table and policy file.
"""

from __future__ import annotations

import logging
import os
from dataclasses import dataclass
from decimal import ROUND_CEILING, Decimal, InvalidOperation
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Callable

import psycopg
import yaml


LOGGER = logging.getLogger(__name__)
POLICY_PATH = Path(__file__).resolve().parents[2] / "configs" / "app" / "llm_usage_policy.yml"
LIMIT_ENV = "QUERY_FORGE_LLM_DAILY_COST_LIMIT_USD"
JOB_ID_ENV = "QUERY_FORGE_LLM_JOB_ID"
BLOCK_DAILY_LIMIT_REACHED = "llm_daily_limit_reached"
BLOCK_LIMIT_NOT_CONFIGURED = "llm_daily_limit_not_configured"
BLOCK_PRICE_NOT_CONFIGURED = "llm_price_not_configured"
BLOCK_USAGE_STORE_UNAVAILABLE = "llm_usage_store_unavailable"
BLOCK_JOB_CALL_LIMIT_REACHED = "llm_job_call_limit_reached"
BYTES_PER_TOKEN = 3


class LlmCallBlockedError(RuntimeError):
    """The model was not called. Do not handle it as a failed call: a fallback would silently change the results."""

    def __init__(self, category: str, message: str) -> None:
        super().__init__(f"{message} [category={category}]")
        self.category = category


@dataclass(frozen=True, slots=True)
class ModelPrice:
    """US dollars per million tokens."""

    input: Decimal
    output: Decimal

    def cost(self, input_tokens: int, output_tokens: int) -> Decimal:
        dollars = (self.input * input_tokens + self.output * output_tokens) / Decimal(1_000_000)
        return dollars.quantize(Decimal("0.00000001"), rounding=ROUND_CEILING)


@dataclass(frozen=True, slots=True)
class LlmUsagePolicy:
    daily_limit_usd: Decimal | None
    timezone: str
    prices: dict[str, ModelPrice]

    @classmethod
    def load(cls, path: Path = POLICY_PATH) -> LlmUsagePolicy:
        root = yaml.safe_load(path.read_text(encoding="utf-8"))
        prices: dict[str, ModelPrice] = {}
        for model, value in (root.get("model_prices") or {}).items():
            input_price = _amount((value or {}).get("input_usd_per_million_tokens"))
            output_price = _amount((value or {}).get("output_usd_per_million_tokens"))
            if input_price is not None and output_price is not None:
                prices[_model_key(model)] = ModelPrice(input_price, output_price)
        limit = str(os.getenv(LIMIT_ENV) or "").strip() or root.get("daily_cost_limit_usd")
        return cls(_amount(limit), str(root["timezone"]), prices)

    def price(self, model: str) -> ModelPrice | None:
        return self.prices.get(_model_key(model))


@dataclass(frozen=True, slots=True)
class LlmUsage:
    input_tokens: int
    output_tokens: int

    @classmethod
    def from_response(cls, body: Any) -> LlmUsage | None:
        """Returns None when nothing was reported. Gemini bills thinking tokens but only adds them to the total."""
        body = body if isinstance(body, dict) else {}
        if isinstance(body.get("usageMetadata"), dict):
            usage, keys = body["usageMetadata"], ("promptTokenCount", "candidatesTokenCount", "totalTokenCount")
        elif isinstance(body.get("usage"), dict):
            usage, keys = body["usage"], ("prompt_tokens", "completion_tokens", "total_tokens")
        else:
            return None
        input_tokens, output_tokens, total_tokens = (int(usage.get(key) or 0) for key in keys)
        output_tokens = max(output_tokens, total_tokens - input_tokens)
        return cls(input_tokens, output_tokens) if input_tokens > 0 or output_tokens > 0 else None


@dataclass(frozen=True, slots=True)
class Reservation:
    usage_id: Any
    price: ModelPrice


class LlmUsageLedger:
    def __init__(
        self,
        *,
        connect: Callable[[], psycopg.Connection[Any]],
        load_policy: Callable[[], LlmUsagePolicy] = LlmUsagePolicy.load,
    ) -> None:
        self._connect = connect
        self._load_policy = load_policy

    def reserve(
        self,
        *,
        purpose: str,
        provider: str,
        model: str,
        input_tokens: int,
        output_tokens: int,
        call_count: int = 1,
    ) -> Reservation:
        call = {"purpose": purpose, "provider": provider, "model": model, "job_id": os.getenv(JOB_ID_ENV) or None}
        try:
            policy = self._load_policy()
        except (OSError, ValueError, TypeError, KeyError, AttributeError, InvalidOperation, yaml.YAMLError) as exc:
            LOGGER.warning("Failed to read the LLM usage policy: %s", exc)
            policy = None
        try:
            if policy is None or policy.daily_limit_usd is None:
                raise self._block(
                    call,
                    BLOCK_LIMIT_NOT_CONFIGURED,
                    f"No usable daily LLM cost limit. Check daily_cost_limit_usd in {POLICY_PATH.name} or {LIMIT_ENV}.",
                )
            price = policy.price(model)
            if price is None:
                raise self._block(
                    call, BLOCK_PRICE_NOT_CONFIGURED, f"No price for model {model}. Add it to {POLICY_PATH.name}."
                )
            cost = price.cost(input_tokens, output_tokens)
            with self._connect() as connection, connection.cursor() as cursor:
                # Held until the transaction ends. The backend takes the same lock before it adds up today's cost.
                cursor.execute("SELECT pg_advisory_xact_lock(hashtext('llm_usage'))")
                max_calls = self._exhausted_job_limit(cursor, call["job_id"], call_count)
                if max_calls is not None:
                    raise self._block(
                        call,
                        BLOCK_JOB_CALL_LIMIT_REACHED,
                        f"The job used the {max_calls} LLM calls that were approved for it.",
                    )
                cursor.execute(
                    """
                    INSERT INTO llm_usage (purpose, provider, model, status, call_count, input_tokens, output_tokens,
                                           cost_usd, llm_job_id)
                    SELECT %(purpose)s, %(provider)s, %(model)s, 'reserved', %(call_count)s, %(input_tokens)s,
                           %(output_tokens)s, %(cost)s, %(job_id)s::uuid
                    WHERE %(cost)s + (
                        SELECT COALESCE(SUM(cost_usd), 0)
                        FROM llm_usage
                        WHERE created_at >= date_trunc('day', NOW(), %(timezone)s)
                    ) <= %(limit)s
                    RETURNING llm_usage_id
                    """,
                    {
                        **call,
                        "call_count": call_count,
                        "input_tokens": input_tokens,
                        "output_tokens": output_tokens,
                        "cost": cost,
                        "timezone": policy.timezone,
                        "limit": policy.daily_limit_usd,
                    },
                )
                row = cursor.fetchone()
            if row is None:
                raise self._block(
                    call,
                    BLOCK_DAILY_LIMIT_REACHED,
                    f"The daily LLM cost limit of ${policy.daily_limit_usd} was reached. "
                    f"Calls are possible again after midnight in {policy.timezone}.",
                )
            return Reservation(row["llm_usage_id"], price)
        except psycopg.Error as exc:
            raise LlmCallBlockedError(
                BLOCK_USAGE_STORE_UNAVAILABLE, "LLM usage cannot be recorded, so the model was not called."
            ) from exc

    def settle(
        self,
        reservation: Reservation,
        *,
        succeeded: bool,
        usage: LlmUsage | None = None,
        http_status: int | None = None,
        billed: bool = True,
    ) -> None:
        """Without a reported usage, a call that may have been billed keeps its reserved cost as the estimate."""
        if not billed:
            usage = LlmUsage(0, 0)
        values: dict[str, Any] = {
            "usage_id": reservation.usage_id,
            "status": "succeeded" if succeeded else "failed",
            "http_status": http_status,
        }
        assignments = "status = %(status)s, http_status = %(http_status)s, settled_at = NOW()"
        if usage is not None:
            values.update(
                input_tokens=usage.input_tokens,
                output_tokens=usage.output_tokens,
                cost=reservation.price.cost(usage.input_tokens, usage.output_tokens),
            )
            assignments += (
                ", input_tokens = %(input_tokens)s, output_tokens = %(output_tokens)s, cost_usd = %(cost)s,"
                " estimated = FALSE"
            )
        try:
            with self._connect() as connection, connection.cursor() as cursor:
                cursor.execute(f"UPDATE llm_usage SET {assignments} WHERE llm_usage_id = %(usage_id)s", values)
        except psycopg.Error as exc:
            # The reserved row stays and counts with its highest possible cost.
            LOGGER.warning("Failed to record LLM usage. usage_id=%s cause=%s", reservation.usage_id, type(exc).__name__)

    @staticmethod
    def _exhausted_job_limit(cursor: Any, job_id: str | None, call_count: int) -> int | None:
        """The approved number of calls when this one would go over it. Calls of earlier attempts of the job count."""
        if job_id is None:
            return None
        cursor.execute(
            """
            SELECT (command_args ->> 'max_llm_calls')::integer AS max_calls,
                   (SELECT COALESCE(SUM(call_count), 0) FROM llm_usage WHERE llm_job_id = job_id) AS used_calls
            FROM llm_job
            WHERE job_id = %(job_id)s::uuid
            """,
            {"job_id": job_id},
        )
        row = cursor.fetchone()
        if row is None or row["max_calls"] is None or row["used_calls"] + call_count <= row["max_calls"]:
            return None
        return row["max_calls"]

    def _block(self, call: dict[str, Any], category: str, message: str) -> LlmCallBlockedError:
        with self._connect() as connection, connection.cursor() as cursor:
            cursor.execute(
                """
                INSERT INTO llm_usage (purpose, provider, model, status, call_count, block_reason, llm_job_id, settled_at)
                VALUES (%(purpose)s, %(provider)s, %(model)s, 'blocked', 0, %(category)s, %(job_id)s::uuid, NOW())
                """,
                {**call, "category": category},
            )
        return LlmCallBlockedError(category, message)


def usage_ledger() -> LlmUsageLedger:
    return LlmUsageLedger(connect=_connect_from_env)


def estimate_tokens(*texts: str) -> int:
    """Higher than the real count for both English and Korean text."""
    return sum(len(text.encode("utf-8")) // BYTES_PER_TOKEN + 1 for text in texts)


def _connect_from_env() -> psycopg.Connection[Any]:
    try:
        from loaders.common import connect, default_database_args
    except ModuleNotFoundError:  # pragma: no cover - direct module execution fallback
        from pipeline.loaders.common import connect, default_database_args

    args = default_database_args()
    return connect(
        SimpleNamespace(
            database_url=args["database_url"],
            host=args["db_host"],
            port=args["db_port"],
            database=args["db_name"],
            user=args["db_user"],
            password=args["db_password"],
        )
    )


def _model_key(model: Any) -> str:
    return str(model).strip().lower().removeprefix("models/")


def _amount(value: Any) -> Decimal | None:
    text = "" if value is None else str(value).strip()
    if not text:
        return None
    amount = Decimal(text)
    if not amount.is_finite() or amount < 0:
        raise ValueError(f"invalid amount: {text}")
    return amount
