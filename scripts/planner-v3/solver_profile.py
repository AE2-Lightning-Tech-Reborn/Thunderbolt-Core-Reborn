"""Fit auditable scheduling priors from independent numeric searches, grouped by original graph."""
import argparse
import csv
import hashlib
import json
import math
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path


METHODS = ("PRIMARY", "RETRY", "CUTS", "REVERSE", "FRACTIONAL", "DEMAND")
BINS = (0, 1024, 4096, 16384, 65536)


def load(path):
    models = defaultdict(dict)
    checkpoints = defaultdict(lambda: defaultdict(dict))
    descriptions = {}
    with path.open(newline="") as source:
        for row in csv.DictReader(source):
            if row["method"] not in METHODS:
                continue
            key = row["graph_id"], row["model_id"]
            budget, work, first = (int(row[name]) for name in ("budget", "work", "first_vector_work"))
            if budget <= 0 or not 0 <= work <= budget or not -1 <= first <= work:
                raise ValueError(f"invalid work accounting for {key}")
            if row["status"] not in ("vector", "numeric_infeasible", "cutoff", "time_cutoff"):
                raise ValueError(f"invalid numeric status for {key}")
            if any(row[name] not in ("true", "false") for name in ("optimal", "exhausted", "incomplete")):
                raise ValueError(f"invalid boolean observation for {key}")
            description = tuple(row[name] for name in ("request", "dataset", "family", "group", "mode",
                                                       "patterns", "variables", "rows"))
            if key in descriptions and descriptions[key] != description:
                raise ValueError(f"inconsistent numeric model features for {key}")
            descriptions[key] = description
            runs = checkpoints[key][row["method"]]
            if budget in runs:
                raise ValueError(f"duplicate numeric attempt for {key}/{row['method']}/{budget}")
            runs[budget] = row
    for key, methods in checkpoints.items():
        if set(methods) != set(METHODS):
            raise ValueError(f"incomplete independent methods for {key}")
        budgets = {tuple(sorted(runs)) for runs in methods.values()}
        if len(budgets) != 1:
            raise ValueError(f"different work checkpoints for {key}")
        for method, runs in methods.items():
            models[key][method] = runs[max(runs)]
    for key, runs in models.items():
        if set(runs) != set(METHODS):
            raise ValueError(f"incomplete independent methods for {key}")
    if not models:
        raise ValueError("empty numeric screen")
    return models


def held_out(graph):
    return int.from_bytes(hashlib.sha256(graph.encode()).digest()[:8], "big") % 5 == 0


def event(row, goal):
    # Before an incumbent, a completed negative search also avoids further work.
    # This is only a statement about the sampled numeric model.
    if row["status"] == "numeric_infeasible":
        return int(row["work"])
    if goal == "feasible":
        value = int(row["first_vector_work"])
        return value if value >= 0 else math.inf
    if row["optimal"] == "true" or row["status"] == "numeric_infeasible":
        return int(row["work"])
    return math.inf


@dataclass(frozen=True)
class Episode:
    events: tuple
    ends: tuple
    weight: float
    quantum: int
    graph: str


def episodes(models, goal, start, quantum=256):
    result = []
    eligible = []
    for (graph, _), runs in models.items():
        events = tuple(event(runs[method], goal) for method in METHODS)
        if min(events) <= start:
            continue
        eligible.append((graph, runs, events))
    counts = Counter(graph for graph, _, _ in eligible)
    for graph, runs, events in eligible:
        ends = tuple(int(runs[method]["work"]) if runs[method]["exhausted"] == "true"
                     or runs[method]["incomplete"] == "true" else math.inf for method in METHODS)
        first = next(iter(runs.values()))
        indivisible_scan = math.ceil((int(first["rows"]) + 2) * (int(first["variables"]) + 2) / 16)
        effective_quantum = max(quantum, indivisible_scan)
        result.append(Episode(tuple(t - start for t in events), tuple(t - start for t in ends),
                              1 / counts[graph], effective_quantum, graph))
    return result


def simulated_work(episode, weights, cap=65536):
    events, ends, quantum = episode.events, episode.ends, episode.quantum
    spent = [0] * len(METHODS)
    service = [0.] * len(METHODS)
    total = 0
    while total < cap:
        eligible = [i for i in range(len(METHODS)) if spent[i] < ends[i]]
        if not eligible:
            break
        i = min(eligible, key=lambda j: (service[j] + quantum / weights[j], -weights[j], j))
        amount = min(quantum, ends[i] - spent[i], cap - total)
        if events[i] <= spent[i] + amount:
            return total + min(amount, events[i] - spent[i])
        spent[i] += amount
        service[i] += amount / weights[i]
        total += amount
    return cap


def score(data, weights):
    total = 0.
    for episode in data:
        work = simulated_work(episode, weights)
        # Integrated capped work values reward early success and retain the difficult tail.
        total += episode.weight * sum(min(work, limit) / limit for limit in (1024, 4096, 16384, 65536))
    return total / sum(e.weight for e in data) if data else 0.


def fit(data):
    neutral = (1.,) * len(METHODS)
    best, best_score = neutral, score(data, neutral)
    candidates = [neutral]
    for first in range(len(METHODS)):
        for rest in (.25, .5, 1.):
            candidates.append(tuple(4. if i == first else rest for i in range(len(METHODS))))
        for second in range(first):
            candidates.append(tuple(4. if i in (first, second) else .25 for i in range(len(METHODS))))
    for weights in candidates:
        measured = score(data, weights)
        if measured < best_score - 1e-9:
            best, best_score = weights, measured
    return best, best_score, score(data, neutral)


def report(models):
    output = {}
    groups = sorted({next(iter(runs.values()))["group"] for runs in models.values()})
    for group in groups:
        selected = [runs for runs in models.values() if next(iter(runs.values()))["group"] == group]
        methods = {}
        for method in METHODS:
            rows = [runs[method] for runs in selected]
            methods[method] = {"models": len(rows), "vectors": sum(r["status"] == "vector" for r in rows),
                               "optimal_vectors": sum(r["optimal"] == "true" for r in rows),
                               "numeric_infeasible": sum(r["status"] == "numeric_infeasible" for r in rows),
                               "time_cutoffs": sum(r["status"] == "time_cutoff" for r in rows),
                               "mean_work": sum(int(r["work"]) for r in rows) / len(rows)}
        complementary = {}
        for first in METHODS:
            complementary[first] = {second: sum(runs[first]["status"] != "vector"
                                               and runs[second]["status"] == "vector" for runs in selected)
                                    for second in METHODS if second != first}
        output[group] = {"methods": methods, "additional_vectors_after_failure": complementary}
    return output


def train(path, properties, audit, prefix, quantum=256):
    if quantum <= 0:
        raise ValueError("quantum must be positive")
    models = load(path)
    eligible = {key: runs for key, runs in models.items() if key[0].startswith(prefix)}
    if not eligible:
        raise ValueError("no training graphs with the explicit training prefix")
    training = {key: runs for key, runs in eligible.items() if not held_out(key[0])}
    validation = {key: runs for key, runs in eligible.items() if held_out(key[0])}
    external = {key: runs for key, runs in models.items() if key not in eligible}
    buckets = defaultdict(dict)
    for key, runs in training.items():
        first = next(iter(runs.values()))
        buckets[first["family"]][key] = runs
        buckets[first["group"].rsplit(".", 1)[0]][key] = runs
        buckets[first["group"]][key] = runs
    lines = ["# Offline numeric-model priors. Unobserved groups and stages retain weight 1.",
             "# Trained with solver_profile.py. See the adjacent experiment report for scope."]
    fitted = {}
    for group, selected in sorted(buckets.items()):
        selected_validation = {key: runs for key, runs in validation.items()
                               if group in (next(iter(runs.values()))["family"],
                                            next(iter(runs.values()))["group"].rsplit(".", 1)[0],
                                            next(iter(runs.values()))["group"])}
        for goal in ("feasible", "optimal"):
            for bin_id, start in enumerate(BINS):
                data = episodes(selected, goal, start, quantum)
                independent_graphs = len({episode.graph for episode in data})
                if len(data) < 20 or independent_graphs < 20:
                    continue
                weights, measured, neutral = fit(data)
                check = episodes(selected_validation, goal, start, quantum)
                validation_score, validation_neutral = score(check, weights), score(check, (1.,) * len(METHODS))
                # Model selection uses training only. Validation is retained for independent review.
                key = f"{group}.{goal}.{bin_id}"
                fitted[key] = {"episodes": len(data), "independent_graphs": independent_graphs,
                               "weights": dict(zip(METHODS, weights)), "training_score": measured,
                               "neutral_training_score": neutral, "validation_episodes": len(check),
                               "validation_score": validation_score, "neutral_validation_score": validation_neutral}
                for method, weight in zip(METHODS, weights):
                    lines.append(f"{group}.{method}.{goal}.{bin_id}={weight:g}")
    temporary = properties.with_suffix(properties.suffix + ".tmp")
    temporary.write_text("\n".join(lines) + "\n")
    temporary.replace(properties)
    document = {"input_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "training_prefix": prefix, "split": "sha256(graph_id) first 8 bytes modulo 5, zero held out",
                "training_graphs": sorted({key[0] for key in training}),
                "validation_graphs": sorted({key[0] for key in validation}),
                "external_graphs": sorted({key[0] for key in external}),
                "scheduler_quantum": quantum,
                "training_models": len(training), "validation_models": len(validation),
                "external_models": len(external), "fitted": fitted, "all_models": report(models),
                "pre_incumbent_event": "first numeric vector or completed numeric infeasibility proof",
                "limitations": ["Numeric-model outcomes do not establish original-graph executability.",
                                "Scheduling simulation omits shared incumbents and online progress rewards.",
                                "Later-stage observations are independent single-strategy runs, not recorded live-portfolio histories.",
                                "Final acceptance requires fresh whole-order physical replay."]}
    audit.write_text(json.dumps(document, indent=2) + "\n")
    print(f"Trained on {len(training)} models, held out {len(validation)}, external {len(external)}")
    print(f"Wrote {len(fitted)} group and stage profiles")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--properties", type=Path, required=True)
    parser.add_argument("--audit", type=Path, required=True)
    parser.add_argument("--train-prefix", default="generated-")
    parser.add_argument("--quantum", type=int, default=256,
                        help="scheduler quantum used when fitting this runtime variant")
    args = parser.parse_args()
    train(args.csv, args.properties, args.audit, args.train_prefix, args.quantum)
