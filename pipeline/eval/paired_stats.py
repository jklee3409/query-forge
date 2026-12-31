"""Statistics for two conditions that answered the same questions.

Questions about the same document tend to succeed or fail together. They are resampled and flipped as one cluster, so
that they do not count as independent evidence.
"""

from __future__ import annotations

import math
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any

import numpy as np


@dataclass(frozen=True, slots=True)
class Stratum:
    """The scores of one question set under both conditions. Each set keeps its own size when it is resampled."""

    before: Sequence[float]
    after: Sequence[float]
    cluster: Sequence[int]


def clusters(documents: dict[str, set[str]]) -> dict[str, int]:
    """One number per group of questions that are connected through shared documents."""
    parent: dict[str, str] = {}

    def root(item: str) -> str:
        parent.setdefault(item, item)
        while parent[item] != item:
            parent[item] = parent[parent[item]]
            item = parent[item]
        return item

    for question, names in documents.items():
        for name in names:
            parent[root(f"document {name}")] = root(f"question {question}")
    numbers: dict[str, int] = {}
    return {question: numbers.setdefault(root(f"question {question}"), len(numbers)) for question in documents}


def paired_difference(
    strata: Sequence[Stratum], *, resamples: int, seed: int, confidence: float = 0.95,
) -> dict[str, Any]:
    """Mean difference per question with a cluster bootstrap interval and a cluster sign-flip test."""
    rng = np.random.default_rng(seed)
    sums = np.zeros(resamples)
    counts = np.zeros(resamples)
    flipped = np.zeros(resamples)
    total = 0.0
    questions = 0
    for stratum in strata:
        difference = np.asarray(stratum.after, dtype=float) - np.asarray(stratum.before, dtype=float)
        _, cluster = np.unique(np.asarray(stratum.cluster), return_inverse=True)
        cluster_sum = np.bincount(cluster, weights=difference)
        cluster_size = np.bincount(cluster)
        drawn = rng.multinomial(len(cluster_sum), np.full(len(cluster_sum), 1 / len(cluster_sum)), size=resamples)
        sums += drawn @ cluster_sum
        counts += drawn @ cluster_size
        flipped += (rng.integers(0, 2, size=(resamples, len(cluster_sum))) * 2 - 1) @ cluster_sum
        total += difference.sum()
        questions += len(difference)
    means = sums / counts
    tail = (1 - confidence) / 2
    low, high = np.quantile(means, [tail, 1 - tail])
    as_extreme = int(np.count_nonzero(np.abs(flipped) >= abs(total) - 1e-9))
    return {
        "difference": total / questions,
        "low": float(low),
        "high": float(high),
        "p_value": (as_extreme + 1) / (resamples + 1),
        "standard_error": float(means.std()),
    }


def mcnemar_exact(better: int, worse: int) -> float:
    """Two-sided exact test on the questions whose result changed. It treats questions as independent."""
    changed = better + worse
    tail = sum(math.comb(changed, count) for count in range(min(better, worse) + 1))
    return min(1.0, 2 * tail / 2**changed)


def holm(p_values: Sequence[float]) -> list[float]:
    """Adjusts p-values for having tested all of them. The order of the input is kept."""
    order = sorted(range(len(p_values)), key=lambda index: p_values[index])
    adjusted = [0.0] * len(p_values)
    highest = 0.0
    for position, index in enumerate(order):
        highest = max(highest, min(1.0, p_values[index] * (len(p_values) - position)))
        adjusted[index] = highest
    return adjusted
