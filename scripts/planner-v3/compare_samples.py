"""Run the frozen AWR cohorts in A/B/B/A order with a fresh JVM per dataset and pass."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import subprocess

from replay_samples import BENCH, MANIFEST, prepare, verify
from verify_independence import RESULT_FIELDS


def timing(rows):
    values = sorted(row["plan_ms"] for row in rows)
    allocations = [row.get("allocated_bytes", -1) for row in rows]
    return dict(samples=len(rows), mean_total_ms=round(sum(values) / 2, 3),
                mean_allocated_bytes=sum(allocations) // 2 if min(allocations) >= 0 else None,
                **{f"p{p}_ms": round(values[math.ceil(len(rows) * p / 100) - 1], 5) for p in (50, 95, 99)})


def compare(a1, b1, b2, a2):
    if not a1 or not a1.keys() == b1.keys() == b2.keys() == a2.keys():
        raise ValueError("different order sets across passes")
    for key in a1:
        if any(side[key]["target_stock"] != a1[key]["target_stock"] for side in (b1, b2, a2)):
            raise ValueError(f"target stock changed for {key}")

    def classify(rows):
        return Counter(row.get("v3_status", "FEASIBLE" if row["feasible"] else "NO_PLAN") for row in rows.values())

    def changes(first, second):
        return {field: sum(first[k].get(field) != second[k].get(field) for k in first) for field in RESULT_FIELDS}

    before = {k for k, row in a1.items() if row["feasible"]}
    after = {k for k, row in b1.items() if row["feasible"]}
    common = before & after
    costs = [(int(a1[k]["cost"]), int(b1[k]["cost"])) for k in common]

    # Include early rejections in the total, then compare identical orders
    # separately so solving a formerly rejected graph is visible in the time.
    def paired_timing(keys):
        return dict(A=timing([side[k] for side in (a1, a2) for k in keys]),
                    B=timing([side[k] for side in (b1, b2) for k in keys]))

    groups = dict(common=common, gained=after - before, lost=before - after,
                  neither=a1.keys() - (before | after))
    return dict(requests=len(a1), baseline=classify(a1), candidate=classify(b1), common=len(common),
                gained=len(after - before), lost=len(before - after),
                gain_paths=Counter(b1[k]["v3_path"] for k in after - before),
                cheaper=sum(x > y for x, y in costs), same=sum(x == y for x, y in costs),
                costlier=sum(x < y for x, y in costs),
                cost_before=sum(x for x, _ in costs), cost_after=sum(y for _, y in costs),
                repeat_changes=dict(baseline=changes(a1, a2), candidate=changes(b1, b2)),
                timing=paired_timing(a1),
                timing_by_outcome={name: paired_timing([k for k in a1 if k in keys])
                                   for name, keys in groups.items() if keys})


def run(before, after, baseline, output):
    data = json.loads(MANIFEST.read_text(encoding="utf-8"))
    output.mkdir(parents=True, exist_ok=False)
    passes = [("A1", before, baseline), ("B1", after, "v3"), ("B2", after, "v3"), ("A2", before, baseline)]
    rows = {tag: {} for tag, _, _ in passes}
    sources = {}
    for sample in data["sample_amounts"]:
        for dataset in (["recipes-nast"] if sample == "nast" else data["inputs"]):
            for tag, build, planner in passes:
                print(sample, tag, dataset, flush=True)
                dest = output / tag / sample
                cfg, requests = prepare(build, dest, data, sample, dataset, planner)
                source = json.loads(cfg.read_text(encoding="utf-8"))["sources"]
                tree = source["tb_source_tree"]
                if (sources.setdefault(tag[0], tree) != tree
                        or source["adapter_java"]["sha256"] != data["adapter"]["sha256"]):
                    raise ValueError(f"inconsistent source or adapter in {cfg}")
                cp = (build / "classpath.txt").read_text(encoding="utf-8").strip()
                subprocess.run(["java", *data["settings"]["jvm"], "-cp", cp, BENCH, cfg], check=True)
                results = verify(dest / (dataset + ".jsonl"), requests, planner, data["settings"]["search"])
                for key, result in results.items():
                    full_key = (dataset, *key)
                    if full_key in rows[tag]:
                        raise ValueError(f"duplicate request across samples for {full_key}")
                    rows[tag][full_key] = result
    summary = compare(*rows.values())
    summary["sources"] = sources
    summary["datasets"] = {ds: compare(*({k: r for k, r in side.items() if k[0] == ds} for side in rows.values()))
                           for ds in data["inputs"]}
    (output / "comparison.json").write_text(json.dumps(summary, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    print(f"{summary['requests']} orders, {summary['gained']} gained, {summary['lost']} lost")
    if any(any(counts.values()) for counts in summary["repeat_changes"].values()):
        raise SystemExit("non-timing fields changed between repeats, inspect comparison.json")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path, help="trusted planner-stress run for the baseline")
    parser.add_argument("after", type=Path, help="trusted planner-stress run for V3")
    parser.add_argument("output", type=Path, help="fresh output directory")
    parser.add_argument("--baseline", choices=("v2", "v3"), default="v2")
    args = parser.parse_args()
    run(args.before, args.after, args.baseline, args.output.resolve())
