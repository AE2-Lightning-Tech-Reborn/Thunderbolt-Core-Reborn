"""Replay ordinary AWR requests with every whole-order V2 entry point replaced by an assertion."""
import argparse
import json
import os
import re
import subprocess
import tempfile
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PACKAGE = "com.moakiee.thunderbolt.core.crafting.planner"
SOURCE = ROOT / "src/main/java" / PACKAGE.replace(".", "/") / "CraftPlannerV2.java"
ENTRY = re.compile(r"static\s+<K>\s+(?:CraftPlan|PlanningResult)<K>\s+(plan|planDetailed|planCore)\s*\([^)]*\)\s*\{")


def verify(run, jobs=1):
    if jobs < 1:
        raise ValueError("--jobs must be positive")
    with tempfile.TemporaryDirectory() as tmp:
        scratch = Path(tmp)
        source = SOURCE.read_text(encoding="utf-8")
        entries = Counter(ENTRY.findall(source))
        if entries != {"plan": 3, "planDetailed": 4, "planCore": 1}:
            raise AssertionError(f"review changed V2 entry points before running this check: {entries}")
        guarded = ENTRY.sub(lambda m: m[0] + '\n        if (Boolean.getBoolean("reject.v2")) '
                            'throw new AssertionError("unexpected V2 entry: ' + m[1] + '");', source)
        java = scratch / SOURCE.name
        java.write_text(guarded, encoding="utf-8")
        cp = (run / "classpath.txt").read_text(encoding="utf-8").strip()
        subprocess.run(["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8",
                        "-cp", cp, "-d", tmp, str(java)], check=True)
        groups = {}
        for path in sorted(run.glob("*/config.json")):
            config = json.loads(path.read_text(encoding="utf-8"))
            if config["config"] != "tb-v3":
                raise ValueError(f"expected an ordinary V3 run, got {path}")
            config.update(warmup_passes=0, repeats=1, request_workers=jobs,
                          output_path=str(scratch / (path.parent.name + ".jsonl")))
            new = scratch / (path.parent.name + ".json")
            new.write_text(json.dumps(config), encoding="utf-8")
            groups.setdefault(tuple(config["jvm_arguments"]), []).append(new)
        outcomes = Counter()
        workers = ["--workers", str(jobs)] if jobs > 1 else []
        for flags, configs in groups.items():
            subprocess.run(["java", *flags, "-Dreject.v2=true", "-cp", tmp + os.pathsep + cp,
                            PACKAGE + ".AwrBench", *workers, *configs], check=True)
            for config in configs:
                lines = config.with_suffix(".jsonl").read_text(encoding="utf-8").splitlines()
                header = json.loads(lines[0])
                selection = json.loads(config.read_text(encoding="utf-8")).get("query_selection")
                if len(lines) != 1 + header["query_count_per_pass"] or (selection and len(lines) != 1 + len(selection)):
                    raise AssertionError(f"incomplete run for {config.name}")
                for index, line in enumerate(lines[1:]):
                    row = json.loads(line)
                    if selection and selection[index] != f"{row['stock']}/{row['target']}/{row['amount']}":
                        raise AssertionError(f"unexpected request in {config.name} at index {index}")
                    if row["status"] not in ("ok", "missing") or not row.get("v3_path"):
                        raise AssertionError(row)
                    if row["feasible"] and (row["replay"] != "pass" or not row["stock_within_inventory"]
                                            or not row["balance_ok"] or not row["cost_consistent"]):
                        raise AssertionError(row)
                    outcomes[row["status"]] += 1
        if not outcomes:
            raise ValueError("no requests found")
        print(f"V2 entry points blocked: {dict(entries)}. Ordinary V3 results: {dict(outcomes)}. Workers: {jobs}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path, help="planner-stress V3 output directory with its matching classpath")
    parser.add_argument("--jobs", type=int, default=1, help="shared AwrBench request workers per JVM")
    args = parser.parse_args()
    verify(args.run, args.jobs)
