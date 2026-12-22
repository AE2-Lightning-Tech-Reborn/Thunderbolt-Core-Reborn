"""Project a GTO Expert runtime export into the planner's deterministic AWR v3 format."""
import argparse
from collections import Counter
import gzip
import hashlib
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from wormgate.convert import Unsupported, integer, merge, write_awr_v3


def project(row, tags):
    _, _, items, fluids, products, liquids = row
    inputs, outputs = [], []
    for amount, chance, keys in items + fluids:
        if chance == 0:
            continue
        if chance != 10000:
            raise Unsupported("random input")
        if not keys:
            raise Unsupported("empty ingredient")
        key = keys[0]
        if len(keys) > 1:
            members = tuple(sorted(set(keys)))
            key = "tag_gto:" + hashlib.sha256(json.dumps(members).encode()).hexdigest()
            tags[key] = members
        inputs.append((key, integer(amount)))
    for amount, chance, keys in products + liquids:
        if chance != 10000:
            continue
        if len(keys) != 1:
            raise Unsupported("ambiguous output")
        outputs.append((keys[0], integer(amount)))
    if not inputs or not outputs:
        raise Unsupported("no consumed input or guaranteed output")
    ins = tuple(merge(inputs))
    outs = dict(merge(outputs))
    if dict(ins) == outs:
        raise Unsupported("identity")
    primary = outputs[0][0]
    return ins, ((primary, outs.pop(primary)), *outs.items())


def convert(source, prefix):
    tags, recipes, skipped = {}, {}, Counter()
    with gzip.open(source, "rt", encoding="utf-8") as stream:
        header = json.loads(next(stream))
        if header["preset"] != "expert" or header["rules"] != "da91d41cae93ebd0":
            raise ValueError("expected the unmodified dev36 Expert preset")
        count = 0
        for count, line in enumerate(stream, 1):
            row = json.loads(line)
            try:
                ins, outs = project(row, tags)
            except Unsupported as exc:
                skipped[str(exc)] += 1
                continue
            if (ins, outs) in recipes:
                skipped["duplicate"] += 1
                continue
            recipes[ins, outs] = dict(inputs=ins, outputs=outs, type=row[1])
    if count != header["records"]:
        raise ValueError("runtime recipe count mismatch")
    if not any(r["type"] != "mc" for r in recipes.values()):
        raise ValueError("missing GT machine recipes")
    stats = write_awr_v3(prefix, [recipes[k] for k in sorted(recipes)], tags)
    stats["skipped"] = skipped
    return stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, nargs="?", default=Path("recipes/recipes-gto-expert.jsonl.gz"))
    parser.add_argument("--awr-out", type=Path, default=Path("recipes/recipes-gto-expert"))
    args = parser.parse_args()
    print(json.dumps(convert(args.source, args.awr_out), indent=2))
