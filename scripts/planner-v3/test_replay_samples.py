"""Check frozen inputs, per-request replay and policy-dependent shortage certificates."""
import argparse
from collections import Counter
import contextlib
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import compare_samples
import replay_samples as replay
import study_sample
import verify_independence as independence
import verify_sample_bounds as bounds
import verify_shortages as verify


class SamplesTest(unittest.TestCase):
    run_path = None

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.data = json.loads(replay.MANIFEST.read_text(encoding="utf-8"))

    def test_study_draws_disjoint_outputs_in_a_stable_order(self):
        pool = list(range(1, 1201))
        exclude = {1, 4, 7}
        groups = list(study_sample.cohorts("recipes-wormgate", pool, exclude))
        self.assertEqual(groups, list(study_sample.cohorts("recipes-wormgate", reversed(pool), exclude)))
        self.assertEqual([len(group) for _, group, _ in groups], [96, 96, 768, 96])
        self.assertEqual([amounts[1] for _, _, amounts in groups], [64, 64, 97, 127])
        seen = set(exclude)
        for _, handles, _ in groups:
            self.assertEqual(sorted(set(handles)), handles)
            self.assertTrue(seen.isdisjoint(handles))
            seen.update(handles)
        self.assertEqual(len(list(study_sample.cohorts("recipes-small", pool, exclude))), 3)
        with self.assertRaises(ValueError):
            list(study_sample.cohorts("recipes-small", range(50), exclude))

    def test_study_samples_side_products_but_excludes_tags_and_reference_targets(self):
        folder = self.root / "recipes-sample"
        folder.mkdir()
        source = folder / "config.json"
        graph = folder / "input.bin"
        # Two reserved outputs, 288 side outputs and one virtual tag.
        graph.write_bytes(struct.pack(">iiiii", -0x415752, 2, 290, 291, 1)
                          + struct.pack(">iqii", 0, 1, 1, 290)
                          + b"".join(struct.pack(">iq", k, 1) for k in range(1, 291)) + struct.pack(">i", 0))
        source.write_text(json.dumps(dict(dataset=folder.name, config="tb-v3", target_stock_policy="additional",
                                          input_path=str(graph), counts={"n_real": 290})), encoding="utf-8")
        (self.root / "recipes-sample.targets.tsv").write_text("# targets\n1\tfirst\n", encoding="utf-8")
        industrial = {"datasets": [{"dataset": folder.name, "queries": [{"key": "leaves/2/10"}]}]}
        orders = list(study_sample.prepare(source, self.root, self.root / "draw", industrial))
        self.assertEqual(len(orders), 3)
        self.assertEqual({h for _, _, q in orders for _, h, _ in q}, set(range(3, 291)))
        for path, output, queries in orders:
            cfg = json.loads(path.read_text(encoding="utf-8"))
            self.assertEqual(cfg["output_path"], str(output))
            self.assertEqual(len(queries), 576)
            self.assertEqual(cfg["output_anchors"], "all")
            self.assertEqual(cfg["jvm_arguments"], study_sample.jvm_arguments(262144))
            self.assertEqual(set(cfg["query_selection"]), {f"{s}/{h}/{n}" for s, h, n in queries})

    def test_budget_retry_only_selects_pending_rows_from_an_identical_draw(self):
        folder = self.root / "recipes-test"
        folder.mkdir()
        cfg = dict(dataset=folder.name, config="tb-v3", target_stock_policy="additional", output_anchors="all",
                   input_path="input.bin", stock_paths={"leaves": "stock.bin"}, counts={"n_real": 5},
                   query_selection=["leaves/3/1", "leaves/1/1", "leaves/2/1"])
        (folder / "config.json").write_text(json.dumps(cfg), encoding="utf-8")
        queries = [("leaves", h, 1) for h in (3, 1, 2)]
        row = dict(type="query", dataset=folder.name, config="tb-v3", stock="leaves", amount=1,
                   target_stock_policy="additional", target_stock=0, effective_amount=1, status="missing",
                   timeout=False, feasible=False, v3_path="CUTOFF", v3_status="UNRESOLVED", plan_ms=1,
                   diagnostics=dict(consumedSearchBudget=2, configuredSearchBudget=262144), v3_work=2)
        data = [dict(row, target=1, v3_status="PROVEN_INFEASIBLE"), dict(row, target=2), dict(row, target=3)]
        with contextlib.redirect_stdout(io.StringIO()):
            for budget in (262144, 16384):
                row["diagnostics"]["configuredSearchBudget"] = budget
                (self.root / "recipes-test.jsonl").write_text("".join(json.dumps(v) + "\n" for v in data))
                if budget == 262144:
                    self.assertEqual(study_sample.pending(queries, cfg, self.root), [queries[0], queries[2]])
                else:
                    with self.assertRaisesRegex(ValueError, "default-budget"):
                        study_sample.pending(queries, cfg, self.root)
        with self.assertRaisesRegex(ValueError, "inconsistent stock_paths"):
            study_sample.pending(queries, dict(cfg, stock_paths={}), self.root)
        with self.assertRaisesRegex(ValueError, "full baseline"):
            study_sample.pending(queries[:-1], cfg, self.root)

    def test_probe_admission_and_additional_demand(self):
        if self.run_path is None:
            self.skipTest("pass --run with a trusted AWR classpath for Java probe checks")
        cp = (self.run_path / "classpath.txt").read_text(encoding="utf-8").strip()
        sources = [Path(__file__).with_name(name + ".java") for name in ("ComponentProbe", "PartialSampleProbe")]
        subprocess.run(["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8",
                        "-cp", cp, "-d", str(self.root), *sources], check=True)
        java = ["java", "-Xmx512m", "-cp", str(self.root) + os.pathsep + cp]
        # Two unit batches in series, weighted 1 and 2. Three raw inputs
        # plus one existing product can deliver four total at cost nine.
        graph, stock, targets, config, output = (self.root / name for name in
                                                ("graph.bin", "stock", "targets", "config.json", "tiny.jsonl"))
        # An unrelated tag recipe must not turn this chain into a tag workload.
        graph.write_bytes(struct.pack(">iiiii", -0x415752, 2, 3, 4, 3) + b"".join(
            struct.pack(">iqiiiiq", i, 1, cost, 0, 1, i - 1, 1) for i, cost in [(1, 1), (2, 2), (3, 0)]))
        stock.write_text("1\t3\n3\t1\n")
        targets.write_text("3\tItem 3\t3,4\n")
        config.write_text(json.dumps(dict(dataset="tiny", stock_paths={"stock": str(stock)},
                                          input_path=str(graph), targets_path=str(targets), output_path=str(output),
                                          target_stock_policy="additional", output_anchors="all", config="tb-v3")))
        methods = ["DAG", "FRONTIER", "SUPPLY", "FRONTIER_SUPPLY"]
        for limit in (1, 65_536):
            cmd = [*java, "-Dbench.methods=" + "|".join(methods), "-Dbench.budgets=1,65536",
                   f"-Dbench.scanWork={limit}", replay.BENCH.removesuffix("AwrBench") + "ComponentProbe", config]
            rows = list(csv.DictReader(io.StringIO(subprocess.check_output(cmd, text=True))))
            self.assertEqual(len(rows), len(methods) * 4)
            for row in rows:
                rejected = limit == 1 and row["method"] == "DAG"
                expected = not rejected and row["request"].endswith("/3") and row["budget"] == "65536"
                self.assertEqual(row["graph_group"], "unindexed" if limit == 1 else "ordinary/small/single-route", row)
                self.assertEqual(row["status"] == "unsupported", rejected, row)
                self.assertEqual(row["status"] == "pass", expected, row)
                self.assertEqual(row["cost"], "9" if expected else "", row)
                self.assertLessEqual(int(row["consumed_work"]), int(row["budget"]))
        subprocess.run([*java, replay.PARTIAL, config], check=True)
        results = replay.partial_rows(output, {("stock", 3, n) for n in (3, 4)}, 262_144)
        self.assertEqual([results["stock", 3, n]["delivered"] for n in (3, 4)], [4, 4])
        self.assertEqual(replay.partial_summary(results)["full"], 1)
        full, short = (results["stock", 3, n] for n in (3, 4))
        self.assertEqual((full["first_status"], full["first_cost"]), ("FEASIBLE", 9))
        self.assertEqual(full["first_work"], full["work"])
        self.assertNotEqual(short["first_status"], "FEASIBLE")
        self.assertNotIn("first_cost", short)
        self.assertGreater(short["probes"], 1)
        self.assertLessEqual(short["first_work"], short["work"])

    def test_first_probe_is_compared_by_order_before_smaller_successful_probes(self):
        direct = dict(target_stock=4, effective_amount=10, feasible=True, cost=2**66,
                      v3_status="FEASIBLE", v3_path="FRONTIER", v3_work=22)
        missing = dict(direct, feasible=False, v3_status="UNRESOLVED", cost=0)
        full = dict(target_stock=4, delivered=10, probes=1, first_status="FEASIBLE", first_cost=2**66 + 1,
                    first_work=22, work=22, first_path="FRONTIER")
        reduced = dict(target_stock=4, delivered=9, probes=4, first_status="UNRESOLVED",
                       first_work=12, work=22, first_path="CUTOFF")
        result = bounds.compare_first({1: direct, 2: missing, 3: direct, 4: direct},
                                      {2: full, 1: reduced, 3: full, 4: dict(full, first_cost=1)})
        self.assertEqual((result["first_checked"], result["first_missed"], result["first_only"]), (4, 1, 1))
        self.assertEqual((result["first_costlier"], result["first_cheaper"]), (1, 1))
        self.assertEqual(result["first_status_changed"], 2)
        self.assertEqual(result["first_work_changed"], 1)
        self.assertEqual(result["first_path_changed"], 1)
        for bad in (dict(full, first_cost=True), dict(full, probes=2), dict(full, first_cost=-1),
                    dict(full, first_work=21), dict(full, target_stock=5), dict(full, first_path=""),
                    dict(reduced, first_cost=1), dict(reduced, first_work=23), dict(reduced, delivered=10), {}):
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, "first probe"):
                bounds.compare_first({1: direct}, {1: bad})
        with self.assertRaisesRegex(ValueError, "orders"):
            bounds.compare_first({1: direct}, {2: full})
        with self.assertRaisesRegex(ValueError, "partial results"):
            bounds.run(self.root, check_first=True)

    def test_all_frozen_samples_rebuild_with_their_own_digest(self):
        all_requests = set()
        for dataset, spec in self.data["inputs"].items():
            folder = self.root / dataset
            folder.mkdir()
            paths = {}
            for key in [*self.data["sample_stocks"], "input"]:
                path = folder / key
                path.write_bytes(key.encode())
                paths[key] = str(path)
                spec["sha256"][key] = hashlib.sha256(path.read_bytes()).hexdigest()
            config = dict(dataset=dataset, input_path=paths.pop("input"), stock_paths=paths)
            (folder / "config.json").write_text(json.dumps(config))
            for name in self.data["sample_amounts"]:
                if name == "nast" and dataset != "recipes-nast":
                    continue
                cfg, requests = replay.prepare(self.root, self.root / name, self.data, name, dataset, "v3")
                prepared = json.loads(cfg.read_text())
                self.assertEqual(prepared["config"], "tb-v3")
                self.assertGreater(prepared["counts"]["n_recipe"], 0)
                self.assertEqual(len(requests), 768)
                all_requests.update((dataset, *request) for request in requests)
            spec["extra_handles"].reverse()
            with self.assertRaisesRegex(ValueError, "target list"):
                replay.prepare(self.root, self.root / "wrong", self.data, "extra", dataset, "v2")
            Path(paths["leaves"]).write_bytes(b"different")
            with self.assertRaisesRegex(ValueError, "leaves"):
                replay.prepare(self.root, self.root / "changed", self.data, "extra", dataset, "v2")
        self.assertEqual(len(all_requests), 9984)

    def test_alternative_targets_are_disjoint_and_only_change_targets(self):
        def keys(data):
            return {(ds, h) for ds, spec in data["inputs"].items()
                    for field, handles in spec.items() if field.endswith("_handles") for h in handles}

        used = keys(replay.samples())
        for name, size in (("development", 832), ("validation", 832), ("audit", 704)):
            path = replay.MANIFEST.with_name(f"planner-v3-supply-{name}-20261221.json")
            data = replay.samples(path)
            selected = keys(data)
            self.assertEqual(len(selected), size)
            if name == "audit":
                for group in ("validation", "blind"):
                    self.assertNotIn(group + "_handles", data["inputs"]["recipes-vanilla"])
            self.assertTrue(used.isdisjoint(selected))
            used.update(selected)
            self.assertEqual(data["settings"], self.data["settings"])
            for ds, spec in data["inputs"].items():
                for field in ["input", *data["sample_stocks"]]:
                    self.assertEqual(spec["sha256"][field], self.data["inputs"][ds]["sha256"][field])
        broken = json.loads(path.read_text(encoding="utf-8"))
        del broken["recipes-vanilla"]
        subset = self.root / "subset.json"
        subset.write_text(json.dumps(broken))
        self.assertEqual(replay.samples(subset)["inputs"].keys(), broken.keys())
        group = broken["recipes-atm"]["extra"]
        group["handles"].reverse()
        bad = self.root / "broken.json"
        bad.write_text(json.dumps(broken))
        with self.assertRaisesRegex(ValueError, "mismatch"):
            replay.samples(bad)
        group["handles"][0] = 0
        bad.write_text(json.dumps(broken))
        with self.assertRaisesRegex(ValueError, "invalid"):
            replay.samples(bad)

    def test_comparison_rejects_an_unrecognized_or_changed_replay_adapter(self):
        original = self.data["adapter"]["sha256"]
        current = compare_samples.SUPPLY_ADAPTER_SHA256
        adapter = replay.MANIFEST.parents[2] / self.data["adapter"]["file"]
        lf = adapter.read_bytes().replace(b"\r\n", b"\n")
        self.assertEqual(hashlib.sha256(lf).hexdigest(), current)
        aliases = compare_samples.adapter_digests(self.data)
        for content in (lf, lf.replace(b"\n", b"\r\n")):
            self.assertEqual(aliases[hashlib.sha256(content).hexdigest()], current)
            self.assertNotIn(hashlib.sha256(content + b" ").hexdigest(), aliases)
        self.assertNotEqual(current, original)
        for i, pair in enumerate([("unrecognized",), (original, current), (current, original)]):
            def prepare(*args):
                cfg = self.root / "adapter.json"
                digest = next(digests)
                cfg.write_text(json.dumps({"sources": {"adapter_java": {"sha256": digest}, "tb_source_tree": {}}}))
                return cfg, set()

            digests = iter(pair)
            (self.root / "classpath.txt").write_text("stub")
            with patch.object(compare_samples, "prepare", side_effect=prepare), \
                    patch.object(compare_samples.subprocess, "run"), patch.object(compare_samples, "verify", return_value={}), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaisesRegex(ValueError, "adapter"):
                compare_samples.run(self.root, self.root, "v3", self.root / f"out{i}")

    def test_holdout_is_disjoint_reproducible_and_keeps_only_real_produced_items(self):
        dataset = "recipes-atm"
        spec = self.data["inputs"][dataset]
        folder = self.root / dataset
        folder.mkdir()
        targets = folder / "targets.tsv"
        targets.write_text("# handle\tname\n1\tA\n2\tB\n")
        graph = folder / "normalized.bin"
        stocks = {}
        for name in self.data["sample_stocks"]:
            path = folder / name
            path.write_bytes(b"")
            spec["sha256"][name] = hashlib.sha256(b"").hexdigest()
            stocks[name] = str(path)
        cfg = dict(dataset=dataset, targets_path=str(targets), input_path=str(graph), stock_paths=stocks)
        (folder / "config.json").write_text(json.dumps(cfg))
        spec["counts"]["n_real"] = 600
        # Output handles 1..500 are real. The last two are synthetic tags.
        graph.write_bytes(struct.pack(">iiiii", -0x415752, 2, 600, 602, 502) + b"".join(
            struct.pack(">iqiii", i, 1, 1, 0, 0) for i in [*range(500), 600, 601]))
        spec["sha256"]["input"] = hashlib.sha256(graph.read_bytes()).hexdigest()
        original = json.dumps(self.data)
        draw = compare_samples.holdout(self.root, self.data, dataset)
        self.assertEqual(draw, compare_samples.holdout(self.root, self.data, dataset))
        self.assertEqual(json.dumps(self.data), original)
        self.assertEqual(list(draw["inputs"]), [dataset])
        self.assertEqual(set(draw["sample_amounts"]), {"extra", "validation", "blind"})
        seen = {1, 2}
        for name in draw["sample_amounts"]:
            seen.update(spec[name + "_handles"])
        for name in draw["sample_amounts"]:
            _, _, requests, _ = replay.sample_inputs(self.root, draw, name, dataset)
            selected = {h for _, h, _ in requests}
            self.assertEqual(len(selected), 64)
            self.assertFalse(seen & selected)
            self.assertTrue(selected <= set(range(1, 501)))
            seen.update(selected)
        targets.write_text("".join(f"{h}\tA\n" for h in range(1, 501)))
        with self.assertRaisesRegex(ValueError, "too few"):
            compare_samples.holdout(self.root, self.data, dataset)
        spec["sha256"]["input"] = "changed"
        with self.assertRaisesRegex(ValueError, "differs"):
            compare_samples.holdout(self.root, self.data, dataset)

    def test_order_validation_rejects_wrong_engine_duplicates_and_bad_replay(self):
        output = self.root / "pack.jsonl"
        row = dict(type="query", dataset="pack", config="tb-v3", stock="none", target=1, amount=7,
                   target_stock_policy="additional", target_stock=1, effective_amount=8, status="ok",
                   timeout=False, feasible=True, v3_path="STOCK", v3_status="FEASIBLE", plan_ms=1,
                   diagnostics=dict(consumedSearchBudget=2, configuredSearchBudget=16), v3_work=2,
                   replay="pass", stock_within_inventory=True, balance_ok=True, cost_consistent=True,
                   firings_valid=True, cost=2)

        def check(*rows):
            output.write_text("".join(json.dumps(r) + "\n" for r in rows))
            with contextlib.redirect_stdout(io.StringIO()):
                replay.verify(output, {("none", 1, 7)}, "v3", 16)

        check(row)
        for bad in ((), (row, row), (dict(row, config="tb-v2"),), (dict(row, effective_amount=7),),
                    (dict(row, v3_work=3),),
                    (dict(row, diagnostics=dict(consumedSearchBudget=2, configuredSearchBudget=1)),),
                    (dict(row, diagnostics=dict(consumedSearchBudget=2, configuredSearchBudget=17)),),
                    (dict(row, replay="failed"),), (dict(row, v3_status="UNRESOLVED"),),
                    (dict(row, status="missing", feasible=False, v3_status="unknown"),),
                    (dict(row, plan_ms=float("nan")),), (dict(row, stock_within_inventory=False),)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                check(*bad)

    def test_guarded_comparison_checks_order_identity_and_every_result_field(self):
        first, second = self.root / "before", self.root / "after"
        row = dict(type="query", dataset="pack", stock="none", target=3, amount=4,
                   target_stock_policy="additional", target_stock=0, config="tb-v3",
                   status="ok", feasible=True, cost=3, firings=[[2, 3]], missing={}, used_stock={},
                   v3_status="FEASIBLE", v3_path="FIXED")

        def write(path, *rows):
            path.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")

        write(first, {"dataset": "pack"}, dict(row, warmup=True), row)
        write(second, {"type": "config"}, dict(row, plan_ms=2))
        independence.check_results(first, second)
        for field in independence.RESULT_FIELDS:
            write(second, dict(row, **{field: None}))
            with self.assertRaisesRegex(AssertionError, field):
                independence.check_results(first, second)
        write(second, dict(row, target_stock=1))
        with self.assertRaisesRegex(AssertionError, "orders differ"):
            independence.check_results(first, second)
        write(second, row, row)
        with self.assertRaises(ValueError):
            independence.check_results(first, second)

    def test_partial_baseline_must_use_the_same_engine_budget_and_targets(self):
        before = self.root / "previous" / "pack"
        after = self.root / "current" / "pack"
        settings = dict(dataset="pack", config="tb-v3", output_anchors="all",
                        target_stock_policy="additional", jvm_arguments=["-Xss16m"])
        for folder in (before, after):
            folder.mkdir(parents=True)
            (folder / "config.json").write_text(json.dumps(settings))
            (folder / "targets.tsv").write_text("1\tItem 1\t10\n")
        replay.check_baseline(before.parent, after / "config.json")
        for change in (dict(config="tb-v2"), dict(target_stock_policy="available"),
                       dict(jvm_arguments=[]), dict(output_anchors="first")):
            (before / "config.json").write_text(json.dumps(dict(settings, **change)))
            with self.subTest(change=change), self.assertRaises(ValueError):
                replay.check_baseline(before.parent, after / "config.json")
        (before / "config.json").write_text(json.dumps(settings))
        (before / "targets.tsv").write_text("1\tItem 1\t11\n")
        with self.assertRaisesRegex(ValueError, "requests"):
            replay.check_baseline(before.parent, after / "config.json")

    def test_comparison_excludes_lost_and_new_plans_from_cost_and_keeps_repeats(self):
        plan = dict(target_stock=3, feasible=True, cost=3, plan_ms=1, allocated_bytes=10, firings=[[1, 3]])
        missing = dict(plan, feasible=False, cost=42, firings=[])
        before = {1: plan, 2: plan, 3: missing}
        after = {1: dict(plan, cost=2, v3_path="PRICED"), 2: dict(missing, v3_path="CUTOFF"),
                 3: dict(plan, cost=100, v3_path="SUPPLY", plan_ms=10)}
        repeat = {**after, 1: dict(after[1], firings=[[2, 2]])}
        result = compare_samples.compare(before, after, repeat, before)
        self.assertEqual((result["lost"], result["gained"], result["common"]), (1, 1, 1))
        self.assertEqual((result["cost_before"], result["cost_after"], result["cheaper"]), (3, 2, 1))
        self.assertEqual(result["gain_paths"], {"SUPPLY": 1})
        self.assertEqual(result["repeat_changes"]["candidate"]["firings"], 1)
        self.assertEqual(result["timing"]["B"]["mean_total_ms"], 12)
        self.assertEqual(result["timing"]["B"]["p95_ms"], 10)
        self.assertEqual(result["timing"]["A"]["mean_allocated_bytes"], 30)
        outcomes = result["timing_by_outcome"]
        self.assertEqual(set(outcomes), {"common", "gained", "lost"})
        self.assertEqual(outcomes["common"]["A"]["mean_total_ms"], 1)
        self.assertEqual(outcomes["gained"]["B"]["mean_total_ms"], 10)
        self.assertEqual(outcomes["lost"]["B"]["samples"], 2)
        unchanged = compare_samples.compare(before, before, before, before)["timing_by_outcome"]
        self.assertEqual(set(unchanged), {"common", "neither"})
        self.assertEqual(unchanged["neither"]["B"]["samples"], 2)
        for bad in ({}, {**after, 1: dict(after[1], target_stock=2)}):
            with self.assertRaises(ValueError):
                compare_samples.compare(before, after, bad, before)

    def test_partial_credits_only_extra_units_and_compares_individual_orders(self):
        output = self.root / "pack.jsonl"
        row = dict(dataset="pack", stock="random20", target=1, amount=10, target_stock=7,
                   delivered=7, work=200, probes=5, replays=2)
        other = dict(row, target=2, delivered=17, probes=1, replays=1)
        keys = {("random20", t, 10) for t in (1, 2)}

        def read(*rows):
            output.write_text("".join(json.dumps(r) + "\n" for r in rows))
            return replay.partial_rows(output, keys, 200)

        previous = read(row, other)
        summary = replay.partial_summary(previous)
        self.assertEqual(summary["additional"], 1)
        self.assertEqual(summary["full"], 1)
        current = read(dict(other, delivered=16), dict(row, delivered=17))
        summary = replay.partial_summary(current, previous)
        self.assertEqual(summary["additional"], 2)
        self.assertEqual((summary["increased"], summary["decreased"]), (1, 1))
        with self.assertRaisesRegex(ValueError, "stock changed"):
            replay.partial_summary(read(dict(row, target_stock=8, delivered=8), other), previous)
        for bad in (dict(work=201), dict(delivered=18), dict(delivered=-1), dict(delivered=0), dict(delivered=6),
                    dict(replays=0), dict(replays=6), dict(amount=11), dict(dataset="other"),
                    dict(work=True), dict(delivered=1.5)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                read(dict(row, **bad), other)
        with self.assertRaisesRegex(ValueError, "incomplete"):
            read(row)
        with self.assertRaises(ValueError):
            read(row, row, other)


class ConditionalCertificateTest(unittest.TestCase):
    # Stock includes one gate. 1 board -> 1 gate -> 2 boards is excluded only
    # in conditional mode. The 2 boards -> 1 gate neutral route stays available.
    routes = [([(0, 1)], [(1, 1)]), ([(1, 1)], [(0, 2), (2, 4)]), ([(0, 2)], [(1, 1)])]
    entry = dict(graph="sha", via=[2], branches=[{"1": 1, "2": 2}, {"1": 1}])

    def test_independent_bounds_round_net_batches_and_preserve_initial_stock(self):
        stock = Counter({0: 10, 1: 1})
        routes = [([(0, 3)], [(1, 3)])]
        self.assertEqual(bounds.upper_bound(routes, stock, 1, {0: 1, 1: 1}), 10)
        # The extra route changes the net target by two, not four. Its presence
        # breaks the multiple-of-three restriction, even if never selected.
        routes.append(([(0, 2), (1, 1), (1, 1)], [(1, 2), (1, 2)]))
        self.assertEqual(bounds.upper_bound(routes, stock, 1, {0: 1, 1: 1}), 11)
        for prices in ({0: 1}, {0: 1, 1: 0}, {1: 1}, {0: 1, 1: True}, {0: 1, 1: 1, 2: -1}):
            with self.assertRaises(ValueError):
                bounds.upper_bound(routes, stock, 1, prices)

    def test_unique_producers_round_whole_batches_and_include_all_outputs(self):
        pack = ([(0, 2), (0, 1)], [(1, 2), (1, 1)])
        finish = ([(1, 3), (4, 1)], [(2, 3)])
        unlimited = ([], [(4, 1)])
        stock = Counter({0: 10, 1: 2, 2: 7})
        recipes = {1: [pack], 2: [finish], 4: [unlimited]}
        self.assertEqual(bounds.batch_limits(recipes, stock, {2}), {2: 16})
        recipes[1].append(([], [(3, 1), (1, 1)]))
        self.assertEqual(bounds.batch_limits(recipes, stock, {2}), {})
        # A circular bill without a bounded feed gives no bound at all.
        recipes[1] = [([(2, 2)], [(1, 2)])]
        self.assertEqual(bounds.batch_limits(recipes, stock, {2}), {})

    def test_independent_bounds_keep_unverified_requests_open_and_catch_overproduction(self):
        routes = {1: [([(0, 3)], [(1, 3)])]}
        stocks = {"s": Counter({0: 10, 1: 1})}
        key = ("s", 2, 10)
        row = dict(target_stock=1, effective_amount=11, v3_status="UNRESOLVED")
        cert = {"s/2": {"1": 1, "2": 1}}

        def check(status, proofs, delivered=10):
            quantities = {key: dict(target_stock=1, delivered=delivered)}
            return bounds.classify(routes, stocks, {key: dict(row, v3_status=status)}, proofs, quantities)

        self.assertEqual(check("UNRESOLVED", {}), {"open": 1})
        self.assertEqual(check("PROVEN_INFEASIBLE", {}), {"uncertified_proof": 1})
        self.assertEqual(check("UNRESOLVED", cert),
                         {"conservation": 1, "unresolved_certified_short": 1, "partial_at_bound": 1})
        with self.assertRaisesRegex(AssertionError, "executable order"):
            check("FEASIBLE", cert)
        with self.assertRaisesRegex(AssertionError, "partial plan"):
            check("UNRESOLVED", cert, 11)

    def test_batch_reachability_keeps_startup_stock_and_side_outputs_separate(self):
        joint = ([(0, 2)], [(1, 1), (2, 3)])
        layer = ([(2, 3)], [(3, 1)])
        cycle = ([(3, 1)], [(2, 3)])
        graph = {1: [joint], 2: [joint, cycle], 3: [layer]}
        for stock in (Counter(), Counter({0: 1}), Counter({1: 3}), Counter({2: 1})):
            batch = verify.reachable_targets(graph, stock, [0, 1, 2, 3])
            produced = {k for _, outputs in batch for k, _ in outputs}
            self.assertNotIn(0, produced)
            self.assertEqual(3 in produced, bool(stock[0] or stock[2]))
            self.assertEqual(1 in produced, bool(stock[0]))
            self.assertEqual(len({id(route) for route in batch}), len(batch))
            for target in range(4):
                individual = verify.reachable(graph, stock, target)
                self.assertEqual(target in produced,
                                 any(k == target for _, outs in individual for k, _ in outs))

    def test_every_branch_has_to_bound_the_order_including_side_outputs(self):
        def bound(routes=self.routes, amount=3, entry=self.entry):
            return verify.conditional_bound(routes, Counter({1: 1}), 0, amount, entry)

        self.assertEqual(bound(), 2)
        for changes in (dict(amount=2), dict(routes=self.routes[1:]),
                        dict(routes=self.routes + self.routes[:1]),
                        dict(routes=self.routes + [([], [(0, 1)])]),
                        dict(entry=dict(self.entry, branches=[{"1": 1}])),
                        dict(entry=dict(self.entry, branches=[{"1": 1, "2": 2, "3": 1}, {"1": 1}])),
                        dict(entry=dict(self.entry, branches=[{"1": 1, "2": 2}, {"1": 1, "2": 3}]))):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                bound(**changes)

    def test_gain_cycle_is_unresolved_by_default(self):
        key = "pack/none/1/3"
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()):
            root = Path(tmp)
            folder = root / "pack"
            folder.mkdir()
            stock = folder / "stock"
            stock.write_text("2\t1\n")
            output = folder / "pack.jsonl"
            row = dict(type="query", status="missing", dataset="pack", stock="none",
                       target=1, amount=3, effective_amount=3)
            output.write_text(json.dumps(row) + "\n")
            cfg = dict(output_path=str(output), stock_paths={"none": str(stock)}, input_path="graph",
                       target_stock_policy="additional")
            (folder / "config.json").write_text(json.dumps(cfg))
            graph = {0: [self.routes[1]], 1: [self.routes[0], self.routes[2]]}
            with patch.object(verify, "read_recipes", return_value=(graph, "sha")):
                self.assertEqual(verify.check(root, {key: self.entry}, False)[key], "unresolved")
                self.assertEqual(verify.check(root, {key: self.entry}, False, True)[key],
                                 "conditional_non_growing")
                with self.assertRaisesRegex(ValueError, "graph mismatch"):
                    verify.check(root, {key: dict(self.entry, graph="wrong")}, False, True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, add_help=False)
    parser.add_argument("--run", type=Path, default=os.getenv("PLANNER_STRESS_RUN"),
                        help="trusted planner-stress run with classpath.txt (default PLANNER_STRESS_RUN)")
    options, remaining = parser.parse_known_args()
    SamplesTest.run_path = options.run
    unittest.main(argv=[sys.argv[0], *remaining])
