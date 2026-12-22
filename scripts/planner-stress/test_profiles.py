#!/usr/bin/env python3
"""Check sparse request identity, v2 player-oriented profiles, cache invalidation and tiered acceptance."""
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest

sys.dont_write_bytecode = True
import profiles
import run
import verify_serial


class ProfileChecks(unittest.TestCase):
    def test_compact_real_selection_retains_all_daily_controls(self):
        _, panels = profiles.load_selection(profiles.HERE / "full-real-v2.json")
        self.assertEqual({k: len(v["queries"]) for k, v in panels.items()},
                         {"recipes-small": 16, "recipes-vanilla": 24, "recipes-gto-expert": 36})
        for profile in ("smoke", "player", "optimization", "extended"):
            _, entries = profiles.load_selection(profiles.SELECTIONS[profile])
            for name, panel in panels.items():
                self.assertEqual(panel["awr_sha256"], entries[name]["awr_sha256"])
                frozen = {q["key"]: q["name"] for q in panel["queries"]}
                for query in entries[name]["queries"]:
                    self.assertEqual(frozen[query["key"]], query["name"])

    def test_per_order_shortage_stock_does_not_expand_the_target_grid(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "player"
            case, = run.player_scenarios.generate_suite(root, families=["tech-tree-dag"])["cases"]
            targets = profiles.read_targets(root / (case["dataset"] + ".targets.tsv"))
            for compact in (True, False):
                keys = profiles.suite_queries(case, targets, case["profiles"], compact=compact)
                self.assertEqual(len(keys), 12)
                self.assertEqual(set(keys), set(case["query_oracles"]))
            with self.assertRaisesRegex(ValueError, "regenerate"):
                profiles.suite_queries(case, targets, ["one-short"], compact=True)

    def test_gto_orders_are_frozen_across_profiles(self):
        dataset = "recipes-gto-expert"
        _, extended = profiles.load_selection(profiles.SELECTIONS["extended"])
        entry = extended[dataset]
        for profile, count in (("smoke", 1), ("player", 4), ("optimization", 3), ("extended", 10)):
            cases, _, _, selected = run.collect_entries([], Path("recipes"), False, profile, [dataset])
            self.assertEqual(cases, [({"dataset": dataset, "family": f"baseline/{dataset}"}, Path("recipes"))])
            self.assertEqual(selected[dataset]["awr_sha256"], entry["awr_sha256"])
            self.assertEqual(len(selected[dataset]["queries"]), count)
            for query in selected[dataset]["queries"]:
                self.assertIn(query, entry["queries"])
            with self.assertRaisesRegex(ValueError, "outside"):
                run.collect_entries([], None, True, profile, [dataset])

    def test_industrial_targets_verify_resource_and_reuse_handles_across_stocks(self):
        _, _, _, selected = run.collect_entries([], Path("recipes"), False, "industrial-real")
        self.assertEqual(list(selected), ["recipes-gto-expert"])
        entry = selected["recipes-gto-expert"]
        self.assertEqual(len(entry["queries"]), 20)
        resources = {q["key"].split("/")[1]: q["name"] for q in entry["queries"]}
        self.assertEqual(len(resources), 16)
        self.assertTrue(any(name.startswith("fluid:") for name in resources.values()))
        with tempfile.TemporaryDirectory() as directory:
            names = Path(directory) / "names.tsv"
            names.write_text("".join(f"{k}\t{v}\tlabel\n" for k, v in resources.items()), encoding="utf-8")
            targets = profiles.resource_targets(entry["queries"], names)
            self.assertEqual(len(targets), 16)
            orders = profiles.select_queries(entry, targets, ["leaves", "random20"], entry["awr_sha256"])
            self.assertEqual(orders, [q["key"] for q in entry["queries"]])
            names.write_text(names.read_text().replace("gtceu:", "wrong:"), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "missing or renamed"):
                profiles.resource_targets(entry["queries"], names)

    def test_serial_check_rejects_changed_limits_and_detects_cost_neutral_firing_and_big_block_changes(self):
        with tempfile.TemporaryDirectory() as tmp:
            serial, parallel = Path(tmp) / "serial", Path(tmp) / "parallel"
            selection = {"queries": {"d": ["s/1/1"]}, "big_queries": {"d": ["s/1/2"]}}
            for directory, jobs in ((serial, 1), (parallel, 4)):
                directory.mkdir()
                flags = ["-Xmx3g", "-Xss16m", f"-XX:ActiveProcessorCount={jobs}", "-Dlimit=10"]
                config = {"profile": "full", "repeats": 1, "warmup": 0, "jobs": jobs,
                          "jvm_args": flags, "dataset_jvm_args": {"d": flags}}
                summary = {"planner": "v3", "inputs": {"d": {}}, "configuration": config}
                for amount, (kind, engine) in enumerate((("queries", "tb-v3"), ("big_queries", "tb-v2-big")), 1):
                    summary[kind] = {f"d/s/1/{amount}": {"classification": {"solved": 1}}}
                    header = {"type": "config", "config": engine, "dataset": "d", "query_count_per_pass": 1,
                              "sources": {"tb_source_tree": "tree"}, "java": "21", "overrides": {}}
                    row = {"type": "query", "config": engine, "dataset": "d", "stock": "s", "repeat": 0,
                           "target": 1, "amount": amount, "plan_ms": jobs, "cost": 10, "replay": "pass"}
                    if amount == 1:
                        row["firings"] = [[jobs, 1]]
                    else:
                        row["program_blocks"] = jobs
                    (directory / f"d.{engine}.jsonl").write_text(json.dumps(header) + "\n" + json.dumps(row))
                (directory / "summary.json").write_text(json.dumps(summary))
                (directory / "selection.json").write_text(json.dumps(selection))
            self.assertEqual(verify_serial.verify(serial, parallel),
                             {"d/s/1/1": ["firings"], "d/s/1/2": ["program_blocks"]})
            flags[-1] = "-Dlimit=20"
            (parallel / "summary.json").write_text(json.dumps(summary))
            with self.assertRaisesRegex(ValueError, "settings"):
                verify_serial.verify(serial, parallel)

    def test_fixed_source_boundary_includes_shared_code_and_exact_template_dependencies(self):
        adapter = run.load_adapter()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            planner = root / "src/main/java/com/moakiee/thunderbolt/core/crafting/planner"
            planner.mkdir(parents=True)

            def digest(big=False):
                return run.v2_source_digest(adapter, root, big)

            before = digest()
            for name in ("V3Solver.java", "CraftPlannerV3.java"):
                (planner / name).write_text("v3")
                self.assertEqual(before, digest())
                self.assertNotEqual(before, digest(True))
            for path in (planner / "CraftPlannerV2.java", planner / "CraftGraph.java", root / "build.gradle"):
                path.write_text("original")
                original = digest()
                path.write_text("modified")
                self.assertNotEqual(original, digest())

    def test_checked_v2_baseline_rejects_stale_settings_results_and_invalid_controls(self):
        config = {"repeats": 3, "fixed_v2": {"source_sha256": "v2"}, "java_version": "21",
                  "harness_sha256": "awr", "jvm_args": ["-Xmx3g"]}
        inputs = {"graph": {"awr": "hash", "stocks": {"a": "original"}}}
        row = {"samples": 3, "tier": "P1", "classification": {"solved": 3}, "cost_min": 10, "cost_max": 10,
               "budget_exhausted": 0, "metrics": {"plan_ms": {"median": 100}}}
        original = {"schema": 2, "planner": "v2", "configuration": config, "inputs": inputs,
                    "queries": {"test": row}, "big_queries": {}}
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            path = out / "summary.json"
            path.write_text(json.dumps(original), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "--freeze-v2"):
                run.read_fixed_v2(path, config, inputs)
            (out / "v2-baseline.json").write_text(json.dumps({"summary_sha256": profiles.digest_json(original)}))
            saved = run.read_fixed_v2(path, config, inputs)
            for key in ("fixed_v2", "java_version", "harness_sha256", "jvm_args", "repeats"):
                with self.subTest(key=key), self.assertRaises(ValueError):
                    run.read_fixed_v2(path, {**config, key: "changed"}, inputs)
            with self.assertRaises(ValueError):
                run.read_fixed_v2(path, config, {"graph": {"stocks": {"a": "changed"}}})
            for change in ({"planner": "v3"}, {"projected_from": "extended"}, {"queries": {}},
                           {"big_queries": {"exact": {**row, "classification": {"unverified": 3}}}}):
                with self.assertRaises(ValueError):
                    run.validate_fixed_v2({**original, **change}, config, inputs)
            current = {**original, "planner": "v3"}
            run.write_comparison(out, saved, current)
            report = json.loads((out / "acceptance.json").read_text())
            self.assertEqual(report["verdict"], "REVIEW")
            self.assertEqual(report["mode"], "reused-v2-baseline")
            self.assertIn("fixed V2 baseline", (out / "comparison.md").read_text(encoding="utf-8"))
            row["cost_max"] = 11
            self.assertEqual(run.evaluate_acceptance(run.compare(saved, current))["verdict"], "FAIL")
            path.write_text(json.dumps(original), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "changed"):
                run.read_fixed_v2(path, config, inputs)

    def test_smoke_selects_player_real_and_small_graphs_with_one_big_order(self):
        selection, entries = profiles.load_selection(profiles.SELECTIONS["smoke"])
        self.assertEqual(selection["query_count"], 16)
        self.assertEqual(selection["big_query_count"], 1)
        self.assertEqual({n for n in entries if n.startswith("player-")},
                         {f"player-{f}-seed20261206" for f in run.player_scenarios.FAMILIES})
        self.assertEqual({n for n in entries if n in run.BASELINES}, set(run.BASELINES) - {"recipes-atm"})
        self.assertEqual({n for n in entries if n.startswith("stress-") or n.startswith("industrial-")},
                         {f"stress-{f}-s1-seed20261106" for f in run.generate.FAMILIES}
                         | {"industrial-pack-s1-seed20261108"})
        self.assertEqual(profiles.measurement_defaults("smoke"), (0, 1))

    def test_player_profile_focuses_on_player_scenarios_and_real_corpora(self):
        selection, entries = profiles.load_selection(profiles.SELECTIONS["player"])
        self.assertEqual(selection["query_count"], 38)
        self.assertEqual(selection["big_query_count"], 5)
        self.assertEqual({n for n in entries if n.startswith("player-")},
                         {f"player-{f}-seed20261206" for f in run.player_scenarios.FAMILIES})
        self.assertEqual({n for n in entries if n in run.BASELINES}, set(run.BASELINES))
        self.assertFalse(any(n.startswith(("stress-", "industrial-")) for n in entries))
        self.assertEqual(profiles.measurement_defaults("player"), (1, 3))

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

    def test_core_is_tiered_subset_of_extended_covering_player_real_structural_and_industrial(self):
        selection, entries = profiles.load_selection(profiles.SELECTIONS["optimization"])
        _, extended = profiles.load_selection(profiles.SELECTIONS["extended"])
        self.assertEqual(selection["query_count"], 29)
        self.assertEqual(selection["big_query_count"], 3)
        self.assertEqual(len([name for name in entries if name.startswith("player-")]), 4)
        self.assertEqual(len([name for name in entries if name.startswith("stress-")]), 6)
        self.assertEqual(len(entries["recipes-atm"]["queries"]), 3)
        self.assertEqual(len(entries["recipes-nast"]["queries"]), 1)
        self.assertEqual(len(entries["recipes-wormgate"]["queries"]), 2)
        industrial = entries["industrial-pack-s3-seed20261108"]["queries"]
        self.assertEqual({q["key"].split("/")[0] for q in industrial}, {"frontier", "cold-start", "power-cut"})
        for name, entry in entries.items():
            self.assertEqual(entry["awr_sha256"], extended[name]["awr_sha256"])
            ext_keys = {(q["key"], q["name"]) for q in extended[name]["queries"]}
            self.assertTrue(all((q["key"], q["name"]) in ext_keys for q in entry["queries"]))
            ext_big = {(q["key"], q["name"]) for q in extended[name].get("big_queries", ())}
            self.assertTrue(all((q["key"], q["name"]) in ext_big for q in entry.get("big_queries", ())))
        # Every query in v2 core carries an explicit valid tier
        for entry in entries.values():
            for q in (*entry["queries"], *entry.get("big_queries", ())):
                self.assertIn(q.get("tier"), profiles.VALID_TIERS)

    def test_full_checks_once_and_explicit_measurement_overrides_are_preserved(self):
        self.assertEqual(profiles.measurement_defaults("optimization"), (1, 3))
        self.assertEqual(profiles.measurement_defaults("player"), (1, 3))
        self.assertEqual(profiles.measurement_defaults("extended"), (1, 3))
        self.assertEqual(profiles.measurement_defaults("full"), (0, 1))
        self.assertEqual(profiles.measurement_defaults("matrix"), (0, 1))
        self.assertEqual(profiles.measurement_defaults("full", 1, 3), (1, 3))
        self.assertEqual(profiles.measurement_defaults("optimization", 0, 1), (0, 1))

    def test_frozen_extended_covers_player_corpora_structures_industrial_and_six_big_orders(self):
        selection, entries = profiles.load_selection()
        self.assertEqual(selection["query_count"], 96)
        self.assertEqual(selection["big_query_count"], 6)
        self.assertEqual(sum(len(entries[n]["queries"]) for n in entries if n.startswith("player-")), 26)
        self.assertEqual([len(entries[n]["queries"]) for n in run.BASELINES], [4, 4, 8, 8, 8, 10])
        structures = [n for n in entries if n.startswith("stress-")]
        self.assertEqual(len(structures), 6)
        self.assertTrue(all(len(entries[n]["queries"]) == 2 for n in structures))
        industrial = [v for k, v in entries.items() if k.startswith("industrial-")]
        self.assertEqual([len(v["queries"]) for v in industrial], [4, 8, 4])
        for entry in industrial:
            self.assertEqual({q["key"].split("/")[0] for q in entry["queries"]},
                             {"frontier", "warehouse", "cold-start", "power-cut"})
        self.assertEqual({q["key"].split("/")[-1] for q in industrial[-1]["queries"]}, {"4096", "1000000"})
        self.assertEqual(industrial[-1]["awr_sha256"], "d9e20a12493eb9938a6eedbc0bab55a11d274525986f57a30ca6c06c0988a5e4")

    def test_big_query_selection_summary_and_comparison(self):
        big_spec = {"key": "exact-frontier/25967/9223372036854775809", "name": "endgame/quantum-computer",
                    "witness_ref": "frontier/25967/1", "expected": "feasible",
                    "witness_cost": "100", "witness_exceeds_long_items": 1281}
        entry = {"dataset": "s3", "awr_sha256": "sha", "queries": [{"key": "frontier/1/1", "name": "x"}],
                 "big_queries": [{"key": big_spec["key"], "name": big_spec["name"], "witness_ref": big_spec["witness_ref"]}]}
        self.assertEqual(profiles.select_big_queries(entry, [big_spec], "sha"), [big_spec["key"]])
        self.assertEqual(profiles.select_big_queries(None, [big_spec], "sha"), [big_spec["key"]])
        with self.assertRaises(ValueError):
            profiles.select_big_queries(entry, [{**big_spec, "witness_ref": "other"}], "sha")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            case = {"dataset": "s3", "family": "industrial-pack", "scale": 3, "queries": 1,
                    "selected_queries": ["frontier/1/1"], "selected_big_queries": [big_spec["key"]],
                    "big_requests": [big_spec], "input_fingerprint": {}}
            ordinary = {"type": "query", "stock": "frontier", "target": 1, "amount": 1, "repeat": 0,
                        "status": "ok", "feasible": True, "replay": "pass", "cost": 5, "plan_ms": 1.0}
            (root / "s3.tb-v2.jsonl").write_text("\n".join(json.dumps(r) for r in [
                {**ordinary, "type": "warmup", "repeat": -1}, ordinary,
                {**ordinary, "repeat": 1}, {**ordinary, "repeat": 2}]), encoding="utf-8")
            big_row = {"type": "query", "stock": "exact-frontier", "target": 25967,
                       "amount": "9223372036854775809", "target_name": "endgame/quantum-computer",
                       "repeat": 0, "status": "ok", "feasible": True, "verified": True, "executable": True,
                       "replay": "pass", "cost": "1234567890123456789012345", "exceeds_long_stock_items": 1281,
                       "plan_ms": 200.0, "allocated_bytes": 1048576, "replay_ms": 12.5}
            (root / "s3.tb-v2-big.jsonl").write_text("\n".join(json.dumps(r) for r in [
                {**big_row, "type": "warmup", "repeat": -1}, big_row,
                {**big_row, "repeat": 1}, {**big_row, "repeat": 2}]), encoding="utf-8")
            summary = run.summarize(root, [case], {"repeats": 3, "warmup": 1})
            full_key = f"s3/{big_spec['key']}"
            self.assertEqual(summary["big_queries"][full_key]["classification"], {"solved": 3})
            self.assertEqual(summary["big_queries"][full_key]["cost_min"], "1234567890123456789012345")
            self.assertEqual(summary["big_queries"][full_key]["metrics"]["replay_ms"]["median"], 12.5)
            self.assertIn("Big-number exact queries", (root / "summary.md").read_text(encoding="utf-8"))
            compared = run.compare(summary, summary)
            self.assertTrue(compared[full_key]["timing_comparable"])
            self.assertIn("replay_ms", compared[full_key]["metrics"])

            v3 = {**ordinary, "config": "tb-v3", "profile": "tb-v3", "v3_path": "DELEGATED",
                  "v3_status": "FEASIBLE", "dataset": "s3", "target_name": "x"}
            path = root / "s3.tb-v3.jsonl"
            def summarize_v3(row):
                path.write_text("\n".join(json.dumps(r) for r in [
                    {**v3, "type": "warmup", "repeat": -1, "v3_path": "WARMUP"}, row,
                    {**row, "repeat": 1}, {**row, "repeat": 2}]), encoding="utf-8")
                return run.summarize(root, [case], summary["configuration"], planner="v3")
            candidate = summarize_v3(v3)
            self.assertEqual(candidate["v3_paths"], {"DELEGATED": 3})
            self.assertEqual(candidate["v3_statuses"], {"FEASIBLE": 3})
            self.assertEqual(candidate["big_queries"], summary["big_queries"])
            compared = run.compare(summary, candidate)
            self.assertTrue(compared[full_key]["control"])
            self.assertEqual(run.evaluate_acceptance(compared)["tiers"]["P1"]["time_before_ms"], 1.0)
            changed = summarize_v3({**v3, "used_stock": {"2": 3}})
            self.assertIn("behavior-change", run.compare(summary, changed)["s3/frontier/1/1"]["review_reasons"])
            with self.assertRaisesRegex(ValueError, "missing V3"):
                summarize_v3({**v3, "v3_status": None})
            with self.assertRaisesRegex(ValueError, "expected tb-v3"):
                summarize_v3(ordinary)

    def test_v3_status_must_agree_with_plan_and_witness(self):
        row = {"feasible": False, "status": "missing", "v3_status": "PROVEN_INFEASIBLE"}
        self.assertEqual(run.classify(row, "feasible"), "invalid")
        self.assertEqual(run.classify(row, "infeasible"), "certified-shortage")
        self.assertEqual(run.classify({**row, "v3_status": "FEASIBLE"}, "unknown"), "invalid")
        self.assertEqual(run.classify({**row, "v3_status": "UNRESOLVED"}, "feasible"), "missed-known-feasible")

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
                (path / "suite.json").write_text(json.dumps({"schema": 3 if i else 2, "cases": [{"dataset": f"toy-{i}"}]}))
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
            stamp = binary.stat()
            binary.write_bytes(b"x" * stamp.st_size)
            os.utime(binary, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
            with self.assertRaisesRegex(ValueError, "invalid graph cache"):
                prepare()

    def test_projection_rebuilds_frozen_order_stock_tiers_and_full_gate(self):
        frozen, entries = profiles.load_selection(profiles.SELECTIONS["extended"])
        config = {"profile": "extended", "repeats": 3, "selection_sha256": profiles.digest_json(frozen),
                  "dataset_jvm_args": {n: [n] for n in entries}}
        source = {"configuration": config, "inputs": {}, "queries": {}, "big_queries": {}, "planner": "v3"}
        for name, entry in entries.items():
            fingerprint = {"awr": entry["awr_sha256"]}
            source["inputs"][name] = fingerprint
            for kind, stocks in (("queries", "stocks"), ("big_queries", "big_stocks")):
                for query in entry.get(kind, ()):
                    stock, target, amount = query["key"].split("/")
                    fingerprint.setdefault(stocks, {})[stock] = stock
                    row = {"tier": "P2", "family": name, "target_name": query["name"], "samples": 3,
                           "scale": None, "classification": {"solved": 3}, "budget_exhausted": 0,
                           "v3_paths": {"DAG": 3}, "v3_statuses": {"FEASIBLE": 3}, "scenarios": ["old"],
                           "metrics": {"plan_ms": {"median": 2}}, "cost_min": 10, "cost_max": 10}
                    if kind == "big_queries":
                        row.update(witness_ref=query.get("witness_ref"), exceeds_long_stock_items_min=0,
                                   exceeds_long_stock_items_max=0)
                    source[kind][f"{name}/{query['key']}"] = row
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / "summary.json"
            path.write_text(json.dumps(source, sort_keys=True), encoding="utf-8")
            run.project_reports(path, path, root / "reports")
            for profile in ("player", "optimization", "extended"):
                dest = root / "reports" / profile
                _, selected = profiles.load_selection(profiles.SELECTIONS[profile])
                expected, big = profiles.selection_metadata(selected)
                result = run.project_summary(source, profile)
                self.assertEqual(list(expected), list(result["queries"]))
                self.assertEqual(list(big), list(result["big_queries"]))
                self.assertEqual(result["v3_paths"], {"DAG": 3 * len(expected)})
                for k, meta in expected.items():
                    self.assertEqual(result["queries"][k]["tier"], meta["tier"])
                    self.assertEqual(result["queries"][k].get("scenarios", []), meta["scenarios"])
                for name, fingerprint in result["inputs"].items():
                    self.assertEqual(set(fingerprint["stocks"]),
                                     {q["key"].split("/")[0] for q in selected[name]["queries"]})
                comp = run.compare(result, result)
                self.assertEqual(json.loads((dest / "summary.json").read_text(encoding="utf-8")), result)
                self.assertEqual(json.loads((dest / "acceptance.json").read_text(encoding="utf-8")),
                                 run.evaluate_acceptance(comp))
                self.assertEqual((dest / "comparison.md").read_text(encoding="utf-8"), run.comparison_markdown(comp))
                with self.assertRaisesRegex(ValueError, "origins"):
                    run.compare(result, {**result, "projected_from": None})
            source["big_queries"].clear()
            path.write_text(json.dumps(source), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "big_queries"):
                run.read_extended(path)
            config["skip_big"] = True
            path.write_text(json.dumps(source), encoding="utf-8")
            partial = run.project_summary(run.read_extended(path), "optimization")
            self.assertFalse(partial["big_queries"])
            self.assertFalse(any("big_stocks" in f for f in partial["inputs"].values()))
            next(iter(source["queries"].values()))["samples"] = 1
            path.write_text(json.dumps(source), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "incomplete samples"):
                run.read_extended(path)

    def test_interleaved_order_and_partial_or_shared_gate(self):
        config = {"warmup": 1, "repeats": 3, "interleave": True}
        rows = [{"type": "warmup" if i < 0 else "query", "stock": "s", "target": target, "amount": 1,
                 "repeat": i, "pair_position": 1 + ((i + target - 1) % 2)}
                for i in range(-1, 3) for target in (1, 2)]
        keys = ["s/1/1", "s/2/1"]
        run.validate_pair_order(rows, keys, config, "v2")
        with self.assertRaisesRegex(ValueError, "pair order"):
            run.validate_pair_order(rows, keys, config, "v3")
        for row in rows:
            row["pair_position"] = 3 - row["pair_position"]
        run.validate_pair_order(rows, keys, config, "v3")
        sample = {"samples": 3, "tier": "P1", "classification": {"solved": 3}, "cost_min": 10, "cost_max": 10,
                  "budget_exhausted": 0, "metrics": {"plan_ms": {"median": 100}}}
        for mode in (config, {"skip_big": True}):
            summary = {"configuration": mode, "inputs": {}, "queries": {"test": sample}}
            comparison = run.compare(summary, summary)
            self.assertEqual(run.evaluate_acceptance(comparison)["verdict"], "REVIEW")
            if mode.get("interleave"):
                self.assertFalse(comparison["test"]["timing_comparable"])
            else:
                self.assertIn("--skip-big", run.comparison_markdown(comparison))
            comparison["test"]["cost_after"] = [11, 11]
            self.assertEqual(run.evaluate_acceptance(comparison)["verdict"], "FAIL")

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
        original = {"samples": 3, "tier": "P0", "classification": {"solved": 3}, "cost_min": 10, "cost_max": 10,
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

    def test_tiered_acceptance_requires_p0_gain_forbids_p0_p1_regression_allows_bounded_p2_slack(self):
        def make_summary(p0_ms, p1_ms, p2_ms, p0_alloc=1_000_000, p2_alloc=1_000_000, p2_cls=None):
            return {
                "configuration": {},
                "inputs": {},
                "queries": {
                    "q_p0": {"samples": 3, "tier": "P0", "classification": {"solved": 3},
                             "cost_min": 10, "cost_max": 10, "budget_exhausted": 0,
                             "metrics": {"plan_ms": {"median": p0_ms}, "allocated_bytes": {"median": p0_alloc}}},
                    "q_p1": {"samples": 3, "tier": "P1", "classification": {"solved": 3},
                             "cost_min": 10, "cost_max": 10, "budget_exhausted": 0,
                             "metrics": {"plan_ms": {"median": p1_ms}, "allocated_bytes": {"median": 1_000_000}}},
                    "q_p2": {"samples": 3, "tier": "P2", "classification": p2_cls or {"solved": 3},
                             "cost_min": 10, "cost_max": 10, "budget_exhausted": 0,
                             "metrics": {"plan_ms": {"median": p2_ms}, "allocated_bytes": {"median": p2_alloc}}},
                },
            }
        base = make_summary(100.0, 100.0, 100.0)
        # P0 gains -10%, P1 within noise (+1.5%), P2 bounded minor slack (+4% time, +2.5% alloc) -> PASS
        good = make_summary(90.0, 101.5, 104.0, p0_alloc=900_000, p2_alloc=1_025_000)
        acc_good = run.evaluate_acceptance(run.compare(base, good))
        self.assertEqual(acc_good["verdict"], "PASS")
        self.assertEqual(acc_good["tiers"]["P0"]["status"], "PASS")
        self.assertEqual(acc_good["tiers"]["P2"]["status"], "PASS")

        # Identical run -> NO_GAIN on P0 -> REVIEW
        same = make_summary(100.0, 100.0, 100.0)
        acc_same = run.evaluate_acceptance(run.compare(base, same))
        self.assertEqual(acc_same["verdict"], "REVIEW")
        self.assertEqual(acc_same["tiers"]["P0"]["status"], "NO_GAIN")

        # P0 regression beyond noise (+5%) -> FAIL
        bad_p0 = make_summary(105.0, 100.0, 100.0)
        acc_bad_p0 = run.evaluate_acceptance(run.compare(base, bad_p0))
        self.assertEqual(acc_bad_p0["verdict"], "FAIL")

        # P2 excessive regression (+10% > +8% item / +5% total) -> FAIL
        bad_p2 = make_summary(90.0, 100.0, 110.0)
        acc_bad_p2 = run.evaluate_acceptance(run.compare(base, bad_p2))
        self.assertEqual(acc_bad_p2["verdict"], "FAIL")

        # P2 correctness regression (solved drop) -> FAIL even with P0 gain
        bad_p2_cls = make_summary(80.0, 100.0, 100.0, p2_cls={"missed-known-feasible": 3})
        acc_bad_cls = run.evaluate_acceptance(run.compare(base, bad_p2_cls))
        self.assertEqual(acc_bad_cls["verdict"], "FAIL")


if __name__ == "__main__":
    unittest.main()
