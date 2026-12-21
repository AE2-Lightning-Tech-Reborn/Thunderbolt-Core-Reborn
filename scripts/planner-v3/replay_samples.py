"""Replay frozen orders on a matching local planner-stress build and AWR export."""
import argparse
import hashlib
import json
import math
import os
import subprocess
import tempfile
from collections import Counter
from pathlib import Path


MANIFEST = Path(__file__).resolve().parents[2] / "docs/benchmarks/planner-v3-independent-20261219.json"
BENCH = "com.moakiee.thunderbolt.core.crafting.planner.AwrBench"
PARTIAL = BENCH.removesuffix("AwrBench") + "PartialSampleProbe"


def target_list(handles, amounts):
    sizes = ",".join(map(str, amounts))
    return "".join(f"{h}\tItem {h}\t{sizes}\n" for h in handles).encode("utf-8")


def samples(targets=None):
    """Use a different set of real targets without importing JVM arguments or changing inventory."""
    data = json.loads(MANIFEST.read_text(encoding="utf-8"))
    if targets is None:
        return data
    groups = json.loads(targets.read_text(encoding="utf-8"))
    if not groups or not groups.keys() <= data["inputs"].keys():
        raise ValueError("different datasets in target list")
    data["inputs"] = {ds: spec for ds, spec in data["inputs"].items() if ds in groups}
    for dataset, spec in data["inputs"].items():
        expected = {s for s in data["sample_amounts"] if s + "_handles" in spec}
        selected = groups[dataset].keys()
        if not selected or not selected <= expected:
            raise ValueError(f"unexpected target groups for {dataset}")
        # An export with few distinct outputs may run out of fresh targets.
        # Omitted groups must not accidentally replay the original orders.
        for name in expected - selected:
            del spec[name + "_handles"]
            del spec["sha256"][name + "_replay_tsv"]
        seen = set()
        for name, group in groups[dataset].items():
            handles = group["handles"]
            if (len(handles) != 64 or any(type(h) is not int or not 1 <= h <= spec["counts"]["n_real"]
                                          for h in handles) or len(set(handles)) != 64 or seen.intersection(handles)):
                raise ValueError(f"invalid or duplicate targets in {dataset}/{name}")
            seen.update(handles)
            digest = hashlib.sha256(target_list(handles, data["sample_amounts"][name])).hexdigest()
            if digest != group["sha256"]:
                raise ValueError(f"target list mismatch for {dataset}/{name}")
            spec[name + "_handles"] = handles
            spec["sha256"][name + "_replay_tsv"] = digest
    if any(not any(name in group for group in groups.values()) for name in data["sample_amounts"]):
        raise ValueError("missing target group across all datasets")
    return data


def sample_inputs(run, data, sample, dataset):
    original = json.loads((run / dataset / "config.json").read_text(encoding="utf-8"))
    if original["dataset"] != dataset:
        raise ValueError(f"mismatched dataset in {run / dataset}")
    spec = data["inputs"][dataset]
    stocks = data["sample_stocks"]
    paths = {key: original["stock_paths"][key] for key in stocks}
    for key, path in dict(paths, input=original["input_path"]).items():
        if hashlib.sha256(Path(path).read_bytes()).hexdigest() != spec["sha256"][key]:
            raise ValueError(f"{dataset} {key} differs from the frozen sample")
    handles = spec[sample + "_handles"]
    amounts = data["sample_amounts"][sample]
    requests = {(s, h, n) for s in stocks for h in handles for n in amounts}
    if len(handles) != 64 or len(amounts) != 4 or len(stocks) != 3 or len(requests) != 768:
        raise ValueError(f"missing or duplicate requests for {dataset}")
    targets = target_list(handles, amounts)
    if hashlib.sha256(targets).hexdigest() != spec["sha256"][sample + "_replay_tsv"]:
        raise ValueError(f"{dataset} {sample} target list differs from the frozen sample")
    return original, paths, requests, targets


def prepare(run, dest, data, sample, dataset, planner):
    original, paths, requests, content = sample_inputs(run, data, sample, dataset)
    folder = dest / dataset
    folder.mkdir(parents=True, exist_ok=False)
    targets = folder / "targets.tsv"
    targets.write_bytes(content)
    engine = "tb-" + planner
    config = dict(type="config", dataset=dataset, profile=engine, config=engine, request_workers=1,
                  input_path=original["input_path"], targets_path=str(targets), stock_paths=paths,
                  output_path=str(dest / (dataset + ".jsonl")), output_anchors="all",
                  target_stock_policy="additional", warmup_passes=0, repeats=1,
                  time_limit_seconds=data["settings"]["time_limit_seconds"], jvm_arguments=data["settings"]["jvm"],
                  counts=data["inputs"][dataset]["counts"], sources=original.get("sources", {}))
    path = folder / "config.json"
    path.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
    return path, requests


def verify(output, requests, planner, budget):
    rows = {}
    statuses = Counter()
    cost = 0
    with output.open(encoding="utf-8") as lines:
        for row in map(json.loads, lines):
            if row["type"] != "query":
                continue
            key = row["stock"], row["target"], row["amount"]
            diagnostics = row["diagnostics"]
            spent = diagnostics["consumedSearchBudget"]
            limit = diagnostics["configuredSearchBudget"]
            if (type(spent) is not int or type(limit) is not int or not 0 <= spent <= limit <= budget
                    or (planner == "v3" and row["v3_work"] != spent)):
                raise ValueError(f"inconsistent search work in {output} for {key}")
            if (key not in requests or key in rows or row["status"] not in ("ok", "missing") or row["timeout"]
                    or row["dataset"] != output.stem or row["config"] != "tb-" + planner
                    or row.get("warmup") or row.get("target_stock_policy") != "additional"
                    or not math.isfinite(row["plan_ms"]) or row["plan_ms"] < 0
                    or row["target_stock"] < 0
                    or row["effective_amount"] != row["amount"] + row["target_stock"]
                    or (planner == "v3") != bool(row.get("v3_path"))
                    or (planner == "v3" and row.get("v3_status") not in
                        ("FEASIBLE", "UNRESOLVED", "PROVEN_INFEASIBLE"))
                    or (planner == "v3" and (row["v3_status"] == "FEASIBLE") != row["feasible"])
                    or row["feasible"] != (row["status"] == "ok")):
                raise ValueError(f"unexpected result in {output} for {key}")
            rows[key] = row
            statuses[row.get("v3_status", row["status"])] += 1
            if row["feasible"]:
                if row["replay"] != "pass" or int(row["cost"]) < 0 or not all(row[k] for k in (
                        "stock_within_inventory", "balance_ok", "cost_consistent", "firings_valid")):
                    raise ValueError(f"invalid plan in {output} for {key}")
                cost += int(row["cost"])
    if not rows or rows.keys() != requests:
        raise ValueError(f"{len(requests) - len(rows)} requests missing in {output}")
    timings = sorted(row["plan_ms"] for row in rows.values())
    p95 = timings[math.ceil(0.95 * len(timings)) - 1]
    print(output.stem, dict(statuses), f"cost={cost} total_ms={sum(timings):.3f} p95_ms={p95:.3f}")
    return rows


def partial_rows(output, requests, budget):
    rows = {}
    with output.open(encoding="utf-8") as lines:
        for row in map(json.loads, lines):
            key = row["stock"], row["target"], row["amount"]
            initial = row["target_stock"]
            delivered = row["delivered"]
            if (key not in requests or key in rows or row["dataset"] != output.stem
                    or any(type(row[k]) is not int for k in
                           ("target", "amount", "target_stock", "delivered", "work", "replays", "probes"))
                    or not 0 <= initial <= delivered <= row["amount"] + initial
                    or not 0 <= row["work"] <= budget or row["probes"] < 1
                    or not 0 <= row["replays"] <= row["probes"]
                    or (delivered > 0) != (row["replays"] > 0)):
                raise ValueError(f"invalid partial result in {output} for {key}")
            rows[key] = row
    if rows.keys() != requests:
        raise ValueError(f"incomplete partial results in {output}")
    return rows


def partial_summary(rows, previous=None):
    summary = Counter(requests=len(rows), full=0, additional=0, probes=0, replays=0, work=0)
    if previous is not None:
        summary.update(increased=0, decreased=0)
    for key, row in rows.items():
        for name in ("probes", "replays", "work"):
            summary[name] += row[name]
        initial = row["target_stock"]
        quantity = row["delivered"]
        summary["full"] += quantity == initial + row["amount"]
        summary["additional"] += quantity > initial
        if previous is not None:
            if previous[key]["target_stock"] != initial:
                raise ValueError(f"target stock changed for {key}")
            summary["increased"] += quantity > previous[key]["delivered"]
            summary["decreased"] += quantity < previous[key]["delivered"]
    return summary


def check_baseline(compare, cfg):
    current = json.loads(cfg.read_text(encoding="utf-8"))
    folder = compare / current["dataset"]
    previous = json.loads((folder / "config.json").read_text(encoding="utf-8"))
    for field in ("dataset", "config", "output_anchors", "target_stock_policy", "jvm_arguments"):
        if previous.get(field) != current[field]:
            raise ValueError(f"partial baseline differs in {field} for {folder}")
    if (folder / "targets.tsv").read_bytes() != (cfg.parent / "targets.tsv").read_bytes():
        raise ValueError(f"partial baseline has different requests for {folder}")


def run_partial(cp, settings, configs, dest, compare):
    if compare is not None:
        for cfg, _ in configs.values():
            check_baseline(compare, cfg)
    totals = Counter()
    with tempfile.TemporaryDirectory() as classes:
        source = Path(__file__).with_name("PartialSampleProbe.java")
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-proc:none",
                        "-cp", cp, "-d", classes, str(source)],
                       check=True)
        for dataset, (cfg, requests) in configs.items():
            subprocess.run(["java", *settings["jvm"], "-cp", classes + os.pathsep + cp, PARTIAL, str(cfg)],
                           check=True)
            output = dest / (dataset + ".jsonl")
            rows = partial_rows(output, requests, settings["search"])
            previous = None if compare is None else partial_rows(compare / output.name, requests, settings["search"])
            stats = partial_summary(rows, previous)
            print(dataset, dict(stats))
            totals.update(stats)
    print("total", dict(totals))
    if totals["decreased"]:
        raise SystemExit("at least one partial quantity decreased")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path, help="trusted local planner-stress run with classpath.txt")
    parser.add_argument("output", type=Path, help="new results directory")
    parser.add_argument("--sample", choices=("extra", "validation", "blind", "nast"), required=True)
    parser.add_argument("--planner", choices=("v2", "v3"), required=True)
    parser.add_argument("--targets", type=Path, help="optional target lists for the same graphs, amounts and stocks")
    parser.add_argument("--partial", action="store_true", help="walk CRAFT_LESS quantities in one V3 session per order")
    parser.add_argument("--compare", type=Path, help="matching earlier --partial output, fail on any smaller result")
    args = parser.parse_args()
    if (args.partial and args.planner != "v3") or (args.compare and not args.partial):
        parser.error("--partial requires --planner v3 and --compare requires --partial")
    data = samples(args.targets)
    cp = (args.run / "classpath.txt").read_text(encoding="utf-8").strip()
    dest = args.output.resolve()
    dest.mkdir(parents=True, exist_ok=False)
    (dest / "classpath.txt").write_text(cp + "\n", encoding="utf-8")
    datasets = [ds for ds, spec in data["inputs"].items() if args.sample + "_handles" in spec]
    configs = {ds: prepare(args.run, dest, data, args.sample, ds, args.planner) for ds in datasets}
    if args.partial:
        run_partial(cp, data["settings"], configs, dest, args.compare)
        return
    for dataset, (cfg, requests) in configs.items():
        subprocess.run(["java", *data["settings"]["jvm"], "-cp", cp, BENCH, str(cfg)], check=True)
        verify(dest / (dataset + ".jsonl"), requests, args.planner, data["settings"]["search"])


if __name__ == "__main__":
    main()
