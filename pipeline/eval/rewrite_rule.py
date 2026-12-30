"""Which rule may replace a question with its rewrite in an evaluation.

New evaluations use the rule of the Java backend, which is the one the chat uses. The two older rules stay only to
repeat results that were produced with them, so a config has to name them in ``rewrite_rule``.
"""

from __future__ import annotations

from typing import Any

from .java_retrieval_client import (
    OFFICIAL_EVAL_POLICY_VERSION,
    RETRIEVAL_EVAL_BACKEND_JAVA,
    JavaRetrievalClientError,
    JavaRetrievalEvalResult,
    normalize_forced_mode,
    retrieval_eval_backend_policy,
)


SHARED_RULE = "confidence_delta"
# Java evaluations without eval_policy_version took the best candidate and never compared it with the raw question.
LEGACY_JAVA_RULE = "legacy_best_candidate"
# runtime.run_selective_rewrite: a weighted score with memory bonuses. The chat never used it.
LEGACY_PYTHON_RULE = "legacy_python_score"


def resolve_rewrite_rule(raw_config: dict[str, Any], *, backend: str | None = None) -> str:
    backend = backend or retrieval_eval_backend_policy(raw_config)
    rule = raw_config.get("rewrite_rule")
    if backend != RETRIEVAL_EVAL_BACKEND_JAVA:
        if rule != LEGACY_PYTHON_RULE:
            raise ValueError(
                "The Python evaluation decides on rewrites differently from the chat. Use retrieval_eval_backend=java, "
                f"or set rewrite_rule={LEGACY_PYTHON_RULE} to repeat an old result."
            )
        return LEGACY_PYTHON_RULE
    if rule is None or rule == SHARED_RULE:
        return SHARED_RULE
    if rule != LEGACY_JAVA_RULE or raw_config.get("eval_policy_version") == OFFICIAL_EVAL_POLICY_VERSION:
        raise ValueError(
            f"Unsupported rewrite_rule {rule!r} for the Java evaluation: use {SHARED_RULE}, "
            f"or {LEGACY_JAVA_RULE} to repeat a result without eval_policy_version."
        )
    return LEGACY_JAVA_RULE


def legacy_python_rule(threshold: float) -> dict[str, Any]:
    return {"name": LEGACY_PYTHON_RULE, "version": 1, "threshold": threshold}


def java_rewrite_rule(result: JavaRetrievalEvalResult, requested: str) -> dict[str, Any] | None:
    """The rule Java reports. A search that could adopt a rewrite must report the requested one."""
    rule = result.raw_response.get("rewriteRule")
    if not isinstance(rule, dict):
        rule = None
    selected_mode = normalize_forced_mode(result.selected_mode)
    # The agentic search always used the shared rule, also in runs from before it had a name.
    expected = SHARED_RULE if selected_mode == "agentic_multi_query" else requested
    if selected_mode != "raw_only" and (rule is None or rule.get("name") != expected):
        raise JavaRetrievalClientError(
            code="rewrite_rule_mismatch",
            detail=f"The evaluation expects rewrite rule {expected}, but Java reported {rule}. "
                   "Check that the backend runs the same version as the pipeline.",
        )
    return rule


def rule_of_rows(rules: list[dict[str, Any] | None]) -> dict[str, Any] | None:
    """The one rule behind a run, or None when no row could adopt a rewrite."""
    found: list[dict[str, Any]] = []
    for rule in rules:
        if rule is not None and rule not in found:
            found.append(rule)
    if len(found) > 1:
        raise ValueError(f"One evaluation run mixed several rewrite rules: {found}")
    return found[0] if found else None
