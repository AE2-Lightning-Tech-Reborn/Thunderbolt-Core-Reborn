#!/usr/bin/env python3
"""Summarize latency, allocation, scale growth and planner work from saved runs."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import statistics

PHASES = {"graph_compile_ms": "graphCompileNanos", "linear_pass_ms": "linearPassNanos",
          "search_ms": "searchNanos", "consumption_optimization_ms": "consumptionOptimizationNanos"}
STRUCTURE = ("reachableWorkEstimate", "reachableItems", "reachablePatterns", "inputEdges", "contendedOutputs",
             "configuredSearchBudget", "configuredResolutionBudget", "configuredFallbackBudget", "planRuns")


def analyze(directory):
    directory = Path(directory)
    summary = json.loads((directory / "summary.json").read_text(encoding="utf-8"))
    planner = summary.get("planner", "v2")
    raw = defaultdict(list)
    for dataset in summary["inputs"]:
        for line in (directory / f"{dataset}.tb-{planner}.jsonl").read_text(encoding="utf-8").splitlines():
            row = json.loads(line)
            if row.get("type") != "query":
                continue
            key = f"{row['dataset']}/{row['stock']}/{row['target']}/{row['amount']}"
            raw[key].append(row)
    if raw.keys() != summary["queries"].keys():
        raise ValueError("raw query set differs from summary")
    queries, groups = {}, defaultdict(list)
    for key, query in summary["queries"].items():
        rows = raw[key]
        if len(rows) != query["samples"]:
            raise ValueError(f"{key}: sample count differs from summary")
        phases = {name: statistics.median(row["diagnostics"][field] for row in rows
                                          if field in row.get("diagnostics", {})) / 1_000_000
                  for name, field in PHASES.items()
                  if any(field in row.get("diagnostics", {}) for row in rows)}
        metrics = query["metrics"]
        queries[key] = {"family": query["family"], "scale": query["scale"],
                        "name": rows[0]["target_name"], "classification": query["classification"],
                        "samples": len(rows), "budget_exhausted_samples": query["budget_exhausted"],
                        "plan_ms": metrics["plan_ms"], "allocated_bytes": metrics.get("allocated_bytes"),
                        "allocation_samples": sum("allocated_bytes" in row for row in rows),
                        "cost_range": [query["cost_min"], query["cost_max"]], "phase_median_ms": phases,
                        "planning_structure": {field: {"median": statistics.median(values), "min": min(values), "max": max(values)}
                                               for field in STRUCTURE
                                               if (values := [r["diagnostics"][field] for r in rows
                                                              if field in r.get("diagnostics", {})])},
                        "work": {field: value for field, value in metrics.items()
                                 if field not in ("plan_ms", "allocated_bytes")}}
        group = query["family"] + (f"/s{query['scale']}" if query["scale"] else "")
        groups[group].append(key)
    aggregates = {}
    for group, keys in sorted(groups.items()):
        statuses = Counter()
        for key in keys:
            statuses.update(queries[key]["classification"])
        measured_allocation = [queries[key]["allocated_bytes"]["median"] for key in keys
                               if queries[key]["allocated_bytes"] is not None]
        aggregates[group] = {"queries": len(keys), "outcomes": dict(statuses),
                             "sum_query_median_ms": sum(queries[key]["plan_ms"]["median"] for key in keys),
                             "sum_query_median_allocated_bytes": sum(measured_allocation) if measured_allocation else None,
                             "queries_with_allocation": len(measured_allocation),
                             "budget_exhausted_samples": sum(queries[key]["budget_exhausted_samples"] for key in keys)}
    growth = {}
    for family in sorted({q["family"] for q in queries.values() if q["scale"]}):
        if summary["configuration"].get("profile") in ("optimization", "extended", "player"):
            continue
        scales = sorted({q["scale"] for q in queries.values() if q["family"] == family})
        if len(scales) < 2:
            continue
        first_scale, last_scale = scales[0], scales[-1]
        first, last = aggregates[f"{family}/s{first_scale}"], aggregates[f"{family}/s{last_scale}"]
        ratio_name = f"s{last_scale}_over_s{first_scale}"
        growth[family] = {f"time_{ratio_name}": last["sum_query_median_ms"] / first["sum_query_median_ms"],
                          f"allocation_{ratio_name}": (last["sum_query_median_allocated_bytes"] / first["sum_query_median_allocated_bytes"]
                                                       if first["sum_query_median_allocated_bytes"] and last["sum_query_median_allocated_bytes"] is not None else None)}
    slowest = sorted(queries, key=lambda key: queries[key]["plan_ms"]["median"], reverse=True)[:15]
    allocations = sorted((key for key in queries if queries[key]["allocated_bytes"] is not None),
                         key=lambda key: queries[key]["allocated_bytes"]["median"], reverse=True)[:15]
    big_raw = defaultdict(list)
    big_queries = {}
    for dataset in {row["dataset"] for row in summary.get("big_queries", {}).values()}:
        for line in (directory / f"{dataset}.tb-v2-big.jsonl").read_text(encoding="utf-8").splitlines():
            row = json.loads(line)
            if row.get("type") != "query":
                continue
            key = f"{row['dataset']}/{row['stock']}/{row['target']}/{row['amount']}"
            big_raw[key].append(row)
    if big_raw.keys() != summary.get("big_queries", {}).keys():
        raise ValueError("raw big query set differs from summary")
    for key, query in summary.get("big_queries", {}).items():
        rows = big_raw[key]
        if len(rows) != query["samples"]:
            raise ValueError(f"{key}: big sample count differs from summary")
        metrics = query["metrics"]
        big_queries[key] = {
            "dataset": query["dataset"], "family": query["family"], "scale": query["scale"],
            "name": rows[0]["target_name"], "amount": query["amount"], "witness_ref": query.get("witness_ref"),
            "classification": query["classification"], "samples": len(rows),
            "verified_samples": query.get("verified_samples", 0),
            "executable_samples": query.get("executable_samples", 0),
            "plan_ms": metrics["plan_ms"], "allocated_bytes": metrics.get("allocated_bytes"),
            "replay_ms": metrics.get("replay_ms"),
            "allocation_samples": sum("allocated_bytes" in row for row in rows),
            "cost_range": [query["cost_min"], query["cost_max"]],
            "witness_cost": query.get("witness_cost"),
            "exceeds_long_stock_items_range": [query.get("exceeds_long_stock_items_min"),
                                               query.get("exceeds_long_stock_items_max")],
        }
    return {"schema": 1, "planner": planner, "configuration": summary["configuration"], "inputs": summary["inputs"],
            "aggregates": aggregates, "growth": growth, "queries": queries, "big_queries": big_queries,
            "slowest_queries": slowest, "largest_allocations": allocations}


def render(report):
    all_scales = sorted({q["scale"] for q in report["queries"].values() if q["scale"]})
    lines = ["# Planner performance pressure", "",
             "Cells show the sum of per-query median ms / allocated MiB; query counts are retained in performance.json.", "",
             "| Family | " + " | ".join(f"S{s} ms / MiB" for s in all_scales) + " | Last/first time | Last/first allocation |",
             "| --- | " + " | ".join("---:" for _ in all_scales) + " | ---: | ---: |"]
    if report["configuration"].get("profile") in ("optimization", "extended", "player"):
        lines[2] += " Optimization scales select different requests; scale-growth ratios are omitted."
    for family in sorted({q["family"] for q in report["queries"].values() if q["scale"]}):
        growth = report["growth"].get(family, {})
        cells = []
        for scale in all_scales:
            group = report["aggregates"].get(f"{family}/s{scale}")
            if group is None:
                cells.append("n/a")
                continue
            allocated = group["sum_query_median_allocated_bytes"]
            memory = f"{allocated / 1024**2:.1f}" if allocated is not None else "n/a"
            cells.append(f"{group['sum_query_median_ms']:.1f} / {memory}")
        allocation_growth = next((value for key, value in growth.items() if key.startswith("allocation_")), None)
        ratio = f"{allocation_growth:.2f}x" if allocation_growth is not None else "n/a"
        time_growth = next((value for key, value in growth.items() if key.startswith("time_")), None)
        time_ratio = f"{time_growth:.2f}x" if time_growth is not None else "n/a"
        lines.append(f"| {family} | {' | '.join(cells)} | {time_ratio} | {ratio} |")
    baselines = {key: value for key, value in report["aggregates"].items() if key.startswith("baseline/")}
    if baselines:
        lines += ["", "## Real corpora", "", "| Corpus | Queries | Sum of query median ms | Allocated MiB |",
                  "| --- | ---: | ---: | ---: |"]
        for name, group in baselines.items():
            allocated = group["sum_query_median_allocated_bytes"]
            memory = f"{allocated / 1024**2:.1f}" if allocated is not None else "n/a"
            lines.append(f"| {name} | {group['queries']} | {group['sum_query_median_ms']:.1f} | {memory} |")
    lines += ["", "## Slowest queries", "",
              "| Query | Median ms | P95 ms | Median allocated MiB | Budget cutoffs / samples |",
              "| --- | ---: | ---: | ---: | ---: |"]
    for key in report["slowest_queries"]:
        query = report["queries"][key]
        allocated = query["allocated_bytes"]
        memory = f"{allocated['median'] / 1024**2:.1f}" if allocated is not None else "n/a"
        lines.append(f"| {key} | {query['plan_ms']['median']:.3f} | {query['plan_ms']['p95']:.3f} | {memory} | {query['budget_exhausted_samples']}/{query['samples']} |")
    if report.get("big_queries"):
        lines += ["", "## Big-number exact queries", "",
                  "| Query | Outcomes | Median plan ms | P95 plan ms | Median allocated MiB | Median replay ms | Exceeds-long items |",
                  "| --- | --- | ---: | ---: | ---: | ---: | ---: |"]
        for key, query in report["big_queries"].items():
            allocated = query.get("allocated_bytes")
            memory = f"{allocated['median'] / 1024**2:.1f}" if allocated is not None else "n/a"
            replay = query.get("replay_ms")
            replay_ms = f"{replay['median']:.3f}" if replay is not None else "n/a"
            lo, hi = query.get("exceeds_long_stock_items_range", [None, None])
            exceeds = f"{lo}" if lo is not None and lo == hi else f"{lo}..{hi}" if lo is not None else "n/a"
            lines.append(f"| {key} | {query['classification']} | {query['plan_ms']['median']:.3f} | "
                         f"{query['plan_ms']['p95']:.3f} | {memory} | {replay_ms} | {exceeds} |")
    lines += ["", "Allocation is cumulative thread allocation. Phase timers describe reported planner stages and can overlap.",
              "Inspect outcomes and work counts alongside timing; budget-limited searches may do less work at a larger scale."]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--results", type=Path, required=True, help="completed run with summary.json and raw JSONL")
    parser.add_argument("--output", type=Path, help="default RESULTS/performance")
    args = parser.parse_args()
    report = analyze(args.results)
    output = args.output or args.results / "performance"
    output.mkdir(parents=True, exist_ok=True)
    (output / "performance.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (output / "performance.md").write_text(render(report), encoding="utf-8")
    print(render(report))


if __name__ == "__main__":
    main()
