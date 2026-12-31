"""Scores of one ranked result against the graded passages of a question.

``success@5`` is 1 when at least one answer is in the first five results. It is not a share of all answers, so a
question with many answer chunks is not harder than one with a single chunk. ``retrieval_eval`` still reports the older
``recall@5``, which is that share.

The same quote can appear in several chunks, for example in the pages of two versions. A copy earns nothing once the
quote was found, and the best possible ranking does not need the copies either.
"""

from __future__ import annotations

import math
from collections import defaultdict
from functools import lru_cache

from .question_set import Passage, Question


METRICS = ("success@5", "ndcg@10", "mrr@10")


def score(question: Question, ranked_chunk_ids: list[str]) -> dict[str, float]:
    ranked = list(dict.fromkeys(ranked_chunk_ids))
    rank = next((index for index, chunk_id in enumerate(ranked[:10], start=1) if chunk_id in question.answers), None)
    top = ranked[:5]
    return {
        "success@5": 1.0 if rank is not None and rank <= 5 else 0.0,
        "ndcg@10": _dcg(question.passages, ranked[:10]) / _ideal_dcg(question.passages),
        "mrr@10": 1.0 / rank if rank else 0.0,
        # A low share means that the top results contain chunks nobody has checked. Judge them before comparing.
        "judged@5": sum(chunk_id in question.judged for chunk_id in top) / len(top) if top else 1.0,
    }


def _dcg(passages: tuple[Passage, ...], ranked: list[str]) -> float:
    grades = _grades_by_chunk(passages)
    found: set[str] = set()
    total = 0.0
    for index, chunk_id in enumerate(ranked, start=1):
        new = {quote: grade for quote, grade in grades.get(chunk_id, {}).items() if quote not in found}
        total += sum(new.values()) / math.log2(index + 1)
        found.update(new)
    return total


@lru_cache(maxsize=None)
def _ideal_dcg(passages: tuple[Passage, ...]) -> float:
    """The best total over every order of the chunks, found by the set of quotes that is already covered."""
    chunks = [frozenset(quotes.items()) for quotes in _grades_by_chunk(passages).values()]
    best = {frozenset(): 0.0}
    for index in range(1, 11):
        following = dict(best)
        for found, total in best.items():
            for chunk in chunks:
                new = [(quote, grade) for quote, grade in chunk if quote not in found]
                if new:
                    covered = found | {quote for quote, _ in new}
                    value = total + sum(grade for _, grade in new) / math.log2(index + 1)
                    following[covered] = max(following.get(covered, 0.0), value)
        if following == best:
            break
        best = following
    return max(best.values())


def _grades_by_chunk(passages: tuple[Passage, ...]) -> dict[str, dict[str, int]]:
    grades: dict[str, dict[str, int]] = defaultdict(dict)
    for passage in passages:
        quote = " ".join(passage.quote.split())
        grades[passage.chunk_id][quote] = max(passage.grade, grades[passage.chunk_id].get(quote, 0))
    return grades
