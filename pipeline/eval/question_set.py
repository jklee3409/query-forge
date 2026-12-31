"""A frozen evaluation question set: its questions, graded answer passages, and later label versions.

The question file never changes after its hash is written to the manifest. Answers found later go to a label file,
which has its own version and names the question file it belongs to.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any


FACETS = ("question_type", "answer_shape", "query_style", "origin")
PASSAGE_FIELDS = ("chunk_id", "document_id", "document_url", "section", "quote", "chunk_sha256", "grade")


@dataclass(frozen=True, slots=True)
class Passage:
    chunk_id: str
    document_id: str
    document_url: str
    section: str
    quote: str
    chunk_sha256: str
    grade: int

    @classmethod
    def read(cls, value: dict[str, Any]) -> Passage:
        passage = cls(**{name: value[name] for name in PASSAGE_FIELDS})
        if passage.grade not in (1, 2) or not passage.quote.strip():
            raise ValueError(f"Passage in {passage.chunk_id} needs grade 1 or 2 and a quote.")
        return passage


@dataclass(frozen=True, slots=True)
class Question:
    sample_id: str
    split: str
    text: str
    passages: tuple[Passage, ...]
    facets: dict[str, str]
    not_relevant: frozenset[str] = frozenset()

    @property
    def answers(self) -> frozenset[str]:
        """Chunks that answer the question. A question that no single passage answers accepts its partial ones."""
        best = max(passage.grade for passage in self.passages)
        return frozenset(passage.chunk_id for passage in self.passages if passage.grade == best)

    @property
    def judged(self) -> frozenset[str]:
        return self.not_relevant | {passage.chunk_id for passage in self.passages}


@dataclass(frozen=True, slots=True)
class QuestionSet:
    key: str
    version: str
    domain: str
    frozen_on: str
    file_sha256: str
    corpus_sha256: str
    questions: dict[str, Question]
    near_duplicates: frozenset[str]
    rows: list[dict[str, Any]] = field(repr=False)
    label_version: str = "v1"

    def split(self, name: str) -> dict[str, Question]:
        return {key: question for key, question in self.questions.items() if question.split == name}


def load_question_set(manifest_path: Path, labels_path: Path | None = None) -> QuestionSet:
    """Reads the set and refuses a file that no longer matches the hash written when it was frozen."""
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    names = [name for name in manifest["files"] if "_no_answer_" not in name]
    if len(names) != 1:
        raise ValueError(f"{manifest_path.name} must name one question file, found {names}.")
    frozen = manifest["files"][names[0]]
    data = (manifest_path.parent / names[0]).read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    rows = [json.loads(line) for line in data.decode("utf-8").splitlines() if line.strip()]
    if digest != frozen["sha256"] or len(rows) != frozen["rows"]:
        raise ValueError(f"{names[0]} is not the file that was frozen in {manifest_path.name}. Make a new version instead.")

    questions = {row["sample_id"]: _question(row) for row in rows}
    if len(questions) != len(rows):
        raise ValueError(f"{names[0]} repeats a sample ID.")
    loaded = QuestionSet(
        key=Path(names[0]).stem,
        version=manifest["version"],
        domain=manifest["corpus"]["domain"],
        frozen_on=manifest["frozen_on"],
        file_sha256=digest,
        corpus_sha256=manifest["corpus"]["sha256"],
        questions=questions,
        near_duplicates=frozenset(
            sample_id
            for name in ("near_duplicates_of_memory", "near_duplicates_of_existing_eval_sets")
            for sample_id in manifest[name]["sample_ids"]
        ),
        rows=rows,
    )
    return with_labels(loaded, json.loads(labels_path.read_text(encoding="utf-8"))) if labels_path else loaded


def with_labels(question_set: QuestionSet, labels: dict[str, Any]) -> QuestionSet:
    """The same questions with the answers of a later label version."""
    if labels["question_set"] != question_set.key or labels["questions_sha256"] != question_set.file_sha256:
        raise ValueError(f"Label version {labels.get('version')} belongs to another question set or file.")
    questions = dict(question_set.questions)
    for sample_id, judged in labels["judgments"].items():
        base = question_set.questions[sample_id]
        passages = base.passages + tuple(Passage.read(item) for item in judged["passages"])
        not_relevant = frozenset(judged["not_relevant"])
        both = not_relevant & {passage.chunk_id for passage in passages}
        if both:
            raise ValueError(f"{sample_id} marks {sorted(both)} both as an answer and as not relevant.")
        questions[sample_id] = replace(base, passages=passages, not_relevant=not_relevant)
    return replace(question_set, questions=questions, label_version=labels["version"])


def _question(row: dict[str, Any]) -> Question:
    metadata = row["metadata"]
    question = Question(
        sample_id=row["sample_id"],
        split=row["split"],
        text=row["user_query_ko"],
        passages=tuple(Passage.read(item) for item in metadata["relevance"]),
        facets={name: metadata[name] for name in FACETS},
    )
    if question.answers != set(row["expected_chunk_ids"]):
        raise ValueError(f"{question.sample_id}: expected_chunk_ids differ from the best graded passages.")
    return question
