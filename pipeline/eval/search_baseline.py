"""Search with the original question only, under several embedding models and index sizes. It never calls an LLM.

The text search, the candidate pool and the rank fusion repeat ``DomainScopedRetrievalService`` with the ``db_ann``
backend, so a result can be compared with the chat search. Vectors are compared exactly instead of through the
approximate index. Only the dev questions are read.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import time
from collections import defaultdict
from collections.abc import Callable, Sequence
from dataclasses import asdict, dataclass, replace
from datetime import datetime, timezone
from pathlib import Path
from statistics import fmean
from typing import Any

import numpy as np
import psycopg
import yaml
from psycopg.rows import dict_row

from .graded_metrics import METRICS, score
from .paired_stats import Stratum, clusters, holm, mcnemar_exact, paired_difference
from .question_set import Passage, Question, QuestionSet, load_question_set


LOGGER = logging.getLogger(__name__)
RRF_K = 60
MODES = ("text", "dense", "hybrid")
TERM = re.compile(r"[@A-Za-z0-9_./:$-]{2,}|[가-힣]{2,}")
PUNCTUATION = "./:@$_-"
BUDGET_METRIC = "success@same_text"
PART_SIZE = 64


@dataclass(frozen=True, slots=True)
class Encoder:
    model: str
    revision: str
    query_prefix: str = ""
    passage_prefix: str = ""
    max_tokens: int = 512
    dimensions: int | None = None
    batch_size: int = 16

    def passage(self, text: str) -> str:
        return self.passage_prefix + text

    def query(self, text: str) -> str:
        return self.query_prefix + text

    def identity(self) -> str:
        """What decides the vectors. The batch size only decides how long they take."""
        return json.dumps({name: value for name, value in asdict(self).items() if name != "batch_size"}, sort_keys=True)

    def load(self, model_dir: Path | None = None) -> Any:
        """Opens only a model that is already on this computer, and never runs code from its repository.

        ``model_dir`` is a Hugging Face cache folder. A model that is not in it comes from the default cache.
        """
        from sentence_transformers import SentenceTransformer

        folder = model_dir and model_dir / f"models--{self.model.replace('/', '--')}"
        model = SentenceTransformer(
            self.model, revision=self.revision, device="cpu", local_files_only=True, trust_remote_code=False,
            cache_folder=str(model_dir) if folder and folder.exists() else None,
            truncate_dim=self.dimensions,
            # A CPU computes the bfloat16 weights of some models several times slower than float32.
            model_kwargs={"use_safetensors": True, "dtype": "float32"},
        )
        model.max_seq_length = self.max_tokens
        return model


@dataclass(frozen=True, slots=True)
class Corpus:
    """The chunks of one question set and the shorter pieces that were cut from them."""

    chunk_ids: list[str]
    texts: list[str]
    piece_ids: list[str]
    piece_texts: list[str]
    piece_parent: dict[str, str]
    tokens: dict[str, int]


def fuse(rankings: dict[str, list[str]], weights: dict[str, float]) -> list[str]:
    scores: dict[str, float] = defaultdict(float)
    for name, ranking in rankings.items():
        for index, item in enumerate(ranking, start=1):
            scores[item] += weights[name] / (RRF_K + index)
    return sorted(scores, key=lambda item: (-scores[item], item))


def top_ids(ids: Sequence[str], similarities: Sequence[float], limit: int) -> list[str]:
    values = np.asarray(similarities)
    # A few more than the limit, so that equal values at the edge are still ordered by ID.
    nearest = np.argsort(-values, kind="stable")[: limit + 20]
    return [ids[index] for index in sorted(nearest, key=lambda index: (-values[index], ids[index]))[:limit]]


def best_parents(ranked_pieces: Sequence[str], parent: dict[str, str]) -> list[str]:
    return list(dict.fromkeys(parent[piece] for piece in ranked_pieces))


def split_offsets(
    text: str, offsets: Sequence[tuple[int, int]], *, max_tokens: int, overlap_tokens: int,
) -> list[tuple[int, int]]:
    """Character spans of at most ``max_tokens`` tokens. A span ends with a line or sentence when one is near its end."""
    if len(offsets) <= max_tokens:
        return [(0, len(text))]
    spans = []
    first = 0
    while True:
        last = min(first + max_tokens, len(offsets))
        if last < len(offsets):
            earliest = first + max_tokens * 2 // 3
            last = next(
                (index for index in range(last, earliest, -1) if _ends_sentence(text, offsets[index - 1][1])), last)
        start = 0 if not spans else offsets[first][0]
        end = len(text) if last == len(offsets) else offsets[last - 1][1]
        spans.append((start, end))
        if last == len(offsets):
            return spans
        first = last - overlap_tokens


def answers_in_pieces(
    passages: Sequence[Passage], texts: dict[str, str], parent: dict[str, str],
) -> tuple[tuple[Passage, ...], list[Passage]]:
    """The judged passages again, on the pieces that contain their whole quote, and the passages that no piece contains."""
    found, lost = [], []
    for item in passages:
        quote = " ".join(item.quote.split())
        pieces = [
            piece for piece, text in texts.items()
            if parent[piece] == item.chunk_id and quote in " ".join(text.split())
        ]
        found += [replace(item, chunk_id=piece) for piece in pieces]
        if not pieces:
            lost.append(item)
    return tuple(found), lost


def within_budget(ranked: Sequence[str], tokens: dict[str, int], budget: int) -> list[str]:
    taken, used = [], 0
    for item in ranked:
        used += tokens[item]
        if used > budget:
            break
        taken.append(item)
    return taken


def judged_share(rows: Sequence[dict[str, Any]]) -> float | None:
    """How much of the top five was judged, over the questions that had any result."""
    shares = [row["judged@5"] for row in rows if row["top"]]
    return fmean(shares) if shares else None


def recommend(result: dict[str, Any]) -> bool:
    """A change needs clear evidence. An uncertain difference keeps the current setting."""
    return (
        result["low"] > 0 and result["adjusted_p"] < 0.05
        and all(part["high"] >= 0 for part in result["sets"].values())
    )


def run_search_baseline(
    *, config_path: Path, cache_dir: Path, output_dir: Path, database: dict[str, Any], model_dir: Path | None = None,
) -> dict[str, Any]:
    config = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    encoders = {name: Encoder(**values) for name, values in config["encoders"].items()}
    settings = [config["baseline"], *config["candidates"]]
    sets = [load_question_set(Path(path)) for path in config["question_sets"]]
    cache_dir.mkdir(parents=True, exist_ok=True)
    models: dict[str, Any] = {}

    def model(name: str) -> Any:
        if name not in models:
            models[name] = encoders[name].load(model_dir)
        return models[name]

    results: dict[str, dict[str, dict[str, Any]]] = {}
    notes: dict[str, Any] = {"passage_seconds": {}, "query_ms": {}, "pieces": {}}
    with psycopg.connect(**database, row_factory=dict_row, autocommit=True) as connection:
        for question_set in sets:
            questions = question_set.split("dev")
            corpus = _corpus(connection, question_set, model(config["pieces"]["encoder"]), config["pieces"])
            results[question_set.key] = _search(
                connection, question_set, questions, corpus, settings, encoders, model, config, cache_dir, notes)

    report = _report(config, sets, results, notes)
    output_dir.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    path = output_dir / f"search_baseline_{stamp}.json"
    path.write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    markdown = path.with_suffix(".md")
    markdown.write_text(render(report), encoding="utf-8")
    return {"report": str(path), "markdown": str(markdown)}


def name_of(setting: dict[str, str], mode: str) -> str:
    return "text" if mode == "text" else f"{mode}|{setting['encoder']}|{setting['index']}"


def _search(
    connection: Any, question_set: QuestionSet, questions: dict[str, Question], corpus: Corpus,
    settings: list[dict[str, str]], encoders: dict[str, Encoder], model: Callable[[str], Any],
    config: dict[str, Any], cache_dir: Path, notes: dict[str, Any],
) -> dict[str, dict[str, Any]]:
    """Scores by condition and sample. Every condition answers the same questions."""
    pool = config["candidate_pool"]
    chunk_text = {key: _text_search(connection, "corpus_chunks", question_set.domain, item.text, pool)
                  for key, item in questions.items()}
    piece_text = {key: _text_search(connection, "search_pieces", question_set.domain, item.text, pool)
                  for key, item in questions.items()}
    piece_texts = dict(zip(corpus.piece_ids, corpus.piece_texts, strict=True))
    relinked, lost, without_answer = {}, 0, []
    for key, item in questions.items():
        judged = {passage.chunk_id for passage in item.passages}
        near = {piece: text for piece, text in piece_texts.items() if corpus.piece_parent[piece] in judged}
        passages, missing = answers_in_pieces(item.passages, near, corpus.piece_parent)
        best = max(passage.grade for passage in item.passages)
        lost += len(missing)
        relinked[key] = {passage.chunk_id for passage in passages if passage.grade == best}
        if not relinked[key]:
            without_answer.append(key)
    notes["pieces"][question_set.key] = {
        "chunks": len(corpus.chunk_ids), "pieces": len(corpus.piece_ids),
        "passages": sum(len(item.passages) for item in questions.values()),
        "passages_in_no_piece": lost, "questions_without_answer_piece": without_answer,
    }

    ranked: dict[str, dict[str, list[str]]] = {"text": chunk_text}
    for setting in settings:
        encoder, index = setting["encoder"], setting["index"]
        ids, texts = (corpus.chunk_ids, corpus.texts) if index == "chunk" else (corpus.piece_ids, corpus.piece_texts)
        vectors = _vectors(encoders[encoder], lambda: model(encoder), texts, cache_dir, notes)
        dense, hybrid = {}, {}
        for key, item in questions.items():
            started = time.perf_counter()
            query = model(encoder).encode(
                [encoders[encoder].query(item.text)], normalize_embeddings=True, show_progress_bar=False)[0]
            notes["query_ms"].setdefault(encoder, []).append((time.perf_counter() - started) * 1000)
            similarities = vectors @ query
            if index == "piece_to_chunk":
                # Enough pieces to be left with a full pool of chunks.
                dense[key] = best_parents(top_ids(ids, similarities, pool * 8), corpus.piece_parent)[:pool]
            else:
                dense[key] = top_ids(ids, similarities, pool)
            text_ranking = piece_text if index == "piece" else chunk_text
            hybrid[key] = fuse({"dense": dense[key], "text": text_ranking[key]}, config["weights"])
        ranked[name_of(setting, "dense")] = dense
        ranked[name_of(setting, "hybrid")] = hybrid

    base = {mode: ranked[name_of(config["baseline"], mode)] for mode in ("dense", "hybrid")}
    scores: dict[str, dict[str, Any]] = {}
    for name, by_sample in ranked.items():
        in_pieces = name.endswith("|piece")
        scores[name] = {}
        for key, item in questions.items():
            if in_pieces:
                budget = sum(corpus.tokens[chunk] for chunk in base[name.split("|")[0]][key][:5])
                taken = within_budget(by_sample[key], corpus.tokens, budget)
                values = {
                    BUDGET_METRIC: float(bool(relinked[key] & set(taken))),
                    "success@5": float(bool(relinked[key] & set(by_sample[key][:5]))), "taken": len(taken),
                }
            else:
                values = score(item, by_sample[key])
                values[BUDGET_METRIC] = values["success@5"]
            scores[name][key] = {**values, "top": by_sample[key][:10]}
    return scores


def _corpus(connection: Any, question_set: QuestionSet, model: Any, settings: dict[str, Any]) -> Corpus:
    rows = connection.execute(
        """
        SELECT c.chunk_id, c.document_id, c.chunk_text, c.section_path_text, c.domain_id::text AS domain_id
        FROM corpus_chunks c JOIN tech_doc_domain d ON d.domain_id = c.domain_id
        WHERE d.domain_key = %s ORDER BY c.chunk_id
        """, (question_set.domain,)).fetchall()
    texts = {row["chunk_id"]: row["chunk_text"] for row in rows}
    for item in question_set.split("dev").values():
        for passage in item.passages:
            text = texts.get(passage.chunk_id)
            if text is None or hashlib.sha256(text.encode("utf-8")).hexdigest() != passage.chunk_sha256:
                raise ValueError(f"{item.sample_id}: chunk {passage.chunk_id} is not the one that was judged.")

    tokenizer = model.tokenizer
    # Temporary: it disappears with this connection.
    connection.execute(
        """
        CREATE TEMP TABLE IF NOT EXISTS search_pieces (
            chunk_id text PRIMARY KEY, document_id text, chunk_text text, section_path_text text, domain_id uuid,
            search_vector tsvector GENERATED ALWAYS AS (
                setweight(to_tsvector('english', translate(section_path_text, './:@$_-', '       ')), 'A')
                || to_tsvector('english', translate(chunk_text, './:@$_-', '       '))) STORED)
        """)
    pieces, tokens = [], {}
    for row in rows:
        encoded = tokenizer(row["chunk_text"], add_special_tokens=False, return_offsets_mapping=True, truncation=False)
        offsets = encoded["offset_mapping"]
        tokens[row["chunk_id"]] = len(offsets)
        for index, (start, end) in enumerate(split_offsets(
            row["chunk_text"], offsets, max_tokens=settings["max_tokens"], overlap_tokens=settings["overlap_tokens"],
        )):
            piece_id = f"{row['chunk_id']}#{index:02d}"
            tokens[piece_id] = sum(1 for left, right in offsets if left >= start and right <= end)
            pieces.append((piece_id, row["document_id"], row["chunk_text"][start:end], row["section_path_text"],
                           row["domain_id"], row["chunk_id"]))
    with connection.cursor() as cursor:
        cursor.executemany(
            "INSERT INTO search_pieces (chunk_id, document_id, chunk_text, section_path_text, domain_id)"
            " VALUES (%s, %s, %s, %s, %s)", [piece[:5] for piece in pieces])
    return Corpus(
        chunk_ids=list(texts), texts=list(texts.values()),
        piece_ids=[piece[0] for piece in pieces], piece_texts=[piece[2] for piece in pieces],
        piece_parent={piece[0]: piece[5] for piece in pieces}, tokens=tokens,
    )


def _vectors(
    encoder: Encoder, model: Callable[[], Any], texts: list[str], cache_dir: Path, notes: dict[str, Any],
) -> np.ndarray:
    digest = hashlib.sha256(encoder.identity().encode("utf-8"))
    for text in texts:
        digest.update(hashlib.sha256(text.encode("utf-8")).digest())
    path = cache_dir / f"{digest.hexdigest()[:24]}.npz"
    if not path.exists():
        LOGGER.info("[search-baseline] embedding %s texts with %s", len(texts), encoder.model)
        vectors, seconds = _encode_in_parts(encoder, model, texts, path)
        np.savez(path, vectors=vectors, seconds=seconds)
    with np.load(path) as saved:
        notes["passage_seconds"][f"{encoder.model} {len(texts)}"] = round(float(saved["seconds"]), 1)
        return saved["vectors"]


def _encode_in_parts(
    encoder: Encoder, model: Callable[[], Any], texts: list[str], path: Path,
) -> tuple[np.ndarray, float]:
    """Saves the vectors after every part, so that a run that was interrupted continues where it stopped."""
    folder = path.with_suffix(".parts")
    folder.mkdir(exist_ok=True)
    # Texts of similar length share a batch, because every text is padded to the longest one of its batch.
    order = sorted(range(len(texts)), key=lambda index: len(texts[index]))
    vectors, seconds = None, 0.0
    for start in range(0, len(order), PART_SIZE):
        part = order[start:start + PART_SIZE]
        saved = folder / f"{start:06d}.npz"
        if not saved.exists():
            started = time.perf_counter()
            encoded = model().encode(
                [encoder.passage(texts[index]) for index in part], batch_size=encoder.batch_size,
                normalize_embeddings=True, show_progress_bar=False)
            unfinished = saved.with_suffix(".tmp.npz")
            np.savez(unfinished, vectors=np.asarray(encoded, dtype=np.float32), seconds=time.perf_counter() - started)
            unfinished.replace(saved)
            LOGGER.info("[search-baseline] %s of %s texts", start + len(part), len(order))
        with np.load(saved) as content:
            if vectors is None:
                vectors = np.empty((len(texts), content["vectors"].shape[1]), dtype=np.float32)
            vectors[part] = content["vectors"]
            seconds += float(content["seconds"])
    return vectors, seconds


def _text_search(connection: Any, table: str, domain: str, question: str, limit: int) -> list[str]:
    """Full text search first, then LIKE for the matches it misses, as in ``ChunkRetrievalRepository``."""
    terms = list(dict.fromkeys(match.group().lower() for match in TERM.finditer(question)))[:16]
    if not terms:
        return []
    values: dict[str, Any] = {"domain": domain}
    for index, term in enumerate(terms):
        values[f"term{index}"] = term.translate(str.maketrans(PUNCTUATION, " " * len(PUNCTUATION)))
        values[f"like{index}"] = f"%{term}%"
    query = "(" + " || ".join(f"plainto_tsquery('english', %(term{index})s)" for index in range(len(terms))) + ")"
    likes = [
        f"(LOWER(COALESCE(c.chunk_text, '')) LIKE %(like{index})s"
        f" OR LOWER(COALESCE(c.section_path_text, '')) LIKE %(like{index})s"
        f" OR LOWER(COALESCE(d.title, '')) LIKE %(like{index})s)" for index in range(len(terms))
    ]
    source = (
        f"SELECT c.chunk_id FROM {table} c LEFT JOIN corpus_documents d ON d.document_id = c.document_id"
        " WHERE c.domain_id = (SELECT domain_id FROM tech_doc_domain WHERE domain_key = %(domain)s)"
    )
    pool = [row["chunk_id"] for row in connection.execute(
        f"{source} AND c.search_vector @@ {query}"
        f" ORDER BY ts_rank(c.search_vector, {query}) DESC, c.chunk_id LIMIT %(limit)s", {**values, "limit": limit})]
    if len(pool) < limit:
        count = " + ".join(f"CASE WHEN {like} THEN 1 ELSE 0 END" for like in likes)
        pool += [row["chunk_id"] for row in connection.execute(
            f"{source} AND NOT c.search_vector @@ {query} AND ({' OR '.join(likes)})"
            f" ORDER BY ({count}) DESC, c.chunk_id LIMIT %(limit)s", {**values, "limit": limit - len(pool)})]
    return pool


def _report(
    config: dict[str, Any], sets: list[QuestionSet], results: dict[str, dict[str, dict[str, Any]]], notes: dict[str, Any],
) -> dict[str, Any]:
    names = list(next(iter(results.values())))
    groups = {
        item.key: clusters({key: {passage.document_id for passage in question.passages}
                            for key, question in item.split("dev").items()})
        for item in sets
    }

    def compare(before: str, after: str, metric: str) -> dict[str, Any]:
        strata = {
            key: Stratum(
                [by_name[before][sample][metric] for sample in groups[key]],
                [by_name[after][sample][metric] for sample in groups[key]], list(groups[key].values()))
            for key, by_name in results.items()
        }
        options = {"resamples": config["resamples"], "seed": config["seed"], "confidence": config["confidence"]}
        better = sum(b < a for item in strata.values() for b, a in zip(item.before, item.after, strict=True))
        worse = sum(b > a for item in strata.values() for b, a in zip(item.before, item.after, strict=True))
        return {
            "before": before, "after": after, "metric": metric, "better": better, "worse": worse,
            "mcnemar_p": mcnemar_exact(better, worse),
            **paired_difference(list(strata.values()), **options),
            "sets": {key: paired_difference([item], **options) for key, item in strata.items()},
        }

    base = config["baseline"]
    planned = []
    for candidate in config["candidates"]:
        metric = BUDGET_METRIC if candidate["index"] == "piece" else "success@5"
        planned.append(compare(name_of(base, "hybrid"), name_of(candidate, "hybrid"), metric))
    for item, adjusted in zip(planned, holm([item["p_value"] for item in planned]), strict=True):
        item["adjusted_p"] = adjusted
        item["recommended"] = recommend(item)
    reference = [
        compare("text", name_of(base, "hybrid"), "success@5"),
        compare(name_of(base, "dense"), name_of(base, "hybrid"), "success@5"),
    ]
    for candidate in config["candidates"]:
        metric = BUDGET_METRIC if candidate["index"] == "piece" else "success@5"
        reference.append(compare(name_of(base, "dense"), name_of(candidate, "dense"), metric))

    summary = {}
    for name in names:
        rows = {key: list(by_name[name].values()) for key, by_name in results.items()}
        everything = [row for part in rows.values() for row in part]
        summary[name] = {"sets": {key: _means(part) for key, part in rows.items()}, "both": _means(everything)}
        metric = BUDGET_METRIC if name.endswith("|piece") else "success@5"
        strata = {
            key: Stratum([0.0] * len(group), [results[key][name][sample][metric] for sample in group], list(group.values()))
            for key, group in groups.items()
        }
        for values, parts in (
            *((summary[name]["sets"][key], [item]) for key, item in strata.items()),
            (summary[name]["both"], list(strata.values())),
        ):
            interval = paired_difference(
                parts, resamples=config["resamples"], seed=config["seed"], confidence=config["confidence"])
            values["interval"] = [interval["low"], interval["high"]]
    return {
        "schema": "search-baseline-v1", "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "split": "dev", "config": config,
        "question_sets": {item.key: {"file_sha256": item.file_sha256, "questions": len(groups[item.key]),
                                     "clusters": len(set(groups[item.key].values()))} for item in sets},
        "conditions": summary, "planned": planned, "reference": reference,
        "notes": {**notes, "query_ms": {key: round(float(np.median(values)), 1) for key, values in notes["query_ms"].items()}},
        "rows": results,
    }


def _means(rows: list[dict[str, Any]]) -> dict[str, Any]:
    means: dict[str, Any] = {m: fmean(row[m] for row in rows) for m in (*METRICS, BUDGET_METRIC) if m in rows[0]}
    if "judged@5" in rows[0]:
        means["judged@5"] = judged_share(rows)
    return {**means, "without_result": sum(not row["top"] for row in rows)}


def render(report: dict[str, Any]) -> str:
    def percent(value: float | None) -> str:
        return "" if value is None else f"{value * 100:.1f}"

    lines = [
        "# LLM 없는 검색 비교 (연습용 문항)", "",
        "| 조건 | 문항 | success@5 | 같은 글 양에서 성공 | 95% 구간 | nDCG@10 | MRR@10 | 채점된 비율 | 결과 없음 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for name, summary in report["conditions"].items():
        for key, values in (*summary["sets"].items(), ("합산", summary["both"])):
            cells = [percent(values.get(m)) for m in ("success@5", BUDGET_METRIC, "ndcg@10", "mrr@10", "judged@5")]
            cells.insert(2, " ~ ".join(percent(value) for value in values["interval"]))
            lines.append(f"| {name.replace('|', ' / ')} | {key} | {' | '.join(cells)} | {values['without_result']} |")
    for title, items in (("미리 정한 비교", report["planned"]), ("참고", report["reference"])):
        lines += ["", f"## {title}", "",
                  "| 전 | 후 | 차이(%p) | 95% 구간 | 좋아짐/나빠짐 | 보정한 p | 바꾸기 추천 |",
                  "| --- | --- | --- | --- | --- | --- | --- |"]
        for item in items:
            lines.append(
                f"| {item['before'].replace('|', ' / ')} | {item['after'].replace('|', ' / ')}"
                f" | {item['difference'] * 100:+.1f} | {item['low'] * 100:+.1f} ~ {item['high'] * 100:+.1f}"
                f" | {item['better']}/{item['worse']} | {format(item['adjusted_p'], '.3f') if 'adjusted_p' in item else ''}"
                f" | {'예' if item.get('recommended') else '아니요' if 'recommended' in item else ''} |")
    return "\n".join([*lines, "", "```json", json.dumps(report["notes"], ensure_ascii=False, indent=1), "```", ""])


def _ends_sentence(text: str, end: int) -> bool:
    return text[end:end + 1] == "\n" or (text[end - 1] in ".!?" and text[end:end + 1].isspace())
