"""Compares conditions that answered the same frozen questions and judges the result by criteria fixed beforehand."""

from __future__ import annotations

import json
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from statistics import fmean
from typing import Any, Callable

import numpy as np
import yaml

from .graded_metrics import METRICS, score
from .paired_stats import Stratum, clusters, holm, mcnemar_exact, paired_difference
from .question_set import Question, QuestionSet, load_question_set


DEPTH = 10
# With fewer questions an interval says little, so only the counts are shown.
MIN_SLICE = 30
# Multiplies the standard error: 5% two-sided significance and 80% power.
DETECTABLE = 1.96 + 0.84

Rows = dict[str, dict[str, dict[str, Any]]]


def run_condition_comparison(
    *, criteria_path: Path, rankings_paths: list[Path], labels_paths: list[Path], output_dir: Path,
) -> dict[str, Any]:
    criteria = yaml.safe_load(criteria_path.read_text(encoding="utf-8"))
    labels = {}
    for path in labels_paths:
        content = json.loads(path.read_text(encoding="utf-8"))
        if labels.setdefault(content["question_set"], path) != path:
            raise ValueError(f"Two label files were given for {content['question_set']}.")
    sets = {}
    for entry in criteria["question_sets"]:
        manifest = Path(entry["manifest"])
        question_set = load_question_set(manifest, labels.get(manifest.name.removesuffix(".manifest.json")))
        if question_set.file_sha256 != entry["file_sha256"]:
            raise ValueError(f"The criteria name another version of {question_set.key}.")
        sets[question_set.key] = question_set
    rankings = [json.loads(path.read_text(encoding="utf-8")) for path in rankings_paths]
    report = compare_conditions(criteria, sets, rankings)

    output_dir.mkdir(parents=True, exist_ok=True)
    name = f"condition_comparison_{report['split']}_{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}"
    json_path, markdown_path = output_dir / f"{name}.json", output_dir / f"{name}.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
    markdown_path.write_text(render_report(report), encoding="utf-8")
    return {
        "json": str(json_path),
        "markdown": str(markdown_path),
        "verdicts": {item["name"]: item["verdict"]["result"] for item in report["comparisons"] if item["verdict"]},
    }


def compare_conditions(
    criteria: dict[str, Any], sets: dict[str, QuestionSet], rankings: list[dict[str, Any]],
) -> dict[str, Any]:
    split = _shared_split(rankings)
    if split == "test" and criteria["status"] != "confirmed":
        raise ValueError(f"The criteria are still {criteria['status']}. Confirm them before judging the test questions.")
    planned = [(item, True) for item in criteria["primary_comparisons"]]
    planned += [(item, False) for item in criteria["reference_comparisons"]]
    rows = _aligned_rows(sets, rankings, split)
    available = set.intersection(*(set(by_mode) for by_mode in rows.values()))
    missing = {
        mode for item in criteria["primary_comparisons"] for mode in (item["before"], item["after"])
    } - available
    if missing:
        raise ValueError(f"A primary comparison needs {', '.join(sorted(missing))} for every question set.")
    conditions = _checked_conditions(rows, rankings)

    asked = {key: sets[key].split(split) for key in rows}
    scores = {
        key: {
            mode: {sample_id: score(asked[key][sample_id], row["chunk_ids"]) for sample_id, row in by_sample.items()}
            for mode, by_sample in by_mode.items()
        }
        for key, by_mode in rows.items()
    }
    for mode, summary in conditions.items():
        found = [scores[key][mode] for key in rows if mode in scores[key]]
        summary.update({
            metric: fmean(item[metric] for by_sample in found for item in by_sample.values())
            for metric in (*METRICS, "judged@5")
        })

    view = _View(criteria, sets, asked, rows, scores, {
        ranking["dataset"]["key"]: set(ranking["memory_covered"])
        for ranking in rankings if ranking.get("memory_covered") is not None
    })
    comparisons = [
        view.compare(item, primary) for item, primary in planned if {item["before"], item["after"]} <= available
    ]
    _judge(comparisons, criteria, split)
    return {
        "schema": "condition-comparison-v1",
        "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "split": split,
        "criteria": criteria,
        "question_sets": {
            key: {
                "version": sets[key].version, "file_sha256": sets[key].file_sha256,
                "label_version": sets[key].label_version, "questions": len(asked[key]),
            }
            for key in rows
        },
        "runs": [
            {key: ranking.get(key) for key in ("experiment_key", "experiment_run_id", "config_hash", "eval_concurrency")}
            for ranking in rankings
        ],
        "conditions": conditions,
        "comparisons": comparisons,
        "not_compared": [
            item["name"] for item, _ in planned if not {item["before"], item["after"]} <= available
        ],
    }


def _shared_split(rankings: list[dict[str, Any]]) -> str:
    splits = {ranking["split"] for ranking in rankings}
    if len(splits) != 1:
        raise ValueError(f"The runs must use one split, found {sorted(splits) or 'no runs'}.")
    return splits.pop()


def _aligned_rows(sets: dict[str, QuestionSet], rankings: list[dict[str, Any]], split: str) -> dict[str, Rows]:
    """Rows by set, mode and sample. Every mode must have asked every question of the split exactly once."""
    rows: dict[str, Rows] = {}
    problems = []
    for ranking in rankings:
        key = ranking["dataset"]["key"]
        if key not in sets or ranking["dataset"]["file_sha256"] != sets[key].file_sha256:
            raise ValueError(f"The run {ranking['experiment_key']} used another file than the criteria name for {key}.")
        if ranking["depth"] < DEPTH:
            raise ValueError(f"The run {ranking['experiment_key']} kept {ranking['depth']} of the {DEPTH} results needed.")
        by_mode: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for row in ranking["rows"]:
            by_mode[row["mode"]].append(row)
        expected = set(sets[key].split(split))
        for mode, found in by_mode.items():
            if mode in rows.setdefault(key, {}):
                raise ValueError(f"Two runs contain {mode} for {key}. Choose one.")
            rows[key][mode] = {row["sample_id"]: row for row in found}
            counts = {
                "missing": len(expected - set(rows[key][mode])),
                "unknown": len(set(rows[key][mode]) - expected),
                "repeated": len(found) - len(rows[key][mode]),
            }
            if any(counts.values()):
                problems.append(f"{key} {mode}: " + ", ".join(f"{count} {name}" for name, count in counts.items() if count))
    absent = sorted(set(sets) - set(rows))
    if absent:
        raise ValueError(f"No run was given for {', '.join(absent)}.")
    if problems:
        raise ValueError("The conditions did not answer the same questions. " + "; ".join(problems))
    return rows


def _checked_conditions(rows: dict[str, Rows], rankings: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    """Stops when a mode was not one condition, or when modes differ in more than rewriting, memory and anchors."""
    found: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for by_mode in rows.values():
        for mode, by_sample in by_mode.items():
            found[mode] += by_sample.values()

    # Snapshots belong to one question set, so they are compared within it.
    for key, by_mode in rows.items():
        snapshots = set()
        for mode, by_sample in by_mode.items():
            distinct = {_identity(row["condition"]) for row in by_sample.values()}
            if len(distinct) > 1:
                raise ValueError(f"{key} {mode} ran under {len(distinct)} conditions.")
            condition = next(iter(by_sample.values()))["condition"]
            if condition["memory"]:
                snapshots.add(json.dumps([condition.get("sourceGatingRunIds"), condition.get("gatingPreset")]))
        if len(snapshots) > 1:
            raise ValueError(f"The conditions of {key} used different memory snapshots.")

    settings = {name: set() for name in ("retrieverMode", "embeddingModel", "rerankerModel", "rewriteModel")}
    for items in found.values():
        for condition in (item["condition"] for item in items):
            for name, values in settings.items():
                if name != "rewriteModel" or condition["rewrite"]:
                    values.add(condition.get(name))
    settings["rewrite_rule"] = {json.dumps(ranking.get("rewrite_rule"), sort_keys=True) for ranking in rankings}
    different = {name: sorted(map(str, values)) for name, values in settings.items() if len(values) > 1}
    if different:
        raise ValueError(f"The conditions differ in more than the compared parts: {different}.")

    return {
        mode: {
            "questions": len(items),
            "adopted": sum(item["rewrite_applied"] for item in items),
            # A failed rewrite searched with the original question. That is what a user would get, so it stays scored.
            "rewrite_failed": sum(item["rewrite_failed"] for item in items),
            "mean_latency_ms": fmean(item["latency_ms"] for item in items),
            "p95_latency_ms": float(np.quantile([item["latency_ms"] for item in items], 0.95)),
            "llm_calls_per_question": fmean(item["llm_calls"] for item in items),
        }
        for mode, items in found.items()
    }


def _identity(condition: dict[str, Any]) -> str:
    return json.dumps({key: value for key, value in condition.items() if key != "memoryCount"}, sort_keys=True)


class _View:
    """The scored questions of all sets, and the ways to compare or cut them."""

    def __init__(self, criteria, sets, asked, rows, scores, covered) -> None:
        self.criteria = criteria
        self.sets: dict[str, QuestionSet] = sets
        self.asked: dict[str, dict[str, Question]] = asked
        self.rows: dict[str, Rows] = rows
        self.scores = scores
        self.covered: dict[str, set[str]] = covered
        self.cluster = {
            key: clusters({
                sample_id: {passage.document_url for passage in question.passages}
                for sample_id, question in questions.items()
            })
            for key, questions in asked.items()
        }

    def compare(self, item: dict[str, str], primary: bool) -> dict[str, Any]:
        before, after = item["before"], item["after"]
        everything = {key: list(questions) for key, questions in self.asked.items()}
        main = self.criteria["primary_metric"]
        return {
            "name": item["name"], "before": before, "after": after, "primary": primary, "verdict": None,
            "metrics": {
                metric: {
                    "both": self._measure(before, after, metric, everything),
                    "sets": {
                        key: self._measure(before, after, metric, {key: ids}) for key, ids in everything.items()
                    },
                }
                for metric in METRICS
            },
            "best_choice": self._best_choice(before, after, main),
            "slices": self._slices(before, after, main),
        }

    def _measure(self, before: str, after: str, metric: str, chosen: dict[str, list[str]]) -> dict[str, Any]:
        strata = [
            Stratum(
                before=[self.scores[key][before][sample_id][metric] for sample_id in ids],
                after=[self.scores[key][after][sample_id][metric] for sample_id in ids],
                cluster=[self.cluster[key][sample_id] for sample_id in ids],
            )
            for key, ids in chosen.items() if ids
        ]
        first = [value for stratum in strata for value in stratum.before]
        second = [value for stratum in strata for value in stratum.after]
        better = sum(new > old for old, new in zip(first, second, strict=True))
        worse = sum(new < old for old, new in zip(first, second, strict=True))
        measured = {
            "questions": len(first), "before": fmean(first), "after": fmean(second), "better": better, "worse": worse,
            **paired_difference(
                strata, resamples=self.criteria["resamples"], seed=self.criteria["seed"],
                confidence=self.criteria["confidence"],
            ),
        }
        measured["detectable_difference"] = DETECTABLE * measured.pop("standard_error")
        if metric == "success@5":
            measured["mcnemar_p"] = mcnemar_exact(better, worse)
        return measured

    def _best_choice(self, before: str, after: str, metric: str) -> float:
        """The score if someone who knows the answers picked the better result for every question."""
        best = []
        for key, questions in self.asked.items():
            for sample_id, question in questions.items():
                options = [
                    self.rows[key][before][sample_id]["chunk_ids"], self.rows[key][after][sample_id]["chunk_ids"],
                    *self.rows[key][after][sample_id]["candidate_chunk_ids"],
                ]
                best.append(max(score(question, ranked)[metric] for ranked in options))
        return fmean(best)

    def _slices(self, before: str, after: str, metric: str) -> list[dict[str, Any]]:
        def cut(keep: Callable[[str, Question], bool], keys=None) -> dict[str, list[str]]:
            return {
                key: [sample_id for sample_id, question in questions.items() if keep(key, question)]
                for key, questions in self.asked.items() if keys is None or key in keys
            }

        facets = Counter(
            (name, value) for questions in self.asked.values()
            for question in questions.values() for name, value in question.facets.items()
        )
        cuts = [
            (name, value, cut(lambda _, question, name=name, value=value: question.facets[name] == value))
            for name, value in sorted(facets)
        ]
        if self.covered:
            cuts += [
                ("memory", "covered", cut(lambda key, question: question.sample_id in self.covered[key], self.covered)),
                ("memory", "not_covered",
                 cut(lambda key, question: question.sample_id not in self.covered[key], self.covered)),
            ]
        cuts.append((
            "near_duplicates", "removed",
            cut(lambda key, question: question.sample_id not in self.sets[key].near_duplicates),
        ))
        result = []
        for facet, value, chosen in cuts:
            if not any(chosen.values()):
                continue
            measured = self._measure(before, after, metric, chosen)
            # A test on every slice would find something by chance, so slices carry no p-values.
            shown = ["questions", "before", "after", "better", "worse", "difference"]
            shown += ["low", "high"] if measured["questions"] >= MIN_SLICE else []
            result.append({"facet": facet, "value": value, **{name: measured[name] for name in shown}})
        return result


def _judge(comparisons: list[dict[str, Any]], criteria: dict[str, Any], split: str) -> None:
    metric, margin = criteria["primary_metric"], criteria["minimum_difference"]
    primary = [item for item in comparisons if item["primary"]]
    adjusted = holm([item["metrics"][metric]["both"]["p_value"] for item in primary])
    for item, p_holm in zip(primary, adjusted, strict=True):
        both = item["metrics"][metric]["both"]
        both["p_holm"] = p_holm
        if split != "test":
            item["verdict"] = {"result": None, "reason": "연습용 문항은 설정을 고르는 데만 쓴다."}
            continue
        significant = p_holm < 1 - criteria["confidence"]
        opposite = [key for key, value in item["metrics"][metric]["sets"].items() if value["difference"] < 0]
        if both["low"] > 0 and significant and not opposite:
            small = both["difference"] < margin
            verdict = ("효과 있음", f"개선이 {_points(margin)}보다 작다." if small else "구간 전체가 0보다 크다.")
        elif both["high"] < 0 and significant:
            verdict = ("나빠짐", "구간 전체가 0보다 작다.")
        elif -margin < both["low"] and both["high"] < margin:
            verdict = ("의미 있는 차이 없음", f"구간이 ±{_points(margin)} 안에 있다.")
        elif both["low"] > 0 and opposite:
            verdict = ("판단할 수 없음", f"합치면 좋아졌지만 {', '.join(opposite)}에서는 나빠졌다.")
        else:
            verdict = ("판단할 수 없음", "구간이 0이나 의미 있는 차이의 경계를 포함한다.")
        item["verdict"] = {"result": verdict[0], "reason": verdict[1]}


def _points(value: float) -> str:
    return f"{value * 100:.1f}%p"


def render_report(report: dict[str, Any]) -> str:
    criteria = report["criteria"]
    metric = criteria["primary_metric"]
    percent = f"{criteria['confidence']:.0%}"

    def signed(value: float) -> str:
        return f"{value * 100:+.1f}"

    def interval(value: dict[str, Any]) -> str:
        return f"{signed(value['low'])} ~ {signed(value['high'])}" if "low" in value else "문항이 적어 표시하지 않음"

    lines = [
        "# 조건 비교", "",
        f"- 문항: {'시험용' if report['split'] == 'test' else '연습용'} "
        + ", ".join(
            f"{key} {item['questions']}개(문항 {item['version']}, 정답 {item['label_version']})"
            for key, item in report["question_sets"].items()),
        f"- 판정 기준: v{criteria['version']} ({criteria['status']}), 주 지표 {metric}, "
        f"의미 있는 차이 {_points(criteria['minimum_difference'])}",
        "- success@5는 상위 5개에 정답이 하나라도 있는 문항의 비율이다. 차이의 단위는 %p다.", "",
        "## 판정", "", f"| 비교 | 전 | 후 | 차이 | {percent} 구간 | 좋아짐/나빠짐 | p(보정) | 찾아낼 수 있는 차이 | 판정 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for item in report["comparisons"]:
        both = item["metrics"][metric]["both"]
        if item["primary"]:
            verdict = item["verdict"]
            lines.append(
                f"| {item['name']} | {both['before']:.1%} | {both['after']:.1%} | {signed(both['difference'])} | "
                f"{interval(both)} | {both['better']}/{both['worse']} | {both['p_holm']:.4f} | "
                f"{_points(both['detectable_difference'])} | {verdict['result'] or '판정하지 않음'}. {verdict['reason']} |")
    lines += [
        "", "## 문서별 결과와 다른 지표", "",
        f"| 비교 | 지표 | 문서 | 전 | 후 | 차이 | {percent} 구간 | 좋아짐/나빠짐 | p |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for item in report["comparisons"]:
        name = item["name"] if item["primary"] else f"{item['name']} (참고)"
        for metric_name, measured in item["metrics"].items():
            for label, value in (("합침", measured["both"]), *measured["sets"].items()):
                lines.append(
                    f"| {name} | {metric_name} | {label} | {value['before']:.3f} | {value['after']:.3f} | "
                    f"{signed(value['difference'])} | {interval(value)} | {value['better']}/{value['worse']} | "
                    f"{value['p_value']:.4f} |")
    lines += [
        "", "## 조건별 상태", "",
        "| 조건 | 문항 | success@5 | 채택 | 재작성 실패 | 채점된 비율(상위 5) | 지연 평균 | 지연 p95 | 문항당 LLM 호출 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for mode, item in report["conditions"].items():
        lines.append(
            f"| {mode} | {item['questions']} | {item['success@5']:.1%} | {item['adopted']} | {item['rewrite_failed']} | "
            f"{item['judged@5']:.1%} | {item['mean_latency_ms']:.0f}ms | {item['p95_latency_ms']:.0f}ms | "
            f"{item['llm_calls_per_question']:.2f} |")
    concurrency = {run["eval_concurrency"] for run in report["runs"]}
    lines += ["", f"재작성에 실패한 문항은 원 질문으로 검색한 결과로 채점했다. 지연은 동시에 {sorted(map(str, concurrency))}개씩 "
                  "보낸 상태에서 쟀다."]
    lines += ["", "정답을 알고 문항마다 더 나은 쪽을 골랐을 때의 상한선(실제로는 쓸 수 없다): " + ", ".join(
        f"{item['name']} {item['best_choice']:.1%}" for item in report["comparisons"] if item["primary"])]
    lines += [
        "", "## 나눠 보기 (탐색용)", "",
        "여러 번 나눠 보면 우연히 큰 차이가 나올 수 있다. 결론으로 쓰지 않고 다음에 확인할 것을 찾는 데만 쓴다.", "",
        f"| 비교 | 기준 | 값 | 문항 | 전 | 후 | 차이 | {percent} 구간 |", "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for item in report["comparisons"]:
        for part in item["slices"] if item["primary"] else ():
            lines.append(
                f"| {item['name']} | {part['facet']} | {part['value']} | {part['questions']} | {part['before']:.1%} | "
                f"{part['after']:.1%} | {signed(part['difference'])} | {interval(part)} |")
    if report["not_compared"]:
        lines += ["", f"실행하지 않은 조건이 있어 비교하지 않은 것: {', '.join(report['not_compared'])}"]
    return "\n".join(lines) + "\n"
