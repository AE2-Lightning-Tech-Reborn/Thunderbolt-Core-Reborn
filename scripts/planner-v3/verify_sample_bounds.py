"""Check independent material bounds on a V3 pass of the frozen real orders."""
import argparse
from collections import Counter
import json
from math import gcd
from pathlib import Path

from replay_samples import MANIFEST, check_baseline, partial_rows, sample_inputs, verify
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


def batch_limits(recipes, stock, targets):
    """Bound gross supply through unique producers, independently of V3.

    Start at materials with no producer. A finite bound on even one input
    limits the number of whole batches. Keep the tightest incoming bound.
    All output anchors are present, so a side supplier invalidates uniqueness.
    Inputs shared by multiple consumers are deliberately credited in full to
    each. Never assume that a cycle, or an unbounded input, supplies zero.
    """
    pending = list(targets)
    seen = set(pending)
    limits = {}
    users = {}
    for item in pending:
        routes = recipes.get(item, ())
        if not routes:
            limits[item] = stock[item]
        elif len(routes) == 1:
            inputs, outputs = routes[0]
            gain = sum(amount for key, amount in outputs if key == item)
            bill = Counter()
            for key, amount in inputs:
                bill[key] += amount
            for key, units in bill.items():
                users.setdefault(key, []).append((item, units, gain))
                if key not in seen:
                    seen.add(key)
                    pending.append(key)
    # A simple path uses at most len(seen) materials. Avoid iterating
    # a lossy cycle once per item of a potentially huge initial inventory.
    ready = set(limits)
    for _ in range(len(seen)):
        if not ready:
            break
        changes = {}
        for key in ready:
            for item, units, gain in users.get(key, ()):
                high = stock[item] + limits[key] // units * gain
                if item not in limits or high < limits[item]:
                    changes[item] = min(high, changes.get(item, high))
        limits.update(changes)
        ready = changes.keys()
    return {item: limits[item] for item in targets if item in limits}


def classify(recipes, stocks, records, certificates, quantities=None, *, derive_batches=False):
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

    derived = {}
    if derive_batches:
        for name, handles in targets.items():
            for item, cap in batch_limits(recipes, stocks[name], handles).items():
                derived[name, item] = cap

    counts = Counter()
    for key, row in records.items():
        name, handle, amount = key
        target = handle - 1
        initial = stocks[name][target]
        goal = initial + amount
        if initial != row["target_stock"] or goal != row["effective_amount"]:
            raise ValueError(f"order does not match stock: {key}")
        cap = bounds.get((name, target))
        method = "conservation"
        batch = derived.get((name, target))
        if batch is not None and (cap is None or batch < cap):
            if cap is None or cap >= goal:
                method = "whole_batches"
            cap = batch
        if target not in produced[name]:
            cap = initial
        short = cap is not None and cap < goal
        status = row["v3_status"]
        if status == "FEASIBLE":
            if short:
                raise AssertionError(f"executable order above independent upper bound: {key}")
            counts["feasible"] += 1
        elif short:
            counts["unreachable" if target not in produced[name] else method] += 1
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


def compare_first(records, quantities):
    """Only the first probe can satisfy the original request. Compare before counting smaller probes."""
    if not records or records.keys() != quantities.keys():
        raise ValueError("different first-probe orders")
    counts = Counter(first_checked=len(records), first_missed=0, first_only=0, first_status_changed=0,
                     first_path_changed=0, first_work_changed=0, first_cheaper=0, first_costlier=0)
    for key, direct in records.items():
        probe = quantities[key]
        work, status, path = (probe.get("first_" + name) for name in ("work", "status", "path"))
        full = status == "FEASIBLE"
        if (status not in ("FEASIBLE", "UNRESOLVED", "PROVEN_INFEASIBLE")
                or not isinstance(path, str) or not path or type(work) is not int or not 0 <= work <= probe["work"]
                or probe["probes"] == 1 and work != probe["work"]
                or probe["target_stock"] != direct["target_stock"]
                or full != (probe["delivered"] == direct["effective_amount"])
                or full and (probe["probes"] != 1 or type(probe.get("first_cost")) is not int
                             or probe["first_cost"] < 0)
                or not full and "first_cost" in probe):
            raise ValueError(f"missing or inconsistent first probe for {key}")
        counts["first_missed"] += direct["feasible"] and not full
        counts["first_only"] += full and not direct["feasible"]
        counts["first_status_changed"] += status != direct["v3_status"]
        counts["first_path_changed"] += path != direct["v3_path"]
        counts["first_work_changed"] += work != direct["v3_work"]
        if direct["feasible"] and full:
            counts["first_cheaper"] += probe["first_cost"] < int(direct["cost"])
            counts["first_costlier"] += probe["first_cost"] > int(direct["cost"])
    return counts


def run(root, partial=None, check_first=False):
    if check_first and not partial:
        raise ValueError("first-probe comparison requires partial results")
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
                if check_first:
                    other, _, _, _ = sample_inputs(partial / sample, manifest, sample, dataset)
                    check_baseline(partial / sample, folder / dataset / "config.json")
                    source = config["sources"]["tb_source_tree"]
                    if not source or source != other["sources"]["tb_source_tree"]:
                        raise ValueError(f"first probe uses a different build for {dataset} in {sample}")
                quantities.update(partial_rows(partial / sample / filename, orders, budget))
        # sample_inputs has pinned the same graph and inventories for every cohort.
        recipes, _ = read_recipes(Path(config["input_path"]))
        stocks = {name: read_stock(Path(path)) for name, path in paths.items()}
        result = classify(recipes, stocks, records, certificates[dataset], quantities, derive_batches=True)
        if check_first:
            result.update(compare_first(records, quantities))
        print(dataset, len(records), dict(result))
        counts.update(result)
    print("total", dict(counts))
    if counts["uncertified_proof"]:
        raise SystemExit("some V3 shortage proofs lack an independent bound")
    if counts["first_missed"]:
        raise SystemExit("first probes missed feasible standalone orders")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pass_dir", type=Path, help="V3 pass such as comparison/B1")
    parser.add_argument("--partial", type=Path, help="optional root with one partial results folder per sample")
    parser.add_argument("--check-first", action="store_true", help="compare first probes from the same V3 build")
    args = parser.parse_args()
    if args.check_first and not args.partial:
        parser.error("--check-first requires --partial")
    run(args.pass_dir, args.partial, args.check_first)
