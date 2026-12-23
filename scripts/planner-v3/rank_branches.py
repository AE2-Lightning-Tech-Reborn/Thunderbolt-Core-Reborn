"""Score offline WIDEN branch choices with an entire modpack held out at a time."""
import argparse
import csv
import json
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

from rank_components import COLUMNS, describe, fit
from screen import STATUSES, load_checkpoints


def read(path, reference):
    """Require a continuous baseline-first sequence and cross-check the unmodified search."""
    plain = load_checkpoints(reference)
    runs = defaultdict(lambda: defaultdict(list))
    with path.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            key, work, rank = row["request"], int(row["budget"]), int(row["branch"])
            if (row["method"] != "WIDEN" or not key.startswith(row["dataset"] + "/")
                    or work <= 0 or not 0 <= int(row["consumed_work"]) <= work
                    or row["status"] not in STATUSES - {"time_cutoff"}
                    or row["status"] == "pass" and int(row["cost"]) < 0):
                raise ValueError(f"invalid branch for {key}")
            choices = runs[work][key]
            if len(choices) != rank or choices and any(choices[0][k] != row[k] for k in (*COLUMNS, "choices")):
                raise ValueError(f"invalid sequence or state for {key}")
            if rank or row["features"]:
                features = list(map(float, row["features"].split()))
                if len(features) != 21 or not np.isfinite(features).all() or features[0] != rank:
                    raise ValueError(f"invalid branch features for {key}")
            choices.append(row)
    if not runs or not runs.keys() <= plain.keys():
        raise ValueError("need a baseline control for every checkpoint")
    for work, orders in runs.items():
        if any(orders.keys() != comparison.keys() for comparison in plain.values()):
            raise ValueError("unmatched requests")
        for key, choices in orders.items():
            if int(choices[0]["choices"]) != len(choices) or bool(choices[0]["features"]) != (len(choices) > 1):
                raise ValueError(f"incomplete choice for {key}")
            control = plain[work][key].get("WIDEN")
            if not control or any(control[k] != choices[0][k] for k in (*COLUMNS, "consumed_work", "cost", "status")):
                raise ValueError(f"instrumentation changed baseline for {key}")
    return runs


def score(orders, selected, retry=False):
    """Count both attempts when retaining the incumbent, even if the retry fails."""
    counts = Counter(orders=len(orders))
    for key, rows in orders.items():
        costs = [int(row["cost"]) if row["status"] == "pass" else None for row in rows]
        pick = selected.get(key, 0)
        base, cost = costs[0], costs[pick]
        counts["work"] += int(rows[pick]["consumed_work"])
        if retry and pick:
            counts["additional"] += 1
            counts["work"] += int(rows[0]["consumed_work"])
            if base is not None and (cost is None or base < cost):
                cost = base
        if cost is not None:
            counts["solved"] += 1
            if cost == min(c for c in costs if c is not None):
                counts["cheapest"] += 1
            if base is None:
                counts["found"] += 1
            elif base != cost:
                counts["cheaper" if cost < base else "pricier"] += 1
                counts["delta"] += cost - base
        elif base is not None:
            counts["lost"] += 1
    return dict(counts)


def branch_features(row):
    features = np.array(list(map(float, row["features"].split())))
    return np.sign(features) * np.log1p(np.abs(features))


def holdout(x, y, packs, width, seed):
    prediction, prior = np.zeros_like(y), np.zeros_like(y)
    for pack in sorted(set(packs)):
        train = packs != pack
        prediction[~train] = fit(x[train], y[train], x[~train], width, seed)
        prior[~train] = y[train].mean(axis=0)
    return prediction, prior


def evaluate(test, training, seeds):
    x, y, packs, eligible, oracle = [], [], [], {}, {}
    retry_x, retry_y, retry_packs, retry_choices = [], [], [], {}
    if test.keys() & training.keys():
        raise ValueError("duplicate requests across screens")
    for key, rows in (test | training).items():
        if len(rows) < 2:
            continue
        costs = [int(row["cost"]) if row["status"] == "pass" else None for row in rows]
        best = min((cost for cost in costs if cost is not None), default=None)
        start, retry_start = len(x), len(retry_x)
        original, base = rows[0], costs[0]
        original_features = branch_features(original)
        # Only the optional retry sees the first attempt's result. Pay
        # for that search even if the model declines every alternative.
        context = [*describe(original), base is not None, np.log1p(float(base or 0)),
                   int(original["consumed_work"]) / int(original["budget"]), *original_features]
        for row, cost in zip(rows, costs):
            features = branch_features(row)
            x.append([*describe(row), *features])
            packs.append(row["dataset"])
            y.append([float(cost is not None), float(cost is not None and cost == best),
                      0 if cost is None else (best + 1) / (cost + 1)])
            if row is not original:
                improves = cost is not None and (base is None or cost < base)
                savings = 0
                if improves:
                    savings = 1 if base is None else (base - cost) / (base + 1)
                retry_x.append([*context, *features, *(features - original_features)])
                retry_y.append([float(improves), savings])
                retry_packs.append(row["dataset"])
        if key in test:
            eligible[key] = slice(start, len(x))
            retry_choices[key] = slice(retry_start, len(retry_x))
            oracle[key] = costs.index(best)
    if not eligible or len(set(packs)) < 2:
        raise ValueError("need eligible branches in the scored data and at least two packs")
    x, y, packs = map(np.array, (x, y, packs))
    retry_x, retry_y, retry_packs = map(np.array, (retry_x, retry_y, retry_packs))
    summary = {"features": x.shape[1], "examples": len(x), "eligible": len(eligible),
               "retry_features": retry_x.shape[1], "retry_examples": len(retry_x),
               "fixed": score(test, {}), "oracle": score(test, oracle),
               "second": score(test, dict.fromkeys(eligible, 1), retry=True)}
    # Keep a paid plan for the coverage-only comparison. A failed branch
    # can stop after exploring its choices or because it exhausted work.
    for name, outcomes in (("failed", {"none", "cutoff"}), ("none", {"none"}), ("cutoff", {"cutoff"})):
        picks = {key: 1 for key in eligible if test[key][0]["status"] in outcomes}
        summary["second_on_" + name] = score(test, picks, retry=True)
    for width, model in ((0, "logistic"), (16, "mlp")):
        for seed in seeds:
            prediction, _ = holdout(x, y, packs, width, seed)
            for i, label in enumerate(("pass", "cheapest", "ratio")):
                first = {k: int(np.argmax(prediction[s, i])) for k, s in eligible.items()}
                retry = {k: 1 + int(np.argmax(prediction[s, i][1:])) for k, s in eligible.items()}
                summary.setdefault(model + "/" + label, {})[seed] = {
                    "first": score(test, first), "retry": score(test, retry, retry=True)}
            # Estimate incremental value above the held-in packs' mean.
            # No test outcomes or timing data set the retry threshold.
            gain, prior = holdout(retry_x, retry_y, retry_packs, width, seed)
            for i, label in enumerate(("wins", "savings")):
                retry = {}
                for key, s in retry_choices.items():
                    j = int(np.argmax(gain[s, i]))
                    if gain[s, i][j] > prior[s, i][j]:
                        retry[key] = j + 1
                summary.setdefault(model + "/selective_" + label, {})[seed] = score(test, retry, retry=True)
    return summary


def pairwise(test, training, seeds):
    """Compare each alternative to the original using only the two pre-search states."""
    if test.keys() & training.keys():
        raise ValueError("duplicate requests across screens")
    x, y, packs, choices = [], [], [], {}
    for key, rows in (test | training).items():
        if len(rows) < 2:
            continue
        original = rows[0]
        start = len(x)
        feature = branch_features(original)
        base = int(original["cost"]) if original["status"] == "pass" else None
        for row in rows[1:]:
            other = branch_features(row)
            x.append([*describe(original), *feature, *other, *(other - feature)])
            cost = int(row["cost"]) if row["status"] == "pass" else None
            # Both failed or delivered at equal cost. Still score the pair
            # at test time, but don't train on this uninformative outcome.
            y.append(-1 if cost == base else int(cost is not None and (base is None or cost < base)))
            packs.append(original["dataset"])
        if key in test:
            choices[key] = slice(start, len(x))
    if not choices or len(set(packs)) < 2:
        raise ValueError("need eligible branches in the scored data and at least two packs")
    x, y, packs = map(np.array, (x, y, packs))
    output = {"features": x.shape[1], "pairs": len(x), "informative": int((y >= 0).sum())}
    for width, model in ((0, "logistic"), (16, "mlp")):
        output[model] = {}
        for seed in seeds:
            # Leave ties on the original branch, including packs for which
            # the other packs supply no disagreement to learn from.
            weights = np.full(len(x), 0.5)
            for pack in sorted(set(packs)):
                train = (packs != pack) & (y >= 0)
                if train.any():
                    weights[packs == pack] = fit(x[train], y[train, None], x[packs == pack], width, seed)[:, 0]
            first, retry, failed = {}, {}, {}
            for key, s in choices.items():
                selected = int(np.argmax(weights[s]))
                if weights[s][selected] > 0.5:
                    first[key] = 1 + selected
                retry[key] = 1 + selected
                if test[key][0]["status"] != "pass":
                    failed[key] = 1 + selected
            output[model][seed] = {
                "first": score(test, first), "retry": score(test, retry, retry=True),
                "failed": score(test, failed, retry=True),
                "guarded": score(test, first | failed, retry=True)}
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("branches", type=Path)
    parser.add_argument("screen", type=Path, help="matching unmodified ComponentProbe CSV including WIDEN")
    parser.add_argument("--training", type=Path, nargs=2, metavar=("BRANCHES", "SCREEN"))
    parser.add_argument("--seeds", type=int, nargs="+", default=[20261223])
    parser.add_argument("--pairwise", action="store_true", help="train on non-tied comparisons to the first branch")
    args = parser.parse_args()
    test = read(args.branches, args.screen)
    extra = read(*args.training) if args.training else {work: {} for work in test}
    if test.keys() != extra.keys():
        raise ValueError("unmatched branch checkpoints")
    experiment = pairwise if args.pairwise else evaluate
    print(json.dumps({w: experiment(test[w], extra[w], args.seeds) for w in sorted(test)}, indent=2))


if __name__ == "__main__":
    main()
