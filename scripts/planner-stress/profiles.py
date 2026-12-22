"""Frozen request selection, scenario tiering, and reusable graph preparation."""
import hashlib
import json
from pathlib import Path
import tempfile
import time

import generate
import modpack
import player_scenarios

HERE = Path(__file__).resolve().parent
VALID_TIERS = ("P0", "P1", "P2")
SELECTIONS = {
    "smoke": HERE / "smoke-v2.json",
    "player": HERE / "player-v2.json",
    "optimization": HERE / "optimization-core-v2.json",
    "extended": HERE / "optimization-v2.json",
    "industrial-real": HERE / "industrial-real-v2.json",
}


def measurement_defaults(profile, warmup=None, repeats=None):
    return (
        warmup if warmup is not None else 0 if profile in ("smoke", "full", "matrix") else 1,
        repeats if repeats is not None else 1 if profile in ("smoke", "full", "matrix") else 3,
    )


def digest_json(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def infer_tier(family, scale=None):
    if family and family.startswith("player-"):
        return "P0"
    if family and family.startswith("baseline/"):
        return "P1"
    if family == "industrial-pack":
        return "P2" if scale == 4 else "P1"
    if scale is not None and scale >= 3:
        return "P2"
    return "P1"


def load_selection(path=HERE / "optimization-v2.json"):
    selection = json.loads(path.read_text(encoding="utf-8"))
    if selection["schema"] not in (1, 2):
        raise ValueError("unsupported request selection version")
    datasets = {}
    for entry in selection["datasets"]:
        name = entry["dataset"]
        keys = [query["key"] for query in entry["queries"]]
        big_keys = [query["key"] for query in entry.get("big_queries", ())]
        if name in datasets or not keys or len(set(keys)) != len(keys) or len(set(big_keys)) != len(big_keys):
            raise ValueError(f"{name}: duplicate dataset, empty or duplicate queries")
        for query in (*entry["queries"], *entry.get("big_queries", ())):
            tier = query.get("tier")
            if tier is not None and tier not in VALID_TIERS:
                raise ValueError(f"{name}: unsupported tier {tier!r} on {query['key']}")
        datasets[name] = entry
    if sum(len(entry["queries"]) for entry in datasets.values()) != selection["query_count"]:
        raise ValueError("selection query count mismatch")
    if sum(len(entry.get("big_queries", ())) for entry in datasets.values()) != selection.get("big_query_count", 0):
        raise ValueError("selection big query count mismatch")
    return selection, datasets


def selection_metadata(selected):
    """Return {dataset/key: {'tier': ..., 'scenarios': [...]}} for ordinary and big queries."""
    ordinary, big = {}, {}
    for name, entry in (selected or {}).items():
        for query in entry.get("queries", ()):
            ordinary[f"{name}/{query['key']}"] = {
                "tier": query.get("tier"),
                "scenarios": list(query.get("scenarios", ())),
            }
        for query in entry.get("big_queries", ()):
            big[f"{name}/{query['key']}"] = {
                "tier": query.get("tier"),
                "scenarios": list(query.get("scenarios", ())),
            }
    return ordinary, big


def read_targets(path):
    result = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        handle, name, amounts = line.split("\t")[:3]
        for amount in amounts.split(","):
            key = f"{int(handle)}/{int(amount)}"
            if key in result or int(handle) <= 0 or int(amount) <= 0:
                raise ValueError(f"{path}: duplicate or invalid target {key}")
            result[key] = name
    if not result:
        raise ValueError(f"{path}: empty targets")
    return result


def resource_targets(queries, names_path):
    """Resolve handpicked orders against the AWR resource table."""
    names = {}
    with names_path.open(encoding="utf-8") as stream:
        for line in stream:
            if line.strip() and not line.startswith("#"):
                handle, resource = line.split("\t")[:2]
                names[int(handle)] = resource.strip()
    targets = {}
    for query in queries:
        _, handle, amount = query["key"].split("/")
        if int(amount) <= 0 or names.get(int(handle)) != query["name"]:
            raise ValueError(f"resource target missing or renamed: {query}")
        targets[f"{handle}/{amount}"] = query["name"]
    return targets


def select_queries(entry, targets, stocks, awr_hash):
    if entry is None:
        return [f"{stock}/{key}" for stock in stocks for key in targets]
    if entry["awr_sha256"] != awr_hash:
        raise ValueError(f"{entry['dataset']}: selection AWR fingerprint mismatch")
    selected = []
    for query in entry["queries"]:
        stock, target, amount = query["key"].split("/")
        if stock not in stocks or targets.get(f"{target}/{amount}") != query["name"]:
            raise ValueError(f"{entry['dataset']}: selected query missing or renamed: {query}")
        selected.append(query["key"])
    return selected


def suite_queries(case, targets, stocks, *, compact):
    """Keep valid stock/target pairs and skip cold starts with identical execution witnesses."""
    keys = select_queries(None, targets, stocks, None)
    oracles = case.get("query_oracles")
    if oracles is None:
        return keys
    if case["family"].startswith("player-"):
        if case["family"] == "player-tech-tree-dag" and compact and "one-short" in stocks:
            raise ValueError("regenerate player_scenarios.py inputs for per-order shortage stocks")
        keys = [key for key in keys if key in oracles]
        if len(keys) != len(oracles):
            raise ValueError(f"{case['dataset']}: unknown player order in query_oracles")
    if compact and case["family"] == "industrial-pack":
        keys = [key for key in keys if not key.startswith("cold-start/")
                or oracles[key]["witness"] != oracles[key.replace("cold-start/", "frontier/")]["witness"]]
    return keys


def select_big_queries(entry, big_requests, awr_hash):
    by_key = {item["key"]: item for item in big_requests}
    if len(by_key) != len(big_requests):
        raise ValueError("duplicate big request keys in suite case")
    if entry is None:
        return [item["key"] for item in big_requests]
    if entry["awr_sha256"] != awr_hash:
        raise ValueError(f"{entry['dataset']}: selection AWR fingerprint mismatch")
    selected = []
    for query in entry.get("big_queries", ()):
        item = by_key.get(query["key"])
        if item is None or item["name"] != query["name"] or item.get("witness_ref") != query.get("witness_ref"):
            raise ValueError(f"{entry['dataset']}: selected big query missing or mismatched: {query}")
        selected.append(query["key"])
    return selected


def validate_oracle(case, graph):
    """Validate the saved witness and cut against the actual prepared columns."""
    w = generate.Workload(case["dataset"], case["family"], case["scale"], case["seed"], case["amount"])
    w.target = str(case["target"])
    for rid, r in enumerate(graph.recipes):
        w.recipes.append(generate.Recipe(str(rid), str(r.out + 1), r.out_amt,
                                         {str(k + 1): v for k, v in r.inputs},
                                         {str(k + 1): v for k, v in r.byproducts}, r.cost))
    w.blocks = [(block["repeat"], [(str(r), n) for r, n in block["steps"]]) for block in case["witness"]]
    required, cost = generate.witness_summary(w)
    for name in ("witness", "buffered"):
        profile = case["profiles"][name]
        if cost != profile["witness_cost"] or any(profile["stock"].get(k, 0) < v for k, v in required.items()):
            raise ValueError(f"{case['dataset']}: invalid {name} witness")
    potential = case["potential"]
    for r in w.recipes:
        incoming = sum(v * potential[k] for k, v in r.inputs.items())
        outgoing = r.amount * potential[r.output] + sum(v * potential[k] for k, v in r.sides.items())
        if incoming < outgoing:
            raise ValueError(f"{case['dataset']}: invalid cut column {r.name}")
    cut = case["profiles"]["resource-cut"]
    available = sum(v * potential[k] for k, v in cut["stock"].items())
    demand = case["amount"] * potential[w.target]
    if available >= demand or cut["certificate"]["stock_potential"] != available:
        raise ValueError(f"{case['dataset']}: invalid resource cut")
    if case["family"] == "batch-frontier":
        for profile in case["profiles"].values():
            raw = sum(profile["stock"].values())
            if profile["optimal_cost"] != generate.batch_optimum(w, raw):
                raise ValueError(f"{case['dataset']}: invalid DP optimum")


def validator_hashes(adapter):
    return {name: adapter.sha256(HERE / name)
            for name in ("profiles.py", "generate.py", "modpack.py", "player_scenarios.py")}


def validate_prepared(case, graph, awr_hash):
    if "profiles" not in case:
        return
    if awr_hash != case["awr_sha256"] or graph.counts() != case["counts"]:
        raise ValueError(f"{case['dataset']}: suite input mismatch")
    if case.get("family", "").startswith("player-"):
        player_scenarios.validate_case(case, graph)
    elif "query_oracles" in case:
        modpack.validate_case(case, graph)
    else:
        validate_oracle(case, graph)


def prepare_graph(adapter, Graph, awr, meta, case, cache, sources, validate=None, *, awr_hash=None):
    """Cache normalization and proofs independently of scheduling and report code."""
    started = time.perf_counter()
    signature = {
        "schema": 1,
        "awr": awr_hash or adapter.sha256(awr),
        "meta": adapter.sha256(meta),
        "reader": sources["normalizer"]["sha256"],
        "adapter": sources["adapter_python"]["sha256"],
        "validator": sources.get("validators") or validator_hashes(adapter),
        "oracle": digest_json({k: v for k, v in case.items() if k != "input_directory"}),
    }
    directory = cache / digest_json(signature)
    directory.mkdir(parents=True, exist_ok=True)
    binary, record = directory / "normalized.bin", directory / "validated.json"
    hit = record.is_file() and binary.is_file()
    info = {"cache_hit": hit, "meta_sha256": signature["meta"]}
    if hit:
        saved = json.loads(record.read_text(encoding="utf-8"))
        if saved["signature"] != signature or adapter.sha256(binary) != saved["normalized_sha256"]:
            raise ValueError(f"invalid graph cache: {directory}; recycle this entry and retry")
    else:
        if validate is None:
            def validate(graph):
                validate_prepared(case, graph, signature["awr"])
        with tempfile.TemporaryDirectory(dir=directory) as scratch:
            staged = Path(scratch) / binary.name
            counts, info["normalize_ms"] = adapter.normalize(Graph, awr, meta, staged, validate=validate)
            if adapter.sha256(awr) != signature["awr"] or adapter.sha256(meta) != signature["meta"]:
                raise ValueError(f"input changed during normalization: {awr}")
            saved = {"signature": signature, "counts": counts, "normalized_sha256": adapter.sha256(staged)}
            staged_record = Path(scratch) / record.name
            staged_record.write_text(json.dumps(saved, indent=2) + "\n", encoding="utf-8")
            staged.replace(binary)
            staged_record.replace(record)
    info.update(prepare_ms=(time.perf_counter() - started) * 1000, normalized_sha256=saved["normalized_sha256"])
    return binary, saved["counts"], info
