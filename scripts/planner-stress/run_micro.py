#!/usr/bin/env python3
"""Unified runner and tiered comparison gate for CommonOrdersBench and GamePlanConversionBench."""
from __future__ import annotations

import argparse
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
import importlib.util
import json
import math
from pathlib import Path
import statistics
import subprocess
import sys
import time

sys.dont_write_bytecode = True

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
QUICK_PROTOCOL = 2

DEFAULT_MICRO_POLICY = {
    "P0": {
        "max_item_time_pct": 3.0,
        "time_noise_ns": 100.0,
        "max_item_alloc_pct": 2.0,
        "alloc_noise_bytes": 256.0,
        "max_total_time_pct": 0.0,
        "max_total_alloc_pct": 0.0,
        "min_gain_pct": -2.0,
    },
    "P1": {
        "max_item_time_pct": 3.0,
        "time_noise_ns": 200.0,
        "max_item_alloc_pct": 2.0,
        "alloc_noise_bytes": 256.0,
        "max_total_time_pct": 2.0,
        "max_total_alloc_pct": 1.5,
    },
}

# Scenarios not listed explicitly default to P0 for player-critical hot paths and P1 for specialized micro-cases.
P1_PREFIXES = (
    "midstock-chain256-",
    "game-combos-tie-trunc-",
    "game-combos-sameid-variant-",
    "game-catalog-allvariants-",
)


def load_adapter():
    spec = importlib.util.spec_from_file_location("micro_awr_adapter", HERE.parent / "awr-benchmark" / "run.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def scenario_tier(name):
    return "P1" if any(name.startswith(prefix) for prefix in P1_PREFIXES) else "P0"


def percentile(values, q):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(q * len(ordered)) - 1)] if ordered else None


def summarize_micro(rows, configuration):
    grouped = defaultdict(list)
    for row in rows:
        grouped[row["scenario"]].append(row)
    scenarios = {}
    for name, items in sorted(grouped.items()):
        ns = [r["ns"] for r in items]
        alloc = [r["bytes"] for r in items]
        scenarios[name] = {
            "tier": scenario_tier(name),
            "samples": len(items),
            "probes": items[0]["probes"],
            "ns": {"median": statistics.median(ns), "p95": percentile(ns, 0.95)},
            "bytes": {"median": statistics.median(alloc), "p95": percentile(alloc, 0.95)},
        }
    return {"schema": 1, "configuration": configuration, "scenarios": scenarios}


def compare_micro(baseline, current, policy=None):
    policy = policy or DEFAULT_MICRO_POLICY
    quick = current["configuration"].get("quick", False)
    if baseline["configuration"].get("quick", False) != quick:
        raise ValueError("quick and standard micro samples require separate comparisons")
    if quick and baseline["configuration"].get("quick_protocol") != current["configuration"].get("quick_protocol"):
        raise ValueError("quick sampling protocols differ; recreate the quick baseline")
    if baseline["scenarios"].keys() != current["scenarios"].keys():
        raise ValueError("micro benchmark scenario sets differ")
    items = {}
    for name, new in current["scenarios"].items():
        old = baseline["scenarios"][name]
        tier = new.get("tier") or scenario_tier(name)
        t_before, t_after = old["ns"]["median"], new["ns"]["median"]
        a_before, a_after = old["bytes"]["median"], new["bytes"]["median"]
        items[name] = {
            "tier": tier,
            "ns_before": t_before,
            "ns_after": t_after,
            "ns_delta": t_after - t_before,
            "ns_percent": 100 * (t_after / t_before - 1) if t_before else None,
            "bytes_before": a_before,
            "bytes_after": a_after,
            "bytes_delta": a_after - a_before,
            "bytes_percent": 100 * (a_after / a_before - 1) if a_before else None,
        }
    tiers_report = {}
    hard_failures, review_items = [], []
    if quick:
        review_items.append("Quick micro run with capped batches. Confirm with standard independent JVMs.")
    for tier in ("P0", "P1"):
        group = [(k, v) for k, v in items.items() if v["tier"] == tier]
        if not group:
            continue
        limits = policy[tier]
        tb = sum(v["ns_before"] for _, v in group)
        ta = sum(v["ns_after"] for _, v in group)
        ab = sum(v["bytes_before"] for _, v in group)
        aa = sum(v["bytes_after"] for _, v in group)
        tp = 100 * (ta / tb - 1) if tb else None
        ap = 100 * (aa / ab - 1) if ab else None
        regressions, gains = [], []
        for name, row in group:
            if row["ns_percent"] is not None:
                if row["ns_percent"] > limits["max_item_time_pct"] and row["ns_delta"] > limits["time_noise_ns"]:
                    regressions.append(f"{name}: time {row['ns_percent']:+.2f}% ({row['ns_delta']:+.1f} ns)")
                elif row["ns_percent"] <= -limits["max_item_time_pct"] and row["ns_delta"] < -limits["time_noise_ns"]:
                    gains.append(f"{name}: time {row['ns_percent']:+.2f}%")
            if row["bytes_percent"] is not None:
                if row["bytes_percent"] > limits["max_item_alloc_pct"] and row["bytes_delta"] > limits["alloc_noise_bytes"]:
                    regressions.append(f"{name}: alloc {row['bytes_percent']:+.2f}% ({row['bytes_delta']:+.0f} B)")
                elif row["bytes_percent"] <= -limits["max_item_alloc_pct"] and row["bytes_delta"] < -limits["alloc_noise_bytes"]:
                    gains.append(f"{name}: alloc {row['bytes_percent']:+.2f}%")
        if tp is not None and tp > limits["max_total_time_pct"] and (ta - tb) > limits["time_noise_ns"]:
            regressions.append(f"{tier} total time {tp:+.2f}% exceeds {limits['max_total_time_pct']:+.2f}%")
        if ap is not None and ap > limits["max_total_alloc_pct"] and (aa - ab) > limits["alloc_noise_bytes"]:
            regressions.append(f"{tier} total alloc {ap:+.2f}% exceeds {limits['max_total_alloc_pct']:+.2f}%")
        status = "PASS"
        if regressions:
            status = "FAIL"
            hard_failures.extend(f"{tier}: {r}" for r in regressions)
        elif tier == "P0":
            min_gain = limits.get("min_gain_pct", -2.0)
            if not ((tp is not None and tp <= min_gain) or (ap is not None and ap <= min_gain) or gains):
                status = "NO_GAIN"
                review_items.append("P0 micro: no measurable gain beyond noise band")
        tiers_report[tier] = {
            "status": status,
            "scenarios": len(group),
            "ns_before": tb,
            "ns_after": ta,
            "ns_percent": tp,
            "bytes_before": ab,
            "bytes_after": aa,
            "bytes_percent": ap,
            "regressions": regressions,
            "gains": gains,
        }
    verdict = "FAIL" if hard_failures else "REVIEW" if review_items else "PASS"
    return {
        "verdict": verdict,
        "tiers": tiers_report,
        "hard_failures": hard_failures,
        "review_items": review_items,
        "scenarios": items,
    }


def render_summary(summary):
    title = "# Planner micro-benchmark results"
    if summary["configuration"].get("quick"):
        title += " (quick, exploratory)"
    lines = [title, "",
             "| Tier | Scenario | Samples | Median (µs) | P95 (µs) | Median B |",
             "| --- | --- | ---: | ---: | ---: | ---: |"]
    for name, row in summary["scenarios"].items():
        lines.append(
            f"| {row['tier']} | `{name}` | {row['samples']} | {row['ns']['median'] / 1000:.3f} | "
            f"{row['ns']['p95'] / 1000:.3f} | {row['bytes']['median']:.0f} |"
        )
    return "\n".join(lines) + "\n"


def render_comparison(comp):
    lines = [
        "# Planner micro-benchmark comparison",
        "",
        f"**Acceptance verdict**: `{comp['verdict']}`",
        "",
        "| Tier | Status | Scenarios | Time % | Alloc % | Regressions |",
        "| --- | --- | ---: | ---: | ---: | ---: |",
    ]
    for tier, info in comp["tiers"].items():
        tp = f"{info['ns_percent']:+.2f}%" if info["ns_percent"] is not None else "n/a"
        ap = f"{info['bytes_percent']:+.2f}%" if info["bytes_percent"] is not None else "n/a"
        lines.append(f"| {tier} | `{info['status']}` | {info['scenarios']} | {tp} | {ap} | {len(info['regressions'])} |")
    if comp["hard_failures"]:
        lines += ["", "### Hard failures", ""] + [f"- {x}" for x in comp["hard_failures"]]
    if comp["review_items"]:
        lines += ["", "### Review items", ""] + [f"- {x}" for x in comp["review_items"]]
    lines += [
        "",
        "| Tier | Scenario | Before (µs) | After (µs) | Time % | Before B | After B | Alloc % |",
        "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for name, row in comp["scenarios"].items():
        tp = f"{row['ns_percent']:+.2f}" if row["ns_percent"] is not None else "n/a"
        ap = f"{row['bytes_percent']:+.2f}" if row["bytes_percent"] is not None else "n/a"
        lines.append(
            f"| {row['tier']} | `{name}` | {row['ns_before'] / 1000:.3f} | {row['ns_after'] / 1000:.3f} | {tp} | "
            f"{row['bytes_before']:.0f} | {row['bytes_after']:.0f} | {ap} |"
        )
    return "\n".join(lines) + "\n"


def write_comparison(out, comp):
    encoded = json.dumps(comp, indent=2, sort_keys=True) + "\n"
    report = render_comparison(comp)
    for stem in ("micro-comparison", "comparison"):
        (out / f"{stem}.json").write_text(encoded, encoding="utf-8")
        (out / f"{stem}.md").write_text(report, encoding="utf-8")
    acceptance = {key: comp[key] for key in ("verdict", "tiers", "hard_failures", "review_items")}
    acceptance["policy"] = DEFAULT_MICRO_POLICY
    (out / "acceptance.json").write_text(json.dumps(acceptance, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def run_suite(target, args, java, jvm_args, cp, env, out):
    label, main_cls = target
    cmd = [java, *jvm_args, "-cp", cp, main_cls]
    if args.filter:
        cmd.append(args.filter)
    runs, rows = [], []
    for idx in range(args.runs):
        print(f"Running {label} micro-bench ({idx + 1}/{args.runs})", flush=True)
        run_start = time.perf_counter()
        proc = subprocess.run(cmd, cwd=REPO, env=env, text=True, stdout=subprocess.PIPE, check=True)
        runs.append({"suite": label, "run": idx, "seconds": time.perf_counter() - run_start})
        (out / f"{label}.run{idx}.jsonl").write_text(proc.stdout, encoding="utf-8")
        rows.extend(json.loads(line) for line in proc.stdout.splitlines() if line.strip().startswith("{"))
    return runs, rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", choices=("common", "game", "all"), default="all")
    parser.add_argument("--filter", default="", help="scenario name prefix filter")
    parser.add_argument("--quick", action="store_true", help="exploratory capped batches with one warmup phase")
    parser.add_argument("--runs", type=int, help="independent JVMs per suite (standard: 2, quick: 1)")
    parser.add_argument("--java-home")
    parser.add_argument("--cache-dir", type=Path, default=REPO / "build" / "planner-stress-cache")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--compare", type=Path, help="prior micro-summary.json to compare against")
    args = parser.parse_args()
    if args.runs is None:
        args.runs = 1 if args.quick else 2
    if args.runs < 1:
        parser.error("--runs must be positive")
    started = time.perf_counter()
    adapter = load_adapter()
    java, javac, env = adapter.java_environment(args.java_home)
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    java_version = subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True).strip()
    sources = []
    targets = []
    if args.suite in ("common", "all"):
        sources.append(HERE.parent / "awr-benchmark" / "CommonOrdersBench.java")
        targets.append(("common", "com.moakiee.thunderbolt.core.crafting.planner.CommonOrdersBench"))
    if args.suite in ("game", "all"):
        sources.append(HERE.parent / "awr-benchmark" / "GamePlanConversionBench.java")
        targets.append(("game", "com.moakiee.thunderbolt.core.crafting.planner.GamePlanConversionBench"))
    cp = adapter.build_cached_classpath(out, args.cache_dir.resolve(), javac, java_version, env, extra_sources=tuple(sources))
    jvm_args = ["-Xms3g", "-Xmx3g", "-Xbatch", "-XX:ActiveProcessorCount=1"]
    if args.quick:
        jvm_args.append("-Dthunderbolt.bench.quick=true")
    compiled = time.perf_counter()
    runs = []
    all_rows = []

    def execute(target):
        return run_suite(target, args, java, jvm_args, cp, env, out)

    if args.quick and len(targets) > 1:
        with ThreadPoolExecutor(max_workers=len(targets)) as pool:
            results = list(pool.map(execute, targets))
    else:
        results = list(map(execute, targets))
    for timings, rows in results:
        runs.extend(timings)
        all_rows.extend(rows)
    config = {"suite": args.suite, "filter": args.filter, "runs": args.runs, "java_version": java_version, "jvm_args": jvm_args}
    if args.quick:
        config["quick"] = True
        config["quick_protocol"] = QUICK_PROTOCOL
    summary = summarize_micro(all_rows, config)
    (out / "micro-summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (out / "micro-summary.md").write_text(render_summary(summary), encoding="utf-8")
    if args.compare:
        comp = compare_micro(json.loads(args.compare.read_text(encoding="utf-8")), summary)
        write_comparison(out, comp)
        print(render_comparison(comp))
    else:
        print(render_summary(summary))
    timing = {"classpath_seconds": compiled - started, "runs": runs, "total_seconds": time.perf_counter() - started}
    (out / "timing.json").write_text(json.dumps(timing, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
