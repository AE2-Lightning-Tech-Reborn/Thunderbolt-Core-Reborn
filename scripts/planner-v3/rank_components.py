"""Offline leave-one-pack-out component ranking experiment. Requires NumPy, never used by the game."""
import argparse
import json
from collections import defaultdict
from pathlib import Path

import numpy as np

from screen import STATUSES, load_checkpoints


FEATURES = ("graph_work", "keys", "patterns", "inputs", "sides", "alternatives", "stocked", "amount",
            "roots", "slots", "ready", "funded", "root_sides", "root_alternatives",
            "stock_fraction", "batch_fraction")
COLUMNS = ("dataset", "graph_group", "graph_id", *FEATURES)


def describe(r):
    x = [float(r[k]) for k in FEATURES]
    if not all(np.isfinite(v) and v >= 0 for v in x):
        raise ValueError("invalid entry feature")
    _, keys, patterns, inputs, sides, alternatives, stocked, _, roots, slots, ready, funded, _, _, _, _ = x
    return [*np.log1p(x), stocked / max(1, keys), alternatives / max(1, keys),
            sides / max(1, patterns + sides), inputs / max(1, inputs + patterns),
            ready / max(1, roots), funded / max(1, slots), float(keys == 0)]


def collect(files):
    scoring, x, hits, cheapest, packs, groups = [], [], [], [], [], []
    methods = None
    seen = set()
    budgets = set()
    for i, file in enumerate(files):
        checkpoints = load_checkpoints(file)
        if len(checkpoints) != 1:
            raise ValueError("one work checkpoint per screen required")
        budget, orders = next(iter(checkpoints.items()))
        budgets.add(budget)
        for key, rows in orders.items():
            if key in seen:
                raise ValueError(f"duplicate request across screens: {key}")
            seen.add(key)
            if any(row["status"] not in STATUSES or row["status"] == "time_cutoff" for row in rows.values()):
                raise ValueError(f"unknown or wall-time-dependent outcome: {key}")
            if methods is None:
                methods = sorted(rows)
            if any(not row.get(name) for row in rows.values() for name in COLUMNS):
                raise ValueError(f"missing entry features for {key}, enable -Dbench.entryFeatures=true")
            if methods != sorted(rows) or len({tuple(r[k] for k in COLUMNS) for r in rows.values()}) != 1:
                raise ValueError(f"unmatched methods or initial state: {key}")
            r = rows[methods[0]]
            dataset = r["dataset"]
            if not key.startswith(dataset + "/") or not r["graph_id"].startswith(dataset + "/"):
                raise ValueError(f"inconsistent dataset: {key}")
            groups.append(r["graph_group"])
            packs.append(dataset)
            scoring.append(i == 0)
            x.append(describe(r))
            costs = [int(rows[m]["cost"]) if rows[m]["status"] == "pass" else None for m in methods]
            low = min((v for v in costs if v is not None), default=None)
            hits.append([v is not None for v in costs])
            cheapest.append([v is not None and v == low for v in costs])
    if not methods or len(methods) < 2:
        raise ValueError("need at least two candidate methods")
    if len(budgets) != 1:
        raise ValueError("different budgets")
    return (methods, next(iter(budgets)), *map(np.array, (x, hits, cheapest, packs, groups, scoring)))


def fit(x, y, test, width, seed):
    """Full batch Adam on binary cross entropy. Zero hidden units gives logistic regression."""
    mu, scale = x.mean(axis=0), x.std(axis=0)
    x, test = [(a - mu) / np.where(scale > 1e-8, scale, 1) for a in (x, test)]
    rng = np.random.default_rng(seed)
    sizes = [x.shape[1]] + ([width] if width else []) + [y.shape[1]]
    params = []
    for a, b in zip(sizes, sizes[1:]):
        params.extend((rng.normal(0, np.sqrt(2 / (a + b)), (a, b)), np.zeros(b)))
    m, v = [[np.zeros_like(p) for p in params] for _ in range(2)]

    def forward(data):
        hidden = np.tanh(data @ params[0] + params[1]) if width else data
        z = hidden @ params[-2] + params[-1]
        return hidden, 1 / (1 + np.exp(-np.clip(z, -40, 40)))

    for step in range(1, 151):
        hidden, prediction = forward(x)
        error = (prediction - y) / len(y)
        grads = [hidden.T @ error, error.sum(axis=0)]
        if width:
            delta = (error @ params[-2].T) * (1 - hidden * hidden)
            grads = [x.T @ delta, delta.sum(axis=0), *grads]
        for i, (p, g) in enumerate(zip(params, grads)):
            m[i] = 0.9 * m[i] + 0.1 * g
            v[i] = 0.999 * v[i] + 0.001 * g * g
            p -= 0.02 * (m[i] / (1 - 0.9**step)) / (np.sqrt(v[i] / (1 - 0.999**step)) + 1e-8)
    return forward(test)[1]


def evaluate(files, seed=20261223):
    # The first screen is scored. Extra screens only augment training.
    # Exclude all samples of the held-out pack, including old versions.
    methods, budget, x, hit, cheap, packs, groups, evaluate_on = collect(files)
    report = {"work_per_attempt": budget, "methods": methods, "seed": seed, "orders": len(x), "folds": {}}
    totals = defaultdict(lambda: np.zeros(4, dtype=int))
    for pack in sorted(set(packs[evaluate_on])):
        train, test = packs != pack, (packs == pack) & evaluate_on
        if not np.any(train):
            raise ValueError("need more than one training pack")
        record = {"train": int(train.sum()), "test": int(test.sum()),
                  "any_success": int(hit[test].any(axis=1).sum()), "scores": {}}
        report["folds"][str(pack)] = record
        for objective, y in [("feasibility", hit), ("cost", cheap)]:
            prior = y[train].mean(axis=0)
            record[objective + "_prior"] = [methods[j] for j in np.argsort(-prior, kind="stable")[:2]]
            grouped = {g: y[train & (groups == g)].mean(axis=0) for g in set(groups[train])}
            scores = {"constant": np.tile(prior, (test.sum(), 1)),
                      "group": np.array([grouped.get(g, prior) for g in groups[test]]),
                      "logistic": fit(x[train], y[train], x[test], 0, seed),
                      "mlp": fit(x[train], y[train], x[test], 16, seed)}
            for policy, weights in scores.items():
                order = np.argsort(-weights, kind="stable", axis=1)
                picks = [int(np.take_along_axis(target[test], order[:, :k], axis=1).any(axis=1).sum())
                         for k in (1, 2) for target in (hit, cheap)]
                key = objective + "/" + policy
                record["scores"][key] = picks
                totals[key] += picks
    report["test"] = int(evaluate_on.sum())
    report["any_success"] = int(hit[evaluate_on].any(axis=1).sum())
    report["columns"] = ["top1_pass", "top1_cheapest", "top2_pass", "top2_cheapest"]
    report["scores"] = {k: v.tolist() for k, v in totals.items()}
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("test", type=Path, help="ComponentProbe CSV with -Dbench.entryFeatures=true")
    parser.add_argument("training", nargs="*", type=Path, help="optional training-only screens with the same methods")
    parser.add_argument("--seed", type=int, default=20261223)
    args = parser.parse_args()
    print(json.dumps(evaluate([args.test, *args.training], args.seed), indent=2))
