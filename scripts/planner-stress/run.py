#!/usr/bin/env python3
"""Run witnessed stress graphs together with the four real AWR corpora."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
import importlib.util
import json
import math
import os
from pathlib import Path
import statistics
import subprocess
import sys
import time

sys.dont_write_bytecode = True
import generate
import modpack
import profiles
import performance

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
BASELINES = ("recipes-vanilla", "recipes-small", "recipes-nast", "recipes-atm")


def load_adapter():
    spec = importlib.util.spec_from_file_location("stress_awr_adapter", HERE.parent / "awr-benchmark" / "run.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def validate_oracle(case, graph):
    """Validate the saved witness and cut against the actual prepared columns."""
    w = generate.Workload(case["dataset"], case["family"], case["scale"], case["seed"], case["amount"])
    w.target = str(case["target"])
    for rid, r in enumerate(graph.recipes):
        w.recipes.append(generate.Recipe(str(rid), str(r.out + 1), r.out_amt,
                                        {str(k + 1): v for k, v in r.inputs},
                                        {str(k + 1): v for k, v in r.byproducts}, r.cost))
    w.blocks = [(block["repeat"], [(str(r), n) for r, n in block["steps"]]) for block in case["witness"]]
    required, cost = generate.witness_summary(w)
    for name in ("witness", "buffered"):
        profile = case["profiles"][name]
        if cost != profile["witness_cost"] or any(profile["stock"].get(k, 0) < v for k, v in required.items()):
            raise ValueError(f"{case['dataset']}: invalid {name} witness")
    potential = case["potential"]
    for r in w.recipes:
        incoming = sum(v * potential[k] for k, v in r.inputs.items())
        outgoing = r.amount * potential[r.output] + sum(v * potential[k] for k, v in r.sides.items())
        if incoming < outgoing:
            raise ValueError(f"{case['dataset']}: invalid cut column {r.name}")
    cut = case["profiles"]["resource-cut"]
    available = sum(v * potential[k] for k, v in cut["stock"].items())
    demand = case["amount"] * potential[w.target]
    if available >= demand or cut["certificate"]["stock_potential"] != available:
        raise ValueError(f"{case['dataset']}: invalid resource cut")
    if case["family"] == "batch-frontier":
        for profile in case["profiles"].values():
            raw = sum(profile["stock"].values())
            if profile["optimal_cost"] != generate.batch_optimum(w, raw):
                raise ValueError(f"{case['dataset']}: invalid DP optimum")


def classify(row, expected):
    if row["status"] in ("error", "timeout", "invalid"):
        return row["status"]
    if expected == "infeasible" and row["feasible"]:
        return "false-positive"
    if row["feasible"] and row.get("replay") != "pass":
        return "replay-inconclusive"
    if expected == "feasible" and not row["feasible"]:
        return "missed-known-feasible"
    return "solved" if row["feasible"] else "certified-shortage" if expected == "infeasible" else "missing"


def classify_big(row, expected):
    if row["status"] in ("error", "timeout", "unverified", "invalid", "replay-failed"):
        return row["status"]
    if expected == "infeasible" and row["feasible"]:
        return "false-positive"
    if row["feasible"] and row.get("replay") != "pass":
        return "replay-failed"
    if expected == "feasible" and not row["feasible"]:
        return "missed-known-feasible"
    return "solved" if row["feasible"] else "certified-shortage" if expected == "infeasible" else "missing"


def percentile(values, q):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(q * len(ordered)) - 1)] if ordered else None


def summarize(out, cases, configuration):
    samples, big_samples, inputs = {}, {}, {}
    for case in cases:
        dataset = case["dataset"]
        inputs[dataset] = case["input_fingerprint"]
        rows = [json.loads(line) for line in (out / f"{dataset}.tb-v2.jsonl").read_text(encoding="utf-8").splitlines()]
        measured = [row for row in rows if row.get("type") == "query"]
        expected_count = case["queries"] * configuration["repeats"]
        if len(measured) != expected_count:
            raise ValueError(f"{dataset}: expected {expected_count} rows, got {len(measured)}")
        grouped = defaultdict(list)
        for row in measured:
            grouped[(row["stock"], row["target"], row["amount"])].append(row)
        if "selected_queries" in case:
            actual = {f"{stock}/{target}/{amount}" for stock, target, amount in grouped}
            if actual != set(case["selected_queries"]):
                raise ValueError(f"{dataset}: measured query set differs from selection")
            for group in grouped.values():
                if sorted(r["repeat"] for r in group) != list(range(configuration["repeats"])):
                    raise ValueError(f"{dataset}: missing or duplicate measured repeat")
            warmups = [row for row in rows if row.get("type") == "warmup"]
            expected_warmups = {(key, repeat) for key in case["selected_queries"]
                                for repeat in range(-configuration["warmup"], 0)}
            actual_warmups = [(f"{r['stock']}/{r['target']}/{r['amount']}", r["repeat"]) for r in warmups]
            if len(actual_warmups) != len(expected_warmups) or set(actual_warmups) != expected_warmups:
                raise ValueError(f"{dataset}: missing or duplicate warmup")
        for (stock, target, amount), group in grouped.items():
            oracle = (case["query_oracles"][f"{stock}/{target}/{amount}"] if "query_oracles" in case
                      else case.get("profiles", {}).get(stock, {}))
            expected = oracle.get("expected", "unknown")
            key = f"{dataset}/{stock}/{target}/{amount}"
            optimum = oracle.get("optimal_cost")
            if optimum is not None and any(r.get("feasible") and r.get("cost", 0) < optimum for r in group):
                raise ValueError(f"{key}: claimed cost below independently proved optimum")
            statuses = Counter(classify(row, expected) for row in group)
            costs = [row["cost"] for row in group if classify(row, expected) == "solved"]
            metrics = {"plan_ms": [r["plan_ms"] for r in group],
                       "allocated_bytes": [r["allocated_bytes"] for r in group if "allocated_bytes" in r]}
            for field in ("consumedSearchBudget", "consumedResolutionBudget", "consumedFallbackBudget",
                          "consumptionOptimizationProbes", "consumptionOptimizationImprovements",
                          "compiledOrientations", "cycleCuts", "lowWidthIntegerNodes"):
                metrics[field] = [r["diagnostics"][field] for r in group if field in r.get("diagnostics", {})]
            samples[key] = {"family": case.get("family", "baseline"), "scale": case.get("scale"),
                            "expected": expected, "classification": dict(statuses), "samples": len(group),
                            "target_name": group[0]["target_name"] if "target_name" in group[0] else str(target),
                            "budget_exhausted": sum(r.get("budget_exhausted", False) for r in group),
                            "cost_min": min(costs) if costs else None, "cost_max": max(costs) if costs else None,
                            "witness_cost": oracle.get("witness_cost"), "optimal_cost": oracle.get("optimal_cost"),
                            "best_witness_gap_percent": (100 * (min(costs) / oracle["witness_cost"] - 1)
                                                         if costs and oracle.get("witness_cost") else None),
                            "best_optimality_gap_percent": (100 * (min(costs) / optimum - 1)
                                                           if costs and optimum else None),
                            "metrics": {k: {"median": statistics.median(v), "p95": percentile(v, .95)}
                                        for k, v in metrics.items() if v}}
        selected_big = case.get("selected_big_queries", ())
        if selected_big:
            big_by_key = {item["key"]: item for item in case.get("big_requests", ())}
            big_rows = [json.loads(line) for line in (out / f"{dataset}.tb-v2-big.jsonl").read_text(encoding="utf-8").splitlines()]
            big_measured = [row for row in big_rows if row.get("type") == "query"]
            expected_big_count = len(selected_big) * configuration["repeats"]
            if len(big_measured) != expected_big_count:
                raise ValueError(f"{dataset}: expected {expected_big_count} big rows, got {len(big_measured)}")
            big_grouped = defaultdict(list)
            for row in big_measured:
                big_grouped[(row["stock"], row["target"], str(row["amount"]))].append(row)
            actual_big = {f"{stock}/{target}/{amount}" for stock, target, amount in big_grouped}
            if actual_big != set(selected_big):
                raise ValueError(f"{dataset}: measured big query set differs from selection")
            for group in big_grouped.values():
                if sorted(r["repeat"] for r in group) != list(range(configuration["repeats"])):
                    raise ValueError(f"{dataset}: missing or duplicate measured big repeat")
            big_warmups = [row for row in big_rows if row.get("type") == "warmup"]
            expected_big_warmups = {(key, repeat) for key in selected_big
                                    for repeat in range(-configuration["warmup"], 0)}
            actual_big_warmups = [(f"{r['stock']}/{r['target']}/{r['amount']}", r["repeat"]) for r in big_warmups]
            if len(actual_big_warmups) != len(expected_big_warmups) or set(actual_big_warmups) != expected_big_warmups:
                raise ValueError(f"{dataset}: missing or duplicate big warmup")
            for (stock, target, amount), group in big_grouped.items():
                req_key = f"{stock}/{target}/{amount}"
                spec = big_by_key.get(req_key, {})
                expected = spec.get("expected", "feasible")
                key = f"{dataset}/{req_key}"
                statuses = Counter(classify_big(row, expected) for row in group)
                solved_rows = [row for row in group if classify_big(row, expected) == "solved"]
                costs = [int(row["cost"]) for row in solved_rows if "cost" in row]
                exceeds = [row["exceeds_long_stock_items"] for row in solved_rows if "exceeds_long_stock_items" in row]
                metrics = {"plan_ms": [r["plan_ms"] for r in group],
                           "allocated_bytes": [r["allocated_bytes"] for r in group if "allocated_bytes" in r],
                           "replay_ms": [r["replay_ms"] for r in group if "replay_ms" in r]}
                big_samples[key] = {
                    "dataset": dataset, "family": case.get("family", "baseline"), "scale": case.get("scale"),
                    "stock": stock, "target": target, "amount": amount,
                    "target_name": group[0].get("target_name", spec.get("name", str(target))),
                    "witness_ref": spec.get("witness_ref"), "expected": expected,
                    "classification": dict(statuses), "samples": len(group),
                    "verified_samples": sum(bool(r.get("verified")) for r in group),
                    "executable_samples": sum(bool(r.get("executable")) for r in group),
                    "cost_min": str(min(costs)) if costs else None,
                    "cost_max": str(max(costs)) if costs else None,
                    "witness_cost": spec.get("witness_cost"),
                    "witness_exceeds_long_items": spec.get("witness_exceeds_long_items"),
                    "exceeds_long_stock_items_min": min(exceeds) if exceeds else None,
                    "exceeds_long_stock_items_max": max(exceeds) if exceeds else None,
                    "metrics": {k: {"median": statistics.median(v), "p95": percentile(v, .95)}
                                for k, v in metrics.items() if v},
                }
    families = {}
    for family in sorted({row["family"] for row in samples.values()}):
        group = [r for r in samples.values() if r["family"] == family]
        status = Counter()
        for row in group:
            status.update(row["classification"])
        families[family] = {"queries": len(group), "outcomes": dict(status),
                            "sum_query_median_ms": sum(r["metrics"]["plan_ms"]["median"] for r in group),
                            "budget_exhausted_samples": sum(r["budget_exhausted"] for r in group)}
    summary = {"schema": 1, "configuration": configuration, "inputs": inputs,
               "families": families, "queries": samples, "big_queries": big_samples}
    (out / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    lines = ["# Planner workload results", "", "| Family | Queries | Sum of query medians (ms) | Outcomes |",
             "| --- | ---: | ---: | --- |"]
    for family, values in families.items():
        lines.append(f"| {family} | {values['queries']} | {values['sum_query_median_ms']:.3f} | {values['outcomes']} |")
    if big_samples:
        lines += ["", "## Big-number exact queries", "",
                  "| Query | Samples | Outcomes | Plan median ms | Allocated MiB | Replay median ms | Exceeds-long items | Cost |",
                  "| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |"]
        for key, row in big_samples.items():
            allocated = row["metrics"].get("allocated_bytes")
            mem = f"{allocated['median'] / 1024**2:.1f}" if allocated is not None else "n/a"
            replay = row["metrics"].get("replay_ms")
            replay_ms = f"{replay['median']:.3f}" if replay is not None else "n/a"
            exceeds = (f"{row['exceeds_long_stock_items_min']}"
                       if row["exceeds_long_stock_items_min"] == row["exceeds_long_stock_items_max"]
                       and row["exceeds_long_stock_items_min"] is not None
                       else f"{row['exceeds_long_stock_items_min']}..{row['exceeds_long_stock_items_max']}"
                       if row["exceeds_long_stock_items_min"] is not None else "n/a")
            cost = (row["cost_min"] if row["cost_min"] == row["cost_max"] and row["cost_min"] is not None
                    else f"{row['cost_min']}..{row['cost_max']}" if row["cost_min"] is not None else "n/a")
            lines.append(f"| {key} | {row['samples']} | {row['classification']} | "
                         f"{row['metrics']['plan_ms']['median']:.3f} | {mem} | {replay_ms} | {exceeds} | {cost} |")
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return summary


def compare(baseline, current):
    for field in ("configuration", "inputs"):
        if baseline[field] != current[field]:
            raise ValueError(f"comparison {field} differ; use identical inputs and benchmark settings")
    if baseline["queries"].keys() != current["queries"].keys():
        raise ValueError("comparison query sets differ")
    old_big, new_big = baseline.get("big_queries", {}), current.get("big_queries", {})
    if old_big.keys() != new_big.keys():
        raise ValueError("comparison big query sets differ")
    result = {}
    for key, new in current["queries"].items():
        old = baseline["queries"][key]
        reasons = []
        if current["configuration"].get("jobs", 1) > 1:
            reasons.append("parallel-correctness-run")
        if current["configuration"].get("single_jvm"):
            reasons.append("single-jvm-run")
        if min(old["samples"], new["samples"]) < 3:
            reasons.append("insufficient-samples")
        if any(len(row["classification"]) != 1 for row in (old, new)):
            reasons.append("unstable-result")
        if any(set(row["classification"]) & {"timeout", "error", "invalid", "false-positive", "replay-inconclusive"}
               for row in (old, new)):
            reasons.append("incomplete-or-invalid-result")
        if old["classification"] != new["classification"]:
            reasons.append("result-change")
        if any(row["cost_min"] != row["cost_max"] for row in (old, new)):
            reasons.append("unstable-cost")
        if (old["cost_min"], old["cost_max"]) != (new["cost_min"], new["cost_max"]):
            reasons.append("cost-change")
        if old["budget_exhausted"] != new["budget_exhausted"]:
            reasons.append("budget-change")
        if any(0 < row["budget_exhausted"] < row["samples"] for row in (old, new)):
            reasons.append("unstable-budget")
        result[key] = {"classification_before": old["classification"], "classification_after": new["classification"],
                       "timing_comparable": not reasons, "review_reasons": reasons,
                       "cost_before": [old["cost_min"], old["cost_max"]], "cost_after": [new["cost_min"], new["cost_max"]],
                       "budget_before": old["budget_exhausted"], "budget_after": new["budget_exhausted"],
                       "metrics": {field: {"before": old["metrics"][field]["median"],
                                           "after": new["metrics"][field]["median"],
                                           "delta": new["metrics"][field]["median"] - old["metrics"][field]["median"],
                                           "percent": (100 * (new["metrics"][field]["median"] / old["metrics"][field]["median"] - 1)
                                                       if old["metrics"][field]["median"] else None)}
                                   for field in old["metrics"].keys() & new["metrics"].keys()}}
    for key, new in new_big.items():
        old = old_big[key]
        reasons = []
        if current["configuration"].get("jobs", 1) > 1:
            reasons.append("parallel-correctness-run")
        if current["configuration"].get("single_jvm"):
            reasons.append("single-jvm-run")
        if min(old["samples"], new["samples"]) < 3:
            reasons.append("insufficient-samples")
        if any(len(row["classification"]) != 1 for row in (old, new)):
            reasons.append("unstable-result")
        if any(set(row["classification"]) & {"timeout", "error", "invalid", "false-positive", "replay-failed", "unverified"}
               for row in (old, new)):
            reasons.append("incomplete-or-invalid-result")
        if old["classification"] != new["classification"]:
            reasons.append("result-change")
        if any(row["cost_min"] != row["cost_max"] for row in (old, new)):
            reasons.append("unstable-cost")
        if (old["cost_min"], old["cost_max"]) != (new["cost_min"], new["cost_max"]):
            reasons.append("cost-change")
        result[key] = {"kind": "big", "classification_before": old["classification"],
                       "classification_after": new["classification"],
                       "timing_comparable": not reasons, "review_reasons": reasons,
                       "cost_before": [old["cost_min"], old["cost_max"]], "cost_after": [new["cost_min"], new["cost_max"]],
                       "budget_before": 0, "budget_after": 0,
                       "metrics": {field: {"before": old["metrics"][field]["median"],
                                           "after": new["metrics"][field]["median"],
                                           "delta": new["metrics"][field]["median"] - old["metrics"][field]["median"],
                                           "percent": (100 * (new["metrics"][field]["median"] / old["metrics"][field]["median"] - 1)
                                                       if old["metrics"][field]["median"] else None)}
                                   for field in old["metrics"].keys() & new["metrics"].keys()}}
    return result


def comparison_markdown(comparison):
    lines = ["# Planner optimization comparison", "",
             "Timing is comparable only with at least three samples and stable matching results/costs/budget cutoffs; feasible plans must pass replay. Confirm performance claims with independent A/B/B/A runs.", "",
             "| Query | Review | Result before → after | Cost before → after | Budget before → after | Time % | Allocation % |",
             "| --- | --- | --- | --- | --- | ---: | ---: |"]
    for key, row in comparison.items():
        def percent(field):
            value = row["metrics"].get(field, {}).get("percent")
            return f"{value:+.2f}" if value is not None else "n/a"
        review = ", ".join(row["review_reasons"]) or "comparable"
        lines.append(f"| {key} | {review} | {row['classification_before']} → {row['classification_after']} | "
                     f"{row['cost_before']} → {row['cost_after']} | {row['budget_before']} → {row['budget_after']} | "
                     f"{percent('plan_ms')} | {percent('allocated_bytes')} |")
    return "\n".join(lines) + "\n"


def collect_entries(suite_dirs, corpus_dir, synthetic_only, profile, datasets=(), exclude_datasets=()):
    entries, suite_hashes = {}, []
    adapter = load_adapter()
    for directory in suite_dirs:
        directory = directory.resolve()
        path = directory / "suite.json"
        suite = json.loads(path.read_text(encoding="utf-8"))
        if suite["schema"] not in (generate.VERSION, modpack.SCHEMA):
            raise ValueError("unsupported suite version")
        suite_hashes.append(adapter.sha256(path))
        for case in suite["cases"]:
            location = Path(case.get("input_directory", directory)).resolve()
            name = case["dataset"]
            if name in entries and entries[name] != (case, location):
                raise ValueError(f"conflicting duplicate dataset: {name}")
            entries[name] = (case, location)
    if not synthetic_only:
        entries.update({name: ({"dataset": name, "family": f"baseline/{name}"}, corpus_dir) for name in BASELINES})
    selection, selected = profiles.load_selection(profiles.SELECTIONS[profile]) if profile in profiles.SELECTIONS else (None, {})
    if selection:
        selected = {k: v for k, v in selected.items() if not synthetic_only or k not in BASELINES}
    if datasets:
        unknown = set(datasets) - (selected.keys() if selection else entries.keys())
        if unknown:
            raise ValueError(f"datasets outside {profile} selection: {sorted(unknown)}")
        entries = {k: v for k, v in entries.items() if k in datasets}
        selected = {k: v for k, v in selected.items() if k in datasets}
    if exclude_datasets:
        available = selected.keys() if selection else entries.keys()
        unknown = set(exclude_datasets) - available
        if unknown:
            raise ValueError(f"excluded datasets outside {profile} selection: {sorted(unknown)}")
        entries = {k: v for k, v in entries.items() if k not in exclude_datasets}
        selected = {k: v for k, v in selected.items() if k not in exclude_datasets}
        if not (selected if selection else entries):
            raise ValueError("all datasets were excluded")
    if selection:
        missing = selected.keys() - entries.keys()
        if missing:
            raise ValueError(f"{profile} profile needs these datasets; add their --suite directories: {sorted(missing)}")
        entries = {name: entries[name] for name in selected}
    return list(entries.values()), suite_hashes, selection, selected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", type=Path, nargs="+", required=True, help="one or more frozen suite directories")
    parser.add_argument("--profile", choices=("smoke", "optimization", "extended", "full"), default="optimization", help="smoke: 10 small requests once; optimization: 12 timed requests; extended: 52 ordinary + 1 big timed requests; full: all ordinary + big requests once")
    parser.add_argument("--dataset", action="append", default=[], help="limit profile to this dataset (repeatable)")
    parser.add_argument("--exclude-dataset", action="append", default=[], help="omit this dataset from the profile (repeatable)")
    parser.add_argument("--jobs", type=int, default=1, help="concurrent workers for correctness checks; use 1 for timed comparisons")
    parser.add_argument("--single-jvm", action="store_true", help="run all selected configs sequentially in one JVM (development smoke only; never for formal timing comparisons)")
    parser.add_argument("--awrlib", type=Path, required=True, help="trusted AW bench/awrlib.py")
    parser.add_argument("--corpus-dir", type=Path, help="directory with all four recipes-*.awr files")
    parser.add_argument("--baseline-plans", type=Path, help="frozen matching AW manifests")
    parser.add_argument("--synthetic-only", action="store_true", help="development smoke check; omits real regression corpora")
    parser.add_argument("--output", type=Path, help="new results directory")
    parser.add_argument("--cache-dir", type=Path, default=REPO / "build" / "planner-stress-cache", help="validated normalization cache")
    parser.add_argument("--list", action="store_true", help="validate selection and print request counts without preparing graphs or running Java")
    parser.add_argument("--java-home")
    parser.add_argument("--warmup", type=int, help="default: 1; smoke/full: 0")
    parser.add_argument("--repeats", type=int, help="default: 3; smoke/full: 1")
    parser.add_argument("--time-limit", type=float, default=10)
    parser.add_argument("--jvm-arg", action="append", default=[], help="extra JVM argument, e.g. --jvm-arg=-Dthunderbolt.maxCraftSearchWork=2000000")
    parser.add_argument("--compare", type=Path, help="prior summary.json from an identical run configuration")
    args = parser.parse_args()
    args.warmup, args.repeats = profiles.measurement_defaults(args.profile, args.warmup, args.repeats)
    if not args.list and args.output is None:
        parser.error("--output is required unless --list is used")
    if args.jobs < 1:
        parser.error("--jobs must be positive")
    if args.single_jvm and args.jobs > 1:
        parser.error("--single-jvm cannot be combined with --jobs > 1")
    if args.warmup < 0 or args.repeats < 1 or not math.isfinite(args.time_limit) or not 0 < args.time_limit <= 3600:
        parser.error("invalid warmup/repeats/time-limit")
    started = time.perf_counter()
    adapter = load_adapter()
    corpus = args.corpus_dir.resolve() if args.corpus_dir else None
    entries, suite_hashes, selection, selected = collect_entries(
        args.suite, corpus, args.synthetic_only, args.profile, args.dataset, args.exclude_dataset)
    if any(case["dataset"] in BASELINES for case, _ in entries) and not (corpus and args.baseline_plans):
        parser.error("real datasets require --corpus-dir and --baseline-plans")
    cases, configs, big_configs = [], [], []
    sources = {"normalizer": adapter.source(args.awrlib), "runner": adapter.source(Path(__file__)),
               "adapter_python": adapter.source(HERE.parent / "awr-benchmark" / "run.py"),
               "adapter_java": adapter.source(HERE.parent / "awr-benchmark" / "AwrBench.java"),
               "adapter_big_java": adapter.source(HERE.parent / "awr-benchmark" / "AwrBigBench.java"),
               "tb_source_tree": adapter.tb_source_hash()}
    base_jvm_args = ["-Xmx3g", "-Xss16m", "-XX:ActiveProcessorCount=1",
                "-Dthunderbolt.maxReachablePlanningWork=2000000",
                "-Dthunderbolt.maxCraftSearchWork=2000000"]
    jvm_args = base_jvm_args + args.jvm_arg
    # Validate the fixed selection before creating output, loading large graphs or building.
    requests, big_requests = {}, {}
    for case, data_dir in entries:
        dataset = case["dataset"]
        plans = data_dir if "profiles" in case else args.baseline_plans.resolve()
        targets = profiles.read_targets(plans / f"{dataset}.targets.tsv")
        stocks = case.get("profiles", dict.fromkeys(("none", "leaves", "random20")))
        awr_hash = adapter.sha256(data_dir / f"{dataset}.awr")
        requests[dataset] = profiles.select_queries(selected.get(dataset), targets, stocks, awr_hash)
        big_requests[dataset] = profiles.select_big_queries(selected.get(dataset), case.get("big_requests", ()), awr_hash)
        extra = f" (+{len(big_requests[dataset])} big)" if big_requests[dataset] else ""
        print(f"{dataset}: {len(requests[dataset])} requests{extra}", flush=True)
    total_big = sum(map(len, big_requests.values()))
    big_suffix = f" + {total_big} big" if total_big else ""
    print(f"Profile {args.profile}: {sum(map(len, requests.values()))} requests{big_suffix} per pass", flush=True)
    if args.list:
        return
    java, javac, env = adapter.java_environment(args.java_home)
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    Graph = adapter.load_reader(args.awrlib.resolve())
    configuration = {"suite_sha256": suite_hashes, "reader_sha256": adapter.sha256(args.awrlib),
                     "profile": args.profile, "selection_sha256": profiles.digest_json(selection),
                     "warmup": args.warmup, "repeats": args.repeats, "time_limit": args.time_limit,
                     "java_version": subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True).strip(),
                     "jvm_args": jvm_args, "target_stock_policy": "additional"}
    if args.dataset:
        configuration["datasets"] = sorted(set(args.dataset))
    if args.exclude_dataset:
        configuration["excluded_datasets"] = sorted(set(args.exclude_dataset))
    if args.jobs > 1:
        configuration["jobs"] = args.jobs
    if args.single_jvm:
        configuration["single_jvm"] = True
    configuration["harness_sha256"] = sources["adapter_java"]["sha256"]
    configuration["big_harness_sha256"] = sources["adapter_big_java"]["sha256"]
    configuration["adapter_sha256"] = sources["adapter_python"]["sha256"]
    configuration["runner_sha256"] = sources["runner"]["sha256"]
    configuration["profiles_sha256"] = adapter.sha256(HERE / "profiles.py")
    configuration["dataset_jvm_args"] = {}
    for case, data_dir in entries:
        dataset = case["dataset"]
        run_dir = out / dataset
        run_dir.mkdir()
        plans = data_dir if "profiles" in case else args.baseline_plans.resolve()
        awr, meta, targets = (data_dir / f"{dataset}.awr", plans / f"{dataset}.meta.tsv", plans / f"{dataset}.targets.tsv")
        def validate(graph):
            if "profiles" not in case:
                return
            if adapter.sha256(awr) != case["awr_sha256"] or graph.counts() != case["counts"]:
                raise ValueError(f"{dataset}: suite input mismatch")
            if "query_oracles" in case:
                modpack.validate_case(case, graph)
            else:
                validate_oracle(case, graph)
        normalized, counts, preparation = profiles.prepare_graph(adapter, Graph, awr, meta, case,
                                                                 args.cache_dir.resolve(), sources, validate)
        print(f"Prepared {dataset}: cache {'hit' if preparation['cache_hit'] else 'miss'}", flush=True)
        if "profiles" in case:
            groups = case["profiles"]
        else:
            groups = {name: {} for name in ("none", "leaves", "random20")}
        stocks = {name: plans / f"{dataset}.stock.{name}.tsv" for name in groups}
        if "profiles" in case:
            for name, path in stocks.items():
                actual = {k: int(v) for line in path.read_text().splitlines() if line and not line.startswith("#")
                          for k, v in [line.split("\t")]}
                if actual != case["profiles"][name]["stock"]:
                    raise ValueError(f"{dataset}/{name}: oracle inventory mismatch")
            actual_targets = [line.split("\t") for line in targets.read_text().splitlines() if line and not line.startswith("#")]
            if "query_oracles" in case:
                expected_targets = [(entry["target"], entry["name"], entry["amounts"]) for entry in case["targets"]]
                actual = [(int(row[0]), row[1], list(map(int, row[2].split(",")))) for row in actual_targets]
                if actual != expected_targets:
                    raise ValueError(f"{dataset}: per-query oracle target mismatch")
            elif len(actual_targets) != 1 or int(actual_targets[0][0]) != case["target"] or actual_targets[0][2] != str(case["amount"]):
                raise ValueError(f"{dataset}: oracle target mismatch")
        selected_stocks = {key.split("/")[0] for key in requests[dataset]}
        stocks = {name: path for name, path in stocks.items() if name in selected_stocks}
        manifest = {"awr": adapter.source(awr), "meta": adapter.source(meta), "targets": adapter.source(targets),
                    "stocks": {name: adapter.source(path) for name, path in stocks.items()},
                    "normalized": adapter.source(normalized)}
        case["input_fingerprint"] = {"awr": manifest["awr"]["sha256"], "targets": manifest["targets"]["sha256"],
                                     "normalized": manifest["normalized"]["sha256"],
                                     "stocks": {name: entry["sha256"] for name, entry in manifest["stocks"].items()}}
        case["selected_queries"] = requests[dataset]
        case["queries"] = len(requests[dataset])
        case["selected_big_queries"] = big_requests[dataset]
        dataset_args = base_jvm_args[:]
        if case.get("family") == "industrial-pack" and case.get("scale") == 4:
            dataset_args += ["-Xmx6g", "-Dthunderbolt.maxReachablePlanningWork=8000000"]
        dataset_args += args.jvm_arg
        configuration["dataset_jvm_args"][dataset] = dataset_args
        if big_requests[dataset]:
            big_by_key = {item["key"]: item for item in case.get("big_requests", ())}
            big_entries, big_stocks_manifest = [], {}
            for req_key in big_requests[dataset]:
                spec = big_by_key[req_key]
                stock_path = plans / spec["stock_file"]
                actual_big_stock = {k: v for line in stock_path.read_text(encoding="utf-8").splitlines()
                                    if line and not line.startswith("#")
                                    for k, v in [line.split("\t")]}
                if actual_big_stock != spec["stock"]:
                    raise ValueError(f"{dataset}/{req_key}: exact big inventory file mismatch")
                big_stocks_manifest[spec["stock_name"]] = adapter.source(stock_path)
                oracle = case["query_oracles"][spec["witness_ref"]]
                witness_payload = {
                    "blocks": [{"repeat": str(b["repeat"]), "steps": [[r, str(n)] for r, n in b["steps"]]}
                               for b in oracle["witness"]],
                    "checks": spec.get("witness_checks", {}),
                    "expected_exceeds_long_items": spec.get("witness_exceeds_long_items"),
                    "expected_cost": spec.get("witness_cost"),
                }
                big_entries.append({
                    "key": spec["key"],
                    "stock_name": spec["stock_name"],
                    "stock_path": str(stock_path),
                    "target": spec["target"],
                    "name": spec["name"],
                    "amount": spec["amount"],
                    "witness_ref": spec["witness_ref"],
                    "witness": witness_payload,
                })
            manifest["big_stocks"] = big_stocks_manifest
            case["input_fingerprint"]["big_stocks"] = {name: entry["sha256"] for name, entry in big_stocks_manifest.items()}
            big_config = {
                "type": "config", "dataset": dataset, "profile": "tb-v2-big", "config": "tb-v2-big",
                "warmup_passes": args.warmup, "repeats": args.repeats, "time_limit_seconds": args.time_limit,
                "counts": counts, "preparation": preparation, "versions": {"tb": adapter.git_state(REPO)},
                "sources": sources, "manifest": manifest, "input_path": str(normalized),
                "big_requests": big_entries, "output_path": str(out / f"{dataset}.tb-v2-big.jsonl"),
                "jvm_arguments": dataset_args,
            }
            big_config_path = run_dir / "big-config.json"
            big_config_path.write_text(json.dumps(big_config, indent=2) + "\n", encoding="utf-8")
            big_configs.append(big_config_path)
        config = {"type": "config", "dataset": dataset, "profile": "tb-v2", "config": "tb-v2",
                  "target_stock_policy": "additional", "warmup_passes": args.warmup, "repeats": args.repeats,
                  "time_limit_seconds": args.time_limit, "counts": counts, "preparation": preparation,
                  "versions": {"tb": adapter.git_state(REPO)}, "sources": sources, "manifest": manifest,
                  "input_path": str(normalized), "targets_path": str(targets),
                  "stock_paths": {name: str(path) for name, path in stocks.items()},
                  "query_selection": requests[dataset],
                  "output_path": str(out / f"{dataset}.tb-v2.jsonl"), "jvm_arguments": dataset_args}
        if args.jobs > 1:
            config["request_workers"] = 1 if args.profile == "smoke" else min(args.jobs, len(requests[dataset]))
        config_path = run_dir / "config.json"
        config_path.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
        configs.append(config_path)
        cases.append(case)
    if args.compare:
        previous = json.loads(args.compare.read_text(encoding="utf-8"))
        if previous["configuration"] != configuration or previous["inputs"] != {c["dataset"]: c["input_fingerprint"] for c in cases}:
            raise ValueError("comparison inputs or settings differ; create a matching baseline")
    if args.single_jvm:
        distinct_jvm_args = {tuple(v) for v in configuration["dataset_jvm_args"].values()}
        if len(distinct_jvm_args) > 1:
            raise ValueError("--single-jvm requires identical JVM arguments across selected datasets")
    (out / "selection.json").write_text(json.dumps({"queries": requests, "big_queries": big_requests}
                                                   if total_big else requests, indent=2) + "\n", encoding="utf-8")
    preparation_seconds = time.perf_counter() - started
    cp = adapter.build_cached_classpath(out, args.cache_dir.resolve(), javac, configuration["java_version"], env,
                                        extra_sources=(HERE.parent / "awr-benchmark" / "AwrBench.java",
                                                       HERE.parent / "awr-benchmark" / "AwrBigBench.java"))
    def run_dataset(config):
        print(f"Running {config.parent.name}", flush=True)
        subprocess.run([java, *configuration["dataset_jvm_args"][config.parent.name], "-cp", cp,
                        "com.moakiee.thunderbolt.core.crafting.planner.AwrBench", config], cwd=REPO, env=env, check=True)
    def run_big_dataset(config):
        print(f"Running big-number requests for {config.parent.name}", flush=True)
        subprocess.run([java, *configuration["dataset_jvm_args"][config.parent.name], "-cp", cp,
                        "com.moakiee.thunderbolt.core.crafting.planner.AwrBigBench", config], cwd=REPO, env=env, check=True)
    if args.single_jvm:
        shared_args = next(iter(configuration["dataset_jvm_args"].values()))
        print(f"Running {len(configs)} datasets in a single JVM", flush=True)
        subprocess.run([java, *shared_args, "-cp", cp,
                        "com.moakiee.thunderbolt.core.crafting.planner.AwrBench", *configs], cwd=REPO, env=env, check=True)
        if big_configs:
            subprocess.run([java, *shared_args, "-cp", cp,
                            "com.moakiee.thunderbolt.core.crafting.planner.AwrBigBench", *big_configs], cwd=REPO, env=env, check=True)
    elif args.profile == "smoke" and args.jobs > 1:
        # Smoke has one request per small graph. Large profiles share each graph in a single JVM.
        with ThreadPoolExecutor(max_workers=min(args.jobs, len(configs))) as pool:
            list(pool.map(run_dataset, configs))
        for big_config in big_configs:
            run_big_dataset(big_config)
    else:
        for config in configs:
            run_dataset(config)
        for big_config in big_configs:
            run_big_dataset(big_config)
    summary = summarize(out, cases, configuration)
    if args.compare:
        comparison = compare(json.loads(args.compare.read_text(encoding="utf-8")), summary)
        (out / "comparison.json").write_text(json.dumps(comparison, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        (out / "comparison.md").write_text(comparison_markdown(comparison), encoding="utf-8")
    report = performance.analyze(out)
    destination = out / "performance"
    destination.mkdir()
    (destination / "performance.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    (destination / "performance.md").write_text(performance.render(report), encoding="utf-8")
    (out / "timing.json").write_text(json.dumps({"prepare_seconds": preparation_seconds,
                                                "total_seconds": time.perf_counter() - started}, indent=2) + "\n", encoding="utf-8")
    print((out / "summary.md").read_text(encoding="utf-8"))
    bad = {"invalid", "false-positive", "error", "replay-failed"}
    if any(bad & row["classification"].keys() for row in summary["queries"].values()) or any(
            bad & row["classification"].keys() for row in summary.get("big_queries", {}).values()):
        raise RuntimeError("invalid plans or engine errors; see summary.json and raw JSONL")


if __name__ == "__main__":
    main()
