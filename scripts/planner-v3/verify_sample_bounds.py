"""Check independent material bounds on a V3 pass of the frozen real orders."""
import argparse
from collections import Counter
import json
from math import gcd
from pathlib import Path

from replay_samples import MANIFEST, partial_rows, sample_inputs, verify
from verify_shortages import read_recipes, read_stock, reachable, reachable_targets, valid, value

CERTIFICATES = Path(__file__).with_name("sample-bounds-20261219.json")


def upper_bound(routes, stock, target, weights):
    """Use only exact integer arithmetic, including side outputs and net batch sizes."""
    if type(weights.get(target)) is not int or weights[target] <= 0:
        raise ValueError("expected positive target weight")
    ceiling = value(stock.items(), weights) // weights[target]
    if not valid(routes, stock, target, ceiling + 1, weights):
        raise ValueError("invalid conservation weights")
    # Before delivery, final stock differs from initial stock by an integer
    # combination of net batch changes. Include consumers and repeated slots.
    unit = 0
    for inputs, outputs in routes:
        delta = sum(n for k, n in outputs if k == target) - sum(n for k, n in inputs if k == target)
        unit = gcd(unit, delta)
        if unit == 1:
            return ceiling
    initial = stock[target]
    return initial if not unit else initial + (ceiling - initial) // unit * unit


def classify(recipes, stocks, records, certificates, quantities=None):
    targets = {name: {t - 1 for s, t, _ in records if s == name} for name in stocks}
    produced = {name: {k for _, outputs in reachable_targets(recipes, stock, targets[name]) for k, _ in outputs}
                for name, stock in stocks.items()}
    bounds = {}
    for key, prices in certificates.items():
        name, handle = key.split("/")
        target = int(handle) - 1
        if target not in targets[name]:
            raise ValueError(f"certificate outside sample: {key}")
        weights = {int(k) - 1: n for k, n in prices.items()}
        stock = stocks[name]
        bounds[name, target] = upper_bound(reachable(recipes, stock, target), stock, target, weights)

    counts = Counter()
    for key, row in records.items():
        name, handle, amount = key
        target = handle - 1
        initial = stocks[name][target]
        goal = initial + amount
        if initial != row["target_stock"] or goal != row["effective_amount"]:
            raise ValueError(f"order does not match stock: {key}")
        cap = bounds.get((name, target))
        if target not in produced[name]:
            cap = initial
        short = cap is not None and cap < goal
        status = row["v3_status"]
        if status == "FEASIBLE":
            if short:
                raise AssertionError(f"executable order above independent upper bound: {key}")
            counts["feasible"] += 1
        elif short:
            counts["unreachable" if target not in produced[name] else "conservation"] += 1
            if status == "UNRESOLVED":
                counts["unresolved_certified_short"] += 1
        else:
            counts["uncertified_proof" if status == "PROVEN_INFEASIBLE" else "open"] += 1
        if quantities is not None:
            partial = quantities[key]
            delivered = partial["delivered"]
            if partial["target_stock"] != initial or (cap is not None and delivered > cap):
                raise AssertionError(f"partial plan contradicts stock or upper bound: {key}")
            if delivered == goal or delivered == cap:
                counts["partial_at_bound"] += 1
    return counts


def run(root, partial=None):
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    certificates = json.loads(CERTIFICATES.read_text(encoding="utf-8"))
    budget = manifest["settings"]["search"]
    counts = Counter()
    for dataset, spec in manifest["inputs"].items():
        records = {}
        quantities = {} if partial else None
        for sample in manifest["sample_amounts"]:
            if sample + "_handles" not in spec:
                continue
            folder = root / sample
            config, paths, orders, _ = sample_inputs(folder, manifest, sample, dataset)
            if config["output_anchors"] != "all" or records.keys() & orders:
                raise ValueError(f"wrong anchors or duplicate requests in {folder}")
            filename = dataset + ".jsonl"
            records.update(verify(folder / filename, orders, "v3", budget))
            if partial:
                quantities.update(partial_rows(partial / sample / filename, orders, budget))
        # sample_inputs has pinned the same graph and inventories for every cohort.
        recipes, _ = read_recipes(Path(config["input_path"]))
        stocks = {name: read_stock(Path(path)) for name, path in paths.items()}
        result = classify(recipes, stocks, records, certificates[dataset], quantities)
        print(dataset, len(records), dict(result))
        counts.update(result)
    print("total", dict(counts))
    if counts["uncertified_proof"]:
        raise SystemExit("some V3 shortage proofs lack an independent bound")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pass_dir", type=Path, help="V3 pass such as comparison/B1")
    parser.add_argument("--partial", type=Path, help="optional root with one partial results folder per sample")
    args = parser.parse_args()
    run(args.pass_dir, args.partial)
