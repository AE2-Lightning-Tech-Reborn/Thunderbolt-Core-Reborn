#!/usr/bin/env python3
"""Check sparse request identity, cache invalidation and comparison integrity."""
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest

sys.dont_write_bytecode = True
import profiles
import run


class ProfileChecks(unittest.TestCase):
    def test_smoke_selects_small_graphs_and_one_pass(self):
        selection, entries = profiles.load_selection(profiles.SELECTIONS["smoke"])
        self.assertEqual(selection["query_count"], 10)
        self.assertEqual({n for n in entries if n in run.BASELINES}, set(run.BASELINES) - {"recipes-atm"})
        self.assertEqual({n for n in entries if n not in run.BASELINES},
                         {f"stress-{f}-s1-seed20261106" for f in run.generate.FAMILIES}
                         | {"industrial-pack-s1-seed20261108"})
        self.assertEqual(profiles.measurement_defaults("smoke"), (0, 1))

    def test_filter_preserves_frozen_order_and_rejects_unknown_datasets(self):
        names = ["stress-layered-s1-seed20261106", "stress-batch-frontier-s1-seed20261106"]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "suite.json").write_text(json.dumps({
                "schema": run.generate.VERSION, "cases": [{"dataset": n} for n in names]}))
            entries, _, _, selected = run.collect_entries([root], None, False, "smoke", names[::-1])
            self.assertEqual([case["dataset"] for case, _ in entries], names)
            self.assertEqual(list(selected), names)
            with self.assertRaisesRegex(ValueError, "outside smoke"):
                run.collect_entries([root], None, False, "smoke", ["recipes-atm"])
            with self.assertRaisesRegex(ValueError, "needs these datasets"):
                run.collect_entries([root], None, False, "smoke", ["industrial-pack-s1-seed20261108"])
            kept, _, _, kept_sel = run.collect_entries([root], None, False, "smoke", names, [names[0]])
            self.assertEqual([case["dataset"] for case, _ in kept], [names[1]])
            self.assertEqual(list(kept_sel), [names[1]])
            with self.assertRaisesRegex(ValueError, "excluded datasets outside"):
                run.collect_entries([root], None, False, "smoke", names, ["recipes-atm"])
            with self.assertRaisesRegex(ValueError, "all datasets were excluded"):
                run.collect_entries([root], None, False, "smoke", names, names)

    def test_core_is_fixed_subset_covering_real_graphs_six_algorithms_and_industrial_stocks(self):
        selection, entries = profiles.load_selection(profiles.SELECTIONS["optimization"])
        _, extended = profiles.load_selection(profiles.SELECTIONS["extended"])
        self.assertEqual(selection["query_count"], 12)
        self.assertEqual(len([name for name in entries if name.startswith("stress-")]), 6)
        self.assertEqual(len(entries["recipes-atm"]["queries"]), 2)
        self.assertEqual(len(entries["recipes-nast"]["queries"]), 1)
        industrial = entries["industrial-pack-s3-seed20261108"]["queries"]
        self.assertEqual({q["key"].split("/")[0] for q in industrial}, {"frontier", "warehouse", "cold-start"})
        for name, entry in entries.items():
            self.assertEqual(entry["awr_sha256"], extended[name]["awr_sha256"])
            self.assertTrue(all(q in extended[name]["queries"] for q in entry["queries"]))

    def test_full_checks_once_and_explicit_measurement_overrides_are_preserved(self):
        self.assertEqual(profiles.measurement_defaults("optimization"), (1, 3))
        self.assertEqual(profiles.measurement_defaults("extended"), (1, 3))
        self.assertEqual(profiles.measurement_defaults("full"), (0, 1))
        self.assertEqual(profiles.measurement_defaults("full", 1, 3), (1, 3))
        self.assertEqual(profiles.measurement_defaults("optimization", 0, 1), (0, 1))

    def test_frozen_selection_covers_corpora_structures_inventories_and_million_orders(self):
        selection, entries = profiles.load_selection()
        self.assertEqual(selection["query_count"], 52)
        self.assertEqual([len(entries[n]["queries"]) for n in run.BASELINES], [4, 4, 8, 8])
        structures = [n for n in entries if n.startswith("stress-")]
        self.assertEqual(len(structures), 6)
        self.assertTrue(all(len(entries[n]["queries"]) == 2 for n in structures))
        industrial = [v for k, v in entries.items() if k.startswith("industrial-")]
        self.assertEqual([len(v["queries"]) for v in industrial], [4, 8, 4])
        for entry in industrial:
            self.assertEqual({q["key"].split("/")[0] for q in entry["queries"]},
                             {"frontier", "warehouse", "cold-start", "power-cut"})
        self.assertEqual({q["key"].split("/")[-1] for q in industrial[-1]["queries"]}, {"4096", "1000000"})

    def test_sparse_selection_preserves_order_and_rejects_changed_inputs(self):
        entry = {"dataset": "toy", "awr_sha256": "sha", "queries": [
            {"key": "rich/2/1000000", "name": "second"}, {"key": "empty/1/1", "name": "first"}]}
        targets = {"1/1": "first", "2/1000000": "second"}
        self.assertEqual(profiles.select_queries(entry, targets, ["empty", "rich"], "sha"),
                         ["rich/2/1000000", "empty/1/1"])
        self.assertEqual(len(profiles.select_queries(None, targets, ["empty", "rich"], "sha")), 4)
        for changed_targets, stocks, sha in [(targets, ["rich"], "sha"),
                                               ({"1/1": "renamed", "2/1000000": "second"}, ["empty", "rich"], "sha"),
                                               (targets, ["empty", "rich"], "changed")]:
            with self.assertRaises(ValueError):
                profiles.select_queries(entry, changed_targets, stocks, sha)

    def test_multiple_suites_merge_and_full_profile_keeps_all_cases(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            suites = [root / "a", root / "b"]
            for i, path in enumerate(suites):
                path.mkdir()
                (path / "suite.json").write_text(json.dumps({"schema": 2, "cases": [{"dataset": f"toy-{i}"}]}))
            entries, hashes, selection, _ = run.collect_entries(suites, root, False, "full")
            self.assertEqual([c["dataset"] for c, _ in entries], ["toy-0", "toy-1", *run.BASELINES])
            self.assertEqual(len(hashes), 2)
            self.assertIsNone(selection)
            with self.assertRaisesRegex(ValueError, "needs these datasets"):
                run.collect_entries(suites, root, False, "optimization")
            (suites[1] / "suite.json").write_text(json.dumps({"schema": 2, "cases": [{"dataset": "toy-0"}]}))
            with self.assertRaisesRegex(ValueError, "conflicting duplicate"):
                run.collect_entries(suites, root, True, "full")

    def test_cache_reuses_validation_and_invalidates_data_reader_and_oracle(self):
        adapter = run.load_adapter()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            awr, meta = root / "toy.awr", root / "toy.meta.tsv"
            awr.write_text("original")
            meta.write_text("metadata")
            calls = []
            def normalize(Graph, input_path, metadata, output, validate):
                calls.append(input_path.read_text())
                validate(Graph)
                output.write_bytes(input_path.read_bytes())
                return {"n_item": 2}, 1.0
            fake = SimpleNamespace(sha256=adapter.sha256, normalize=normalize)
            sources = {"normalizer": {"sha256": "reader-a"}, "adapter_python": {"sha256": "adapter-a"}}
            validations = []
            case = {"profiles": {"witness": {"expected": "feasible"}}}
            def prepare():
                return profiles.prepare_graph(fake, "graph", awr, meta, case, root / "cache", sources, validations.append)
            binary, counts, info = prepare()
            self.assertFalse(info["cache_hit"])
            self.assertTrue(prepare()[2]["cache_hit"])
            sources["tb_source_tree"] = {"sha256": "changed-planner"}
            self.assertTrue(prepare()[2]["cache_hit"])
            self.assertEqual(validations, ["graph"])
            awr.write_text("changed recipe")
            self.assertFalse(prepare()[2]["cache_hit"])
            sources["normalizer"]["sha256"] = "reader-b"
            self.assertFalse(prepare()[2]["cache_hit"])
            case["profiles"]["witness"]["expected"] = "infeasible"
            binary, _, _ = prepare()
            self.assertEqual(len(calls), 4)
            binary.write_bytes(b"corrupted")
            with self.assertRaisesRegex(ValueError, "invalid graph cache"):
                prepare()

    def test_summary_rejects_substituted_queries_and_duplicate_repeats(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / "toy.tb-v2.jsonl"
            case = {"dataset": "toy", "queries": 1, "selected_queries": ["stock/1/1"], "input_fingerprint": {}}
            row = {"type": "query", "stock": "stock", "target": 1, "amount": 1, "repeat": 0,
                   "status": "missing", "feasible": False, "plan_ms": 1}
            config = {"repeats": 2, "warmup": 1}
            def write(rows):
                path.write_text("\n".join(map(json.dumps, rows)))
            warmup = {**row, "type": "warmup", "repeat": -1}
            write([warmup, row, {**row, "repeat": 1}])
            self.assertEqual(len(run.summarize(root, [case], config)["queries"]), 1)
            write([warmup, row, row])
            with self.assertRaisesRegex(ValueError, "repeat"):
                run.summarize(root, [case], config)
            write([warmup, {**row, "target": 2}, {**row, "target": 2, "repeat": 1}])
            with self.assertRaisesRegex(ValueError, "query set"):
                run.summarize(root, [case], config)
            write([row, {**row, "repeat": 1}])
            with self.assertRaisesRegex(ValueError, "warmup"):
                run.summarize(root, [case], config)

    def test_comparison_flags_result_cost_budget_and_sample_changes_before_timing(self):
        original = {"samples": 3, "classification": {"solved": 3}, "cost_min": 10, "cost_max": 10,
                    "budget_exhausted": 0, "metrics": {"plan_ms": {"median": 100}}}
        before = {"configuration": {}, "inputs": {}, "queries": {"toy": original}}
        def compare_row(**changes):
            after = {**before, "queries": {"toy": {**original, **changes}}}
            return run.compare(before, after)["toy"]
        self.assertTrue(compare_row()["timing_comparable"])
        parallel = {**before, "configuration": {"jobs": 3}}
        self.assertIn("parallel-correctness-run", run.compare(parallel, parallel)["toy"]["review_reasons"])
        with self.assertRaisesRegex(ValueError, "configuration"):
            run.compare(before, parallel)
        single = {**before, "configuration": {"single_jvm": True}}
        self.assertIn("single-jvm-run", run.compare(single, single)["toy"]["review_reasons"])
        with self.assertRaisesRegex(ValueError, "configuration"):
            run.compare(before, single)
        cases = [({"cost_max": 20}, "unstable-cost"),
                 ({"cost_min": 20, "cost_max": 20}, "cost-change"),
                 ({"classification": {"missed-known-feasible": 3}}, "result-change"),
                 ({"classification": {"timeout": 3}}, "incomplete-or-invalid-result"),
                 ({"budget_exhausted": 3}, "budget-change"),
                 ({"budget_exhausted": 1}, "unstable-budget"),
                 ({"samples": 1, "classification": {"solved": 1}}, "insufficient-samples")]
        for changes, reason in cases:
            with self.subTest(reason=reason):
                row = compare_row(**changes)
                self.assertFalse(row["timing_comparable"])
                self.assertIn(reason, row["review_reasons"])
                self.assertIn(reason, run.comparison_markdown({"toy": row}))


if __name__ == "__main__":
    unittest.main()
