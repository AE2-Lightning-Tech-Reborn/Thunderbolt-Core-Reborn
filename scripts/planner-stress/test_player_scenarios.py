#!/usr/bin/env python3
"""Verify player-realistic workloads, witnesses, shortage certificates and big-number orders."""
import argparse
import copy
from pathlib import Path
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
import player_scenarios
import run
from test_workloads import physical_replay


class PlayerScenarioChecks(unittest.TestCase):
    reader = None

    def test_all_four_families_generate_deterministic_witnesses_and_certificates(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            suite_a = player_scenarios.generate_suite(root / "a")
            suite_b = player_scenarios.generate_suite(root / "b")
            self.assertEqual(suite_a["schema"], player_scenarios.SCHEMA)
            self.assertEqual(len(suite_a["cases"]), 4)
            self.assertEqual([c["awr_sha256"] for c in suite_a["cases"]],
                             [c["awr_sha256"] for c in suite_b["cases"]])
            total_ordinary = sum(len(c["query_oracles"]) for c in suite_a["cases"])
            total_big = sum(len(c.get("big_requests", ())) for c in suite_a["cases"])
            self.assertEqual(total_ordinary, 26)
            self.assertEqual(total_big, 5)
            # Ensure big scenarios cover super-long DAG, intermediate overflow, partial hit, shortage, and compression
            big_stocks = {b["stock_name"] for c in suite_a["cases"] for b in c.get("big_requests", ())}
            self.assertEqual(big_stocks, {
                "exact-big-dag", "exact-mid-overflow", "exact-big-partial",
                "exact-big-shortage", "exact-big-compression",
            })

    def test_one_short_stocks_are_one_ore_away_from_an_executable_plan(self):
        w, targets, stocks, proofs, _ = player_scenarios.build_tech_tree_dag(player_scenarios.DEFAULT_SEED)
        recipes = {r.name: r for r in w.recipes}
        selected = {r.output: r.name for r in w.recipes}
        for target, amounts in targets:
            for amount in amounts:
                name = f"one-short-{amount}"
                self.assertEqual(proofs[name, target, amount][0], "infeasible")
                stock = stocks[name].copy()
                self.assertEqual(sum(w.potential[k] * v for k, v in stock.items()),
                                 amount * w.potential[target] - 1)
                stock["raw/ore-0"] += 1
                blocks = player_scenarios._dag_blocks(recipes, selected, target, amount, stock)
                probe = player_scenarios.generate.Workload(
                    w.name, w.family, 1, w.seed, amount, recipes=w.recipes, blocks=blocks, target=target)
                self.assertTrue(physical_replay(probe, stock))

    def test_small_ordinary_witnesses_execute_one_firing_at_a_time(self):
        for family, builder in player_scenarios.BUILDERS.items():
            w, targets_spec, stocks, proofs, _ = builder(player_scenarios.DEFAULT_SEED)
            recipes = list(w.recipes)
            for (stock_name, target, amount), (expected, blocks, _) in proofs.items():
                if expected != "feasible" or amount > 16:
                    continue
                with self.subTest(family=family, stock=stock_name, target=target, amount=amount):
                    probe = player_scenarios.generate.Workload(
                        w.name, w.family, 1, w.seed, amount,
                        recipes=recipes, blocks=blocks, target=target,
                    )
                    self.assertTrue(physical_replay(probe, stocks[stock_name]))

    def test_aw_reader_round_trip_and_tamper_rejection(self):
        if self.reader is None:
            self.skipTest("provide --awrlib for the actual AW normalizer round trip")
        adapter = run.load_adapter()
        Graph = adapter.load_reader(self.reader)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "suite"
            suite = player_scenarios.generate_suite(root)
            for case in suite["cases"]:
                with self.subTest(dataset=case["dataset"]):
                    awr = root / f"{case['dataset']}.awr"
                    graph = Graph(str(awr)).prepare()
                    self.assertEqual(graph.counts(), case["counts"])
                    player_scenarios.validate_case(case, graph)
                    adapter.normalize(Graph, awr, root / f"{case['dataset']}.meta.tsv",
                                      root / f"{case['dataset']}.bin")
                    broken = copy.deepcopy(case)
                    first_feasible = next(k for k, v in broken["query_oracles"].items() if v["expected"] == "feasible")
                    broken["query_oracles"][first_feasible]["witness_cost"] += 1
                    with self.assertRaises(ValueError):
                        player_scenarios.validate_case(broken, graph)
                    if case.get("big_requests"):
                        broken_big = copy.deepcopy(case)
                        big_feasible = next(b for b in broken_big["big_requests"] if b["expected"] == "feasible")
                        big_feasible["witness_cost"] = str(int(big_feasible["witness_cost"]) + 1)
                        with self.assertRaises(ValueError):
                            player_scenarios.validate_case(broken_big, graph)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--awrlib", type=Path)
    args, rest = parser.parse_known_args()
    PlayerScenarioChecks.reader = args.awrlib.resolve() if args.awrlib else None
    unittest.main(argv=[sys.argv[0], *rest])
