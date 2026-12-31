"""How many questions one LLM call takes: one ("query") or all of a chunk ("chunk")."""

from __future__ import annotations

from typing import Any

PER_QUERY = "query"
PER_CHUNK = "chunk"


def load_call_unit(raw_config: dict[str, Any]) -> str:
    unit = str(raw_config.get("llm_call_unit") or PER_QUERY).strip().lower()
    if unit not in {PER_QUERY, PER_CHUNK}:
        raise ValueError("llm_call_unit must be one of: query, chunk")
    return unit


def match_by_number(items: Any, count: int) -> dict[int, dict[str, Any]]:
    """The answers by their "no" from 1 to count. The order does not matter, but every number must be there once."""
    matched: dict[int, dict[str, Any]] = {}
    for item in items if isinstance(items, list) else []:
        number = item.get("no") if isinstance(item, dict) else None
        if not isinstance(number, int) or isinstance(number, bool) or not 1 <= number <= count:
            raise ValueError(f"unknown question number: {number}")
        if number in matched:
            raise ValueError(f"question number {number} came twice")
        matched[number] = item
    missing = [number for number in range(1, count + 1) if number not in matched]
    if missing:
        raise ValueError(f"question numbers are missing: {missing}")
    return matched
