"""Reproduce the additional V3 study orders on prepared planner-stress inputs."""
import argparse
import json
from pathlib import Path
import random
import subprocess

from replay_samples import BENCH, target_list, verify
from verify_shortages import read_recipes

DEFAULT_SEARCH_WORK = 262144


def cohorts(dataset, outputs, excluded):
    """Each group draws additional real outputs without replacement within the pack."""
    remaining = set(outputs) - set(excluded)
    pack = dataset.removeprefix("recipes-")
    for seed, count, middle, large in ((202612231, 96, 64, 100000), (202612232, 96, 64, 100000),
                                       (202612233, 768, 97, 100000), (202612234, 96, 127, 50000)):
        if seed == 202612233 and pack != "wormgate":
            continue
        handles = sorted(random.Random(str(seed) + pack).sample(sorted(remaining), count))
        remaining.difference_update(handles)
        yield seed, handles, (1, middle, large)


def jvm_arguments(search_work):
    return ["-Xmx3g", "-Xss16m", "-XX:ActiveProcessorCount=1",
            "-Dthunderbolt.maxReachablePlanningWork=65536",
            f"-Dthunderbolt.maxCraftSearchWork={search_work}"]


def pending(queries, cfg, previous):
    """Retry only unresolved orders from the same complete baseline draw."""
    source = previous / cfg["dataset"] / "config.json"
    before = json.loads(source.read_text(encoding="utf-8"))
    for key in ("dataset", "config", "target_stock_policy", "input_path", "stock_paths", "counts"):
        if before[key] != cfg[key]:
            raise ValueError(f"inconsistent {key} in {source}")
    if before["output_anchors"] != "all" or before["query_selection"] != [f"{s}/{h}/{n}" for s, h, n in queries]:
        raise ValueError(f"expected the full baseline draw in {source}")
    rows = verify(previous / (cfg["dataset"] + ".jsonl"), set(queries), "v3", DEFAULT_SEARCH_WORK)
    if any(row["diagnostics"]["configuredSearchBudget"] != DEFAULT_SEARCH_WORK for row in rows.values()):
        raise ValueError(f"expected a default-budget study in {source}")
    return [key for key in queries if rows[key]["v3_status"] == "UNRESOLVED"]


def prepare(source, plans, output, industrial, search_work=DEFAULT_SEARCH_WORK, retry_from=None):
    cfg = json.loads(source.read_text(encoding="utf-8"))
    dataset = cfg["dataset"]
    if dataset != source.parent.name or cfg["config"] != "tb-v3" or cfg["target_stock_policy"] != "additional":
        raise ValueError(f"expected a V3 additional-stock dataset at {source}")
    lines = (plans / f"{dataset}.targets.tsv").read_text(encoding="utf-8").splitlines()
    excluded = {int(line.split("\t")[0]) for line in lines if line and not line.startswith("#")}
    for group in industrial["datasets"]:
        if group["dataset"] == dataset:
            excluded.update(int(q["key"].split("/")[1]) for q in group["queries"])
    recipes, _ = read_recipes(Path(cfg["input_path"]))
    outputs = {k + 1 for k in recipes if k < cfg["counts"]["n_real"]}
    for seed, handles, amounts in cohorts(dataset, outputs, excluded):
        queries = [(stock, h, n) for stock in ("leaves", "random20") for h in handles for n in amounts]
        if retry_from is not None:
            queries = pending(queries, cfg, retry_from / str(seed))
            if not queries:
                continue
        dest = output / str(seed)
        folder = dest / dataset
        folder.mkdir(parents=True, exist_ok=False)
        targets = folder / "targets.tsv"
        targets.write_bytes(target_list(handles, amounts))
        path = folder / "config.json"
        result = dest / (dataset + ".jsonl")
        data = dict(cfg, output_anchors="all", targets_path=str(targets), output_path=str(result),
                    query_selection=[f"{s}/{h}/{n}" for s, h, n in queries], warmup_passes=0, repeats=1,
                    jvm_arguments=jvm_arguments(search_work))
        path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        yield path, result, set(queries)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path, help="local V3 runs from a single revision")
    parser.add_argument("--plans", type=Path, required=True, help="unmodified baseline plans directory")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--search-work", type=int, default=DEFAULT_SEARCH_WORK, help="work limit per order")
    parser.add_argument("--retry-from", type=Path, help="retry unresolved orders from a full default-budget study")
    parser.add_argument("--java", help="Java 21 executable to replay and verify, omit to only prepare inputs")
    args = parser.parse_args()
    if not 0 < args.search_work <= 2**31 - 1:
        parser.error("expected a positive Java int for --search-work")
    sources = [(run, cfg) for run in args.runs for cfg in sorted(run.glob("recipes-*/config.json"))]
    if not sources:
        parser.error("no prepared recipe datasets")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    manifest = Path(__file__).resolve().parents[1] / "planner-stress" / "industrial-real-v2.json"
    industrial = json.loads(manifest.read_text(encoding="utf-8"))
    total = 0
    for run, source in sources:
        for path, result, queries in prepare(source, args.plans, output, industrial, args.search_work, args.retry_from):
            if args.java:
                cp = (run / "classpath.txt").read_text(encoding="utf-8").strip()
                subprocess.run([args.java, *jvm_arguments(args.search_work), "-cp", cp, BENCH, str(path)], check=True)
                rows = verify(result, queries, "v3", args.search_work)
                if any(row["diagnostics"]["configuredSearchBudget"] != args.search_work for row in rows.values()):
                    raise ValueError(f"the JVM applied a different work limit in {result}")
            total += len(queries)
    print(total, "orders", "verified" if args.java else "prepared")


if __name__ == "__main__":
    main()
