#!/usr/bin/env python3
"""Generate shared industrial AWR corpora with many interacting production chains."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import random
import sys

sys.dont_write_bytecode = True
import generate

SCHEMA = 2
SIZES = {1: (8, 12, 8), 2: (20, 24, 12), 3: (40, 32, 16), 4: (40, 48, 16)}
MAX_LONG = (1 << 63) - 1
BIG_ORDER_AMOUNT = (1 << 63) + 1
BIG_ORDER_TARGET = "endgame/quantum-computer"
BIG_ORDER_STOCK = "exact-frontier"
BIG_ORDER_CHECKS = (
    "electronics/plant-02/tier--1/material-00",
    "electronics/plant-02/tier--1/material-01",
    "electronics/plant-02/tier--1/material-02",
    "utility/energy-cell",
)
TARGETS = ("power-grid", "processor-array", "chemical-reactor", "storage-network",
           "fusion-coil", "factory-controller", "orbital-frame", "quantum-computer")
DOMAINS = ("metallurgy", "petrochem", "electronics", "engineering")


@dataclass
class Operation:
    name: str
    inputs: dict[str, int]
    outputs: dict[str, int]
    # One logical operation can be a seeded physical feedback cycle.
    steps: list[tuple[str, int]]
    cyclic: bool = False


class Pack:
    def __init__(self, scale, seed, dimensions=None):
        self.scale, self.seed = scale, seed
        self.modules, self.width, self.depth = dimensions or SIZES[scale]
        self.workload = generate.Workload(f"industrial-pack-s{scale}-seed{seed}", "industrial-pack", scale, seed, 1)
        self.operations = {}
        self.producer = {}
        self.seed_forges = {}
        self.targets = []
        self.build()

    def material(self, tier, module, variant):
        return f"{DOMAINS[module % len(DOMAINS)]}/plant-{module:02}/tier-{tier:02}/material-{variant:02}"

    def tag(self, tier, module, variant):
        return f"tag/tier-{tier:02}/plant-{module:02}/alloy-{variant:02}"

    def add(self, output, amount, inputs, sides=None, cost=1, canonical=False):
        recipe = self.workload.add(output, amount, inputs, sides, cost)
        if canonical:
            outputs = {output: amount, **(sides or {})}
            operation = Operation(recipe, dict(inputs), outputs, [(recipe, 1)])
            self.operations[recipe] = operation
            for key in outputs:
                if key in self.producer:
                    raise ValueError(f"two canonical producers for {key}")
                self.producer[key] = recipe
        return recipe

    def build(self):
        w, rng = self.workload, random.Random(self.seed)
        for module in range(self.modules):
            for variant in range(self.width):
                key = self.material(-1, module, variant)
                w.potential[key] = 1
        for tier in range(self.depth):
            weight = 2 ** (tier + 1)
            for module in range(self.modules):
                for variant in range(self.width):
                    key = self.material(tier, module, variant)
                    side, block, tag = f"slag/{key}", f"block/{key}", self.tag(tier, module, variant)
                    w.potential.update({key: weight, side: weight, block: 9 * weight, tag: weight})
                    w.tags.add(tag)
                    left = self.material(tier - 1, module, variant)
                    right = self.material(tier - 1, (module // 4 * 4 + (module + 1) % 4) % self.modules,
                                          (variant + 1) % self.width)
                    # The selected witness always co-produces a sibling slag stream.
                    canonical_inputs = Counter({left: 2, right: 2})
                    if (tier + module + variant) % 3:
                        canonical_inputs[right] -= 1
                        canonical_inputs[self.material(tier - 1, module, (variant + 3) % self.width)] += 1
                    self.add(key, 1, canonical_inputs, {side: 1}, cost=3, canonical=True)
                    for route, batch in enumerate((2, 3, 5, 7, 11, 13, 17), 1):
                        input_module = (module + route) % self.modules if route == 7 and tier % 4 == 3 else module
                        a = self.material(tier - 1, input_module, (variant + route) % self.width)
                        # Tier zero consumes physical ores; later tiers compete through overlapping tags.
                        b = (self.tag(tier - 1, module, (variant + 2 * route) % self.width) if tier
                             else self.material(-1, module, (variant + 2 * route) % self.width))
                        co_product = route % 2 == 0
                        inputs = Counter({a: batch * (2 if co_product else 1)})
                        inputs[b] += batch * (2 if co_product else 1)
                        self.add(key, batch, inputs, {side: batch} if co_product else {},
                                 cost=max(1, batch // 3 + rng.randrange(1, 9)))
                    self.add(block, 1, {key: 9})
                    self.add(key, 9, {block: 1})
                    self.add(key, 1, {side: 1}, cost=2)
                    # Recovery closes four-tier processing regions. Raw ores remain real leaves;
                    # one-way boundaries retain different reachability scopes across pack targets.
                    if tier % 4:
                        self.add(left, 2, {key: 1}, cost=2)
                    for offset in range(8):
                        member_module = (module // 4 * 4 + (module + offset // 2) % 4) % self.modules
                        member = self.material(tier, member_module, (variant + offset) % self.width)
                        self.add(tag, 1, {member: 1}, cost=0)
                    # A fixed member provides an executable policy for explicit tag demands.
                    chosen_member = self.material(tier, module, variant)
                    chosen = next(r.name for r in reversed(w.recipes[-8:]) if chosen_member in r.inputs)
                    self.operations[chosen] = Operation(chosen, {chosen_member: 1}, {tag: 1}, [(chosen, 1)])
                    self.producer[tag] = chosen
        # Parallel catalyst lines share late chemical feedstocks and conserve their state token.
        for line in range(8):
            product = f"chemistry/catalyzed-{line}"
            feed = self.material(min(self.depth - 1, 4), line % self.modules, line % self.width)
            w.potential[product] = w.potential[feed]
            states = [f"catalyst/line-{line}/state-{i}" for i in range(4)]
            w.potential.update({state: 0 for state in states})
            steps = []
            steps.append((self.add(product, 1, {states[0]: 1, feed: 1}, {states[1]: 1}, cost=2), 1))
            self.add(product, 7, {states[0]: 1, feed: 7}, {states[1]: 1}, cost=8)
            for i in range(1, 4):
                steps.append((self.add(states[(i + 1) % 4], 1, {states[i]: 1}), 1))
                self.add(states[i], 1, {states[(i + 1) % 4]: 1}, cost=3)
            raw_seed = f"ore/catalyst-crystal-{line}"
            w.potential[raw_seed] = 0
            forge = self.add(states[0], 1, {raw_seed: 1}, cost=17)
            self.seed_forges[states[0]] = (forge, raw_seed)
            operation = Operation(f"cycle-{line}", {feed: 1}, {product: 1}, steps, cyclic=True)
            self.operations[operation.name] = operation
            self.producer[product] = operation.name
        w.potential["utility/energy-cell"] = 0
        specifications = (
            ("power-grid", 2, 2, 2, False), ("processor-array", 5, 3, 3, False),
            ("chemical-reactor", 5, 4, 2, True), ("storage-network", self.depth // 2, 6, 3, False),
            ("fusion-coil", self.depth - 3, 8, 4, True),
            ("factory-controller", self.depth - 1, min(12, self.modules), 4, False),
            ("orbital-frame", self.depth - 1, self.modules, 2, False),
            ("quantum-computer", self.depth - 1, self.modules, 3, True))
        for index, (name, tier, module_count, breadth, catalyst) in enumerate(specifications):
            tier = min(self.depth - 1, tier)
            target = f"endgame/{name}"
            inputs = Counter({"utility/energy-cell": 1})
            for step in range(module_count):
                module = (index + step * 3) % self.modules
                for offset in range(breadth):
                    variant = (index * 3 + offset * 5) % self.width
                    key = self.material(tier, module, variant)
                    inputs[key] += 1
                    if offset == 0:
                        inputs[f"slag/{key}"] += 1
                    if offset == 1:
                        inputs[self.tag(tier, module, variant)] += 1
            if catalyst:
                for line in range(2 if name == "chemical-reactor" else 8):
                    inputs[f"chemistry/catalyzed-{line}"] += 1
            if index >= 5:
                inputs[f"endgame/{TARGETS[index - 3]}"] += 1
            w.potential[target] = sum(w.potential[key] * amount for key, amount in inputs.items())
            self.add(target, 1, inputs, cost=11 + index, canonical=True)
            # Alternate assembly batches retain all material and energy charges.
            for batch in (3, 7, 13):
                self.add(target, batch, {key: amount * batch for key, amount in inputs.items()}, cost=batch * 3)
            self.targets.append(target)
        rng.shuffle(w.recipes)

    def witness(self, target, amount):
        """Aggregate demand over the chosen operation DAG; all output streams count."""
        visiting, done, order = set(), set(), []

        def visit(key):
            name = self.producer.get(key)
            if name is None or name in done:
                return
            if name in visiting:
                raise ValueError("canonical operation graph is cyclic")
            visiting.add(name)
            for ingredient in self.operations[name].inputs:
                visit(ingredient)
            visiting.remove(name)
            done.add(name)
            order.append(name)

        visit(target)
        demand, counts = Counter({target: amount}), {}
        for name in reversed(order):
            operation = self.operations[name]
            count = max((demand[key] + batch - 1) // batch for key, batch in operation.outputs.items())
            counts[name] = count
            for key, quantity in operation.inputs.items():
                demand[key] += quantity * count
        blocks = []
        linear = []
        for name in order:
            operation, count = self.operations[name], counts[name]
            if operation.cyclic:
                if linear:
                    blocks.append((1, linear))
                    linear = []
                blocks.append((count, operation.steps))
            else:
                linear += [(recipe, times * count) for recipe, times in operation.steps]
        if linear:
            blocks.append((1, linear))
        return blocks


def prefix_flow(recipes, blocks, target, amount):
    """Sparse exact prefix proof returning (required, net, cost)."""
    required, net, cost = Counter(), Counter(), 0

    def append(need, change, next_need, next_change):
        for key, value in next_need.items():
            need[key] = max(need[key], value - change[key])
        change.update(next_change)

    for repeat, steps in blocks:
        if repeat <= 0:
            raise ValueError("nonpositive witness repetition")
        need, change = Counter(), Counter()
        for recipe_name, count in steps:
            if count <= 0:
                raise ValueError("nonpositive witness firing")
            recipe = recipes[recipe_name]
            inputs = {key: value * count for key, value in recipe.inputs.items()}
            delta = Counter({recipe.output: recipe.amount * count})
            delta.update({key: value * count for key, value in recipe.sides.items()})
            delta.subtract(inputs)
            append(need, change, inputs, delta)
            cost += repeat * count * recipe.cost
        block_need = {key: value + max(0, -(repeat - 1) * change[key]) for key, value in need.items()}
        append(required, net, block_need, {key: value * repeat for key, value in change.items()})
    if net[target] < amount:
        raise ValueError("witness failed to produce the requested target")
    return ({key: value for key, value in required.items() if value > 0},
            {key: value for key, value in net.items() if value != 0}, cost)


def prefix_summary(recipes, blocks, target, amount):
    """Sparse exact prefix proof; no planner routines or per-firing expansion."""
    required, _, cost = prefix_flow(recipes, blocks, target, amount)
    return required, cost


def repeat_witness(recipes, blocks, target, repeat_count):
    """Repeat an entire ordered single-unit witness N times using exact prefix deficit."""
    if repeat_count <= 0:
        raise ValueError("nonpositive repeat count")
    single_required, single_net, single_cost = prefix_flow(recipes, blocks, target, 1)
    required = {}
    for key in single_required.keys() | single_net.keys():
        value = single_required.get(key, 0) + max(0, -(repeat_count - 1) * single_net.get(key, 0))
        if value > 0:
            required[key] = value
    net = {key: value * repeat_count for key, value in single_net.items() if value != 0}
    if net.get(target, 0) < repeat_count:
        raise ValueError("repeated witness failed to produce requested target")
    return required, net, single_cost * repeat_count


def graph_structure(workload, targets):
    """Full-output producer closure plus iterative Kosaraju over physical item edges."""
    producers, forward, reverse = defaultdict(list), defaultdict(set), defaultdict(set)
    for rid, r in enumerate(workload.recipes):
        outputs = [r.output, *r.sides]
        for key in outputs:
            producers[key].append(rid)
        for ingredient in r.inputs:
            for output in outputs:
                forward[ingredient].add(output)
                reverse[output].add(ingredient)
    keys = set(workload.potential)
    visited, finished = set(), []
    for root in sorted(keys):
        if root in visited:
            continue
        stack = [(root, False)]
        while stack:
            key, leave = stack.pop()
            if leave:
                finished.append(key)
            elif key not in visited:
                visited.add(key)
                stack.append((key, True))
                stack.extend((child, False) for child in sorted(forward[key], reverse=True) if child not in visited)
    visited, component_sizes = set(), []
    for root in reversed(finished):
        if root in visited:
            continue
        count, pending = 0, [root]
        visited.add(root)
        while pending:
            key = pending.pop()
            count += 1
            for child in reverse[key]:
                if child not in visited:
                    visited.add(child)
                    pending.append(child)
        component_sizes.append(count)
    closures = {}
    for target in targets:
        seen, recipes, pending = {target}, set(), [target]
        while pending:
            key = pending.pop()
            for rid in producers[key]:
                if rid in recipes:
                    continue
                recipes.add(rid)
                for ingredient in workload.recipes[rid].inputs:
                    if ingredient not in seen:
                        seen.add(ingredient)
                        pending.append(ingredient)
        closures[target] = {"items": len(seen), "physical_recipes": len(recipes),
                            "input_edges": sum(len(workload.recipes[r].inputs) for r in recipes),
                            "multi_output_recipes": sum(bool(workload.recipes[r].sides) for r in recipes)}
    return {"largest_scc_items": max(component_sizes), "cyclic_components": sum(n > 1 for n in component_sizes),
            "target_closures": closures, "multi_output_recipes": sum(bool(r.sides) for r in workload.recipes),
            "weighted_recipes": sum(r.cost > 1 for r in workload.recipes)}


def write_pack(pack, directory, amounts):
    w = pack.workload
    names, handles, n_real, ordered = generate.items_and_recipes(w)
    recipes = {r.name: r for r in w.recipes}
    ids = {r.name: i for i, r in enumerate(ordered)}
    proofs, frontier, cold = {}, Counter(), Counter()
    for target in pack.targets:
        for amount in amounts:
            blocks = pack.witness(target, amount)
            required, cost = prefix_summary(recipes, blocks, target, amount)
            for key, value in required.items():
                frontier[key] = max(frontier[key], value)
            forge_steps = [(pack.seed_forges[key][0], value) for key, value in sorted(required.items())
                           if key in pack.seed_forges]
            cold_blocks = ([(1, forge_steps)] if forge_steps else []) + blocks
            cold_required, cold_cost = prefix_summary(recipes, cold_blocks, target, amount)
            for key, value in cold_required.items():
                cold[key] = max(cold[key], value)
            proofs[(target, amount)] = (blocks, cost, cold_blocks, cold_cost)
    warehouse = Counter(frontier)
    rng = random.Random(pack.seed ^ 0xA1107)
    # Finite intermediate stocks affect route choice; they are additional to the witness supply.
    intermediate = sorted(key for key in names if key not in w.tags and key not in pack.targets
                          and ("/tier-" in key or key.startswith("chemistry/")))
    for key in rng.sample(intermediate, len(intermediate) // 5):
        warehouse[key] += rng.randrange(1, max(amounts) * 4 + 1)
    cut = {key: value for key, value in warehouse.items() if key != "utility/energy-cell"}
    stocks = {"frontier": dict(frontier), "warehouse": dict(warehouse), "cold-start": dict(cold), "power-cut": cut}
    # Independent energy certificate: only the energy cell and final targets carry energy weight.
    energy = {key: int(key == "utility/energy-cell" or key in pack.targets) for key in names}
    for r in ordered:
        incoming = sum(value * energy[key] for key, value in r.inputs.items())
        outgoing = r.amount * energy[r.output] + sum(value * energy[key] for key, value in r.sides.items())
        if incoming < outgoing:
            raise ValueError(f"energy certificate fails for {r.name}")
        mass_in = sum(value * w.potential[key] for key, value in r.inputs.items())
        mass_out = r.amount * w.potential[r.output] + sum(value * w.potential[key] for key, value in r.sides.items())
        if mass_in < mass_out:
            raise ValueError(f"mass certificate fails for {r.name}")
    data = generate.encode(w)
    digest = hashlib.sha256(data).hexdigest()
    prefix = directory / w.name
    prefix.with_suffix(".awr").write_bytes(data)
    prefix.with_suffix(".names.tsv").write_text("".join(f"{handles[key]}\tsimulated:{key}\t{key}\n" for key in names), encoding="utf-8")
    prefix.with_suffix(".targets.tsv").write_text(
        "# handle\tname\tamounts\n" + "".join(f"{handles[key]}\t{key}\t{','.join(map(str, amounts))}\n" for key in pack.targets), encoding="utf-8")
    produced = {r.output for r in ordered} | {key for r in ordered for key in r.sides}
    counts = {"n_real": n_real, "n_item": len(names), "n_recipe": len(ordered), "n_recipe_raw": len(ordered),
              "n_tag_recipe": sum(r.cost == 0 for r in ordered), "n_produced": len(produced - w.tags),
              "n_leaf": n_real - len(produced - w.tags), "r2i_edges": sum(len(r.inputs) for r in ordered),
              "r2o_edges": sum(1 + len(r.sides) for r in ordered), "ws_edges": sum(r.cost > 0 for r in ordered)}
    prefix.with_suffix(".meta.tsv").write_text(
        f"# key\tvalue\nawr_sha256\t{digest}\n" + "".join(f"{k}\t{v}\n" for k, v in counts.items()), encoding="utf-8")
    profiles = {}
    for name, stock in stocks.items():
        if any(not 0 < value < 2 ** 63 for value in stock.values()):
            raise ValueError("stock quantity outside signed long")
        profile = {str(handles[key]): value for key, value in sorted(stock.items()) if value}
        profiles[name] = {"stock": profile}
        prefix.with_suffix(f".stock.{name}.tsv").write_text(
            "# handle\tamount\n" + "".join(f"{key}\t{value}\n" for key, value in profile.items()), encoding="utf-8")

    def saved_blocks(blocks):
        return [{"repeat": repeat, "steps": [[ids[key], count] for key, count in steps]} for repeat, steps in blocks]

    oracles = {}
    for (target, amount), (blocks, cost, cold_blocks, cold_cost) in proofs.items():
        for stock in stocks:
            proof = {"expected": "infeasible" if stock == "power-cut" else "feasible"}
            if stock == "power-cut":
                proof["certificate"] = {"kind": "nonincreasing-energy-potential", "stock_potential": 0,
                                        "target_potential": amount}
            else:
                proof.update(witness_cost=cold_cost if stock == "cold-start" else cost,
                             witness=saved_blocks(cold_blocks if stock == "cold-start" else blocks))
            oracles[f"{stock}/{handles[target]}/{amount}"] = proof
    case = {"dataset": w.name, "family": "industrial-pack", "scale": pack.scale, "seed": pack.seed,
            "dimensions": {"plants": pack.modules, "materials_per_plant": pack.width, "tiers": pack.depth},
            "awr_sha256": digest, "counts": counts, "profiles": profiles, "query_oracles": oracles,
            "targets": [{"target": handles[key], "name": key, "amounts": list(amounts)} for key in pack.targets],
            "energy_potential": {str(handles[key]): value for key, value in energy.items() if value},
            "mass_potential": {str(handles[key]): value for key, value in w.potential.items()},
            "structure": graph_structure(w, pack.targets)}
    if pack.scale == 3 and BIG_ORDER_TARGET in pack.targets and 1 in amounts:
        single_blocks = proofs[(BIG_ORDER_TARGET, 1)][0]
        big_required, big_net, big_cost = repeat_witness(recipes, single_blocks, BIG_ORDER_TARGET, BIG_ORDER_AMOUNT)
        if BIG_ORDER_TARGET in big_required or big_net.get(BIG_ORDER_TARGET) != BIG_ORDER_AMOUNT:
            raise ValueError("invalid repeated big-number witness")
        big_stock = {str(handles[key]): str(value)
                     for key, value in sorted(big_required.items(), key=lambda item: handles[item[0]])}
        stock_filename = f"{w.name}.stock.{BIG_ORDER_STOCK}.tsv"
        (directory / stock_filename).write_text(
            "# handle\tamount\n" + "".join(f"{key}\t{value}\n" for key, value in big_stock.items()), encoding="utf-8")
        target_handle = handles[BIG_ORDER_TARGET]
        witness_checks = {str(handles[key]): str(big_required[key])
                          for key in BIG_ORDER_CHECKS if key in handles and key in big_required}
        case["big_requests"] = [{
            "key": f"{BIG_ORDER_STOCK}/{target_handle}/{BIG_ORDER_AMOUNT}",
            "stock_name": BIG_ORDER_STOCK,
            "stock_file": stock_filename,
            "target": target_handle,
            "name": BIG_ORDER_TARGET,
            "amount": str(BIG_ORDER_AMOUNT),
            "witness_ref": f"frontier/{target_handle}/1",
            "expected": "feasible",
            "witness_cost": str(big_cost),
            "witness_exceeds_long_items": sum(value > MAX_LONG for value in big_required.values()),
            "witness_checks": witness_checks,
            "stock": big_stock,
        }]
    return case


def validate_case(case, graph):
    """Check saved per-request witnesses against the AW-prepared physical recipe list."""
    recipes = {str(i): generate.Recipe(str(i), str(r.out + 1), r.out_amt,
                                      {str(k + 1): v for k, v in r.inputs},
                                      {str(k + 1): v for k, v in r.byproducts}, r.cost)
               for i, r in enumerate(graph.recipes)}
    for potential in (case["energy_potential"], case["mass_potential"]):
        for r in recipes.values():
            incoming = sum(value * potential.get(key, 0) for key, value in r.inputs.items())
            outgoing = r.amount * potential.get(r.output, 0) + sum(value * potential.get(key, 0) for key, value in r.sides.items())
            if incoming < outgoing:
                raise ValueError("prepared graph violates potential certificate")
    expected_queries = {f"{stock}/{target['target']}/{amount}" for stock in case["profiles"]
                        for target in case["targets"] for amount in target["amounts"]}
    if expected_queries != case["query_oracles"].keys():
        raise ValueError("incomplete query oracle manifest")
    for key, proof in case["query_oracles"].items():
        stock_name, target, amount = key.split("/")
        amount, stock = int(amount), case["profiles"][stock_name]["stock"]
        if proof["expected"] == "feasible":
            blocks = [(b["repeat"], [(str(r), n) for r, n in b["steps"]]) for b in proof["witness"]]
            required, cost = prefix_summary(recipes, blocks, target, amount)
            if cost != proof["witness_cost"] or any(stock.get(k, 0) < value for k, value in required.items()):
                raise ValueError(f"{key}: invalid execution witness or initial inventory")
        elif proof["expected"] == "infeasible":
            potential = case["energy_potential"]
            capacity = sum(value * potential.get(k, 0) for k, value in stock.items())
            demand = amount * potential[target]
            if capacity >= demand or capacity != proof["certificate"]["stock_potential"] or demand != proof["certificate"]["target_potential"]:
                raise ValueError(f"{key}: invalid resource-cut certificate")
        else:
            raise ValueError("unknown oracle classification")
    seen_big = set()
    for big in case.get("big_requests", ()):
        key = big["key"]
        if key in seen_big:
            raise ValueError(f"{key}: duplicate big request")
        seen_big.add(key)
        expected_key = f"{big['stock_name']}/{big['target']}/{big['amount']}"
        if key != expected_key:
            raise ValueError(f"{key}: key does not match request fields")
        amount_text = big["amount"]
        if not isinstance(amount_text, str) or not amount_text.isdigit() or int(amount_text) <= 0 or str(int(amount_text)) != amount_text:
            raise ValueError(f"{key}: invalid decimal amount")
        amount = int(amount_text)
        oracle = case["query_oracles"].get(big["witness_ref"])
        if not oracle or oracle.get("expected") != "feasible":
            raise ValueError(f"{key}: missing or infeasible witness reference {big.get('witness_ref')}")
        blocks = [(b["repeat"], [(str(r), n) for r, n in b["steps"]]) for b in oracle["witness"]]
        required, net, cost = repeat_witness(recipes, blocks, str(big["target"]), amount)
        if net.get(str(big["target"])) != amount:
            raise ValueError(f"{key}: repeated witness net target mismatch")
        if str(big["target"]) in big["stock"]:
            raise ValueError(f"{key}: target stock must be zero")
        if {k: str(v) for k, v in required.items()} != big["stock"]:
            raise ValueError(f"{key}: exact big stock does not match repeated witness")
        if str(cost) != big["witness_cost"]:
            raise ValueError(f"{key}: big witness cost mismatch")
        if sum(v > MAX_LONG for v in required.values()) != big["witness_exceeds_long_items"]:
            raise ValueError(f"{key}: big witness exceeds-long count mismatch")
        for check_handle, check_amount in big.get("witness_checks", {}).items():
            if str(required.get(check_handle, 0)) != check_amount:
                raise ValueError(f"{key}: witness check mismatch for handle {check_handle}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="new output directory")
    parser.add_argument("--scales", type=int, nargs="+", choices=tuple(SIZES), default=(1, 2, 3))
    parser.add_argument("--seed", type=int, default=20261108)
    parser.add_argument("--amounts", type=int, nargs="+", help="default: 1,4096 for S1-S3; 4096,1000000 for S4")
    parser.add_argument("--include-structural", type=Path, help="also include all cases from an existing structural suite")
    args = parser.parse_args()
    if args.amounts is not None and (any(amount <= 0 for amount in args.amounts) or len(set(args.amounts)) != len(args.amounts)):
        parser.error("amounts must be distinct positive integers")
    args.output.mkdir(parents=True, exist_ok=False)
    cases = []
    if args.include_structural:
        path = args.include_structural.resolve()
        structural = json.loads((path / "suite.json").read_text(encoding="utf-8"))
        if structural["schema"] != generate.VERSION:
            raise ValueError("expected an original structural suite")
        # References retain each original dataset and its immutable manifests without duplication.
        cases += [{**case, "input_directory": str(path)} for case in structural["cases"]]
    for scale in args.scales:
        pack = Pack(scale, args.seed)
        amounts = args.amounts or ((4096, 1_000_000) if scale == 4 else (1, 4096))
        case = write_pack(pack, args.output, amounts)
        cases.append(case)
        print(f"{case['dataset']}: {case['counts']['n_real']} real items, {case['counts']['n_recipe']} physical recipes, "
              f"largest SCC {case['structure']['largest_scc_items']}, {len(case['query_oracles'])} queries", flush=True)
    suite = {"schema": SCHEMA, "kind": "industrial-modpack-awr-v3", "generator_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
             "writer_sha256": hashlib.sha256(Path(generate.__file__).read_bytes()).hexdigest(), "cases": cases}
    (args.output / "suite.json").write_text(json.dumps(suite, indent=2, sort_keys=True) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
