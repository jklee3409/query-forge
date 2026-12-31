"""Which condition each row of an evaluation runs under, and whether Java really ran it.

A row name is a promise about the search: ``raw_only`` never rewrites, ``rewrite_without_memory`` rewrites from the
question alone, and ``anchor_aware_rewrite`` always adds anchors. ``selective_rewrite`` follows the anchor setting of
the run.
"""

from __future__ import annotations

from typing import Any

from .java_retrieval_client import JavaRetrievalClientError, JavaRetrievalEvalSettings, normalize_forced_mode
from .rewrite_rule import LEGACY_JAVA_RULE


REWRITE_WITHOUT_MEMORY = "rewrite_without_memory"


def validate_row_modes(modes: list[str], raw_config: dict[str, Any], settings: JavaRetrievalEvalSettings) -> None:
    """Stops a run whose rows would repeat one condition under several names."""
    names = [normalize_forced_mode(mode) for mode in modes]
    repeated = sorted({name for name in names if names.count(name) > 1})
    if repeated:
        raise ValueError(f"retrieval_modes lists {', '.join(repeated)} more than once.")
    if settings.forced_mode and len(names) > 1:
        raise ValueError(
            "java_forced_mode makes every row run the same search. Remove it, or evaluate one retrieval mode."
        )
    if {"selective_rewrite", "anchor_aware_rewrite"} <= set(names) and _anchor_setting(raw_config) is not False:
        raise ValueError(
            "selective_rewrite and anchor_aware_rewrite are the same condition unless "
            "rewrite_anchor_injection_enabled is false."
        )
    if REWRITE_WITHOUT_MEMORY in names and raw_config.get("rewrite_rule") == LEGACY_JAVA_RULE:
        raise ValueError(f"{REWRITE_WITHOUT_MEMORY} cannot use rewrite_rule={LEGACY_JAVA_RULE}.")


def row_runtime_config(mode: str, forced_mode: str, runtime_config: dict[str, Any] | None) -> dict[str, Any]:
    runtime = {**(runtime_config or {}), "mode": forced_mode, "forced_retrieval_mode": forced_mode}
    if mode == REWRITE_WITHOUT_MEMORY:
        runtime["rewrite_memory_enabled"] = False
    return runtime


def verified_condition(
    response: dict[str, Any], *, mode: str, forced_mode: str, runtime_config: dict[str, Any],
) -> dict[str, Any]:
    """The condition Java reports, once it matches what the row stands for."""
    condition = response.get("condition")
    reported = condition if isinstance(condition, dict) else {}
    expected = _expected(mode, forced_mode, runtime_config)
    wrong = {key: reported.get(key) for key, value in expected.items() if reported.get(key) is not value}
    if not reported or wrong:
        raise JavaRetrievalClientError(
            code="eval_condition_mismatch",
            detail=f"{mode} must run with {expected}, but Java reported {wrong or condition}. "
                   "Check that the backend runs the same version as the pipeline.",
        )
    return reported


def _expected(mode: str, forced_mode: str, runtime_config: dict[str, Any]) -> dict[str, bool]:
    if forced_mode == "strategy_router":
        return {}
    if forced_mode == "raw_only":
        return {"rewrite": False}
    if mode == REWRITE_WITHOUT_MEMORY:
        return {"rewrite": True, "memory": False, "anchors": False}
    expected = {"rewrite": True, "memory": True}
    if forced_mode == "anchor_aware_rewrite":
        expected["anchors"] = True
    elif forced_mode == "selective_rewrite":
        # The old rule repeats runs that ignored the anchor setting.
        anchors = False if runtime_config.get("rewrite_rule") == LEGACY_JAVA_RULE else _anchor_setting(runtime_config)
        if anchors is not None:
            expected["anchors"] = anchors
    return expected


def _anchor_setting(config: dict[str, Any]) -> bool | None:
    """None when the run leaves the setting to the chat configuration of the domain."""
    for key in ("rewriteAnchorInjectionEnabled", "rewrite_anchor_injection_enabled"):
        if isinstance(config.get(key), bool):
            return config[key]
    return None


def conditions_by_mode(rows: list[tuple[str, dict[str, Any] | None]]) -> dict[str, list[dict[str, Any]]]:
    """The distinct conditions behind each mode with their sample counts. More than one means the run was not uniform."""
    result: dict[str, list[dict[str, Any]]] = {}
    for mode, condition in rows:
        if condition is None:
            continue
        shared = {key: value for key, value in condition.items() if key != "memoryCount"}
        found = result.setdefault(mode, [])
        for item in found:
            if {key: value for key, value in item.items() if key != "sample_count"} == shared:
                item["sample_count"] += 1
                break
        else:
            found.append({**shared, "sample_count": 1})
    return result
