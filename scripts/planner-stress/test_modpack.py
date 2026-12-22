#!/usr/bin/env python3
"""Verify shared modpack corpora, executable orders and per-query certificates."""
import argparse
from collections import Counter
import copy
import json
from pathlib import Path
import random
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
import generate
import modpack
import run
from test_workloads import physical_replay


class ModpackChecks(unittest.TestCase):
    reader = None

    def setUp(self):
        self.pack = modpack.Pack(1, 20261108, dimensions=(4, 8, 3))

    def test_sparse_prefix_proof_matches_original_composition(self):
        rng = random.Random(92001)
        recipes = {}
        for i in range(20):
            recipes[str(i)] = generate.Recipe(str(i), f"k{i % 7}", 1 + rng.randrange(4),
                                              {f"k{(i + 2) % 7}": 1 + rng.randrange(4)}, cost=1 + rng.randrange(5))
        recipes["finish"] = generate.Recipe("finish", "target", 1, {"k0": 1})
        for _ in range(80):
            blocks = [(1 + rng.randrange(20), [(str(rng.randrange(20)), 1 + rng.randrange(10)) for _ in range(8)]),
                      (1, [("finish", 1)])]
            w = generate.Workload("oracle", "toy", 1, 0, 1, recipes=list(recipes.values()), blocks=blocks)
            self.assertEqual(modpack.prefix_summary(recipes, blocks, "target", 1), generate.witness_summary(w))

    def test_all_terminal_witnesses_execute_one_physical_firing_at_a_time(self):
        recipes = {r.name: r for r in self.pack.workload.recipes}
        for target in self.pack.targets:
            with self.subTest(target=target):
                blocks = self.pack.witness(target, 1)
                required, _ = modpack.prefix_summary(recipes, blocks, target, 1)
                w = generate.Workload("toy", "industrial-pack", 1, 0, 1, recipes=list(recipes.values()),
                                      blocks=blocks, target=target)
                self.assertTrue(physical_replay(w, required))
                cold_steps = [(self.pack.seed_forges[key][0], value) for key, value in required.items()
                              if key in self.pack.seed_forges]
                if cold_steps:
                    w.blocks = [(1, cold_steps)] + blocks
                    cold, _ = modpack.prefix_summary(recipes, w.blocks, target, 1)
                    self.assertFalse(any(key.startswith("catalyst/") for key in cold))
                    self.assertTrue(physical_replay(w, cold))

    def test_shared_graph_manifests_have_known_oracles_for_each_stock_target_and_amount(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            case = modpack.write_pack(self.pack, directory, (1, 37))
            self.assertEqual(len(case["targets"]), 8)
            self.assertEqual(len(case["query_oracles"]), 64)
            self.assertEqual(Counter(p["expected"] for p in case["query_oracles"].values()),
                             {"feasible": 48, "infeasible": 16})
            self.assertEqual(len(list(directory.glob("*.awr"))), 1)
            self.assertGreater(case["structure"]["largest_scc_items"], 100)
            self.assertGreater(case["structure"]["multi_output_recipes"], 100)
            targets = run.profiles.read_targets(directory / (case["dataset"] + ".targets.tsv"))
            matrix = run.profiles.suite_queries(case, targets, case["profiles"], compact=False)
            full = run.profiles.suite_queries(case, targets, case["profiles"], compact=True)
            self.assertEqual(set(matrix), set(case["query_oracles"]))
            self.assertEqual(len(full), 56)
            for key in matrix:
                if key.startswith("cold-start/"):
                    cold = case["query_oracles"][key]
                    frontier = case["query_oracles"][key.replace("cold-start/", "frontier/")]
                    self.assertEqual(key in full, cold["witness"] != frontier["witness"])
                else:
                    self.assertIn(key, full)
            energy = case["energy_potential"]
            self.assertEqual(sum(v * energy.get(k, 0) for k, v in case["profiles"]["power-cut"]["stock"].items()), 0)
            for target in case["targets"]:
                for profile in case["profiles"].values():
                    self.assertNotIn(str(target["target"]), profile["stock"])

    def test_seed_and_graph_encoding_are_repeatable_and_materially_distinct(self):
        first = generate.encode(self.pack.workload)
        same = modpack.Pack(1, 20261108, dimensions=(4, 8, 3))
        different = modpack.Pack(1, 20261109, dimensions=(4, 8, 3))
        self.assertEqual(first, generate.encode(same.workload))
        self.assertNotEqual(first, generate.encode(different.workload))

    def test_structure_counts_joint_outputs_and_only_reachable_physical_recipes(self):
        w = generate.Workload("shape", "toy", 1, 0, 1)
        w.add("A", 1, {"raw": 1})
        w.add("B", 1, {"A": 1}, {"C": 1})
        w.add("A", 1, {"B": 1})
        w.add("D", 1, {"C": 1})
        w.add("unrelated", 1, {"other-raw": 1})
        w.potential = {key: 0 for key in ("A", "B", "C", "D", "raw", "unrelated", "other-raw")}
        report = modpack.graph_structure(w, ("D",))
        self.assertEqual(report["largest_scc_items"], 2)
        self.assertEqual(report["cyclic_components"], 1)
        self.assertEqual(report["target_closures"]["D"],
                         {"items": 5, "physical_recipes": 4, "input_edges": 4, "multi_output_recipes": 1})

    def test_aw_normalization_preserves_full_physical_columns_and_saved_query_proofs(self):
        if self.reader is None:
            self.skipTest("provide --awrlib for the actual AW normalizer")
        adapter = run.load_adapter()
        Graph = adapter.load_reader(self.reader)
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            case = modpack.write_pack(self.pack, directory, (1, 37))
            path = directory / f"{case['dataset']}.awr"
            graph = Graph(str(path)).prepare()
            self.assertEqual(graph.counts(), case["counts"])
            modpack.validate_case(case, graph)
            adapter.normalize(Graph, path, directory / f"{case['dataset']}.meta.tsv", directory / "input.bin")
            for failure in ("stock", "cost", "energy", "missing"):
                broken = copy.deepcopy(case)
                proof = next(p for p in broken["query_oracles"].values() if p["expected"] == "feasible")
                if failure == "stock":
                    broken["profiles"]["frontier"]["stock"] = {}
                elif failure == "cost":
                    proof["witness_cost"] += 1
                elif failure == "energy":
                    broken["energy_potential"] = {str(case["targets"][0]["target"]): 1}
                else:
                    broken["query_oracles"].pop(next(iter(broken["query_oracles"])))
                with self.subTest(failure=failure), self.assertRaises(ValueError):
                    modpack.validate_case(broken, graph)

    def test_report_uses_query_oracle_instead_of_whole_inventory_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            case = {"dataset": "pack", "family": "industrial-pack", "scale": 1, "queries": 2,
                    "input_fingerprint": {}, "profiles": {"warehouse": {}},
                    "query_oracles": {"warehouse/1/1": {"expected": "feasible", "witness_cost": 30},
                                      "warehouse/2/1": {"expected": "infeasible"}}}
            rows = [{"type": "query", "stock": "warehouse", "target": target, "amount": 1,
                     "status": "missing", "feasible": False, "plan_ms": 1.0} for target in (1, 2)]
            (directory / "pack.tb-v2.jsonl").write_text("\n".join(json.dumps(r) for r in rows), encoding="utf-8")
            summary = run.summarize(directory, [case], {"repeats": 1})
            self.assertEqual(summary["queries"]["pack/warehouse/1/1"]["classification"], {"missed-known-feasible": 1})
            self.assertEqual(summary["queries"]["pack/warehouse/2/1"]["classification"], {"certified-shortage": 1})

    def test_s3_big_request_repeats_witness_and_validates_against_normalized_graph(self):
        pack = modpack.Pack(3, 20261108, dimensions=(4, 8, 3))
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            case = modpack.write_pack(pack, directory, (1, 37))
            self.assertEqual(len(case["big_requests"]), 1)
            big = case["big_requests"][0]
            self.assertEqual(big["amount"], str(modpack.BIG_ORDER_AMOUNT))
            self.assertEqual(big["name"], modpack.BIG_ORDER_TARGET)
            self.assertNotIn(str(big["target"]), big["stock"])
            self.assertGreater(big["witness_exceeds_long_items"], 0)
            stock_path = directory / big["stock_file"]
            self.assertTrue(stock_path.is_file())
            parsed = {k: v for line in stock_path.read_text(encoding="utf-8").splitlines()
                      if line and not line.startswith("#") for k, v in [line.split("\t")]}
            self.assertEqual(parsed, big["stock"])
            if self.reader is not None:
                adapter = run.load_adapter()
                Graph = adapter.load_reader(self.reader)
                graph = Graph(str(directory / f"{case['dataset']}.awr")).prepare()
                modpack.validate_case(case, graph)
                for failure in ("stock", "cost", "check"):
                    broken = copy.deepcopy(case)
                    entry = broken["big_requests"][0]
                    if failure == "stock":
                        first_key = next(iter(entry["stock"]))
                        entry["stock"][first_key] = str(int(entry["stock"][first_key]) - 1)
                    elif failure == "cost":
                        entry["witness_cost"] = str(int(entry["witness_cost"]) + 1)
                    else:
                        first_check = next(iter(entry["witness_checks"]))
                        entry["witness_checks"][first_check] = "1"
                    with self.subTest(failure=failure), self.assertRaises(ValueError):
                        modpack.validate_case(broken, graph)

    def test_classify_big_separates_shortage_unverified_timeout_and_replay_failure(self):
        self.assertEqual(run.classify_big({"status": "missing", "feasible": False}, "feasible"), "missed-known-feasible")
        self.assertEqual(run.classify_big({"status": "unverified", "feasible": False}, "feasible"), "unverified")
        self.assertEqual(run.classify_big({"status": "timeout", "feasible": False}, "feasible"), "timeout")
        self.assertEqual(run.classify_big({"status": "replay-failed", "feasible": False}, "feasible"), "replay-failed")
        self.assertEqual(run.classify_big({"status": "ok", "feasible": True, "replay": "prefix_underflow"}, "feasible"), "replay-failed")
        self.assertEqual(run.classify_big({"status": "ok", "feasible": True, "replay": "pass"}, "feasible"), "solved")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--awrlib", type=Path)
    args, rest = parser.parse_known_args()
    ModpackChecks.reader = args.awrlib.resolve() if args.awrlib else None
    unittest.main(argv=[sys.argv[0], *rest])
