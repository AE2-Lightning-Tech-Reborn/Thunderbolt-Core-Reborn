#!/usr/bin/env python3
"""Check performance aggregation against fixed independent sample values."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
import performance


class PerformanceChecks(unittest.TestCase):
    def fixture(self, directory, allocation=True):
        summary = {"configuration": {}, "inputs": {"toy": "sha"}, "queries": {}}
        rows = [{"type": "warmup", "plan_ms": 99999}]
        for scale in (1, 3):
            key = f"toy/stock/{scale}/1"
            metrics = {"plan_ms": {"median": 2 * scale, "p95": 3 * scale},
                       "consumedSearchBudget": {"median": 5 * scale, "p95": 5 * scale}}
            if allocation:
                metrics["allocated_bytes"] = {"median": 100 * scale, "p95": 110 * scale}
            summary["queries"][key] = {"samples": 3, "family": "toy", "scale": scale, "budget_exhausted": scale,
                                        "classification": {"solved": 3}, "cost_min": 7, "cost_max": 7, "metrics": metrics}
            for sample in range(3):
                row = {"type": "query", "dataset": "toy", "stock": "stock", "target": scale, "amount": 1,
                       "target_name": "toy", "diagnostics": {"graphCompileNanos": (sample + 1) * scale * 1_000_000,
                                                               "reachablePatterns": 123 * scale}}
                if allocation:
                    row["allocated_bytes"] = (90 + 10 * sample) * scale
                rows.append(row)
        (directory / "summary.json").write_text(json.dumps(summary), encoding="utf-8")
        (directory / "toy.tb-v2.jsonl").write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
        return summary

    def test_growth_phase_medians_and_rankings_exclude_warmups(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            self.fixture(directory)
            report = performance.analyze(directory)
            self.assertEqual(report["growth"]["toy"], {"time_s3_over_s1": 3, "allocation_s3_over_s1": 3})
            self.assertEqual(report["queries"]["toy/stock/3/1"]["phase_median_ms"]["graph_compile_ms"], 6)
            self.assertEqual(report["queries"]["toy/stock/3/1"]["planning_structure"]["reachablePatterns"],
                             {"median": 369, "min": 369, "max": 369})
            self.assertEqual(report["slowest_queries"][0], "toy/stock/3/1")
            self.assertEqual(report["largest_allocations"][0], "toy/stock/3/1")
            self.assertIn("S3 ms / MiB", performance.render(report))

    def test_extreme_scale_is_rendered_and_compared_with_first_available_scale(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            summary = self.fixture(directory)
            summary["queries"]["toy/stock/3/1"]["scale"] = 4
            (directory / "summary.json").write_text(json.dumps(summary), encoding="utf-8")
            report = performance.analyze(directory)
            self.assertEqual(report["growth"]["toy"], {"time_s4_over_s1": 3, "allocation_s4_over_s1": 3})
            self.assertIn("S4 ms / MiB", performance.render(report))

    def test_optimization_selection_does_not_report_scale_growth(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            summary = self.fixture(directory)
            for profile in ("optimization", "extended", "player"):
                summary["configuration"]["profile"] = profile
                (directory / "summary.json").write_text(json.dumps(summary), encoding="utf-8")
                report = performance.analyze(directory)
                self.assertEqual(report["growth"], {})
                self.assertIn("different requests", performance.render(report))

    def test_unavailable_allocation_is_retained_as_unavailable(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            self.fixture(directory, allocation=False)
            report = performance.analyze(directory)
            self.assertIsNone(report["aggregates"]["toy/s1"]["sum_query_median_allocated_bytes"])
            self.assertIsNone(report["growth"]["toy"]["allocation_s3_over_s1"])
            self.assertEqual(report["largest_allocations"], [])

    def test_missing_raw_sample_rejects_report(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            self.fixture(directory)
            path = directory / "toy.tb-v2.jsonl"
            path.write_text("\n".join(path.read_text().splitlines()[:-1]), encoding="utf-8")
            with self.assertRaises(ValueError):
                performance.analyze(directory)

    def test_big_queries_are_reported_separately_with_replay_timing(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            summary = self.fixture(directory)
            big_key = "toy/exact-frontier/9/9223372036854775809"
            summary["big_queries"] = {big_key: {
                "dataset": "toy", "family": "toy", "scale": 3, "stock": "exact-frontier", "target": 9,
                "amount": "9223372036854775809", "target_name": "quantum-computer", "witness_ref": "frontier/9/1",
                "classification": {"unverified": 3}, "samples": 3, "verified_samples": 0, "executable_samples": 0,
                "cost_min": None, "cost_max": None, "witness_cost": "999",
                "exceeds_long_stock_items_min": None, "exceeds_long_stock_items_max": None,
                "metrics": {"plan_ms": {"median": 2400.0, "p95": 2500.0},
                            "allocated_bytes": {"median": 2 * 1024**3, "p95": 2 * 1024**3},
                            "replay_ms": {"median": 0.0, "p95": 0.0}},
            }}
            (directory / "summary.json").write_text(json.dumps(summary), encoding="utf-8")
            big_rows = [{"type": "query", "dataset": "toy", "stock": "exact-frontier", "target": 9,
                         "amount": "9223372036854775809", "target_name": "quantum-computer",
                         "allocated_bytes": 2 * 1024**3, "plan_ms": 2400.0, "replay_ms": 0.0}
                        for _ in range(3)]
            (directory / "toy.tb-v2-big.jsonl").write_text("\n".join(json.dumps(r) for r in big_rows), encoding="utf-8")
            report = performance.analyze(directory)
            self.assertEqual(report["aggregates"]["toy/s3"]["queries"], 1)
            self.assertEqual(report["big_queries"][big_key]["replay_ms"]["median"], 0.0)
            rendered = performance.render(report)
            self.assertIn("Big-number exact queries", rendered)
            self.assertIn(big_key, rendered)


if __name__ == "__main__":
    unittest.main()
