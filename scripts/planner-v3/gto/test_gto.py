import gzip
import json
from pathlib import Path
import tempfile
import unittest

from convert import convert, project, Unsupported


class ExpertProjection(unittest.TestCase):
    def test_deterministic_material_balance(self):
        tags = {}
        row = ["id", "gt", [[1, 0, ["tool"]], [2, 10000, ["b", "a"]]],
               [[25, 10000, ["water"]]], [[2, 10000, ["z"]], [1, 7500, ["rare"]]],
               [[1, 10000, ["gas"]], [2, 10000, ["gas"]]]]
        inputs, outputs = project(row, tags)
        tag, = tags
        self.assertEqual(tags[tag], ("a", "b"))
        self.assertEqual(dict(inputs), {tag: 2, "water": 25})
        self.assertEqual(outputs, (("z", 2), ("gas", 3)))
        row[2][0][1] = 5000
        with self.assertRaisesRegex(Unsupported, "random input"):
            project(row, {})

    def test_order_and_duplicates_do_not_change_awr(self):
        a = ["a", "gt", [[1, 10000, ["item:g:a"]]], [], [[2, 10000, ["item:g:b"]]], []]
        b = ["b", "gt", a[4], [], [[1, 10000, ["item:g:c"]]], []]
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "data.jsonl.gz"

            def digest(rows, preset="expert"):
                header = dict(preset=preset, rules="da91d41cae93ebd0", records=len(rows))
                with gzip.open(source, "wt", encoding="utf-8") as stream:
                    for record in [header, *rows]:
                        stream.write(json.dumps(record) + "\n")
                return convert(source, Path(tmp) / "out")["awr_sha256"]

            self.assertEqual(digest([a, b]), digest([b, a, b]))
            with self.assertRaisesRegex(ValueError, "Expert preset"):
                digest([a], "normal")


if __name__ == "__main__":
    unittest.main()
