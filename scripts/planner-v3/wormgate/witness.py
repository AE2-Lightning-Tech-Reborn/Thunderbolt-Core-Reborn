#!/usr/bin/env python3
"""Generate external inventory and an independently checked physical execution witness."""

import argparse
import collections
import json
import pathlib
import math

R = "item:create:refined_radiance"
CYCLE_IDS = [
    "kubejs:reaction/mekanism/shining_refined_radiance",
    "kubejs:reaction/mekanism/excited_refined_radiance",
    "kubejs:reaction/mekanism/refined_radiance",
]
GASES = {
    "chem:kubejs:lightless_gas": 150,
    "chem:kubejs:unstable_sunlight": 150,
    "chem:kubejs:light_energy_liquid": 200,
}


def profile(recipes, steps):
    need = collections.Counter()
    net = collections.Counter()
    for ri, n in steps:
        if type(n) is not int or n <= 0:
            raise ValueError("step counts must be positive integers")
        r = recipes[ri]
        for k, a in r["inputs"]:
            need[k] = max(need[k], a * n - net[k])
            net[k] -= a * n
        for k, a in r["outputs"]:
            net[k] += a * n
    return (need, net)


def apply_block(recipes, pool, steps, repeats):
    # At each input prefix availability is affine in the iteration number.
    # Its smaller endpoint proves availability for every repeated execution.
    if type(repeats) is not int or repeats <= 0:
        raise ValueError("block repetitions must be positive integers")
    need, net = profile(recipes, steps)
    for k, n in need.items():
        required = n + max(0, -net[k] * (repeats - 1))
        if pool[k] < required:
            raise AssertionError(
                ("prefix shortage", k, pool[k], required, steps, repeats)
            )
    for k, n in net.items():
        pool[k] += n * repeats
    if any((n < 0 for n in pool.values())):
        raise AssertionError("negative inventory")


class Witness:

    def __init__(self, model):
        self.m = model
        self.recipes = model["recipes"]
        self.pool = collections.Counter()
        self.stock = collections.Counter()
        self.blocks = []
        self.stack = []
        self.index = {r["id"]: i for i, r in enumerate(self.recipes)}
        self.cycle = [(self.index[k], 1) for k in CYCLE_IDS]
        self.cycle_need, self.cycle_net = profile(self.recipes, self.cycle)
        producers = collections.defaultdict(list)
        for i, r in enumerate(self.recipes):
            for k, n in r["outputs"]:
                producers[k].append(i)
        # These are explicit test inventory boundaries, independent of a player's inventory.
        self.boundaries = {
            k
            for k in model["materials"]
            if not k.startswith("tag_")
            and (not producers[k])
            and (":flowing_" not in k)
            and (not k.startswith("item:chipped:"))
            and (not k.endswith(("_seeds", "_paxel", "_horse_armor")))
            and (k != "item:minecraft:barrier")
        }
        self.boundaries |= {
            "chem:mekanismelements:nitrogen",
            "chem:mekanism_extras:polonium-208",
            "chem:kubejs:curium",
            "item:minecraft:raw_iron",
            "item:minecraft:sweet_berries",
            "fluid:minecraft:water",
            "fluid:minecraft:lava",
            "fluid:mekanismelements:compressed_air",
            "item:minecraft:sand",
        }
        self.boundaries -= {"fluid:exdeorum:witch_water"}
        self.levels = {k: 0 for k in self.boundaries}
        self.selected = {}
        for _ in range(len(self.recipes) + 1):
            changed = False
            for i, r in enumerate(self.recipes):
                if any((k not in self.levels for k, n in r["inputs"])):
                    continue
                d = 1 + max((self.levels[k] for k, n in r["inputs"]))
                for k, n in r["outputs"]:
                    if d < self.levels.get(k, math.inf):
                        self.levels[k] = d
                        self.selected[k] = i
                        changed = True
            if not changed:
                break
        self.selected[R] = self.index["kubejs:sequenced_assembly/refined_radiance"]
        self.selected["item:minecraft:glowstone_dust"] = self.index[
            "mysticalagriculture:essence/minecraft/glowstone_dust"
        ]
        for tag in (k for k in model["materials"] if k.startswith("tag_fluid:")):
            edge = next(
                (
                    i
                    for i in producers[tag]
                    if self.recipes[i]["inputs"] == [["fluid:minecraft:water", 1]]
                ),
                None,
            )
            if edge is not None:
                self.selected[tag] = edge
        assert (
            model["target"] in self.levels
        ), "target unreachable under explicit external boundaries"

    def execute(self, steps, repeats=1):
        apply_block(self.recipes, self.pool, steps, repeats)
        self.blocks.append({"steps": steps, "repeat": repeats})

    def prepare(self, requirements):
        reserved = collections.Counter()
        for k, n in requirements:
            if not n:
                continue
            self.ensure(k, n)
            self.pool[k] -= n
            reserved[k] += n
        self.pool.update(reserved)

    def ensure(self, key, amount):
        if self.pool[key] >= amount:
            return
        missing = amount - self.pool[key]
        if key in self.boundaries:
            self.stock[key] += missing
            self.pool[key] += missing
            return
        if key in self.stack:
            raise AssertionError(("recursive witness", self.stack, key))
        self.stack.append(key)
        if key in GASES:
            n = (missing + GASES[key] - 1) // GASES[key]
            self.prepare(
                (
                    (k, a + max(0, -self.cycle_net[k] * (n - 1)))
                    for k, a in sorted(self.cycle_need.items())
                )
            )
            self.execute(self.cycle, n)
        else:
            ri = self.selected[key]
            r = self.recipes[ri]
            out = dict(r["outputs"])[key]
            n = (missing + out - 1) // out
            self.prepare(((k, a * n) for k, a in r["inputs"]))
            self.execute([(ri, n)])
        self.stack.pop()
        assert self.pool[key] >= amount, (key, amount, self.pool[key])

    def build(self, amount):
        if type(amount) is not int or amount <= 0:
            raise ValueError("target amount must be a positive integer")
        self.ensure(R, 1)
        self.ensure(self.m["target"], amount)
        replay = collections.Counter(self.stock)
        for b in self.blocks:
            apply_block(self.recipes, replay, b["steps"], b["repeat"])
        assert replay == self.pool
        assert replay[self.m["target"]] >= amount
        assert not any(
            (
                k in self.stock
                for k in (
                    R,
                    *GASES,
                    "item:kubejs:shining_refined_radiance",
                    "item:kubejs:excited_refined_radiance",
                )
            )
        )
        counts = collections.Counter()
        for b in self.blocks:
            for ri, n in b["steps"]:
                counts[ri] += n * b["repeat"]
        assert counts[self.index["kubejs:sequenced_assembly/refined_radiance"]] == 1
        assert self.stock["item:mysticalagriculture:glowstone_essence"] >= 8
        return {
            "target": self.m["target"],
            "amount": amount,
            "stock": dict(sorted(self.stock.items())),
            "blocks": self.blocks,
            "firings": dict(sorted(counts.items())),
            "final_inventory": dict(
                sorted(((k, n) for k, n in self.pool.items() if n))
            ),
            "replay": "pass",
        }


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--model", type=pathlib.Path, required=True)
    p.add_argument("--out", type=pathlib.Path, required=True)
    p.add_argument("--amounts", default="1,1000,10000,1000000")
    a = p.parse_args()
    m = json.loads(a.model.read_text())
    a.out.mkdir(exist_ok=True, parents=True)
    for amount in map(int, a.amounts.split(",")):
        w = Witness(m).build(amount)
        (a.out / f"witness-{amount}.json").write_text(json.dumps(w, indent=2) + "\n")
        (a.out / f"stock-{amount}.tsv").write_text(
            "".join((f"{m['materials'][k]}\t{n}\t{k}\n" for k, n in w["stock"].items()))
        )
        (a.out / f"target-{amount}.tsv").write_text(
            f"{m['materials'][m['target']]}\tinfinite_control_circuit\t{amount}\n"
        )
        print(
            amount,
            "replay",
            w["replay"],
            "boundary",
            len(w["stock"]),
            "firings",
            len(w["firings"]),
            "executions",
            sum(
                (
                    n
                    for i, n in w["firings"].items()
                    if m["recipes"][i]["type"] != "tag_conversion"
                )
            ),
            "cycle",
            w["firings"][
                next((i for i, r in enumerate(m["recipes"]) if r["id"] == CYCLE_IDS[0]))
            ],
        )


if __name__ == "__main__":
    main()
