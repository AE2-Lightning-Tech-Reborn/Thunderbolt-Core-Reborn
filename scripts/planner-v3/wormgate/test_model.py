#!/usr/bin/env python3
"""Check the strict importer and repeated physical execution independently of Java."""

import collections
import math
from pathlib import Path
import random
import struct
import tempfile
import unittest

import convert as converter
import witness


def importer(**registry):
    return converter.Converter({}, {"chemical": {}, "fluid": {}, **registry})


def reaction():
    return {
        "id": "test:reaction",
        "data": {
            "type": "mekanism:reaction",
            "item_input": {"item": "test:seed"},
            "chemical_input": {"chemical": "test:feed", "amount": 250},
            "fluid_input": {"fluid": "test:oil", "amount": 100},
            "item_output": {"id": "test:next"},
            "chemical_output": {"id": "test:gas", "amount": 150},
        },
    }


class ConverterChecks(unittest.TestCase):
    def test_positive_signed_long_quantities(self):
        for value in (1, 3.0, (1 << 63) - 1):
            self.assertEqual(int(value), converter.integer(value))
        for value in (
            True,
            False,
            0,
            -1,
            0.5,
            math.inf,
            math.nan,
            1 << 63,
            1 << 4096,
            "1",
        ):
            with self.subTest(value=repr(value)), self.assertRaises(
                converter.Unsupported
            ):
                converter.integer(value)
        with self.assertRaises(converter.Unsupported):
            converter.qty({"amount": 1, "count": 1})

    def test_reaction_preserves_all_physical_quantities(self):
        result = importer().recipe(reaction(), 17)[0]
        self.assertEqual(17, result["raw_index"])
        self.assertEqual(
            [
                ("chem:test:feed", 250),
                ("fluid:test:oil", 100),
                ("item:test:seed", 1),
            ],
            result["inputs"],
        )
        # Serialization order is deterministic and carries no AE2 primary declaration.
        self.assertEqual(
            [("chem:test:gas", 150), ("item:test:next", 1)], result["outputs"]
        )

    def test_components_chance_and_unknown_effects_are_excluded(self):
        for field, update in (
            ("item_input", {"nbt": "{}"}),
            ("item_output", {"components": {"test:value": 1}}),
            ("chemical_output", {"chance": 0.5}),
            (None, {"unrecognized_effect": True}),
        ):
            row = reaction()
            (row["data"] if field is None else row["data"][field]).update(update)
            with self.subTest(field=field), self.assertRaises(converter.Unsupported):
                importer().recipe(row, 0)

    def test_inactive_recipes_and_disabled_runtime_conditions_are_excluded(self):
        with self.assertRaises(converter.Unsupported):
            importer(active_recipe_ids=[]).recipe(reaction(), 0)
        row = reaction()
        row["data"]["neoforge:conditions"] = [
            {
                "type": "almostunified:conditional",
                "conditions_met": False,
            }
        ]
        c = importer()
        self.assertEqual([], c.convert([row]))
        self.assertEqual("disabled runtime condition", c.rejected[0]["reason"])

    def test_per_tick_consumption_requires_an_explicit_fixed_amount(self):
        row = {
            "id": "test:inject",
            "data": {
                "type": "mekanism:injecting",
                "item_input": {"item": "test:ore"},
                "chemical_input": {"chemical": "test:feed", "amount": 5},
                "output": {"id": "test:ingot"},
            },
        }
        for value in (None, True):
            row["data"]["per_tick_usage"] = value
            with self.subTest(value=value), self.assertRaises(converter.Unsupported):
                importer().recipe(row, 0)
        row["data"]["per_tick_usage"] = False
        self.assertEqual(
            5, dict(importer().recipe(row, 0)[0]["inputs"])["chem:test:feed"]
        )

    def test_alternative_tags_are_stable_and_unresolved_tags_are_excluded(self):
        c = importer()
        alternatives = [{"item": "test:b"}, {"item": "test:a"}]
        first = c.ingredient(alternatives)
        self.assertEqual(first, c.ingredient(list(reversed(alternatives))))
        self.assertEqual({"item:test:a", "item:test:b"}, c.virtual[first[0]])
        with self.assertRaises(converter.Unsupported):
            c.ingredient({"tag": "test:unknown"})

    def test_crafting_remainders_are_physical_outputs(self):
        c = importer(item_remainders={"test:filled": "test:empty"})
        row = {
            "id": "test:craft",
            "data": {
                "type": "minecraft:crafting_shaped",
                "pattern": ["AA"],
                "key": {"A": {"item": "test:filled"}},
                "result": {"id": "test:product"},
            },
        }
        result = c.recipe(row, 0)[0]
        self.assertEqual([("item:test:filled", 2)], result["inputs"])
        self.assertEqual(
            [("item:test:empty", 2), ("item:test:product", 1)], result["outputs"]
        )

    def test_binary_keeps_one_complete_physical_row_and_zero_cost_tag_rows(self):
        c = importer()
        row = c.recipe(reaction(), 0)[0]
        tag = {
            "id": "tag",
            "type": "tag_conversion",
            "inputs": [("item:test:next", 1)],
            "outputs": [("tag_item:test:union", 1)],
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "graph.bin"
            ids, real = converter.write_graph(path, [row, tag])
            with path.open("rb") as stream:

                def take(fmt):
                    return struct.unpack(fmt, stream.read(struct.calcsize(fmt)))

                self.assertEqual((-0x415752, 2, real, len(ids), 2), take(">iiiii"))
                rows = []
                for _ in range(2):
                    primary, amount, cost, extra = take(">iqii")
                    sides = [take(">iq") for _ in range(extra)]
                    inputs = [take(">iq") for _ in range(take(">i")[0])]
                    rows.append((primary, amount, cost, sides, inputs))
                self.assertEqual(b"", stream.read())
        self.assertEqual((ids["chem:test:gas"] - 1, 150, 1), rows[0][:3])
        self.assertEqual([(ids["item:test:next"] - 1, 1)], rows[0][3])
        self.assertEqual(0, rows[1][2])
        self.assertEqual(real, ids["tag_item:test:union"] - 1)

    def test_write_awr_v3_emits_valid_multi_output_and_tag_edges(self):
        c = importer()
        row = c.recipe(reaction(), 0)[0]
        tag_key, _ = c.ingredient([{"item": "test:seed"}, {"item": "test:alt"}])
        tag_user = {
            "id": "test:use_tag",
            "type": "minecraft:crafting_shapeless",
            "raw_index": 1,
            "inputs": [(tag_key, 2)],
            "outputs": [("item:test:out", 1)],
        }
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory) / "recipes-wormgate"
            info = converter.write_awr_v3(prefix, [row, tag_user], c.virtual)
            awr = prefix.with_suffix(".awr").read_bytes()
            self.assertEqual(b"AWR\x03", awr[:4])
            self.assertEqual(2, info["n_physical"])
            self.assertEqual(2, info["n_tag_edges"])
            self.assertEqual(info["n_real"] + 1, info["n_item"])
            names_lines = prefix.with_suffix(".names.tsv").read_text(encoding="utf-8").splitlines()
            self.assertTrue(names_lines[0].startswith("# handle\tresource\t"))
            self.assertEqual(info["n_real"] + 1, len(names_lines))


class WitnessChecks(unittest.TestCase):
    @staticmethod
    def naive(recipes, stock, steps, repeats):
        pool = collections.Counter(stock)
        for _ in range(repeats):
            for index, count in steps:
                row = recipes[index]
                if any(pool[key] < n * count for key, n in row["inputs"]):
                    return None
                for key, n in row["inputs"]:
                    pool[key] -= n * count
                for key, n in row["outputs"]:
                    pool[key] += n * count
        return pool

    def test_affine_replay_matches_independent_finite_execution(self):
        randomizer = random.Random(20261217)
        for sample in range(500):
            rows = [
                {
                    field: [
                        (key, randomizer.randint(1, 3))
                        for key in "ABC"
                        if randomizer.getrandbits(1)
                    ]
                    for field in ("inputs", "outputs")
                }
                for _ in range(3)
            ]
            stock = {key: randomizer.randrange(15) for key in "ABC"}
            steps = [(i, randomizer.randint(1, 2)) for i in range(3)]
            repeats = randomizer.randint(1, 6)
            expected = self.naive(rows, stock, steps, repeats)
            pool = collections.Counter(stock)
            if expected is None:
                with self.subTest(sample=sample), self.assertRaises(AssertionError):
                    witness.apply_block(rows, pool, steps, repeats)
            else:
                witness.apply_block(rows, pool, steps, repeats)
                self.assertEqual(expected, pool, f"sample={sample}")

    def test_a_billion_rounds_need_one_seed_and_every_unit_of_feed(self):
        rows = [
            {"inputs": [("U", 1), ("S", 2)], "outputs": [("V", 1), ("A", 150)]},
            {"inputs": [("V", 1), ("S", 3)], "outputs": [("U", 1), ("B", 200)]},
        ]
        repeats = 1_000_000_000
        stock = {"U": 1, "S": 5 * repeats}
        pool = collections.Counter(stock)
        witness.apply_block(rows, pool, [(0, 1), (1, 1)], repeats)
        self.assertEqual(
            {"U": 1, "V": 0, "S": 0, "A": 150 * repeats, "B": 200 * repeats}, pool
        )
        for insufficient in (
            {"U": 0, "S": 5 * repeats},
            {"U": 1, "S": 5 * repeats - 1},
        ):
            with self.assertRaises(AssertionError):
                witness.apply_block(
                    rows, collections.Counter(insufficient), [(0, 1), (1, 1)], repeats
                )

    def test_nonpositive_step_counts_and_repeats_are_rejected(self):
        rows = [{"inputs": [("A", 1)], "outputs": [("B", 1)]}]
        for value in (0, -1, True, 1.5):
            with self.subTest(value=value), self.assertRaises(ValueError):
                witness.apply_block(rows, collections.Counter(A=10), [(0, 1)], value)
            with self.subTest(value=value), self.assertRaises(ValueError):
                witness.profile(rows, [(0, value)])


if __name__ == "__main__":
    unittest.main()
