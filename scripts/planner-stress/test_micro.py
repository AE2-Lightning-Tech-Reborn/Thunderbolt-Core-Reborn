#!/usr/bin/env python3
"""Unit tests for the unified micro-benchmark aggregator and tiered acceptance gate."""
import sys
import json
from pathlib import Path
import tempfile
import unittest

sys.dont_write_bytecode = True
import run_micro


class MicroBenchChecks(unittest.TestCase):
    def test_comparison_writes_standard_and_legacy_reports_with_gate_details(self):
        rows = [{"scenario": "chain8-stock-first", "probes": 1, "ns": 5000.0, "bytes": 4000.0}]
        baseline = run_micro.summarize_micro(rows, {})
        comparison = run_micro.compare_micro(baseline, baseline)
        with tempfile.TemporaryDirectory() as temporary:
            out = Path(temporary)
            run_micro.write_comparison(out, comparison)
            self.assertEqual((out / "comparison.json").read_bytes(), (out / "micro-comparison.json").read_bytes())
            self.assertEqual((out / "comparison.md").read_bytes(), (out / "micro-comparison.md").read_bytes())
            acceptance = json.loads((out / "acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual(acceptance["verdict"], "REVIEW")
            self.assertEqual(acceptance["tiers"]["P0"]["status"], "NO_GAIN")
            self.assertEqual(acceptance["review_items"], comparison["review_items"])
            self.assertEqual(acceptance["policy"], run_micro.DEFAULT_MICRO_POLICY)

    def test_quick_results_require_matching_mode_and_cannot_pass_formal_gate(self):
        rows = [{"scenario": "chain8-stock-first", "probes": 1, "ns": 5000.0, "bytes": 4000.0}]
        quick = run_micro.summarize_micro(rows, {"quick": True})
        faster = run_micro.summarize_micro([{**rows[0], "ns": 4000}], {"quick": True})
        self.assertEqual(run_micro.compare_micro(quick, faster)["verdict"], "REVIEW")
        with self.assertRaisesRegex(ValueError, "quick"):
            run_micro.compare_micro(run_micro.summarize_micro(rows, {}), faster)

    def test_summarize_and_tiered_comparison(self):
        base_rows = [
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 5000.0, "bytes": 4000.0},
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 5100.0, "bytes": 4000.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1000.0, "bytes": 512.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1000.0, "bytes": 512.0},
        ]
        base = run_micro.summarize_micro(base_rows, {})
        self.assertEqual(base["scenarios"]["diamond-shared-batch-first"]["tier"], "P0")
        self.assertEqual(base["scenarios"]["midstock-chain256-probe"]["tier"], "P1")

        # P0 gains -10%, P1 within noise -> PASS
        good_rows = [
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 4500.0, "bytes": 3600.0},
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 4500.0, "bytes": 3600.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1020.0, "bytes": 512.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1020.0, "bytes": 512.0},
        ]
        comp_good = run_micro.compare_micro(base, run_micro.summarize_micro(good_rows, {}))
        self.assertEqual(comp_good["verdict"], "PASS")

        # P0 unchanged -> NO_GAIN -> REVIEW
        comp_same = run_micro.compare_micro(base, base)
        self.assertEqual(comp_same["verdict"], "REVIEW")
        self.assertEqual(comp_same["tiers"]["P0"]["status"], "NO_GAIN")

        # P0 regresses +6% -> FAIL
        bad_rows = [
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 5400.0, "bytes": 4000.0},
            {"scenario": "diamond-shared-batch-first", "probes": 1, "ns": 5400.0, "bytes": 4000.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1000.0, "bytes": 512.0},
            {"scenario": "midstock-chain256-probe", "probes": 1, "ns": 1000.0, "bytes": 512.0},
        ]
        comp_bad = run_micro.compare_micro(base, run_micro.summarize_micro(bad_rows, {}))
        self.assertEqual(comp_bad["verdict"], "FAIL")


if __name__ == "__main__":
    unittest.main()
