"""Summarize independently replayed component attempts at identical work checkpoints."""
import argparse
import csv
import json
import math
import statistics
from collections import Counter, defaultdict
from pathlib import Path


STATUSES = {"pass", "none", "cutoff", "time_cutoff", "unsupported", "declined"}


def percentile(values, fraction):
    values = sorted(values)
    return values[max(0, math.ceil(len(values) * fraction) - 1)] if values else None


def summarize(attempts):
    methods = sorted(next(iter(attempts.values())))
    summary = {method: {"statuses": Counter(), "successes": 0, "unique": 0, "cheapest": 0,
                        "times": [], "work": [], "allocations": []} for method in methods}
    additions = {a: Counter() for a in methods}
    solved = 0
    for key, runs in attempts.items():
        if sorted(runs) != methods:
            raise ValueError(f"incomplete screen for {key}")
        costs = {}
        for method, run in runs.items():
            entry = summary[method]
            status = run["status"]
            if status not in STATUSES:
                raise ValueError(f"unexpected status {status} for {key}/{method}")
            entry["statuses"][status] += 1
            entry["times"].append(float(run["ms"]))
            if run.get("consumed_work"):
                entry["work"].append(int(run["consumed_work"]))
            if run.get("allocated_bytes") and int(run["allocated_bytes"]) >= 0:
                entry["allocations"].append(int(run["allocated_bytes"]))
            if status == "pass":
                costs[method] = int(run["cost"])
                entry["successes"] += 1
        if costs:
            solved += 1
            if len(costs) == 1:
                summary[next(iter(costs))]["unique"] += 1
            for method, cost in costs.items():
                if cost == min(costs.values()):
                    summary[method]["cheapest"] += 1
            for first in methods:
                if first not in costs:
                    for second in costs:
                        additions[first][second] += 1
    for entry in summary.values():
        for name, values in (("ms", entry.pop("times")), ("work", entry.pop("work")),
                             ("allocated_bytes", entry.pop("allocations"))):
            entry[name] = {"median": statistics.median(values) if values else None,
                           "p95": percentile(values, .95), "max": max(values) if values else None}
    return {"requests": len(attempts), "union": solved, "methods": summary,
            "additional_after_failure": additions}


def summarize_groups(attempts, field):
    groups = defaultdict(dict)
    for key, runs in attempts.items():
        row = next(iter(runs.values()))
        value = row.get(field, "")
        groups[value or "(unclassified)"][key] = runs
    return {name: summarize(group) for name, group in sorted(groups.items())}


def load_checkpoints(path):
    checkpoints = defaultdict(lambda: defaultdict(dict))
    with path.open(newline="") as source:
        for row in csv.DictReader(source):
            key, method, budget = row["request"], row["method"], int(row.get("budget", "1000000"))
            duration = float(row["ms"])
            if budget <= 0 or not math.isfinite(duration) or duration < 0:
                raise ValueError(f"invalid work checkpoint or duration for {key}/{method}")
            if row.get("consumed_work") and not 0 <= int(row["consumed_work"]) <= budget:
                raise ValueError(f"invalid consumed work for {key}/{method}")
            if row["status"] == "pass" and int(row["cost"]) < 0:
                raise ValueError(f"negative execution cost for {key}/{method}")
            attempts = checkpoints[budget]
            if method in attempts[key]:
                raise ValueError(f"duplicate attempt for {key}/{method}/{budget}")
            attempts[key][method] = row
    if not checkpoints:
        raise ValueError("empty screen")
    return checkpoints


def screen(path, output=None):
    checkpoints = load_checkpoints(path)
    result = {}
    reference = None
    for budget, attempts in sorted(checkpoints.items()):
        signature = {key: set(runs) for key, runs in attempts.items()}
        if reference is not None and signature != reference:
            raise ValueError("different requests or methods across work checkpoints")
        reference = signature
        result[budget] = summarize(attempts)
        result[budget]["by_dataset"] = summarize_groups(attempts, "dataset")
        result[budget]["by_graph_group"] = summarize_groups(attempts, "graph_group")
        report = result[budget]
        print(f"\nWork checkpoint {budget}, executable union {report['union']}/{report['requests']}")
        print("method,executable,unique,cheapest_including_ties,cutoff,time_cutoff,unsupported,declined,median_ms,p95_ms")
        for method, entry in report["methods"].items():
            counts = entry["statuses"]
            print(method, entry["successes"], entry["unique"], entry["cheapest"],
                  *(counts[s] for s in ("cutoff", "time_cutoff", "unsupported", "declined")),
                  entry["ms"]["median"], entry["ms"]["p95"], sep=",")
        print("first,second,additional_executable_after_first_failure")
        for first, additions in sorted(report["additional_after_failure"].items()):
            for second, count in sorted(additions.items()):
                if count:
                    print(first, second, count, sep=",")
    if output:
        output.write_text(json.dumps(result, indent=2) + "\n")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()
    screen(args.csv, args.json)
