#!/usr/bin/env python3
"""Deterministic, witnessed AWR v3 workloads for planner optimization."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass, field
import hashlib
import json
from pathlib import Path
import random

VERSION = 1
FAMILIES = ("layered", "batch-frontier", "tag-contention", "byproduct-mesh",
            "feedback-rings", "exact-cover")


@dataclass
class Recipe:
    name: str
    output: str
    amount: int
    inputs: dict[str, int]
    sides: dict[str, int] = field(default_factory=dict)
    cost: int = 1


@dataclass
class Workload:
    name: str
    family: str
    scale: int
    seed: int
    amount: int
    recipes: list[Recipe] = field(default_factory=list)
    # A block repeats an ordered list of (recipe name, consecutive firing count).
    blocks: list[tuple[int, list[tuple[str, int]]]] = field(default_factory=list)
    tags: set[str] = field(default_factory=set)
    extra_stock: dict[str, int] = field(default_factory=dict)
    potential: dict[str, int] = field(default_factory=dict)
    target: str = "target"

    def add(self, output, amount, inputs, sides=None, cost=1, name=None):
        name = name or f"r{len(self.recipes)}"
        self.recipes.append(Recipe(name, output, amount, dict(inputs), dict(sides or {}), cost))
        return name


def compose(required, net, next_required, next_net):
    for key in required.keys() | net.keys() | next_required.keys():
        required[key] = max(required.get(key, 0), next_required.get(key, 0) - net.get(key, 0))
    net.update(next_net)


def witness_summary(workload):
    """Exact prefix requirement of the supplied order, using unbounded integers.

    A repeated block has a constant net vector. Its worst prefix is in the first
    iteration for nonnegative net, and the last iteration for negative net.
    Inputs of a consecutive firing block are reserved before its outputs appear.
    """
    by_name = {r.name: r for r in workload.recipes}
    required, net, cost = Counter(), Counter(), 0
    for repeat, steps in workload.blocks:
        if repeat <= 0:
            raise ValueError("nonpositive block repetition")
        need, change = Counter(), Counter()
        for name, count in steps:
            if count <= 0:
                raise ValueError("nonpositive witness firing")
            recipe = by_name[name]
            inputs = {key: value * count for key, value in recipe.inputs.items()}
            delta = Counter({recipe.output: recipe.amount * count})
            delta.update({key: value * count for key, value in recipe.sides.items()})
            delta.subtract(inputs)
            compose(need, change, inputs, delta)
            cost += repeat * count * recipe.cost
        block_need = {key: value + max(0, -(repeat - 1) * change[key])
                      for key, value in need.items()}
        compose(required, net, block_need, {key: value * repeat for key, value in change.items()})
    if net[workload.target] < workload.amount:
        raise ValueError(f"{workload.name}: witness does not produce the target")
    return {key: value for key, value in required.items() if value > 0}, cost


def dag_witness(workload, selected):
    """Expand a chosen acyclic policy; independent of the production planner."""
    by_name = {r.name: r for r in workload.recipes}
    order, active, done = [], set(), set()

    def visit(key):
        if key in done or key not in selected:
            return
        if key in active:
            raise ValueError("cyclic witness policy")
        active.add(key)
        recipe = by_name[selected[key]]
        for ingredient in recipe.inputs:
            visit(ingredient)
        active.remove(key)
        done.add(key)
        order.append(key)

    visit(workload.target)
    demand = Counter({workload.target: workload.amount})
    counts = {}
    # Demand aggregation precedes rounding so shared suppliers are paid once.
    for key in reversed(order):
        recipe = by_name[selected[key]]
        count = (demand[key] + recipe.amount - 1) // recipe.amount
        counts[key] = count
        demand.update({item: value * count for item, value in recipe.inputs.items()})
    workload.blocks = [(1, [(selected[key], counts[key]) for key in order if counts[key]])]


def layered(scale, seed):
    width, depth, routes = ((8, 6, 4), (16, 12, 6), (32, 20, 8))[scale - 1]
    w = Workload("", "layered", scale, seed, (17, 65, 257)[scale - 1])
    rng, selected = random.Random(seed), {}
    previous = [f"raw/{i}" for i in range(width)]
    w.potential.update({key: 1 for key in previous})
    for level in range(depth):
        current = [f"layer/{level}/{i}" for i in range(width)]
        for i, key in enumerate(current):
            w.potential[key] = 2 ** (level + 1)
            for route in range(routes):
                batch = (1, 3, 5, 7, 11, 13, 17, 19)[route]
                left, right = previous[(i + route) % width], previous[(i + route + 1) % width]
                selected_name = w.add(key, batch, {left: batch, right: batch}, cost=1 + rng.randrange(7))
                if route == 0:
                    selected[key] = selected_name
        previous = current
    selected[w.target] = w.add(w.target, 1, {key: 1 for key in previous})
    w.potential[w.target] = width * 2 ** depth
    dag_witness(w, selected)
    return w


def batch_frontier(scale, seed):
    routes, amount = ((24, 257), (96, 1021), (256, 4093))[scale - 1]
    w = Workload("", "batch-frontier", scale, seed, amount)
    rng = random.Random(seed)
    batches = [1] + rng.sample(range(7, 7 + 3 * routes), routes - 1)
    for batch in batches:
        w.add(w.target, batch, {"raw": batch}, cost=max(1, batch // 5 + rng.randrange(11)))
    # Always executable; DP independently supplies the actual optimum below.
    large = w.recipes[-1]
    count, remainder = divmod(amount, large.amount)
    steps = [(large.name, count)] if count else []
    if remainder:
        steps.append((w.recipes[0].name, remainder))
    w.blocks = [(1, steps)]
    w.potential = {"raw": 1, w.target: 1}
    return w


def tag_contention(scale, seed):
    width = (8, 24, 64)[scale - 1]
    w = Workload("", "tag-contention", scale, seed, (7, 31, 127)[scale - 1])
    selected = {}
    for i in range(width):
        tag, part = f"tag/{i}", f"part/{i}"
        w.tags.add(tag)
        w.potential[tag], w.potential[part] = 1, 2
        for offset in range(4):
            raw = f"raw/{(i + offset) % width}"
            edge = w.add(tag, 1, {raw: 1}, cost=0)
            if offset == 1:
                selected[tag] = edge
            w.potential[raw] = 1
        # The tag's first member competes with this mandatory sibling demand.
        selected[part] = w.add(part, 1, {tag: 1, f"raw/{i}": 1}, cost=3)
        for batch in (3, 5, 7):
            w.add(part, batch, {tag: batch, f"raw/{(i + batch) % width}": batch}, cost=batch)
    selected[w.target] = w.add(w.target, 1, {f"part/{i}": 1 for i in range(width)})
    w.potential[w.target] = 2 * width
    dag_witness(w, selected)
    return w


def byproduct_mesh(scale, seed):
    width, depth = ((8, 3), (24, 6), (64, 10))[scale - 1]
    w = Workload("", "byproduct-mesh", scale, seed, (11, 47, 191)[scale - 1])
    selected = {}
    for i in range(width):
        raw = f"raw/{i}"
        w.potential[raw] = 1
        previous = raw
        for level in range(depth):
            key = f"feed/{level}/{i}"
            selected[key] = w.add(key, 1, {previous: 1})
            w.add(key, 5, {previous: 5}, cost=2)
            w.potential[key] = 1
            previous = key
        main, side = f"main/{i}", f"side/{(i + 1) % width}"
        w.potential[main] = w.potential[side] = 1
        selected[main] = w.add(main, 1, {previous: 2}, {side: 1}, cost=3)
        w.add(main, 7, {previous: 14}, {side: 7}, cost=8)
        w.add(main, 5, {previous: 5}, cost=2)
        w.add(side, 3, {raw: 6}, cost=7)
        # Stocked main products compete with firing them to supply sibling sides.
        w.extra_stock[main] = w.amount // 3
    # Deliberately request the side first: a valid plan must still schedule its supplier.
    inputs = {f"side/{i}": 1 for i in range(width)}
    inputs.update({f"main/{i}": 1 for i in range(width)})
    target = w.add(w.target, 1, inputs)
    selected[w.target] = target
    # Construct an explicit co-production order; the side demands are paid by the mains.
    w.blocks = [(1, [(selected[f"feed/{level}/{i}"], 2 * w.amount)
                      for level in range(depth) for i in range(width)]
                   + [(selected[f"main/{i}"], w.amount) for i in range(width)]
                   + [(target, w.amount)])]
    w.potential[w.target] = 2 * width
    return w


def feedback_rings(scale, seed):
    rings, states = ((4, 4), (12, 16), (32, 32))[scale - 1]
    w = Workload("", "feedback-rings", scale, seed, (13, 53, 211)[scale - 1])
    for ring in range(rings):
        steps = []
        raw, product = f"raw/{ring % 3}", f"product/{ring}"
        w.potential[raw] = w.potential[product] = 1
        for state in range(states):
            current, following = f"state/{ring}/{state}", f"state/{ring}/{(state + 1) % states}"
            w.potential[current] = 0
            if state == 0:
                route = w.add(product, 1, {current: 1, raw: 1}, {following: 1}, cost=2)
                w.add(product, 7, {current: 1, raw: 7}, {following: 1}, cost=8)
            else:
                route = w.add(following, 1, {current: 1})
                # Reverse alternatives enlarge the SCC without creating material.
                w.add(current, 1, {following: 1}, cost=3)
            steps.append((route, 1))
        w.blocks.append((w.amount, steps))
    target = w.add(w.target, 1, {f"product/{i}": 1 for i in range(rings)})
    w.blocks.append((1, [(target, w.amount)]))
    w.potential[w.target] = rings
    return w


def exact_cover(scale, seed):
    groups, decoys = ((6, 24), (12, 96), (24, 384))[scale - 1]
    w = Workload("", "exact-cover", scale, seed, 1)
    rng, count = random.Random(seed), 3 * groups
    sets = set()
    while len(sets) < decoys:
        # Every decoy shares E0; at most one fits an exact cover of 3*groups.
        candidate = (0, *sorted(rng.sample(range(1, count), 2)))
        if candidate != (0, 1, 2):
            sets.add(candidate)
    for subset in sorted(sets):
        w.add("pick", 1, {"raw": 1}, {f"element/{i}": 1 for i in subset})
    steps = []
    for i in range(groups):
        route = w.add("pick", 1, {"raw": 1}, {f"element/{3 * i + j}": 1 for j in range(3)})
        steps.append((route, 1))
    target = w.add(w.target, 1, {"pick": groups, **{f"element/{i}": 1 for i in range(count)}})
    steps.append((target, 1))
    w.blocks = [(1, steps)]
    # Only pick carries weight: exact cover also needs all the element outputs.
    w.potential = {"raw": 1, "pick": 1, w.target: groups,
                   **{f"element/{i}": 0 for i in range(count)}}
    return w


def make_workload(family, scale, seed):
    if family not in FAMILIES or scale not in (1, 2, 3):
        raise ValueError("unknown family or scale")
    workload = globals()[family.replace("-", "_")](scale, seed)
    random.Random(seed ^ 0x5EED).shuffle(workload.recipes)
    workload.name = f"stress-{family}-s{scale}-seed{seed}"
    return workload


def items_and_recipes(workload):
    keys = set()
    for recipe in workload.recipes:
        keys.update((recipe.output, *recipe.inputs, *recipe.sides))
    real = sorted(keys - workload.tags)
    names = real + sorted(workload.tags)
    handles = {name: i + 1 for i, name in enumerate(names)}
    ordered = sorted(workload.recipes, key=lambda r: handles[r.output])
    return names, handles, len(real), ordered


def varint(value):
    if not 0 <= value < 2 ** 63:
        raise ValueError(f"invalid unsigned encoding value: {value}")
    result = bytearray()
    while value >= 128:
        result.append((value & 127) | 128)
        value >>= 7
    result.append(value)
    return result


def encode(workload):
    names, handles, n_real, ordered = items_and_recipes(workload)
    groups = defaultdict(list)
    for recipe in ordered:
        groups[handles[recipe.output]].append(recipe)
    data = bytearray(b"AWR\x03")

    def put(*values):
        for value in values:
            data.extend(varint(value))

    def entries(values):
        put(len(values))
        previous = 0
        for key, amount in sorted(values.items(), key=lambda pair: handles[pair[0]]):
            handle = handles[key]
            put(amount, handle - previous)
            previous = handle

    put(n_real, len(groups))
    previous = 0
    for output, recipes in sorted(groups.items()):
        put(output - previous, len(recipes))
        previous = output
        for recipe in recipes:
            put(recipe.cost, recipe.amount)
            put(0) if recipe.output in workload.tags else put(1, 1)
            entries(recipe.sides)
            entries(recipe.inputs)
    return bytes(data)


def batch_optimum(workload, raw):
    """Exact unbounded integer DP; raw consumed equals output for every route."""
    maximum = max(r.amount for r in workload.recipes)
    upper = min(raw, workload.amount + maximum - 1)
    infinity = 10 ** 100
    dp = [0] + [infinity] * upper
    for output in range(1, upper + 1):
        dp[output] = min((dp[output - r.amount] + r.cost for r in workload.recipes
                          if r.amount <= output), default=infinity)
    best = min(dp[workload.amount:], default=infinity)
    return None if best == infinity else best


def profiles(workload):
    required, cost = witness_summary(workload)
    witness = dict(Counter(required) + Counter(workload.extra_stock))
    buffered = {key: value * 2 for key, value in witness.items()}
    # Certificate checked against every physical recipe, including free tags.
    for r in workload.recipes:
        outgoing = r.amount * workload.potential[r.output]
        outgoing += sum(value * workload.potential[key] for key, value in r.sides.items())
        incoming = sum(value * workload.potential[key] for key, value in r.inputs.items())
        if outgoing > incoming:
            raise ValueError(f"invalid material potential: {r.name}")
    cut = dict(witness)
    capacity = sum(value * workload.potential[key] for key, value in cut.items())
    limit = workload.amount * workload.potential[workload.target] - 1
    for key in sorted(cut):
        weight = workload.potential[key]
        if weight and capacity > limit:
            remove = min(cut[key], (capacity - limit + weight - 1) // weight)
            cut[key] -= remove
            capacity -= remove * weight
    if capacity > limit:
        raise ValueError("failed to construct resource cut")
    result = {
        "witness": {"stock": witness, "expected": "feasible", "witness_cost": cost},
        "buffered": {"stock": buffered, "expected": "feasible", "witness_cost": cost},
        "resource-cut": {"stock": {k: v for k, v in cut.items() if v}, "expected": "infeasible",
                         "certificate": {"kind": "nonincreasing-material-potential",
                                         "stock_potential": capacity, "target_potential": limit + 1}},
    }
    if workload.family == "batch-frontier":
        for profile in result.values():
            profile["optimal_cost"] = batch_optimum(workload, profile["stock"].get("raw", 0))
    return result


def write_workload(workload, directory):
    names, handles, real, ordered = items_and_recipes(workload)
    data = encode(workload)
    digest = hashlib.sha256(data).hexdigest()
    paths = profiles(workload)
    prefix = directory / workload.name
    prefix.with_suffix(".awr").write_bytes(data)
    prefix.with_suffix(".names.tsv").write_text(
        "".join(f"{handles[name]}\tstress:{name}\t{name}\n" for name in names), encoding="utf-8")
    prefix.with_suffix(".targets.tsv").write_text(
        f"# handle\tname\tamounts\n{handles[workload.target]}\t{workload.name}\t{workload.amount}\n", encoding="utf-8")
    produced = {r.output for r in ordered} | {key for r in ordered for key in r.sides}
    counts = {"n_real": real, "n_item": len(names), "n_recipe": len(ordered),
              "n_recipe_raw": len(ordered), "n_tag_recipe": sum(r.cost == 0 for r in ordered),
              "n_produced": len(produced - workload.tags), "n_leaf": real - len(produced - workload.tags),
              "r2i_edges": sum(len(r.inputs) for r in ordered),
              "r2o_edges": sum(1 + len(r.sides) for r in ordered),
              "ws_edges": sum(r.cost > 0 for r in ordered)}
    prefix.with_suffix(".meta.tsv").write_text(
        f"# key\tvalue\nawr_sha256\t{digest}\n" + "".join(f"{k}\t{v}\n" for k, v in counts.items()), encoding="utf-8")
    for name, profile in paths.items():
        profile["stock"] = {str(handles[k]): v for k, v in sorted(profile["stock"].items())}
        prefix.with_suffix(f".stock.{name}.tsv").write_text(
            "# handle\tamount\n" + "".join(f"{k}\t{v}\n" for k, v in profile["stock"].items()), encoding="utf-8")
    ids = {r.name: i for i, r in enumerate(ordered)}
    return {"dataset": workload.name, "family": workload.family, "scale": workload.scale,
            "seed": workload.seed, "amount": workload.amount, "target": handles[workload.target],
            "awr_sha256": digest, "counts": counts, "profiles": paths,
            "potential": {str(handles[k]): v for k, v in workload.potential.items()},
            "witness": [{"repeat": n, "steps": [[ids[r], count] for r, count in steps]}
                        for n, steps in workload.blocks]}


def generate(directory, scales=(1, 2, 3), seeds=(20261106, 20261107), families=FAMILIES):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=False)
    cases = [write_workload(make_workload(family, scale, seed), directory)
             for family in families for scale in scales for seed in seeds]
    suite = {"schema": VERSION, "generator_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
             "kind": "synthetic-witnessed-awr-v3", "cases": cases}
    (directory / "suite.json").write_text(json.dumps(suite, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return suite


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="new output directory")
    parser.add_argument("--scales", type=int, nargs="+", choices=(1, 2, 3), default=(1, 2, 3))
    parser.add_argument("--seeds", type=int, nargs="+", default=(20261106, 20261107))
    parser.add_argument("--families", nargs="+", choices=FAMILIES, default=FAMILIES)
    args = parser.parse_args()
    suite = generate(args.output, args.scales, args.seeds, args.families)
    print(f"Generated {len(suite['cases'])} graphs / {3 * len(suite['cases'])} queries: {args.output}")


if __name__ == "__main__":
    main()
