"""Regression tests for offline sampling validation and graph-separated training."""
import contextlib
import csv
import importlib.util
import io
import json
import math
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    result = importlib.util.module_from_spec(spec)
    sys.modules[name] = result
    spec.loader.exec_module(result)
    return result


profile = module("solver_profile")
screen = module("screen")
independence = module("verify_independence")
oracles = module("run_oracles")


class SolverToolsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def test_oracle_launch_preserves_limits_and_arguments(self):
        for suite, args in (("execution", ["IDENTITY"]), ("tag", ["WIDE"]), ("quantity", ["emit", "0", "8"])):
            with self.subTest(suite=suite), patch("subprocess.run") as launch:
                launch.return_value.stdout = b"output"
                flags = ["-Doracle.failOnMiss=true"]
                self.assertEqual(oracles.launch("java", {}, "cp", suite, flags, args), b"output")
                command = launch.call_args.args[0]
                self.assertEqual(command[-len(args):], args)
                self.assertIn(flags[0], command)
                self.assertIn("-Xmx512m", command)
                self.assertEqual("-XX:ActiveProcessorCount=1" in command, suite == "quantity")
                self.assertTrue(launch.call_args.kwargs["check"])

    def test_independence_keeps_guard_and_rejects_wrong_request_or_failed_replay(self):
        (self.root / "classpath.txt").write_text("cp")
        folder = self.root / "graph"
        folder.mkdir()
        config = {"config": "tb-v3", "jvm_arguments": ["-Xmx6g"], "query_selection": ["s/1/2"]}
        (folder / "config.json").write_text(json.dumps(config))
        row = {"stock": "s", "target": 1, "amount": 2, "status": "ok", "feasible": True, "v3_path": "DAG",
               "replay": "pass", "stock_within_inventory": True, "balance_ok": True, "cost_consistent": True}

        def launch(command, check):
            self.assertTrue(check)
            if command[0] == "javac":
                self.assertEqual(Path(command[-1]).read_text(encoding="utf-8").count("unexpected V2 entry:"), 8)
                return
            self.assertIn("-Dreject.v2=true", command)
            self.assertIn("-Xmx6g", command)
            self.assertEqual(command[-3:-1], ["--workers", "4"])
            command[-1].with_suffix(".jsonl").write_text(json.dumps({"query_count_per_pass": 1}) + "\n" + json.dumps(row))

        with patch("subprocess.run", side_effect=launch), contextlib.redirect_stdout(io.StringIO()):
            independence.verify(self.root, 4)
            row["replay"] = "invalid_plan"
            with self.assertRaises(AssertionError):
                independence.verify(self.root, 4)
            row.update(replay="pass", target=2)
            with self.assertRaisesRegex(AssertionError, "unexpected request"):
                independence.verify(self.root, 4)
        with self.assertRaises(ValueError):
            independence.verify(self.root, 0)

    def write(self, rows):
        path = self.root / "observations.csv"
        with path.open("w", newline="") as target:
            output = csv.DictWriter(target, list(rows[0]))
            output.writeheader()
            output.writerows(rows)
        return path

    @staticmethod
    def numeric(graph="generated-a/0", model="model", budget=1024):
        return [dict(graph_id=graph, model_id=model, request=graph + "/1", dataset="generated-a",
                     family="ORDINARY_COST", group="ORDINARY_COST.small.tall", mode="COST",
                     patterns="2", variables="2", rows="3", budget=str(budget), method=method,
                     status="vector", work="10", first_vector_work="8", optimal="true",
                     exhausted="true", incomplete="false", cost="4") for method in profile.METHODS]

    @staticmethod
    def component(request="r", budget=1024, method="A", status="pass", cost=3):
        return dict(request=request, budget=str(budget), method=method, status=status,
                    cost=str(cost) if status == "pass" else "", ms="1", consumed_work="4",
                    allocated_bytes="10")

    def test_largest_checkpoint_is_selected_after_validation(self):
        rows = self.numeric(budget=1024) + self.numeric(budget=4096)
        runs = next(iter(profile.load(self.write(rows)).values()))
        self.assertTrue(all(row["budget"] == "4096" for row in runs.values()))

    def test_duplicate_numeric_observations_are_rejected(self):
        rows = self.numeric()
        with self.assertRaisesRegex(ValueError, "duplicate"):
            profile.load(self.write(rows + rows[:1]))

    def test_incomplete_numeric_methods_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            profile.load(self.write(self.numeric()[:-1]))

    def test_mismatched_numeric_checkpoints_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "different work checkpoints"):
            profile.load(self.write(self.numeric() + self.numeric(budget=4096)[:1]))

    def test_inconsistent_numeric_features_are_rejected(self):
        rows = self.numeric()
        rows[0]["rows"] = "4"
        with self.assertRaisesRegex(ValueError, "features"):
            profile.load(self.write(rows))

    def test_impossible_work_accounting_is_rejected(self):
        for name, value in (("work", "1025"), ("first_vector_work", "11"), ("budget", "0")):
            with self.subTest(name=name):
                rows = self.numeric()
                rows[0][name] = value
                with self.assertRaisesRegex(ValueError, "work accounting"):
                    profile.load(self.write(rows))

    def test_invalid_numeric_status_and_boolean_are_rejected(self):
        for name, value in (("status", "impossible"), ("optimal", "yes")):
            rows = self.numeric()
            rows[0][name] = value
            with self.assertRaises(ValueError):
                profile.load(self.write(rows))

    def test_numeric_infeasibility_is_a_useful_terminal_event(self):
        row = self.numeric()[0]
        row.update(status="numeric_infeasible", first_vector_work="-1", optimal="false")
        self.assertEqual(10, profile.event(row, "feasible"))
        self.assertEqual(10, profile.event(row, "optimal"))

    def test_censored_hard_models_remain_in_the_sample(self):
        rows = self.numeric()
        for row in rows:
            row.update(status="cutoff", first_vector_work="-1", optimal="false", exhausted="false")
        episodes = profile.episodes(profile.load(self.write(rows)), "feasible", 0)
        self.assertEqual(1, len(episodes))
        self.assertEqual(65536, profile.simulated_work(episodes[0], (1.,) * 6))

    def test_equal_graph_weights_survive_multiple_models_and_requests(self):
        rows = self.numeric("generated-a/0", "m1") + self.numeric("generated-a/0", "m2")
        rows += self.numeric("generated-a/1", "m3")
        episodes = profile.episodes(profile.load(self.write(rows)), "feasible", 0)
        weights = {}
        for episode in episodes:
            weights[episode.graph] = weights.get(episode.graph, 0) + episode.weight
        self.assertEqual({"generated-a/0": 1, "generated-a/1": 1}, weights)

    def test_simulation_uses_the_requested_runtime_quantum(self):
        rows = self.numeric()
        model = profile.load(self.write(rows))
        self.assertEqual(256, profile.episodes(model, "feasible", 0)[0].quantum)
        self.assertEqual(1024, profile.episodes(model, "feasible", 0, 1024)[0].quantum)
        with self.assertRaisesRegex(ValueError, "positive"):
            profile.train(self.write(rows), self.root / "profile.properties", self.root / "audit.json",
                          "generated-", 0)

    def test_training_validation_and_external_graphs_are_disjoint(self):
        rows = sum((self.numeric("generated-a/" + str(i)) for i in range(8)), [])
        rows += self.numeric("real-pack/0")
        properties, audit = self.root / "profile.properties", self.root / "audit.json"
        with contextlib.redirect_stdout(io.StringIO()):
            profile.train(self.write(rows), properties, audit, "generated-")
        result = json.loads(audit.read_text())
        training, validation, external = (set(result[key + "_graphs"])
                                          for key in ("training", "validation", "external"))
        self.assertFalse(training & validation or training & external or validation & external)
        self.assertEqual({"real-pack/0"}, external)
        self.assertTrue(all(not profile.held_out(graph) for graph in training))
        self.assertTrue(all(profile.held_out(graph) for graph in validation))
        self.assertEqual({}, result["fitted"])

    def test_a_completed_competitor_does_not_take_more_service(self):
        episode = profile.Episode((math.inf, 50, math.inf, math.inf, math.inf, math.inf),
                                  (1, 100, 1, 1, 1, 1), 1, 16, "graph")
        self.assertEqual(55, profile.simulated_work(episode, (1.,) * 6))

    def run_screen(self, rows):
        with contextlib.redirect_stdout(io.StringIO()):
            return screen.screen(self.write(rows))

    def test_component_complementarity_counts_ties_and_unique_solutions(self):
        rows = [self.component(method="A"), self.component(method="B"),
                self.component(request="s", method="A", status="none"),
                self.component(request="s", method="B", cost=7)]
        result = self.run_screen(rows)[1024]
        self.assertEqual(2, result["union"])
        self.assertEqual(1, result["methods"]["B"]["unique"])
        self.assertEqual(2, result["methods"]["B"]["cheapest"])
        self.assertEqual(1, result["additional_after_failure"]["A"]["B"])

    def test_component_duplicate_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "duplicate"):
            self.run_screen([self.component()] * 2)

    def test_component_summary_splits_success_and_complementarity_by_graph_features(self):
        rows = [self.component(request="a", method="A"),
                self.component(request="a", method="B", status="none"),
                self.component(request="b", method="A", status="none"),
                self.component(request="b", method="B", cost=7)]
        for row in rows:
            row["dataset"] = "real-a" if row["request"] == "a" else "real-b"
            row["group"] = "small.tall" if row["request"] == "a" else "wide.short"
            row["graph_group"] = "ordinary/small" if row["request"] == "a" else "co-product/wide"
        report = self.run_screen(rows)[1024]
        self.assertEqual(1, report["by_dataset"]["real-a"]["union"])
        self.assertEqual(1, report["by_dataset"]["real-b"]["union"])
        self.assertEqual(1, report["by_graph_group"]["ordinary/small"]["methods"]["A"]["successes"])
        self.assertEqual(1, report["by_graph_group"]["co-product/wide"]["methods"]["B"]["successes"])

    def test_component_checkpoints_must_cover_the_same_requests(self):
        with self.assertRaisesRegex(ValueError, "different requests"):
            self.run_screen([self.component(), self.component(request="s", budget=4096)])

    def test_component_methods_must_cover_the_same_requests(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            self.run_screen([self.component(), self.component(method="B"), self.component(request="s")])

    def test_component_invalid_status_and_measurements_are_rejected(self):
        for name, value in (("status", "invalid"), ("ms", "nan"), ("ms", "-1"),
                            ("consumed_work", "1025"), ("cost", "-1")):
            with self.subTest(name=name):
                row = self.component()
                row[name] = value
                with self.assertRaises(ValueError):
                    self.run_screen([row])

    def test_legacy_component_csv_still_has_its_default_checkpoint(self):
        row = self.component()
        del row["budget"]
        self.assertEqual(1, self.run_screen([row])[1000000]["union"])


if __name__ == "__main__":
    unittest.main()
