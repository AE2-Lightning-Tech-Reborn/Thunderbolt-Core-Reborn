"""Fail on any per-request result change between serial and parallel full correctness runs."""
import argparse
import json
from pathlib import Path
import sys

sys.dont_write_bytecode = True
import run

# Solver work counters and elapsed/allocated resources depend on scheduling and JIT state.
DIAGNOSTICS = {"plan_ms", "replay_ms", "allocated_bytes", "diagnostics", "v3_work", "v3_attempts"}


def settings(summary):
    config = summary["configuration"].copy()
    if (config["profile"] not in ("full", "matrix") or config["repeats"] != 1 or config["warmup"] != 0
            or any(config.get(key) for key in ("datasets", "excluded_datasets", "skip_big", "single_jvm", "interleave"))
            or not summary["queries"] or not summary["big_queries"]):
        raise ValueError("expected a complete single-pass full or matrix run including exact controls")
    config.pop("jobs", None)

    # The runner generates the processor count at index 2. Preserve any explicit user overrides.
    def flags(args):
        if not args[2].startswith("-XX:ActiveProcessorCount="):
            raise ValueError("unexpected stress JVM flags")
        return args[:2] + args[3:]

    config["jvm_args"] = flags(config["jvm_args"])
    config["dataset_jvm_args"] = {k: flags(v) for k, v in config["dataset_jvm_args"].items()}
    return config


def raw_rows(directory, dataset, engine, keys):
    path = directory / f"{dataset}.{engine}.jsonl"
    with path.open(encoding="utf-8") as stream:
        header = json.loads(next(stream))
        if header["type"] != "config" or header["config"] != engine or header["dataset"] != dataset:
            raise ValueError(f"unexpected header in {path}")
        if header["query_count_per_pass"] != len(keys):
            raise ValueError(f"incorrect request count in {path}")
        rows = []
        for key, line in zip(keys, stream, strict=True):
            row = json.loads(line)
            if (row["type"] != "query" or row["repeat"] != 0 or row["config"] != engine or row["dataset"] != dataset
                    or f"{row['stock']}/{row['target']}/{row['amount']}" != key):
                raise ValueError(f"unexpected request in {path}, expected {key}")
            rows.append(row)
    return (header["sources"]["tb_source_tree"], header["overrides"], header["java"]), rows


def verify(serial, parallel):
    before, after = [json.loads((d / "summary.json").read_text(encoding="utf-8")) for d in (serial, parallel)]
    if before["configuration"].get("jobs", 1) != 1 or after["configuration"].get("jobs", 1) <= 1:
        raise ValueError("expected serial then parallel results")
    if (before["planner"] != after["planner"] or before["inputs"] != after["inputs"]
            or settings(before) != settings(after)):
        raise ValueError("planner, inputs or settings differ")
    selection = json.loads((serial / "selection.json").read_text(encoding="utf-8"))
    if selection != json.loads((parallel / "selection.json").read_text(encoding="utf-8")):
        raise ValueError("request selections differ")
    for summary in (before, after):
        run.check_outcomes(summary)
    differences = {}
    for kind, engine in (("queries", "tb-" + before["planner"]), ("big_queries", "tb-v2-big")):
        expected = {f"{name}/{key}" for name, keys in selection[kind].items() for key in keys}
        if expected != before[kind].keys() or expected != after[kind].keys():
            raise ValueError(f"missing or unexpected {kind}")
        for dataset, keys in selection[kind].items():
            if not keys:
                continue
            serial_context, left = raw_rows(serial, dataset, engine, keys)
            parallel_context, right = raw_rows(parallel, dataset, engine, keys)
            if serial_context != parallel_context:
                raise ValueError(f"{dataset}: planner sources or JVM settings differ")
            for key, a, b in zip(keys, left, right, strict=True):
                name = f"{dataset}/{key}"
                changed = sorted(k for k in (a.keys() | b.keys()) - DIAGNOSTICS
                                 if k not in a or k not in b or a[k] != b[k])
                if before[kind][name]["classification"] != after[kind][name]["classification"]:
                    changed.append("classification")
                if changed:
                    differences[name] = changed
        print(f"{kind}: {len(expected)} checked")
    return differences


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", type=Path)
    parser.add_argument("parallel", type=Path)
    args = parser.parse_args()
    changes = verify(args.serial, args.parallel)
    for key, fields in changes.items():
        print(f"{key}: {', '.join(fields)}")
    if changes:
        raise SystemExit(f"{len(changes)} requests differ from serial results")
