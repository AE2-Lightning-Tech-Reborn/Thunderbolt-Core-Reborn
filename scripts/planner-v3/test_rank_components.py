"""Offline ranking tests. NumPy is an optional experiment dependency."""
import csv
import importlib.util
from pathlib import Path
import tempfile
import unittest

if importlib.util.find_spec("numpy"):
    import rank_components as rank
    import rank_branches as branches
else:
    rank = None


@unittest.skipIf(rank is None, "offline ranking requires NumPy")
class RankComponentsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def write(self, name, rows):
        path = self.root / name
        with path.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, rows[0].keys())
            writer.writeheader()
            writer.writerows(rows)
        return path

    @staticmethod
    def order(pack, target, costs):
        return [dict.fromkeys(rank.FEATURES, "1") | dict(
            request=f"{pack}/stock/{target}/1", graph_id=f"{pack}/{target}", dataset=pack, graph_group="ordinary",
            budget="64", consumed_work="17", ms="1.2", method=method,
            status="none" if cost is None else "pass", cost="" if cost is None else str(cost))
                for method, cost in zip(("A", "B"), costs)]

    def test_entire_pack_including_old_versions_is_held_out(self):
        test = self.write("test.csv", self.order("one", 1, (1, None)) + self.order("two", 1, (None, 2)))
        other = self.write("training.csv", self.order("one", 2, (2, None)) + self.order("one", 3, (3, None)))
        report = rank.evaluate([test, other])
        self.assertEqual(1, report["folds"]["one"]["train"])
        self.assertEqual(3, report["folds"]["two"]["train"])
        self.assertEqual(2, report["test"])
        self.assertEqual([0, 0, 2, 2], report["scores"]["feasibility/constant"])
        self.assertEqual([2, 2], report["scores"]["cost/mlp"][2:])

    def test_ties_and_failures_do_not_leak_timing_or_ids_into_features(self):
        rows = self.order("one", 7, (0, 0)) + self.order("two", 8, (None, None))
        rows[-1].update(ms="990", consumed_work="64")
        self.assertEqual(rank.describe(rows[0]), rank.describe(rows[-1]))
        _, _, _, hit, cheap, *_ = rank.collect([self.write("ties.csv", rows)])
        self.assertEqual([[True, True], [False, False]], cheap.tolist())
        self.assertEqual(hit.tolist(), cheap.tolist())

    def test_malformed_or_unequal_screens_are_rejected(self):
        rows = self.order("one", 7, (1, 2))
        first = self.write("first.csv", rows)
        with self.assertRaisesRegex(ValueError, "duplicate request"):
            rank.collect([first, first])
        for bad in [dict(amount="2"), dict(budget="65"), dict(status="time_cutoff"), dict(roots=""),
                    dict(consumed_work="99"), dict(dataset="two")]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                rank.collect([self.write("broken.csv", [rows[0], rows[1] | bad])])
        with self.assertRaisesRegex(ValueError, "unmatched methods"):
            rank.collect([self.write("missing.csv", rows + self.order("two", 1, (1, 2))[:1])])
        with self.assertRaisesRegex(ValueError, "more than one"):
            rank.evaluate([first])

    def test_counterfactuals_preserve_control_and_bill_retries(self):
        before = []
        choices = []
        for pack, costs in [("one", (6, 2)), ("two", (1, None)), ("three", (None, 0))]:
            rows = self.order(pack, 1, costs)
            for i, row in enumerate(rows):
                row.update(method="WIDEN")
                if not i:
                    before.append(row.copy())
                choices.append(row | {"choices": "2", "branch": str(i), "features": " ".join([str(i)] + ["1"] * 20)})
        control = self.write("before.csv", before)
        samples = branches.read(self.write("choices.csv", choices), control)[64]
        report = branches.evaluate(samples, {}, [7])
        self.assertEqual(2, report["fixed"]["solved"])
        self.assertEqual(3, report["oracle"]["solved"])
        self.assertEqual(1, report["second"]["found"])
        self.assertEqual(1, report["second"]["cheaper"])
        self.assertEqual(-4, report["second"]["delta"])
        failed = report["second_on_failed"]
        self.assertEqual((3, 1, 4 * 17), (failed["solved"], failed["additional"], failed["work"]))
        self.assertNotIn("cheaper", failed)
        self.assertEqual(failed, report["second_on_none"])
        self.assertEqual(report["fixed"], report["second_on_cutoff"])
        self.assertEqual(6 * 17, report["mlp/cheapest"][7]["retry"]["work"])
        self.assertEqual(3 * 17, report["logistic/pass"][7]["first"]["work"])
        for model in ("logistic", "mlp"):
            gated = report[model + "/selective_wins"][7]
            self.assertEqual(17 * (3 + gated.get("additional", 0)), gated["work"])
            self.assertGreaterEqual(gated["solved"], report["fixed"]["solved"])
            self.assertNotIn("pricier", gated)
        self.assertEqual(1, branches.score(samples, {k: 1 for k in samples})["lost"])
        with self.assertRaisesRegex(ValueError, "duplicate"):
            branches.evaluate(samples, samples, [7])
        for update in ({"branch": "2"}, {"choices": "3"}, {"cost": "9"}, {"consumed_work": "0"},
                       {"features": "nan"}, {"status": "time_cutoff"}, {"budget": "32"}):
            with self.subTest(change=update), self.assertRaises(ValueError):
                branches.read(self.write("bad.csv", [choices[0] | update, *choices[1:]]), control)
        with self.assertRaisesRegex(ValueError, "incomplete"):
            branches.read(self.write("short.csv", choices[:-1]), control)
        with self.assertRaisesRegex(ValueError, "control"):
            branches.read(self.write("extra.csv", [v | {"budget": "32"} for v in choices]), control)

    def test_probe_instruments_copies_and_rejects_ambiguous_anchors(self):
        import probe_branches as probe
        original = probe.FRONTIER.read_bytes()
        probe.instrument(self.root, 4)
        self.assertEqual(original, probe.FRONTIER.read_bytes())
        self.assertIn("choices = Math.min(keep, 4)", (self.root / probe.FRONTIER.name).read_text())
        with self.assertRaises(ValueError):
            probe.replace_once("twice twice", "twice", "once")
        with self.assertRaises(ValueError):
            probe.instrument(self.root, 1)

    def test_pairwise_training_excludes_ties_but_scores_every_order(self):
        def pair(pack, target, costs):
            return [row | {"features": " ".join([str(i)] + ["1"] * 20)}
                    for i, row in enumerate(self.order(pack, target, costs))]

        orders = {"a": pair("one", 1, (6, 2)), "b": pair("two", 2, (1, 1)),
                  "c": pair("two", 3, (None, None)), "d": pair("two", 4, (None, 0))}
        report = branches.pairwise(orders, {}, [7])
        self.assertEqual((86, 4, 2), (report["features"], report["pairs"], report["informative"]))
        for model in ("logistic", "mlp"):
            result = report[model][7]
            self.assertEqual((3, 1, 8 * 17), tuple(result["retry"][k] for k in ("solved", "cheaper", "work")))
            self.assertEqual((3, 2, 6 * 17), tuple(result["failed"][k] for k in ("solved", "additional", "work")))
            self.assertNotIn("pricier", result["guarded"])
            self.assertNotIn("lost", result["guarded"])
        # Only the test pack has a decisive pair. The other pack's ties
        # provide no signal, so the model must keep the original first.
        tied = branches.pairwise({"a": orders["a"]}, {"b": orders["b"], "c": orders["c"]}, [7])
        self.assertEqual(branches.score({"a": orders["a"]}, {}), tied["mlp"][7]["first"])
        with self.assertRaisesRegex(ValueError, "duplicate"):
            branches.pairwise(orders, orders, [7])


if __name__ == "__main__":
    unittest.main()
