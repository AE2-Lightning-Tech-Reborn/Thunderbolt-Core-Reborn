"""Frozen request selection and reusable, content-checked graph preparation."""
import hashlib
import json
from pathlib import Path
import time

HERE = Path(__file__).resolve().parent
SELECTIONS = {"smoke": HERE / "smoke-v1.json", "optimization": HERE / "optimization-core-v1.json", "extended": HERE / "optimization-v1.json"}


def measurement_defaults(profile, warmup=None, repeats=None):
    return (warmup if warmup is not None else 0 if profile in ("smoke", "full") else 1,
            repeats if repeats is not None else 1 if profile in ("smoke", "full") else 3)


def digest_json(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def load_selection(path=HERE / "optimization-v1.json"):
    selection = json.loads(path.read_text(encoding="utf-8"))
    if selection["schema"] != 1:
        raise ValueError("unsupported request selection version")
    datasets = {}
    for entry in selection["datasets"]:
        name = entry["dataset"]
        keys = [query["key"] for query in entry["queries"]]
        big_keys = [query["key"] for query in entry.get("big_queries", ())]
        if name in datasets or not keys or len(set(keys)) != len(keys) or len(set(big_keys)) != len(big_keys):
            raise ValueError(f"{name}: duplicate dataset, empty or duplicate queries")
        datasets[name] = entry
    if sum(len(entry["queries"]) for entry in datasets.values()) != selection["query_count"]:
        raise ValueError("selection query count mismatch")
    if sum(len(entry.get("big_queries", ())) for entry in datasets.values()) != selection.get("big_query_count", 0):
        raise ValueError("selection big query count mismatch")
    return selection, datasets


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
        if item is None or item["name"] != query["name"] or item["witness_ref"] != query["witness_ref"]:
            raise ValueError(f"{entry['dataset']}: selected big query missing or mismatched: {query}")
        selected.append(query["key"])
    return selected


def prepare_graph(adapter, Graph, awr, meta, case, cache, sources, validate):
    """Cache normalization plus full oracle validation, independent of planner code."""
    signature = {"schema": 1, "awr": adapter.sha256(awr), "meta": adapter.sha256(meta),
                 "reader": sources["normalizer"]["sha256"],
                 "adapter": sources["adapter_python"]["sha256"],
                 "validator": {name: adapter.sha256(HERE / name)
                               for name in ("run.py", "profiles.py", "generate.py", "modpack.py")},
                 "oracle": digest_json({k: v for k, v in case.items() if k != "input_directory"})}
    directory = cache / digest_json(signature)
    directory.mkdir(parents=True, exist_ok=True)
    binary, record = directory / "normalized.bin", directory / "validated.json"
    started = time.perf_counter()
    if record.is_file() and binary.is_file():
        saved = json.loads(record.read_text(encoding="utf-8"))
        if saved["signature"] == signature and adapter.sha256(binary) == saved["normalized_sha256"]:
            return binary, saved["counts"], {"cache_hit": True, "prepare_ms": (time.perf_counter() - started) * 1000}
        raise ValueError(f"invalid graph cache: {directory}; recycle this entry and retry")
    counts, normalize_ms = adapter.normalize(Graph, awr, meta, binary, validate=validate)
    record.write_text(json.dumps({"signature": signature, "counts": counts,
                                  "normalized_sha256": adapter.sha256(binary)}, indent=2) + "\n", encoding="utf-8")
    return binary, counts, {"cache_hit": False, "prepare_ms": (time.perf_counter() - started) * 1000,
                            "normalize_ms": normalize_ms}
