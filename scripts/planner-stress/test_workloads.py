#!/usr/bin/env python3
"""Independent witness replay, exact oracles, and AWR round-trip checks."""
import argparse
from collections import Counter
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
import generate
import run


def physical_replay(workload, stock):
    """One firing at a time; deliberately does not use prefix composition."""
    pool, recipes = Counter(stock), {r.name: r for r in workload.recipes}
    for repeat, steps in workload.blocks:
        for _ in range(repeat):
            for name, count in steps:
                recipe = recipes[name]
                for _ in range(count):
                    if any(pool[key] < amount for key, amount in recipe.inputs.items()):
                        return False
                    pool.subtract(recipe.inputs)
                    pool[recipe.output] += recipe.amount
                    pool.update(recipe.sides)
    return pool[workload.target] >= workload.amount


class WorkloadChecks(unittest.TestCase):
    reader = None

    def test_small_witnesses_execute_one_firing_at_a_time(self):
        for family in generate.FAMILIES:
            for seed in (20261106, 20261107):
                with self.subTest(family=family, seed=seed):
                    w = generate.make_workload(family, 1, seed)
                    required, _ = generate.witness_summary(w)
                    self.assertTrue(physical_replay(w, required))
                    if family == "feedback-rings":
                        unseeded = {k: v for k, v in required.items() if not k.startswith("state/")}
                        self.assertFalse(physical_replay(w, unseeded))

    def test_repeat_prefix_accounts_for_loss_and_startup(self):
        w = generate.Workload("toy", "toy", 1, 0, 9)
        w.add("B", 1, {"A": 3}, name="enter")
        w.add("target", 1, {"B": 1, "raw": 2}, {"A": 2}, name="leave")
        w.blocks = [(9, [("enter", 1), ("leave", 1)])]
        required, cost = generate.witness_summary(w)
        self.assertEqual(required, {"A": 11, "raw": 18})
        self.assertEqual(cost, 18)
        self.assertTrue(physical_replay(w, required))
        self.assertFalse(physical_replay(w, {"A": 10, "raw": 18}))

    def test_batch_dp_matches_exhaustive_integer_counts_and_overshoot(self):
        w = generate.Workload("toy", "batch-frontier", 1, 0, 17)
        for amount, cost in ((1, 7), (5, 4), (9, 6)):
            w.add("target", amount, {"raw": amount}, cost=cost)
        for raw in range(16, 31):
            costs = [a * 7 + b * 4 + c * 6 for a in range(raw + 1)
                     for b in range(raw // 5 + 1) for c in range(raw // 9 + 1)
                     if w.amount <= a + b * 5 + c * 9 <= raw]
            self.assertEqual(generate.batch_optimum(w, raw), min(costs) if costs else None)
        self.assertLess(generate.batch_optimum(w, 18), generate.batch_optimum(w, 17))

    def test_deterministic_distinct_inputs_and_certified_shortages_at_all_scales(self):
        for family in generate.FAMILIES:
            fingerprints = set()
            for scale in (1, 2, 3):
                for seed in (20261106, 20261107):
                    with self.subTest(family=family, scale=scale, seed=seed):
                        w = generate.make_workload(family, scale, seed)
                        data = generate.encode(w)
                        self.assertEqual(data, generate.encode(generate.make_workload(family, scale, seed)))
                        self.assertNotIn(data, fingerprints)
                        fingerprints.add(data)
                        profiles = generate.profiles(w)
                        cut = profiles["resource-cut"]
                        self.assertLess(sum(v * w.potential[k] for k, v in cut["stock"].items()),
                                        w.amount * w.potential[w.target])
                        self.assertTrue(all(0 < v < 2 ** 63 for p in profiles.values() for v in p["stock"].values()))
                        if family == "batch-frontier":
                            self.assertIsNone(cut["optimal_cost"])
                            self.assertGreaterEqual(profiles["witness"]["witness_cost"], profiles["witness"]["optimal_cost"])

    def test_actual_aw_reader_normalization_preserves_every_witness_and_column(self):
        if self.reader is None:
            self.skipTest("provide --awrlib for the actual AW normalizer round trip")
        adapter = run.load_adapter()
        Graph = adapter.load_reader(self.reader)
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            for family in generate.FAMILIES:
                for scale in (1, 2, 3):
                    with self.subTest(family=family, scale=scale):
                        w = generate.make_workload(family, scale, 20261106)
                        case = generate.write_workload(w, directory)
                        awr = directory / f"{w.name}.awr"
                        graph = Graph(str(awr)).prepare()
                        self.assertEqual(case["counts"], graph.counts())
                        run.validate_oracle(case, graph)
                        adapter.normalize(Graph, awr, directory / f"{w.name}.meta.tsv", directory / "normalized.bin")
                        case["profiles"]["witness"]["stock"] = {}
                        with self.assertRaises(ValueError):
                            run.validate_oracle(case, graph)

    def test_report_distinguishes_search_misses_invalid_plans_and_replay_limits(self):
        row = {"status": "missing", "feasible": False, "budget_exhausted": True}
        self.assertEqual(run.classify(row, "feasible"), "missed-known-feasible")
        self.assertEqual(run.classify(row, "infeasible"), "certified-shortage")
        self.assertEqual(run.classify(row, "unknown"), "missing")
        row.update(status="ok", feasible=True, replay="pass")
        self.assertEqual(run.classify(row, "infeasible"), "false-positive")
        row["replay"] = "stuck_inconclusive"
        self.assertEqual(run.classify(row, "feasible"), "replay-inconclusive")
        row["status"] = "invalid"
        self.assertEqual(run.classify(row, "feasible"), "invalid")

    def test_comparison_rejects_changed_inputs_and_settings(self):
        baseline = {"configuration": {"repeats": 3}, "inputs": {"x": "sha"}, "queries": {}}
        self.assertEqual(run.compare(baseline, baseline), {})
        changed = json.loads(json.dumps(baseline))
        changed["inputs"]["x"] = "different"
        with self.assertRaises(ValueError):
            run.compare(baseline, changed)
        changed["inputs"] = baseline["inputs"]
        changed["configuration"]["repeats"] = 1
        with self.assertRaises(ValueError):
            run.compare(baseline, changed)

    def test_summary_retains_misses_cost_gaps_and_excludes_warmups(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            case = {"dataset": "toy", "family": "batch-frontier", "scale": 1, "queries": 1,
                    "input_fingerprint": {"awr": "sha"}, "profiles": {
                        "witness": {"expected": "feasible", "witness_cost": 20, "optimal_cost": 8}}}
            rows = []
            for index, cost in enumerate((10, 12, None)):
                rows.append({"type": "query", "stock": "witness", "target": 2, "amount": 17,
                             "repeat": index, "feasible": cost is not None, "cost": cost,
                             "status": "ok" if cost else "missing", "replay": "pass" if cost else "not_feasible",
                             "plan_ms": 10 + 2 * index, "allocated_bytes": 100 + index,
                             "budget_exhausted": cost is None})
            warmup = {**rows[0], "type": "warmup", "plan_ms": 999, "cost": 1}
            path = directory / "toy.tb-v2.jsonl"
            path.write_text("\n".join(json.dumps(r) for r in [warmup, *rows]), encoding="utf-8")
            summary = run.summarize(directory, [case], {"repeats": 3})
            query = summary["queries"]["toy/witness/2/17"]
            self.assertEqual(query["classification"], {"solved": 2, "missed-known-feasible": 1})
            self.assertEqual(query["best_optimality_gap_percent"], 25)
            self.assertEqual(query["metrics"]["plan_ms"], {"median": 12, "p95": 14})
            self.assertEqual(query["budget_exhausted"], 1)
            rows[0]["cost"] = 7
            path.write_text("\n".join(json.dumps(r) for r in rows), encoding="utf-8")
            with self.assertRaises(ValueError):
                run.summarize(directory, [case], {"repeats": 3})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--awrlib", type=Path)
    args, rest = parser.parse_known_args()
    WorkloadChecks.reader = args.awrlib.resolve() if args.awrlib else None
    unittest.main(argv=[sys.argv[0], *rest])
