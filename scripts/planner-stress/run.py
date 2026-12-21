#!/usr/bin/env python3
"""Run player-oriented, witnessed stress, industrial, and real AWR corpora with tiered acceptance."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
import importlib.util
import json
import math
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import time

sys.dont_write_bytecode = True
import generate
import modpack
import player_scenarios
import profiles
from profiles import validate_oracle  # Used by the standalone workload checks.
import performance

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
BASELINES = ("recipes-vanilla", "recipes-small", "recipes-nast", "recipes-atm", "recipes-wormgate", "recipes-gto-expert")
BAD_OUTCOMES = {"invalid", "false-positive", "error", "replay-inconclusive", "replay-failed"}

DEFAULT_ACCEPTANCE_POLICY = {
    "P0": {
        "max_item_time_pct": 3.0,
        "time_noise_ms": 0.25,
        "max_item_alloc_pct": 2.0,
        "alloc_noise_bytes": 16 * 1024,
        "max_total_time_pct": 0.0,
        "max_total_alloc_pct": 0.0,
        "min_gain_pct": -2.0,
    },
    "P1": {
        "max_item_time_pct": 3.0,
        "time_noise_ms": 0.50,
        "max_item_alloc_pct": 2.0,
        "alloc_noise_bytes": 16 * 1024,
        "max_total_time_pct": 2.0,
        "max_total_alloc_pct": 1.5,
    },
    "P2": {
        "max_item_time_pct": 8.0,
        "time_noise_ms": 1.00,
        "max_item_alloc_pct": 5.0,
        "alloc_noise_bytes": 32 * 1024,
        "max_total_time_pct": 5.0,
        "max_total_alloc_pct": 3.0,
    },
}


def load_adapter():
    spec = importlib.util.spec_from_file_location("stress_awr_adapter", HERE.parent / "awr-benchmark" / "run.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def classify(row, expected):
    if row["status"] in ("error", "timeout", "invalid"):
        return row["status"]
    if "v3_status" in row and ((row["v3_status"] == "FEASIBLE") != row["feasible"]
                               or row["v3_status"] == "PROVEN_INFEASIBLE" and expected == "feasible"):
        return "invalid"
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
    if expected == "infeasible" and not row["feasible"] and row.get("missing_items", 1) <= 0:
        return "invalid"
    return "solved" if row["feasible"] else "certified-shortage" if expected == "infeasible" else "missing"


def percentile(values, q):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(q * len(ordered)) - 1)] if ordered else None


def behavior_digest(row):
    # Compare physical executions, stock draws, shortage previews and AE2 byte accounting even
    # when the two planners have the same feasibility and cost. Work counters are diagnostic.
    fields = ("status", "supported", "planner_feasible", "feasible", "budget_exhausted",
              "missing", "used_stock", "gross_demand", "firings", "cost", "recipe_exec",
              "tag_exec", "stock_within_inventory", "cost_consistent", "balance_ok", "replay")
    return profiles.digest_json({key: row[key] for key in fields if key in row})


def validate_pair_order(rows, keys, config, planner):
    samples = [row for row in rows if row.get("type") in ("warmup", "query")]
    expected = []
    for repeat in range(-config["warmup"], config["repeats"]):
        for index, key in enumerate(keys):
            first = "v2" if (repeat + index) % 2 == 0 else "v3"
            expected.append((key, repeat, 1 if planner == first else 2))
    actual = [(f"{row['stock']}/{row['target']}/{row['amount']}", row["repeat"], row.get("pair_position"))
              for row in samples]
    if actual != expected:
        raise ValueError(f"{planner}: interleaved pair order differs from selection")


def summarize(out, cases, configuration, selected_meta=None, planner="v2"):
    ordinary_meta, big_meta = selected_meta or ({}, {})
    samples, big_samples, inputs = {}, {}, {}
    engine = f"tb-{planner}"
    for case in cases:
        dataset = case["dataset"]
        inputs[dataset] = case["input_fingerprint"]
        rows = [json.loads(line) for line in (out / f"{dataset}.{engine}.jsonl").read_text(encoding="utf-8").splitlines()]
        if configuration.get("interleave"):
            validate_pair_order(rows, case["selected_queries"], configuration, planner)
        if any(row.get("config", "tb-v2") != engine or row.get("profile", "tb-v2") != engine for row in rows):
            raise ValueError(f"{dataset}: expected {engine} planner rows")
        measured = [row for row in rows if row.get("type") == "query"]
        expected_count = case["queries"] * configuration["repeats"]
        if len(measured) != expected_count:
            raise ValueError(f"{dataset}: expected {expected_count} rows, got {len(measured)}")
        grouped = defaultdict(list)
        for row in measured:
            if planner == "v3" and row["status"] not in ("timeout", "error") and not (
                    row.get("v3_path") and row.get("v3_status")):
                raise ValueError(f"{dataset}: missing V3 path or status")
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
            meta = ordinary_meta.get(key, {})
            family = case.get("family", "baseline")
            scale = case.get("scale")
            tier = meta.get("tier") or profiles.infer_tier(family, scale)
            entry = {
                "family": family, "scale": scale, "tier": tier,
                "expected": expected, "classification": dict(statuses), "samples": len(group),
                "behavior_sha256": [behavior_digest(r) for r in sorted(group, key=lambda r: r.get("repeat", 0))],
                "target_name": group[0]["target_name"] if "target_name" in group[0] else str(target),
                "budget_exhausted": sum(r.get("budget_exhausted", False) for r in group),
                "cost_min": min(costs) if costs else None, "cost_max": max(costs) if costs else None,
                "witness_cost": oracle.get("witness_cost"), "optimal_cost": oracle.get("optimal_cost"),
                "best_witness_gap_percent": (100 * (min(costs) / oracle["witness_cost"] - 1)
                                             if costs and oracle.get("witness_cost") else None),
                "best_optimality_gap_percent": (100 * (min(costs) / optimum - 1)
                                               if costs and optimum else None),
                "metrics": {k: {"median": statistics.median(v), "p95": percentile(v, .95)}
                            for k, v in metrics.items() if v},
            }
            if meta.get("scenarios"):
                entry["scenarios"] = meta["scenarios"]
            if planner == "v3":
                entry["v3_paths"] = dict(Counter(r.get("v3_path", "NO_RESULT") for r in group))
                entry["v3_statuses"] = dict(Counter(r.get("v3_status", r["status"]) for r in group))
            samples[key] = entry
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
                meta = big_meta.get(key, {})
                family = case.get("family", "baseline")
                scale = case.get("scale")
                tier = meta.get("tier") or spec.get("tier") or profiles.infer_tier(family, scale)
                entry = {
                    "dataset": dataset, "family": family, "scale": scale, "tier": tier,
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
                if meta.get("scenarios"):
                    entry["scenarios"] = meta["scenarios"]
                big_samples[key] = entry
    return write_summary(out, planner, configuration, inputs, samples, big_samples)


def write_summary(out, planner, configuration, inputs, samples, big_samples, projected_from=None):
    engine = f"tb-{planner}"
    families = {}
    for family in sorted({row["family"] for row in samples.values()}):
        group = [r for r in samples.values() if r["family"] == family]
        status = Counter()
        for row in group:
            status.update(row["classification"])
        families[family] = {"queries": len(group), "outcomes": dict(status),
                            "sum_query_median_ms": sum(r["metrics"]["plan_ms"]["median"] for r in group),
                            "budget_exhausted_samples": sum(r["budget_exhausted"] for r in group)}
    tiers = {}
    for tier in profiles.VALID_TIERS:
        group = [r for r in (*samples.values(), *big_samples.values()) if r.get("tier") == tier]
        if not group:
            continue
        status = Counter()
        for row in group:
            status.update(row["classification"])
        allocs = [r["metrics"]["allocated_bytes"]["median"] for r in group if "allocated_bytes" in r["metrics"]]
        tiers[tier] = {
            "queries": len(group),
            "outcomes": dict(status),
            "sum_query_median_ms": sum(r["metrics"]["plan_ms"]["median"] for r in group),
            "sum_query_median_allocated_bytes": sum(allocs) if allocs else None,
        }
    # The ordinary planner is the variable under test. Keep the full configuration/input
    # equality checks for --compare, including every adapter and runner fingerprint.
    summary = {"schema": 2, "planner": planner, "configuration": configuration, "inputs": inputs,
               "tiers": tiers, "families": families, "queries": samples, "big_queries": big_samples}
    if planner == "v3":
        paths, statuses_v3 = Counter(), Counter()
        for row in samples.values():
            paths.update(row["v3_paths"])
            statuses_v3.update(row["v3_statuses"])
        summary.update(v3_paths=dict(paths), v3_statuses=dict(statuses_v3))
    if projected_from:
        summary["projected_from"] = projected_from
    if out is None:
        return summary
    (out / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    lines = [f"# Planner workload results ({engine} ordinary, BigCraftingPlanner exact)", "",
             run_label(configuration), ""]
    if projected_from:
        lines += ["Projected from the frozen extended run.", ""]
    if planner == "v3":
        lines += ["## Measured ordinary samples", "", f"Paths {dict(paths)}", "", f"Statuses {dict(statuses_v3)}", ""]
    lines += ["## Summary by tier", "",
             "| Tier | Queries | Sum of query medians (ms) | Allocated MiB | Outcomes |",
             "| --- | ---: | ---: | ---: | --- |"]
    for tier, values in tiers.items():
        alloc = values["sum_query_median_allocated_bytes"]
        mem = f"{alloc / 1024**2:.1f}" if alloc is not None else "n/a"
        lines.append(f"| {tier} | {values['queries']} | {values['sum_query_median_ms']:.3f} | {mem} | {values['outcomes']} |")
    lines += ["", "## Summary by family", "", "| Family | Queries | Sum of query medians (ms) | Outcomes |",
              "| --- | ---: | ---: | --- |"]
    for family, values in families.items():
        lines.append(f"| {family} | {values['queries']} | {values['sum_query_median_ms']:.3f} | {values['outcomes']} |")
    if big_samples:
        lines += ["", "## Big-number exact queries", "",
                  "| Tier | Query | Samples | Outcomes | Plan median ms | Allocated MiB | Replay median ms | Exceeds-long items | Cost |",
                  "| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |"]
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
            lines.append(f"| {row['tier']} | {key} | {row['samples']} | {row['classification']} | "
                         f"{row['metrics']['plan_ms']['median']:.3f} | {mem} | {replay_ms} | {exceeds} | {cost} |")
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return summary


def run_label(config):
    if config.get("interleave"):
        mode = "Interleaved V2/V3 in a shared JVM (exploratory)"
    elif config.get("jobs", 1) > 1:
        mode = "Parallel correctness check"
    elif config.get("single_jvm"):
        mode = "Shared JVM development check"
    else:
        mode = "Independent JVMs"
    big = "skipped (--skip-big), partial coverage" if config.get("skip_big") else "included per selection"
    daily = " Fixed V2 baseline for daily comparison (exploratory)." if config.get("fixed_v2") else ""
    return f"{mode}. Big requests {big}.{daily}"


def compare(baseline, current):
    if baseline.get("projected_from") != current.get("projected_from"):
        raise ValueError("comparison origins differ; project both extended runs together")
    for field in ("configuration", "inputs"):
        if baseline[field] != current[field]:
            raise ValueError(f"comparison {field} differ; use identical inputs and benchmark settings")
    if baseline["queries"].keys() != current["queries"].keys():
        raise ValueError("comparison query sets differ")
    old_big, new_big = baseline.get("big_queries", {}), current.get("big_queries", {})
    if old_big.keys() != new_big.keys():
        raise ValueError("comparison big query sets differ")
    before, after = baseline.get("planner", "v2"), current.get("planner", "v2")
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
        if old.get("behavior_sha256") != new.get("behavior_sha256"):
            reasons.append("behavior-change")
        if any(len(set(row.get("behavior_sha256", ()))) > 1 for row in (old, new)):
            reasons.append("unstable-behavior")
        if any(row["cost_min"] != row["cost_max"] for row in (old, new)):
            reasons.append("unstable-cost")
        if (old["cost_min"], old["cost_max"]) != (new["cost_min"], new["cost_max"]):
            reasons.append("cost-change")
        if old["budget_exhausted"] != new["budget_exhausted"]:
            reasons.append("budget-change")
        if any(0 < row["budget_exhausted"] < row["samples"] for row in (old, new)):
            reasons.append("unstable-budget")
        tier = new.get("tier") or old.get("tier") or profiles.infer_tier(new.get("family"), new.get("scale"))
        result[key] = {"tier": tier, "planner_before": before, "planner_after": after,
                       "classification_before": old["classification"],
                       "classification_after": new["classification"],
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
        tier = new.get("tier") or old.get("tier") or profiles.infer_tier(new.get("family"), new.get("scale"))
        result[key] = {"kind": "big", "control": before != after,
                       "tier": tier, "classification_before": old["classification"],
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
    for row in result.values():
        if current["configuration"].get("interleave"):
            row["timing_comparable"] = False
            row["review_reasons"].append("interleaved-jvm-run")
        if current["configuration"].get("skip_big"):
            row["skip_big"] = True
        if current["configuration"].get("fixed_v2"):
            row["fixed_v2"] = True
    return result


def evaluate_acceptance(comparison, policy=None):
    """Evaluate tiered acceptance: P0 gain & zero regression within noise; P1 no regression; P2 bounded slack."""
    policy = policy or DEFAULT_ACCEPTANCE_POLICY
    hard_failures = []
    review_items = []
    tiers_report = {}
    fixed = any(r.get("fixed_v2") for r in comparison.values())
    if fixed:
        review_items.append("Daily comparison reusing a fixed V2 baseline. Rerun independent JVM A/B/B/A for acceptance.")
    if any(r.get("skip_big") for r in comparison.values()):
        review_items.append("Big requests skipped (--skip-big), partial coverage")

    for tier in profiles.VALID_TIERS:
        rows = [(k, r) for k, r in comparison.items() if r.get("tier", "P1") == tier]
        if not rows:
            continue
        limits = policy[tier]
        comparable = [(k, r) for k, r in rows if r["timing_comparable"] and not r.get("control")]
        time_before = sum(r["metrics"]["plan_ms"]["before"] for _, r in comparable if "plan_ms" in r["metrics"])
        time_after = sum(r["metrics"]["plan_ms"]["after"] for _, r in comparable if "plan_ms" in r["metrics"])
        alloc_before = sum(r["metrics"]["allocated_bytes"]["before"] for _, r in comparable if "allocated_bytes" in r["metrics"])
        alloc_after = sum(r["metrics"]["allocated_bytes"]["after"] for _, r in comparable if "allocated_bytes" in r["metrics"])
        time_pct = 100 * (time_after / time_before - 1) if time_before > 0 else None
        alloc_pct = 100 * (alloc_after / alloc_before - 1) if alloc_before > 0 else None

        regressions = []
        gains = []
        for key, row in rows:
            after_cls = row["classification_after"]
            before_cls = row["classification_before"]
            if BAD_OUTCOMES & set(after_cls):
                hard_failures.append(f"{tier} {key}: invalid/error outcome {after_cls}")
            if after_cls.get("timeout", 0) > before_cls.get("timeout", 0):
                hard_failures.append(f"{tier} {key}: timeout increased {before_cls} -> {after_cls}")
            if after_cls.get("solved", 0) < before_cls.get("solved", 0):
                hard_failures.append(f"{tier} {key}: solved count dropped {before_cls} -> {after_cls}")
            if row["cost_before"][1] is not None and row["cost_after"][1] is not None:
                if int(row["cost_after"][1]) > int(row["cost_before"][1]):
                    hard_failures.append(f"{tier} {key}: execution cost regressed {row['cost_before']} -> {row['cost_after']}")
            if not row["timing_comparable"]:
                review_items.append(f"{tier} {key}: {', '.join(row['review_reasons'])}")
                continue
            if row.get("control"):
                continue  # Both runs use BigCraftingPlanner. Only apply correctness gates.
            tm = row["metrics"].get("plan_ms")
            if tm and tm["percent"] is not None:
                if tm["percent"] > limits["max_item_time_pct"] and tm["delta"] > limits["time_noise_ms"]:
                    regressions.append(f"{key}: time {tm['percent']:+.2f}% ({tm['delta']:+.3f} ms)")
                elif tm["percent"] <= -limits["max_item_time_pct"] and tm["delta"] < -limits["time_noise_ms"]:
                    gains.append(f"{key}: time {tm['percent']:+.2f}%")
            am = row["metrics"].get("allocated_bytes")
            if am and am["percent"] is not None:
                if am["percent"] > limits["max_item_alloc_pct"] and am["delta"] > limits["alloc_noise_bytes"]:
                    regressions.append(f"{key}: alloc {am['percent']:+.2f}% ({am['delta'] / 1024:+.1f} KiB)")
                elif am["percent"] <= -limits["max_item_alloc_pct"] and am["delta"] < -limits["alloc_noise_bytes"]:
                    gains.append(f"{key}: alloc {am['percent']:+.2f}%")

        if time_pct is not None and time_pct > limits["max_total_time_pct"] and (time_after - time_before) > limits["time_noise_ms"]:
            regressions.append(f"{tier} total time {time_pct:+.2f}% exceeds limit {limits['max_total_time_pct']:+.2f}%")
        if alloc_pct is not None and alloc_pct > limits["max_total_alloc_pct"] and (alloc_after - alloc_before) > limits["alloc_noise_bytes"]:
            regressions.append(f"{tier} total alloc {alloc_pct:+.2f}% exceeds limit {limits['max_total_alloc_pct']:+.2f}%")

        tier_status = "PASS"
        if regressions:
            tier_status = "FAIL"
            hard_failures.extend(f"{tier} regression: {item}" for item in regressions)
        elif tier == "P0" and comparable:
            min_gain = limits.get("min_gain_pct", -2.0)
            has_net_gain = (
                (time_pct is not None and time_pct <= min_gain)
                or (alloc_pct is not None and alloc_pct <= min_gain)
                or bool(gains)
            )
            if not has_net_gain:
                tier_status = "NO_GAIN"
                review_items.append("P0: no measurable gain beyond noise band")
        elif any(not row["timing_comparable"] for _, row in rows):
            tier_status = "REVIEW"

        tiers_report[tier] = {
            "status": tier_status,
            "queries": len(rows),
            "comparable": len(comparable),
            "time_before_ms": time_before,
            "time_after_ms": time_after,
            "time_percent": time_pct,
            "alloc_before_bytes": alloc_before,
            "alloc_after_bytes": alloc_after,
            "alloc_percent": alloc_pct,
            "regressions": regressions,
            "gains": gains,
        }

    if hard_failures:
        verdict = "FAIL"
    elif review_items:
        verdict = "REVIEW"
    else:
        verdict = "PASS"
    report = {
        "verdict": verdict,
        "policy": policy,
        "tiers": tiers_report,
        "hard_failures": hard_failures,
        "review_items": review_items,
    }
    if fixed:
        report["mode"] = "reused-v2-baseline"
    return report


def comparison_markdown(comparison, acceptance=None):
    acceptance = acceptance or evaluate_acceptance(comparison)
    ordinary = next((row for row in comparison.values() if "planner_before" in row), None)
    title = "# Planner optimization comparison"
    if ordinary:
        title += f" ({ordinary['planner_before']} → {ordinary['planner_after']})"
        if "interleaved-jvm-run" in ordinary["review_reasons"]:
            title += " — exploratory interleaved JVM"
    if acceptance.get("mode") == "reused-v2-baseline":
        title += " — daily comparison reusing a fixed V2 baseline"
    lines = [
        title,
        "",
        "Big requests skipped (--skip-big), partial coverage." if any(r.get("skip_big") for r in comparison.values())
        else "Big requests included per selection.",
        "",
        f"**Acceptance verdict**: `{acceptance['verdict']}`",
        "",
        "Timing is comparable only with at least three samples and stable matching results/costs/budget cutoffs; feasible plans must pass replay. Confirm performance claims with independent A/B/B/A runs.",
        "",
        "## Tiered acceptance summary",
        "",
        "| Tier | Status | Comparable / Total | Sum time before → after (ms) | Time % | Alloc % | Regressions |",
        "| --- | --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for tier, info in acceptance["tiers"].items():
        tp = f"{info['time_percent']:+.2f}%" if info["time_percent"] is not None else "n/a"
        ap = f"{info['alloc_percent']:+.2f}%" if info["alloc_percent"] is not None else "n/a"
        lines.append(
            f"| {tier} | `{info['status']}` | {info['comparable']}/{info['queries']} | "
            f"{info['time_before_ms']:.2f} → {info['time_after_ms']:.2f} | {tp} | {ap} | {len(info['regressions'])} |"
        )
    if acceptance["hard_failures"]:
        lines += ["", "### Hard failures", ""] + [f"- {item}" for item in acceptance["hard_failures"]]
    if acceptance["review_items"]:
        lines += ["", "### Review items", ""] + [f"- {item}" for item in acceptance["review_items"]]
    lines += [
        "",
        "## Per-query comparison",
        "",
        "| Tier | Query | Review | Result before → after | Cost before → after | Budget before → after | Time % | Allocation % |",
        "| --- | --- | --- | --- | --- | --- | ---: | ---: |",
    ]
    for key, row in comparison.items():
        def percent(field):
            value = row["metrics"].get(field, {}).get("percent")
            return f"{value:+.2f}" if value is not None else "n/a"
        review = ", ".join(row["review_reasons"]) or "comparable"
        if row.get("control"):
            review = "BigCraftingPlanner control, excluded from timing gates" + (
                ", " + review if row["review_reasons"] else "")
        lines.append(
            f"| {row.get('tier', 'P1')} | {key} | {review} | {row['classification_before']} → {row['classification_after']} | "
            f"{row['cost_before']} → {row['cost_after']} | {row['budget_before']} → {row['budget_after']} | "
            f"{percent('plan_ms')} | {percent('allocated_bytes')} |"
        )
    return "\n".join(lines) + "\n"


def collect_entries(suite_dirs, corpus_dir, synthetic_only, profile, datasets=(), exclude_datasets=()):
    entries, suite_hashes = {}, []
    adapter = load_adapter()
    for directory in suite_dirs:
        directory = directory.resolve()
        path = directory / "suite.json"
        suite = json.loads(path.read_text(encoding="utf-8"))
        if suite["schema"] not in (generate.VERSION, modpack.SCHEMA, player_scenarios.SCHEMA):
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


def write_comparison(out, baseline, current):
    comparison = compare(baseline, current)
    acceptance = evaluate_acceptance(comparison)
    if acceptance.get("mode") == "reused-v2-baseline":
        acceptance["baseline_sha256"] = profiles.digest_json(baseline)
    for name, data in (("comparison", comparison), ("acceptance", acceptance)):
        (out / f"{name}.json").write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (out / "comparison.md").write_text(comparison_markdown(comparison, acceptance), encoding="utf-8")


def write_performance(out):
    report = performance.analyze(out)
    destination = out / "performance"
    destination.mkdir()
    (destination / "performance.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    (destination / "performance.md").write_text(performance.render(report), encoding="utf-8")


def check_outcomes(summary):
    for kind in ("queries", "big_queries"):
        if any(BAD_OUTCOMES & row["classification"].keys() for row in summary.get(kind, {}).values()):
            raise RuntimeError("invalid plans or engine errors; see summary.json and raw JSONL")


def v2_source_digest(adapter, root, include_big):
    # BigCraftingPlanner calls V3BigTemplate, so exact controls also depend on the V3 sources.
    java = root / "src/main/java"
    planner = java / "com/moakiee/thunderbolt/core/crafting/planner"
    files = {}
    for path in java.rglob("*.java"):
        v3 = path.parent == planner and (path.name == "CraftPlannerV3.java" or path.name.startswith("V3"))
        if v3 and not include_big:
            continue
        files[path.relative_to(root).as_posix()] = adapter.sha256(path)
    for name in ("build.gradle", "gradle.properties", "settings.gradle"):
        if (root / name).is_file():
            files[name] = adapter.sha256(root / name)
    return profiles.digest_json(files)


def fixed_context(adapter, sources, cache, env, include_big):
    cp, _ = adapter.external_classpath(cache, env)
    dependencies = []
    for path in map(Path, cp.split(os.pathsep)):
        files = sorted(p for p in path.rglob("*") if p.is_file()) if path.is_dir() else [path]
        dependencies.extend((str(p), adapter.sha256(p)) for p in files)
    options = ("JAVA_HOME", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
    return {"source_sha256": v2_source_digest(adapter, REPO, include_big),
            "validators": sources["validators"], "dependencies_sha256": profiles.digest_json(dependencies),
            "jvm_environment_sha256": profiles.digest_json([env.get(name) for name in options])}


def validate_fixed_v2(summary, configuration, inputs):
    if (summary.get("schema") != 2 or summary.get("planner") != "v2" or summary.get("projected_from")
            or not configuration.get("fixed_v2") or summary.get("configuration") != configuration
            or summary.get("inputs") != inputs or not summary.get("queries")):
        raise ValueError("fixed V2 baseline source, inputs or settings differ; freeze a matching V2 run")
    for kind in ("queries", "big_queries"):
        for key, row in summary[kind].items():
            counts = row["classification"]
            if (row["samples"] != configuration["repeats"] or sum(counts.values()) != row["samples"]
                    or counts.keys() & (BAD_OUTCOMES | {"timeout", "unverified"})):
                raise ValueError(f"{key}: invalid or incomplete fixed V2 baseline")


def read_fixed_v2(path, configuration, inputs):
    summary = json.loads(path.read_text(encoding="utf-8"))
    stamp = path.with_name("v2-baseline.json")
    expected = {"summary_sha256": profiles.digest_json(summary)}
    if not stamp.is_file() or json.loads(stamp.read_text(encoding="utf-8")) != expected:
        raise ValueError("missing or changed fixed V2 baseline; rerun with --freeze-v2")
    validate_fixed_v2(summary, configuration, inputs)
    return summary


def run_configs(java, cp, env, flags, configs, main_class, shared, workers=1):
    groups = defaultdict(list)
    for path in configs:
        args = tuple(flags[path.parent.name])
        groups[args, None if shared else path].append(path)
    for (args, _), paths in groups.items():
        print(f"Running {main_class} on {len(paths)} dataset(s) starting with {paths[0].parent.name}", flush=True)
        command = [java, *args, "-cp", cp, "com.moakiee.thunderbolt.core.crafting.planner." + main_class]
        if workers > 1:
            command.extend(["--workers", str(workers)])
        subprocess.run([*command, *paths], cwd=REPO, env=env, check=True)
    return len(groups)


def read_extended(path):
    summary = json.loads(path.read_text(encoding="utf-8"))
    config = summary["configuration"]
    frozen, entries = profiles.load_selection(profiles.SELECTIONS["extended"])
    if (summary.get("projected_from") or config["profile"] != "extended" or config["selection_sha256"] != profiles.digest_json(frozen)
            or summary["inputs"].keys() != entries.keys()):
        raise ValueError("projection requires the complete frozen extended selection")
    ordinary, big = profiles.selection_metadata(entries)
    if config.get("skip_big"):
        big = {}
    for kind, expected in (("queries", ordinary), ("big_queries", big)):
        if summary[kind].keys() != expected.keys():
            raise ValueError(f"extended {kind} differ from the frozen selection")
        for key, row in summary[kind].items():
            if row["samples"] != config["repeats"] or sum(row["classification"].values()) != row["samples"]:
                raise ValueError(f"{key}: incomplete samples")
    return summary


def project_summary(source, profile, out=None):
    selection, entries = profiles.load_selection(profiles.SELECTIONS[profile])
    config = source["configuration"].copy()
    origin = {"profile": "extended", "selection_sha256": config["selection_sha256"]}
    config.update(profile=profile, selection_sha256=profiles.digest_json(selection),
                  dataset_jvm_args={name: config["dataset_jvm_args"][name] for name in entries})
    inputs, ordinary, big = {}, {}, {}
    for name, entry in entries.items():
        fingerprint = source["inputs"][name].copy()
        if fingerprint["awr"] != entry["awr_sha256"]:
            raise ValueError(f"{name}: projection AWR fingerprint mismatch")
        inputs[name] = fingerprint
        for kind, stocks, rows in (("queries", "stocks", ordinary), ("big_queries", "big_stocks", big)):
            selected = entry.get(kind, ())
            if not selected or kind == "big_queries" and config.get("skip_big"):
                fingerprint.pop(stocks, None)
                continue
            subset = {}
            for query in selected:
                key = f"{name}/{query['key']}"
                row = source[kind][key].copy()
                if row["target_name"] != query["name"] or row.get("witness_ref") != query.get("witness_ref"):
                    raise ValueError(f"{key}: projection name or witness mismatch")
                stock = query["key"].split("/")[0]
                subset[stock] = fingerprint[stocks][stock]
                row["tier"] = query["tier"]
                row.pop("scenarios", None)
                if query.get("scenarios"):
                    row["scenarios"] = query["scenarios"]
                rows[key] = row
            fingerprint[stocks] = subset
    return write_summary(out, source.get("planner", "v2"), config, inputs, ordinary, big, origin)


def project_reports(path, baseline_path, out):
    started = time.perf_counter()
    source = read_extended(path)
    baseline = None
    if baseline_path:
        if source["configuration"].get("fixed_v2"):
            baseline = read_fixed_v2(baseline_path, source["configuration"], source["inputs"])
        else:
            baseline = read_extended(baseline_path)
    if baseline:
        compare(baseline, source)  # Check the full inputs before dropping any rows.
    out.mkdir(parents=True, exist_ok=False)
    for profile in ("player", "optimization", "extended"):
        directory = out / profile
        directory.mkdir()
        current = project_summary(source, profile, directory)
        if baseline:
            write_comparison(directory, project_summary(baseline, profile), current)
    (out / "timing.json").write_text(json.dumps({"total_seconds": time.perf_counter() - started}) + "\n",
                                     encoding="utf-8")
    check_outcomes(source)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--planner", choices=("v2", "v3"), default="v2",
                        help="ordinary planner (default: v2). Exact big requests always use BigCraftingPlanner")
    parser.add_argument("--suite", type=Path, nargs="+", help="one or more frozen suite directories")
    parser.add_argument("--profile", choices=(*profiles.SELECTIONS, "full", "matrix"), default="optimization",
                        help="full removes redundant orders, matrix runs the original stock/target grid, industrial-real runs GTO orders.")
    parser.add_argument("--dataset", action="append", default=[], help="limit profile to this dataset (repeatable)")
    parser.add_argument("--exclude-dataset", action="append", default=[], help="omit this dataset from the profile (repeatable)")
    parser.add_argument("--jobs", type=int, default=1, help="concurrent workers for correctness checks; use 1 for timed comparisons")
    parser.add_argument("--skip-big", action="store_true", help="omit exact BigCraftingPlanner controls (partial coverage)")
    parser.add_argument("--interleave", action="store_true", help="exploratory paired V2/V3 runs in shared JVMs")
    parser.add_argument("--single-jvm", action="store_true", help="run all selected configs sequentially in one JVM (development smoke only; never for formal timing comparisons)")
    parser.add_argument("--awrlib", type=Path, help="trusted AW bench/awrlib.py")
    parser.add_argument("--corpus-dir", type=Path, help="directory with selected recipes-*.awr files")
    parser.add_argument("--baseline-plans", type=Path, help="frozen matching AW manifests")
    parser.add_argument("--synthetic-only", action="store_true", help="development smoke check; omits real regression corpora")
    parser.add_argument("--output", type=Path, help="new results directory")
    parser.add_argument("--cache-dir", type=Path, default=REPO / "build" / "planner-stress-cache", help="validated normalization cache")
    parser.add_argument("--list", action="store_true", help="validate selection and print request counts without preparing graphs or running Java")
    parser.add_argument("--java-home")
    parser.add_argument("--warmup", type=int, help="default: 1; smoke/full/matrix: 0")
    parser.add_argument("--repeats", type=int, help="default: 3; smoke/full/matrix: 1")
    parser.add_argument("--time-limit", type=float, default=10)
    parser.add_argument("--jvm-arg", action="append", default=[], help="extra JVM argument, e.g. --jvm-arg=-Dthunderbolt.maxCraftSearchWork=2000000")
    comparison = parser.add_mutually_exclusive_group()
    comparison.add_argument("--compare", type=Path, help="prior summary.json from an identical run configuration")
    comparison.add_argument("--freeze-v2", action="store_true", help="save a checked V2 baseline for daily comparisons")
    comparison.add_argument("--reuse-v2", type=Path, help="compare V3 against a frozen V2 summary.json (exploratory)")
    parser.add_argument("--project", type=Path, help="project an extended summary.json into all three timed profiles")
    args = parser.parse_args()
    fixed = args.freeze_v2 or args.reuse_v2 is not None
    if fixed and (args.list or args.interleave or args.project or args.single_jvm):
        parser.error("fixed V2 comparisons require a live, non-interleaved run")
    if (args.freeze_v2 and args.planner != "v2") or (args.reuse_v2 and args.planner != "v3"):
        parser.error("use --planner v2 with --freeze-v2 and --planner v3 with --reuse-v2")
    if args.project:
        if (not args.output or args.list or args.interleave or args.skip_big or args.dataset or args.exclude_dataset
                or args.single_jvm or args.jobs != 1 or args.warmup is not None or args.repeats is not None
                or args.jvm_arg or args.synthetic_only):
            parser.error("use --project with --output and optional --compare; coverage comes from the source")
        return project_reports(args.project, args.compare, args.output)
    if args.profile == "industrial-real" and args.synthetic_only:
        parser.error("industrial-real requires the real GTO corpus")
    real_only = args.profile == "industrial-real" or (
        args.dataset and not args.synthetic_only and set(args.dataset) <= set(BASELINES))
    if not args.awrlib or not (args.suite or real_only):
        parser.error("--awrlib and either --suite or an explicit real --dataset are required")
    if args.interleave and (args.jobs != 1 or args.single_jvm or args.compare or args.planner != "v2"):
        parser.error("--interleave runs V2 and V3 together, requires --jobs 1 and provides its own comparison")
    if args.interleave and args.warmup is None:
        args.warmup = 1
    if args.interleave and args.warmup < 1:
        parser.error("--interleave requires at least one warmup")
    engine = f"tb-{args.planner}"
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
        args.suite or (), corpus, args.synthetic_only, args.profile, args.dataset, args.exclude_dataset)
    if any(case["dataset"] in BASELINES for case, _ in entries) and not (corpus and args.baseline_plans):
        parser.error("real datasets require --corpus-dir and --baseline-plans")
    if args.profile == "full":
        selection, selected = profiles.load_selection(HERE / "full-real-v2.json")
        selected = {case["dataset"]: selected[case["dataset"]] for case, _ in entries
                    if case["dataset"] in selected}
    cases, configs, big_configs = [], [], []
    sources = {"normalizer": adapter.source(args.awrlib), "runner": adapter.source(Path(__file__)),
               "adapter_python": adapter.source(HERE.parent / "awr-benchmark" / "run.py"),
               "adapter_java": adapter.source(HERE.parent / "awr-benchmark" / "AwrBench.java"),
               "adapter_big_java": adapter.source(HERE.parent / "awr-benchmark" / "AwrBigBench.java"),
               "tb_source_tree": adapter.tb_source_hash()}
    # Leave capacity for GC and tiered compilation while keeping controlled runs on one processor.
    processors = min(os.cpu_count() or 1, args.jobs + 2) if args.jobs > 1 else 1
    base_jvm_args = ["-Xmx3g", "-Xss16m", f"-XX:ActiveProcessorCount={processors}",
                     "-Dthunderbolt.maxReachablePlanningWork=2000000",
                     "-Dthunderbolt.maxCraftSearchWork=2000000"]
    jvm_args = base_jvm_args + args.jvm_arg
    requests, big_requests, custom_targets = {}, {}, {}
    paths = {case["dataset"]: directory / (case["dataset"] + ".awr") for case, directory in entries}
    with ThreadPoolExecutor(max_workers=4) as pool:
        awr_hashes = dict(zip(paths, pool.map(adapter.sha256, paths.values())))
    for case, data_dir in entries:
        dataset = case["dataset"]
        plans = data_dir if "profiles" in case else args.baseline_plans.resolve()
        entry = selected.get(dataset)
        custom_only = args.profile == "industrial-real"
        targets = {} if custom_only else profiles.read_targets(plans / f"{dataset}.targets.tsv")
        resources = [q for q in (entry or {}).get("queries", ()) if custom_only or q.get("resource")]
        if resources:
            targets.update(profiles.resource_targets(resources, data_dir / f"{dataset}.names.tsv"))
            custom_targets[dataset] = targets
        stocks = case.get("profiles", dict.fromkeys(("none", "leaves", "random20")))
        awr_hash = awr_hashes[dataset]
        if entry is None:
            requests[dataset] = profiles.suite_queries(case, targets, stocks, compact=args.profile == "full")
        else:
            requests[dataset] = profiles.select_queries(entry, targets, stocks, awr_hash)
            if "query_oracles" in case and not set(requests[dataset]) <= case["query_oracles"].keys():
                raise ValueError(f"{dataset}: selected request has no matching oracle")
        big_requests[dataset] = [] if args.skip_big else profiles.select_big_queries(
            selected.get(dataset), case.get("big_requests", ()), awr_hash)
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
    raw = out / "v2" if args.interleave else out
    if args.interleave:
        raw.mkdir()
        (out / "v3").mkdir()
    Graph = adapter.load_reader(args.awrlib.resolve())
    versions = {"tb": adapter.git_state(REPO)}
    sources["validators"] = profiles.validator_hashes(adapter)
    configuration = {"suite_sha256": suite_hashes, "reader_sha256": sources["normalizer"]["sha256"],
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
    if args.skip_big:
        configuration["skip_big"] = True
    if args.interleave:
        configuration["interleave"] = True
    configuration["harness_sha256"] = sources["adapter_java"]["sha256"]
    configuration["big_harness_sha256"] = sources["adapter_big_java"]["sha256"]
    configuration["adapter_sha256"] = sources["adapter_python"]["sha256"]
    configuration["runner_sha256"] = sources["runner"]["sha256"]
    configuration["profiles_sha256"] = sources["validators"]["profiles.py"]
    if fixed:
        configuration["fixed_v2"] = fixed_context(adapter, sources, args.cache_dir.resolve(), env, total_big > 0)
        configuration["fixed_v2"]["requests_sha256"] = profiles.digest_json([list(requests.items()), big_requests])
    configuration["dataset_jvm_args"] = {}
    for case, data_dir in entries:
        dataset = case["dataset"]
        run_dir = out / dataset
        run_dir.mkdir()
        plans = data_dir if "profiles" in case else args.baseline_plans.resolve()
        awr, meta, targets = (data_dir / f"{dataset}.awr", plans / f"{dataset}.meta.tsv", plans / f"{dataset}.targets.tsv")
        if dataset in custom_targets:
            targets = run_dir / targets.name
            with targets.open("w", encoding="utf-8", newline="\n") as stream:
                for key, name in custom_targets[dataset].items():
                    handle, amount = key.split("/")
                    stream.write(f"{handle}\t{name}\t{amount}\n")
        normalized, counts, preparation = profiles.prepare_graph(
            adapter, Graph, awr, meta, case, args.cache_dir.resolve(), sources, awr_hash=awr_hashes[dataset])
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
        manifest = {"awr": {"path": str(awr), "sha256": awr_hashes[dataset]},
                    "meta": {"path": str(meta), "sha256": preparation["meta_sha256"]},
                    "targets": adapter.source(targets),
                    "stocks": {name: adapter.source(path) for name, path in stocks.items()},
                    "normalized": {"path": str(normalized), "sha256": preparation["normalized_sha256"]}}
        case["input_fingerprint"] = {"awr": manifest["awr"]["sha256"], "targets": manifest["targets"]["sha256"],
                                     "normalized": manifest["normalized"]["sha256"],
                                     "stocks": {name: entry["sha256"] for name, entry in manifest["stocks"].items()}}
        if fixed:
            case["input_fingerprint"]["meta"] = preparation["meta_sha256"]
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
                witness_payload = None
                if spec.get("expected", "feasible") == "feasible":
                    if "witness" in spec and spec["witness"] is not None:
                        blocks_payload = [
                            {"repeat": str(b["repeat"]), "steps": [[r, str(n)] for r, n in b["steps"]]}
                            for b in spec["witness"]
                        ]
                        exact_total = bool(spec.get("exact_total", True))
                    else:
                        oracle = case["query_oracles"][spec["witness_ref"]]
                        blocks_payload = [
                            {"repeat": str(b["repeat"]), "steps": [[r, str(n)] for r, n in b["steps"]]}
                            for b in oracle["witness"]
                        ]
                        exact_total = False
                    witness_payload = {
                        "blocks": blocks_payload,
                        "checks": spec.get("witness_checks", {}),
                        "expected_exceeds_long_items": spec.get("witness_exceeds_long_items"),
                        "expected_cost": spec.get("witness_cost"),
                        "exact_total": exact_total,
                    }
                big_entries.append({
                    "key": spec["key"],
                    "stock_name": spec["stock_name"],
                    "stock_path": str(stock_path),
                    "target": spec["target"],
                    "name": spec["name"],
                    "amount": spec["amount"],
                    "witness_ref": spec.get("witness_ref"),
                    "witness": witness_payload,
                })
            manifest["big_stocks"] = big_stocks_manifest
            case["input_fingerprint"]["big_stocks"] = {name: entry["sha256"] for name, entry in big_stocks_manifest.items()}
            big_config = {
                "type": "config", "dataset": dataset, "profile": "tb-v2-big", "config": "tb-v2-big",
                "warmup_passes": args.warmup, "repeats": args.repeats, "time_limit_seconds": args.time_limit,
                "counts": counts, "preparation": preparation, "versions": versions,
                "sources": sources, "manifest": manifest, "input_path": str(normalized),
                "big_requests": big_entries, "output_path": str(raw / f"{dataset}.tb-v2-big.jsonl"),
                "jvm_arguments": dataset_args,
            }
            big_config_path = run_dir / "big-config.json"
            big_config_path.write_text(json.dumps(big_config, indent=2) + "\n", encoding="utf-8")
            big_configs.append(big_config_path)
        config = {"type": "config", "dataset": dataset, "profile": engine, "config": engine,
                  "target_stock_policy": "additional", "warmup_passes": args.warmup, "repeats": args.repeats,
                  "time_limit_seconds": args.time_limit, "counts": counts, "preparation": preparation,
                  "versions": versions, "sources": sources, "manifest": manifest,
                  "input_path": str(normalized), "targets_path": str(targets),
                  "stock_paths": {name: str(path) for name, path in stocks.items()},
                  "query_selection": requests[dataset],
                  "output_path": str(raw / f"{dataset}.{engine}.jsonl"), "jvm_arguments": dataset_args}
        if args.jobs > 1:
            config["request_workers"] = min(args.jobs, len(requests[dataset]))
        if args.interleave:
            config["paired_output_path"] = str(out / "v3" / f"{dataset}.tb-v3.jsonl")
        config_path = run_dir / "config.json"
        config_path.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
        configs.append(config_path)
        cases.append(case)
    inputs = {c["dataset"]: c["input_fingerprint"] for c in cases}
    if args.reuse_v2:
        previous = read_fixed_v2(args.reuse_v2, configuration, inputs)
    if args.compare:
        previous = json.loads(args.compare.read_text(encoding="utf-8"))
        if previous.get("projected_from"):
            raise ValueError("project both extended runs together")
        if previous["configuration"] != configuration or previous["inputs"] != inputs:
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
                                                       HERE.parent / "awr-benchmark" / "AwrBigBench.java"),
                                        source_tree=sources["tb_source_tree"])
    compiled = time.perf_counter()
    shared = args.single_jvm or args.jobs > 1 or args.interleave
    flags = configuration["dataset_jvm_args"]
    ordinary_jvms = run_configs(java, cp, env, flags, configs, "AwrBench", shared, args.jobs)
    ordinary_done = time.perf_counter()
    big_jvms = run_configs(java, cp, env, flags, big_configs, "AwrBigBench", shared)
    measured = time.perf_counter()
    if fixed and adapter.tb_source_hash() != sources["tb_source_tree"]:
        raise ValueError("source changed during the fixed V2 comparison")
    meta = profiles.selection_metadata(selected)
    summary = summarize(raw, cases, configuration, selected_meta=meta, planner=args.planner)
    write_performance(raw)
    if args.interleave:
        # The exact planner is a shared control. Both summaries use the very same observations.
        for path in raw.glob("*.tb-v2-big.jsonl"):
            shutil.copyfile(path, out / "v3" / path.name)
        previous = summary
        summary = summarize(out / "v3", cases, configuration, selected_meta=meta, planner="v3")
        write_performance(out / "v3")
    if args.compare or args.interleave or args.reuse_v2:
        write_comparison(out, previous, summary)
    finished = time.perf_counter()
    timing = {"prepare_seconds": preparation_seconds, "classpath_seconds": compiled - started - preparation_seconds,
              "ordinary_seconds": ordinary_done - compiled, "big_seconds": measured - ordinary_done,
              "ordinary_jvms": ordinary_jvms, "big_jvms": big_jvms, "report_seconds": finished - measured,
              "total_seconds": finished - started}
    (out / "timing.json").write_text(json.dumps(timing, indent=2) + "\n", encoding="utf-8")
    print((raw / "summary.md").read_text(encoding="utf-8"))
    if args.interleave:
        print((out / "v3" / "summary.md").read_text(encoding="utf-8"))
        check_outcomes(previous)
    check_outcomes(summary)
    if args.freeze_v2:
        validate_fixed_v2(summary, configuration, inputs)
        stamp = {"summary_sha256": profiles.digest_json(summary)}
        (out / "v2-baseline.json").write_text(json.dumps(stamp) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
