#!/usr/bin/env python3
"""Run isolated V2/V3 JVMs against an imported graph and explicit witness inventories."""

import argparse
import importlib.util
import json
import os
from pathlib import Path
import statistics
import subprocess

ROOT = Path(__file__).resolve().parents[3]
ROUNDS = {"a1": "v2", "b1": "v3", "b2": "v3", "a2": "v2"}


def adapter_module():
    spec = importlib.util.spec_from_file_location(
        "awr_adapter", ROOT / "scripts/awr-benchmark/run.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def summarize(directory):
    results = []
    for path in sorted(directory.glob("[ab][12]-*.jsonl")):
        rows = [json.loads(line) for line in path.read_text().splitlines()]
        config, *records = rows
        measured = [row for row in records if row.get("type") == "query"]
        if len(measured) != config["repeats"]:
            raise ValueError(f"incomplete result {path.name}")
        for row in measured:
            if row["status"] not in ("ok", "missing") or row["timeout"]:
                raise ValueError(f"failed request in {path.name}")
            if row["feasible"] and not all(
                (
                    row["replay"] == "pass",
                    row["cost_consistent"],
                    row["balance_ok"],
                    row["stock_within_inventory"],
                    row["firings_valid"],
                )
            ):
                raise ValueError(f"invalid feasible result in {path.name}")
        fields = (
            "repeat",
            "amount",
            "plan_ms",
            "allocated_bytes",
            "status",
            "feasible",
            "budget_exhausted",
            "v3_path",
            "v3_status",
            "v3_work",
            "replay",
            "cost",
            "cost_consistent",
            "balance_ok",
            "stock_within_inventory",
            "firings_valid",
        )
        results.append(
            {
                "run": path.stem,
                "planner": config["config"],
                "output_anchors": config["output_anchors"],
                "java": config["java"],
                "os": config["os"],
                "warmup_passes": config["warmup_passes"],
                "repeats": config["repeats"],
                "time_limit_seconds": config["time_limit_seconds"],
                "request_workers": config["request_workers"],
                "overrides": config["overrides"],
                "physical_recipe_count": config["physical_recipe_count"],
                "projected_pattern_count": config["projected_pattern_count"],
                "median_plan_ms": statistics.median(row["plan_ms"] for row in measured),
                "median_allocated_bytes": statistics.median(
                    row["allocated_bytes"] for row in measured
                ),
                "samples": [
                    {key: row[key] for key in fields if key in row} for row in measured
                ],
            }
        )
    if not results:
        raise ValueError("no completed comparison files")
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument(
        "--amounts", type=int, nargs="+", default=[1, 1000, 10000, 1000000]
    )
    parser.add_argument(
        "--anchors", choices=["all", "first"], nargs="+", default=["all", "first"]
    )
    parser.add_argument(
        "--rounds", choices=list(ROUNDS), nargs="+", default=list(ROUNDS)
    )
    args = parser.parse_args()
    if any(amount <= 0 for amount in args.amounts):
        parser.error("amounts must be positive")
    args.data, args.out = args.data.resolve(), args.out.resolve()
    if args.out.exists() and any(args.out.glob("[ab][12]-*")):
        parser.error("choose an output directory without previous comparison results")
    args.out.mkdir(parents=True, exist_ok=True)
    adapter = adapter_module()
    model = json.loads((args.data / "model.json").read_text())
    if adapter.sha256(args.data / "graph.bin") != model["graph_sha256"]:
        raise ValueError("graph hash does not match the imported model")
    for amount in args.amounts:
        for prefix in ("target", "stock"):
            if not (args.data / f"{prefix}-{amount}.tsv").is_file():
                raise ValueError(f"missing {prefix} manifest for {amount}")
    env = os.environ.copy()
    java_home = Path(env["JAVA_HOME"]) if "JAVA_HOME" in env else None
    executable = lambda name: str(java_home / "bin" / name) if java_home else name
    cp = adapter.build_classpath(args.out, env)
    classes = args.out / "classes"
    classes.mkdir(exist_ok=True)
    adapter.checked_run(
        [
            executable("javac"),
            "--release",
            "21",
            "-proc:none",
            "-cp",
            cp,
            "-d",
            classes,
            ROOT / "scripts/awr-benchmark/AwrBench.java",
        ],
        env=env,
    )
    cp = str(classes) + os.pathsep + cp
    (args.out / "classpath.txt").write_text(cp)
    for name in args.rounds:
        planner = ROUNDS[name]
        for anchors in args.anchors:
            for amount in args.amounts:
                stem = f"{name}-{anchors}-{planner}-{amount}"
                config = {
                    "dataset": "wormgate-full",
                    "profile": f"tb-{planner}",
                    "config": f"tb-{planner}",
                    "target_stock_policy": "available",
                    "warmup_passes": 1,
                    "repeats": 3,
                    "time_limit_seconds": 15,
                    "request_workers": 1,
                    "output_anchors": anchors,
                    "input_path": str(args.data / "graph.bin"),
                    "targets_path": str(args.data / f"target-{amount}.tsv"),
                    "stock_paths": {"tight": str(args.data / f"stock-{amount}.tsv")},
                    "output_path": str(args.out / f"{stem}.jsonl"),
                }
                path = args.out / f"{stem}.config.json"
                path.write_text(json.dumps(config, indent=2) + "\n")
                with (args.out / f"{stem}.log").open("w") as log:
                    subprocess.run(
                        [
                            executable("java"),
                            "-Xmx3g",
                            "-Xss16m",
                            "-XX:ActiveProcessorCount=1",
                            "-cp",
                            cp,
                            "com.moakiee.thunderbolt.core.crafting.planner.AwrBench",
                            str(path),
                        ],
                        env=env,
                        stdout=log,
                        stderr=subprocess.STDOUT,
                        check=True,
                    )
                print(f"Completed {stem}", flush=True)
    report = {
        "production_sources": adapter.tb_source_hash(),
        "graph_sha256": model["graph_sha256"],
        "source_sha256": model["source_sha256"],
        "counts": model["counts"],
        "target": model["target"],
        "target_stock_policy": "available",
        "inventory": "synthetic external stock generated from an independently replayed physical witness",
        "results": summarize(args.out),
    }
    (args.out / "summary.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
