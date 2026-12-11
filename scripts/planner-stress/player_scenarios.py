#!/usr/bin/env python3
"""Generate real-player-oriented AWR v3 workloads aligned with tbv2-optimization-roadmap-and-acceptance."""
from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import random
import sys

sys.dont_write_bytecode = True
import generate
import modpack

SCHEMA = 3
DEFAULT_SEED = 20261206
MAX_LONG = (1 << 63) - 1
FAMILIES = (
    "tech-tree-dag",
    "sparse-alternatives",
    "compression-dag",
    "mixed-byproduct-tag",
)


def _add_catalog_noise(workload, rng, count, prefix="noise"):
    """Add unrelated crafting chains to model large ME catalogs with local orders."""
    for group in range(count // 4):
        raw = f"{prefix}/raw/{group}"
        mid_a = f"{prefix}/plate/{group}"
        mid_b = f"{prefix}/gear/{group}"
        end_a = f"{prefix}/block/{group}"
        end_b = f"{prefix}/decor/{group}"
        workload.potential.update({raw: 1, mid_a: 2, mid_b: 4, end_a: 8, end_b: 8})
        workload.add(mid_a, 1, {raw: 2}, cost=1)
        workload.add(mid_b, 1, {mid_a: 2}, cost=1)
        workload.add(end_a, 1, {mid_b: 2}, cost=1)
        workload.add(end_b, 2, {mid_b: 2, raw: 8}, cost=1)


def _eval_blocks(recipes_by_name, blocks, target, amount):
    required, net, cost = modpack.prefix_flow(recipes_by_name, blocks, target, amount)
    return required, net, cost


def _dag_blocks(recipes_by_name, selected, target, amount, stock=None):
    """Build an acyclic execution block respecting optional existing intermediate stock."""
    stock = stock or {}
    order, active, done = [], set(), set()

    def visit(key):
        if key in done or key not in selected:
            return
        if key in active:
            raise ValueError(f"cyclic witness policy at {key}")
        active.add(key)
        recipe = recipes_by_name[selected[key]]
        for ingredient in recipe.inputs:
            visit(ingredient)
        active.remove(key)
        done.add(key)
        order.append(key)

    visit(target)
    demand = Counter({target: amount})
    counts = {}
    for key in reversed(order):
        need = demand[key]
        if key != target:
            need = max(0, need - stock.get(key, 0))
        if need <= 0:
            counts[key] = 0
            continue
        recipe = recipes_by_name[selected[key]]
        count = (need + recipe.amount - 1) // recipe.amount
        counts[key] = count
        for item, qty in recipe.inputs.items():
            demand[item] += qty * count
    steps = [(selected[key], counts[key]) for key in order if counts[key] > 0]
    return [(1, steps)]


def _check_potential(workload):
    for r in workload.recipes:
        incoming = sum(v * workload.potential[k] for k, v in r.inputs.items())
        outgoing = r.amount * workload.potential[r.output] + sum(
            v * workload.potential[k] for k, v in r.sides.items()
        )
        if incoming < outgoing:
            raise ValueError(f"{workload.name}: potential violated by {r.name}: {incoming} < {outgoing}")


def _cut_one_unit(stock, potential, target, amount):
    """Remove minimum raw stock so stock potential is strictly below demand potential."""
    cut = dict(stock)
    limit = amount * potential[target] - 1
    capacity = sum(v * potential[k] for k, v in cut.items())
    if capacity <= limit:
        return {k: v for k, v in cut.items() if v > 0}
    for key in sorted(cut, key=lambda k: (potential[k], k)):
        weight = potential[key]
        if weight > 0 and capacity > limit:
            remove = min(cut[key], (capacity - limit + weight - 1) // weight)
            cut[key] -= remove
            capacity -= remove * weight
    if capacity > limit:
        raise ValueError("failed to construct certified shortage stock")
    return {k: v for k, v in cut.items() if v > 0}


def build_tech_tree_dag(seed):
    """Scenarios 1, 2, 3, 4, 11.2, 12: deep shared DAG + batch rounding + large catalog + big orders."""
    rng = random.Random(seed)
    w = generate.Workload(f"player-tech-tree-dag-seed{seed}", "player-tech-tree-dag", 1, seed, 1)
    selected = {}
    raws = [f"raw/ore-{i}" for i in range(8)]
    for raw in raws:
        w.potential[raw] = 1

    # Tier 0: ingots & basic plates (single & multi-output batches 2, 4, 8)
    ingots = [f"t0/ingot-{i}" for i in range(8)]
    for i, ingot in enumerate(ingots):
        w.potential[ingot] = 1
        selected[ingot] = w.add(ingot, 2, {raws[i]: 2}, cost=1)

    plates = [f"t1/plate-{i}" for i in range(8)]
    for i, plate in enumerate(plates):
        w.potential[plate] = 2
        selected[plate] = w.add(plate, 4, {ingots[i]: 4, ingots[(i + 1) % 8]: 4}, cost=1)

    # Tier 2: wires, coils, basic circuits (cross-tier sharing of plates & ingots)
    tier2 = [f"t2/component-{i}" for i in range(8)]
    for i, comp in enumerate(tier2):
        batch = (1, 2, 4, 8)[i % 4]
        w.potential[comp] = 5
        selected[comp] = w.add(
            comp,
            batch,
            {plates[i]: batch * 2, ingots[(i + 2) % 8]: batch},
            cost=1,
        )

    # Tier 3: advanced circuits & frames (cross-tier sharing tier2 + plates + ingots)
    tier3 = [f"t3/module-{i}" for i in range(6)]
    for i, mod in enumerate(tier3):
        batch = (1, 2, 4)[i % 3]
        w.potential[mod] = 13
        selected[mod] = w.add(
            mod,
            batch,
            {tier2[i]: batch, tier2[(i + 1) % 8]: batch, plates[(i + 3) % 8]: batch, ingots[i]: batch},
            cost=1,
        )

    # Tier 4: machine sub-assemblies (diamond sharing)
    tier4 = [f"t4/assembly-{i}" for i in range(4)]
    for i, asm in enumerate(tier4):
        w.potential[asm] = 31
        selected[asm] = w.add(
            asm,
            1,
            {tier3[i]: 1, tier3[(i + 2) % 6]: 1, tier2[(i + 4) % 8]: 1},
            cost=1,
        )

    # Simple local target inside the large catalog (3-step chain)
    local_mid = "local/casing-part"
    local_target = "player/simple-local-part"
    w.potential[local_mid] = 4
    w.potential[local_target] = 9
    selected[local_mid] = w.add(local_mid, 2, {plates[0]: 4}, cost=1)
    selected[local_target] = w.add(local_target, 1, {local_mid: 2, ingots[0]: 1}, cost=1)

    # Deep endgame machine target (cross-tier sharing across tiers 1..4)
    adv_target = "player/advanced-machine"
    adv_inputs = {tier4[0]: 1, tier4[1]: 1, tier4[2]: 1, tier4[3]: 1, tier3[0]: 1, plates[0]: 2}
    w.potential[adv_target] = sum(w.potential[k] * v for k, v in adv_inputs.items())
    selected[adv_target] = w.add(adv_target, 1, adv_inputs, cost=1)

    # Unrelated catalog noise: 1,200 physical recipes simulating a large ME network
    _add_catalog_noise(w, rng, 1200, prefix="catalog")

    rng.shuffle(w.recipes)
    _check_potential(w)

    recipes = {r.name: r for r in w.recipes}
    targets_spec = [
        (local_target, [64]),
        (adv_target, [1, 257]),
    ]

    # Build stocks
    raw_ready = Counter()
    proofs = {}
    for target, amounts in targets_spec:
        for amount in amounts:
            blocks = _dag_blocks(recipes, selected, target, amount)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                raw_ready[k] = max(raw_ready[k], v)
            proofs[("raw-ready", target, amount)] = ("feasible", blocks, cost)

    # mid-partial: partial hits on tier2/tier3/tier4 plus raw supply sufficient for remainder
    mid_stock = Counter({
        tier4[0]: 120,
        tier3[0]: 80,
        tier3[1]: 64,
        tier2[0]: 200,
        plates[0]: 300,
        local_mid: 128,
    })
    for target, amounts in targets_spec:
        for amount in amounts:
            blocks = _dag_blocks(recipes, selected, target, amount, stock=mid_stock)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                mid_stock[k] = max(mid_stock[k], v)
            proofs[("mid-partial", target, amount)] = ("feasible", blocks, cost)

    # one-short: 1 unit short for adv_target amount=1 (strictly below demand potential for adv_target/1 and 257)
    adv1_blocks = _dag_blocks(recipes, selected, adv_target, 1)
    adv1_req, _, _ = _eval_blocks(recipes, adv1_blocks, adv_target, 1)
    one_short = _cut_one_unit(adv1_req, w.potential, adv_target, 1)

    # empty-preview: completely empty inventory
    empty_preview = {}

    stocks = {
        "raw-ready": dict(raw_ready),
        "mid-partial": dict(mid_stock),
        "one-short": dict(one_short),
        "empty-preview": dict(empty_preview),
    }

    # Evaluate feasibility of one-short and empty-preview per (target, amount)
    for target, amounts in targets_spec:
        for amount in amounts:
            # empty-preview is always certified infeasible
            proofs[("empty-preview", target, amount)] = ("infeasible", None, None)
            cap = sum(v * w.potential[k] for k, v in one_short.items())
            dem = amount * w.potential[target]
            if cap < dem:
                proofs[("one-short", target, amount)] = ("infeasible", None, None)
            else:
                blocks = _dag_blocks(recipes, selected, target, amount, stock=one_short)
                req, _, cost = _eval_blocks(recipes, blocks, target, amount)
                if all(one_short.get(k, 0) >= v for k, v in req.items()):
                    proofs[("one-short", target, amount)] = ("feasible", blocks, cost)
                else:
                    # Ensure strict certification for local_target if needed by using dedicated cut
                    proofs[("one-short", target, amount)] = ("unknown", None, None)

    # Diverse exact BigInteger scenarios (Chapter 11.2)
    big_specs = []
    # 1) Super-long multi-layer shared DAG (> 2^63)
    big_amt_dag = (1 << 63) + 17
    big_dag_blocks = _dag_blocks(recipes, selected, adv_target, big_amt_dag)
    big_dag_req, _, big_dag_cost = _eval_blocks(recipes, big_dag_blocks, adv_target, big_amt_dag)
    big_specs.append({
        "stock_name": "exact-big-dag",
        "target": adv_target,
        "amount": big_amt_dag,
        "expected": "feasible",
        "exact_total": True,
        "blocks": big_dag_blocks,
        "stock": big_dag_req,
        "cost": big_dag_cost,
        "tier": "P0",
    })
    # 2) Intermediate overflow (target amount <= Long.MAX_VALUE, but upstream demand > Long.MAX_VALUE)
    mid_overflow_amt = 10 ** 18
    mid_ov_blocks = _dag_blocks(recipes, selected, adv_target, mid_overflow_amt)
    mid_ov_req, _, mid_ov_cost = _eval_blocks(recipes, mid_ov_blocks, adv_target, mid_overflow_amt)
    assert any(v > MAX_LONG for v in mid_ov_req.values()), "intermediate overflow must exceed signed long"
    big_specs.append({
        "stock_name": "exact-mid-overflow",
        "target": adv_target,
        "amount": mid_overflow_amt,
        "expected": "feasible",
        "exact_total": True,
        "blocks": mid_ov_blocks,
        "stock": mid_ov_req,
        "cost": mid_ov_cost,
        "tier": "P0",
    })
    # 3) Big-number partial stock hit (both intermediate stock and remaining crafted demand > 2^63)
    big_partial_amt = (1 << 63) + (1 << 62) + 9
    big_partial_seed = {
        tier4[0]: (1 << 63) + 5,
        tier3[0]: (1 << 63) + 11,
        plates[0]: (1 << 63) + 3,
    }
    big_part_blocks = _dag_blocks(recipes, selected, adv_target, big_partial_amt, stock=big_partial_seed)
    big_part_req, _, big_part_cost = _eval_blocks(recipes, big_part_blocks, adv_target, big_partial_amt)
    big_part_stock = dict(big_part_req)
    for k, v in big_partial_seed.items():
        big_part_stock[k] = max(big_part_stock.get(k, 0), v)
    big_specs.append({
        "stock_name": "exact-big-partial",
        "target": adv_target,
        "amount": big_partial_amt,
        "expected": "feasible",
        "exact_total": True,
        "blocks": big_part_blocks,
        "stock": big_part_stock,
        "cost": big_part_cost,
        "tier": "P0",
    })
    # 4) Big-number shortage preview (certified infeasible by potential)
    big_short_amt = (1 << 63) + 33
    big_short_stock = _cut_one_unit(big_dag_req, w.potential, adv_target, big_short_amt)
    big_specs.append({
        "stock_name": "exact-big-shortage",
        "target": adv_target,
        "amount": big_short_amt,
        "expected": "infeasible",
        "exact_total": True,
        "blocks": None,
        "stock": big_short_stock,
        "cost": None,
        "tier": "P0",
    })

    return w, targets_spec, stocks, proofs, big_specs


def build_sparse_alternatives(seed):
    """Scenarios 5 & 10: large ordinary DAG with only ~10% nodes having 2-3 alternate routes."""
    rng = random.Random(seed ^ 0x51A1)
    w = generate.Workload(f"player-sparse-alternatives-seed{seed}", "player-sparse-alternatives", 1, seed, 1)
    primary_sel, fallback_sel = {}, {}
    width, depth = 12, 8
    raws = [f"raw/mat-{i}" for i in range(width)]
    alt_raws = [f"raw/alt-{i}" for i in range(width)]
    for key in raws + alt_raws:
        w.potential[key] = 1

    prev = raws
    for lvl in range(depth):
        curr = [f"stage/{lvl}/item-{i}" for i in range(width)]
        for i, key in enumerate(curr):
            w.potential[key] = 2 ** (lvl + 1)
            left, right = prev[i], prev[(i + 1) % width]
            # Primary modern machine route (batch 4 or 1)
            if (lvl + i) % 10 == 0:
                # Sparse alternative node (~10%): modern high-yield route + legacy/alt-feed route + duplicate source
                fast = w.add(key, 4, {left: 4, right: 4}, cost=2)
                legacy = w.add(key, 1, {left: 1, right: 1}, cost=2)
                alt_feed = w.add(
                    key,
                    2,
                    {alt_raws[i]: 2 ** (lvl + 2)},
                    cost=3,
                )
                # High-tier overclocked machine route (batch 8, lower per-unit cost)
                w.add(key, 8, {left: 8, right: 8}, cost=3)
                primary_sel[key] = fast
                fallback_sel[key] = alt_feed
            else:
                # Ordinary single-route node (~90%)
                route = w.add(key, 1, {left: 1, right: 1}, cost=1)
                primary_sel[key] = route
                fallback_sel[key] = route
        prev = curr

    target = "player/sparse-alt-reactor"
    inputs = {prev[i]: 1 for i in range(6)}
    w.potential[target] = sum(w.potential[k] * v for k, v in inputs.items())
    t_route = w.add(target, 1, inputs, cost=1)
    primary_sel[target] = t_route
    fallback_sel[target] = t_route

    _add_catalog_noise(w, rng, 400, prefix="unrelated")
    rng.shuffle(w.recipes)
    _check_potential(w)

    recipes = {r.name: r for r in w.recipes}
    targets_spec = [(target, [1, 65])]
    proofs = {}

    primary_stock = Counter()
    for _, amounts in targets_spec:
        for amount in amounts:
            blocks = _dag_blocks(recipes, primary_sel, target, amount)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                primary_stock[k] = max(primary_stock[k], v)
            proofs[("primary-ready", target, amount)] = ("feasible", blocks, cost)

    # fallback-mix: primary raws are halved/insufficient, alt_raws supply the fallback routes
    fallback_stock = Counter()
    for _, amounts in targets_spec:
        for amount in amounts:
            blocks = _dag_blocks(recipes, fallback_sel, target, amount)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                fallback_stock[k] = max(fallback_stock[k], v)
            proofs[("fallback-mix", target, amount)] = ("feasible", blocks, cost)

    # all-short: certified infeasible across all routes
    all_short = _cut_one_unit(primary_stock, w.potential, target, 1)
    for _, amounts in targets_spec:
        for amount in amounts:
            proofs[("all-short", target, amount)] = ("infeasible", None, None)

    stocks = {
        "primary-ready": dict(primary_stock),
        "fallback-mix": dict(fallback_stock),
        "all-short": dict(all_short),
    }
    return w, targets_spec, stocks, proofs, []


def build_compression_dag(seed):
    """Scenarios 7 & 11.2.8: multi-tier compress/decompress cycles embedded in ordinary DAG."""
    rng = random.Random(seed ^ 0xC099)
    w = generate.Workload(f"player-compression-dag-seed{seed}", "player-compression-dag", 1, seed, 1)
    metals = ("iron", "copper", "gold", "steel")
    recipes_by_key = {}

    for m in metals:
        nugget, ingot, block, comp2 = f"{m}/nugget", f"{m}/ingot", f"{m}/block", f"{m}/compressed-2x"
        w.potential.update({nugget: 1, ingot: 9, block: 81, comp2: 729})
        # Bidirectional 9:1 compression/decompression loops
        recipes_by_key[(m, "n2i")] = w.add(ingot, 1, {nugget: 9}, cost=1)
        recipes_by_key[(m, "i2n")] = w.add(nugget, 9, {ingot: 1}, cost=1)
        recipes_by_key[(m, "i2b")] = w.add(block, 1, {ingot: 9}, cost=1)
        recipes_by_key[(m, "b2i")] = w.add(ingot, 9, {block: 1}, cost=1)
        recipes_by_key[(m, "b2c")] = w.add(comp2, 1, {block: 9}, cost=1)
        recipes_by_key[(m, "c2b")] = w.add(block, 9, {comp2: 1}, cost=1)

    # Ordinary downstream DAG consuming mixed compression tiers of the same metals
    wire = "dag/fine-wire"
    plate = "dag/heavy-plate"
    frame = "dag/dense-frame"
    target = "player/compressed-machine"
    w.potential[wire] = 4 * w.potential["copper/nugget"] + w.potential["gold/nugget"]
    w.potential[plate] = 2 * w.potential["iron/ingot"] + w.potential["steel/ingot"]
    w.potential[frame] = w.potential["iron/block"] + w.potential["steel/block"] + w.potential["copper/ingot"]
    w.potential[target] = 2 * w.potential[wire] + 2 * w.potential[plate] + w.potential[frame] + w.potential["gold/block"]

    r_wire = w.add(wire, 1, {"copper/nugget": 4, "gold/nugget": 1}, cost=1)
    r_plate = w.add(plate, 1, {"iron/ingot": 2, "steel/ingot": 1}, cost=1)
    r_frame = w.add(frame, 1, {"iron/block": 1, "steel/block": 1, "copper/ingot": 1}, cost=1)
    r_target = w.add(target, 1, {wire: 2, plate: 2, frame: 1, "gold/block": 1}, cost=1)

    _add_catalog_noise(w, rng, 200, prefix="noise")
    rng.shuffle(w.recipes)
    _check_potential(w)

    recipes = {r.name: r for r in w.recipes}
    targets_spec = [(target, [1, 128])]

    def make_compression_blocks(amount):
        # Need per 1 target:
        # copper: 8 nuggets + 1 ingot -> decompress 1 block -> 9 ingots; decompress 1 ingot -> 9 nuggets
        # gold: 2 nuggets + 1 block -> decompress 1 ingot -> 9 nuggets; compress 9 ingots -> 1 block (or use comp2)
        # iron: 4 ingots + 1 block -> compress 45 nuggets -> 5 ingots; decompress 1 comp2 -> 9 blocks
        # steel: 2 ingots + 1 block -> decompress 1 block -> 9 ingots; compress 9 ingots -> 1 block
        steps = [
            # Copper: start from blocks -> decompress to ingots & nuggets
            (recipes_by_key[("copper", "b2i")], (amount * 2 + 8) // 9),
            (recipes_by_key[("copper", "i2n")], (amount * 8 + 8) // 9),
            # Gold: start from comp2 -> blocks + ingots -> nuggets
            (recipes_by_key[("gold", "c2b")], (amount * 2 + 8) // 9),
            (recipes_by_key[("gold", "b2i")], (amount + 8) // 9),
            (recipes_by_key[("gold", "i2n")], (amount * 2 + 8) // 9),
            # Iron: nuggets -> ingots for plates, ingots -> blocks for frame
            (recipes_by_key[("iron", "n2i")], amount * 4),
            (recipes_by_key[("iron", "i2b")], amount),
            # Steel: nuggets -> ingots -> blocks
            (recipes_by_key[("steel", "n2i")], amount * 11),
            (recipes_by_key[("steel", "i2b")], amount),
            # Assemble DAG
            (r_wire, amount * 2),
            (r_plate, amount * 2),
            (r_frame, amount),
            (r_target, amount),
        ]
        return [(1, [(name, cnt) for name, cnt in steps if cnt > 0])]

    scattered = Counter()
    proofs = {}
    for _, amounts in targets_spec:
        for amount in amounts:
            blocks = make_compression_blocks(amount)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                scattered[k] = max(scattered[k], v)
            proofs[("scattered-tiers", target, amount)] = ("feasible", blocks, cost)

    # cycle-no-seed: empty stock despite bidirectional conversion loops
    cycle_no_seed = {}
    for _, amounts in targets_spec:
        for amount in amounts:
            proofs[("cycle-no-seed", target, amount)] = ("infeasible", None, None)

    stocks = {
        "scattered-tiers": dict(scattered),
        "cycle-no-seed": dict(cycle_no_seed),
    }

    # Big-number compression/decompression order (> 2^63)
    big_comp_amt = (1 << 63) + 9
    big_comp_blocks = make_compression_blocks(big_comp_amt)
    big_comp_req, _, big_comp_cost = _eval_blocks(recipes, big_comp_blocks, target, big_comp_amt)
    big_specs = [{
        "stock_name": "exact-big-compression",
        "target": target,
        "amount": big_comp_amt,
        "expected": "feasible",
        "exact_total": True,
        "blocks": big_comp_blocks,
        "stock": big_comp_req,
        "cost": big_comp_cost,
        "tier": "P0",
    }]

    return w, targets_spec, stocks, proofs, big_specs


def build_mixed_byproduct_tag(seed):
    """Scenarios 6 & 8: isolated byproducts + sibling byproduct reuse + exact vs tag contention."""
    rng = random.Random(seed ^ 0xB7A6)
    w = generate.Workload(f"player-mixed-byproduct-tag-seed{seed}", "player-mixed-byproduct-tag", 1, seed, 1)
    width = 8

    # Raw materials and plank/ingot tags
    for i in range(width):
        w.potential[f"raw/exact-{i}"] = 1
        w.potential[f"raw/alt-{i}"] = 1
        w.potential[f"raw/ore-{i}"] = 1
        w.potential[f"waste/slag-{i}"] = 0
        tag = f"tag/group-{i}"
        w.tags.add(tag)
        w.potential[tag] = 1
        # Both exact-i and alt-i satisfy tag/group-i
        w.add(tag, 1, {f"raw/exact-{i}": 1}, cost=0)
        w.add(tag, 1, {f"raw/alt-{i}": 1}, cost=0)

    tag_alt_routes = {
        f"tag/group-{i}": next(r.name for r in w.recipes if r.output == f"tag/group-{i}" and f"raw/alt-{i}" in r.inputs)
        for i in range(width)
    }

    # Ore processing: produces main metal + reusable sibling byproduct + unconsumed waste slag
    main_routes = {}
    side_fallback = {}
    washed_routes = {}
    for i in range(width):
        washed = f"chem/washed-{i}"
        main = f"chem/main-{i}"
        side = f"chem/byproduct-{i}"
        part = f"chem/unit-{i}"
        w.potential.update({washed: 2, main: 2, side: 1, part: 5})
        # Step with unconsumed waste byproduct (Scenario 8.1)
        washed_routes[i] = w.add(washed, 1, {f"raw/ore-{i}": 2}, {f"waste/slag-{i}": 1}, cost=1)
        # Co-production: washed -> main + side (Scenario 8.2/8.3/8.4)
        main_routes[i] = w.add(main, 1, {washed: 1, f"raw/ore-{i}": 1}, {side: 1}, cost=2)
        # Expensive standalone side route if needed
        side_fallback[i] = w.add(side, 1, {f"raw/ore-{i}": 2}, cost=4)
        # Exact input (raw/exact-i) competes with fuzzy tag input (tag/group-i) (Scenario 6.7)
        w.add(
            part,
            1,
            {main: 1, side: 1, f"raw/exact-{i}": 1, f"tag/group-{i}": 1},
            cost=1,
        )

    part_routes = {
        i: next(r.name for r in w.recipes if r.output == f"chem/unit-{i}")
        for i in range(width)
    }
    target = "player/chem-plant-core"
    inputs = {f"chem/unit-{i}": 1 for i in range(width)}
    w.potential[target] = sum(w.potential[k] * v for k, v in inputs.items())
    r_target = w.add(target, 1, inputs, cost=1)

    _add_catalog_noise(w, rng, 200, prefix="noise")
    rng.shuffle(w.recipes)
    _check_potential(w)

    recipes = {r.name: r for r in w.recipes}
    targets_spec = [(target, [1, 64])]

    def make_coop_blocks(amount):
        steps = []
        for i in range(width):
            steps.append((washed_routes[i], amount))
            steps.append((main_routes[i], amount))
            steps.append((tag_alt_routes[f"tag/group-{i}"], amount))
            steps.append((part_routes[i], amount))
        steps.append((r_target, amount))
        return [(1, steps)]

    coop_stock = Counter()
    proofs = {}
    for _, amounts in targets_spec:
        for amount in amounts:
            blocks = make_coop_blocks(amount)
            req, _, cost = _eval_blocks(recipes, blocks, target, amount)
            for k, v in req.items():
                coop_stock[k] = max(coop_stock[k], v)
            proofs[("coop-stock", target, amount)] = ("feasible", blocks, cost)

    # Also pre-stock partial main product (Scenario 8.5) without breaking feasibility
    for i in range(0, width, 2):
        coop_stock[f"chem/main-{i}"] += 16

    tag_short = _cut_one_unit(coop_stock, w.potential, target, 1)
    for _, amounts in targets_spec:
        for amount in amounts:
            proofs[("tag-short", target, amount)] = ("infeasible", None, None)

    stocks = {
        "coop-stock": dict(coop_stock),
        "tag-short": dict(tag_short),
    }
    return w, targets_spec, stocks, proofs, []


def write_player_case(builder_fn, directory, seed):
    w, targets_spec, stocks, proofs, big_specs = builder_fn(seed)
    names, handles, n_real, ordered = generate.items_and_recipes(w)
    ids = {r.name: i for i, r in enumerate(ordered)}
    data = generate.encode(w)
    digest = hashlib.sha256(data).hexdigest()

    prefix = directory / w.name
    prefix.with_suffix(".awr").write_bytes(data)
    prefix.with_suffix(".names.tsv").write_text(
        "".join(f"{handles[k]}\tplayer:{k}\t{k}\n" for k in names), encoding="utf-8"
    )
    prefix.with_suffix(".targets.tsv").write_text(
        "# handle\tname\tamounts\n"
        + "".join(
            f"{handles[t]}\t{t}\t{','.join(map(str, amounts))}\n"
            for t, amounts in targets_spec
        ),
        encoding="utf-8",
    )
    produced = {r.output for r in ordered} | {k for r in ordered for k in r.sides}
    counts = {
        "n_real": n_real,
        "n_item": len(names),
        "n_recipe": len(ordered),
        "n_recipe_raw": len(ordered),
        "n_tag_recipe": sum(r.cost == 0 for r in ordered),
        "n_produced": len(produced - w.tags),
        "n_leaf": n_real - len(produced - w.tags),
        "r2i_edges": sum(len(r.inputs) for r in ordered),
        "r2o_edges": sum(1 + len(r.sides) for r in ordered),
        "ws_edges": sum(r.cost > 0 for r in ordered),
    }
    prefix.with_suffix(".meta.tsv").write_text(
        f"# key\tvalue\nawr_sha256\t{digest}\n"
        + "".join(f"{k}\t{v}\n" for k, v in counts.items()),
        encoding="utf-8",
    )

    profiles_out = {}
    for name, stock in stocks.items():
        if any(not 0 < v < (1 << 63) for v in stock.values()):
            raise ValueError(f"{w.name}/{name}: stock outside signed long")
        profile = {str(handles[k]): v for k, v in sorted(stock.items()) if v}
        profiles_out[name] = {"stock": profile}
        prefix.with_suffix(f".stock.{name}.tsv").write_text(
            "# handle\tamount\n" + "".join(f"{k}\t{v}\n" for k, v in profile.items()),
            encoding="utf-8",
        )

    def saved_blocks(blocks):
        return [
            {"repeat": repeat, "steps": [[ids[r], count] for r, count in steps]}
            for repeat, steps in blocks
        ]

    oracles = {}
    for (stock_name, target, amount), (expected, blocks, cost) in proofs.items():
        qkey = f"{stock_name}/{handles[target]}/{amount}"
        entry = {"expected": expected}
        if expected == "feasible":
            entry["witness_cost"] = cost
            entry["witness"] = saved_blocks(blocks)
        elif expected == "infeasible":
            stock_pot = sum(v * w.potential[k] for k, v in stocks[stock_name].items())
            entry["certificate"] = {
                "kind": "nonincreasing-material-potential",
                "stock_potential": stock_pot,
                "target_potential": amount * w.potential[target],
            }
        oracles[qkey] = entry

    big_requests = []
    for spec in big_specs:
        target = spec["target"]
        target_handle = handles[target]
        amount = spec["amount"]
        stock_name = spec["stock_name"]
        stock_file = f"{w.name}.stock.{stock_name}.tsv"
        big_stock = {
            str(handles[k]): str(v)
            for k, v in sorted(spec["stock"].items(), key=lambda item: handles[item[0]])
            if v > 0
        }
        (directory / stock_file).write_text(
            "# handle\tamount\n" + "".join(f"{k}\t{v}\n" for k, v in big_stock.items()),
            encoding="utf-8",
        )
        item = {
            "key": f"{stock_name}/{target_handle}/{amount}",
            "stock_name": stock_name,
            "stock_file": stock_file,
            "target": target_handle,
            "name": target,
            "amount": str(amount),
            "witness_ref": None,
            "expected": spec["expected"],
            "exact_total": spec["exact_total"],
            "stock": big_stock,
            "tier": spec.get("tier", "P0"),
        }
        if spec["expected"] == "feasible":
            item["witness"] = [
                {"repeat": str(rep), "steps": [[ids[r], str(cnt)] for r, cnt in steps]}
                for rep, steps in spec["blocks"]
            ]
            item["witness_cost"] = str(spec["cost"])
            item["witness_exceeds_long_items"] = sum(
                v > MAX_LONG for v in spec["stock"].values()
            )
            item["witness_checks"] = {}
        else:
            stock_pot = sum(v * w.potential[k] for k, v in spec["stock"].items())
            item["certificate"] = {
                "kind": "nonincreasing-material-potential",
                "stock_potential": str(stock_pot),
                "target_potential": str(amount * w.potential[target]),
            }
        big_requests.append(item)

    return {
        "dataset": w.name,
        "family": w.family,
        "scale": 1,
        "seed": seed,
        "awr_sha256": digest,
        "counts": counts,
        "profiles": profiles_out,
        "query_oracles": oracles,
        "targets": [
            {"target": handles[t], "name": t, "amounts": list(amounts)}
            for t, amounts in targets_spec
        ],
        "mass_potential": {str(handles[k]): v for k, v in w.potential.items() if k in handles},
        "big_requests": big_requests,
    }


def validate_case(case, graph):
    """Independently validate player scenario witnesses, potentials, and big requests."""
    recipes = {
        str(i): generate.Recipe(
            str(i),
            str(r.out + 1),
            r.out_amt,
            {str(k + 1): v for k, v in r.inputs},
            {str(k + 1): v for k, v in r.byproducts},
            r.cost,
        )
        for i, r in enumerate(graph.recipes)
    }
    potential = case["mass_potential"]
    for r in recipes.values():
        incoming = sum(v * potential[k] for k, v in r.inputs.items())
        outgoing = r.amount * potential[r.output] + sum(
            v * potential[k] for k, v in r.sides.items()
        )
        if incoming < outgoing:
            raise ValueError(f"{case['dataset']}: material potential violated by recipe {r.name}")

    for qkey, oracle in case["query_oracles"].items():
        stock_name, target_s, amount_s = qkey.split("/")
        amount = int(amount_s)
        stock = case["profiles"][stock_name]["stock"]
        expected = oracle["expected"]
        if expected == "feasible":
            blocks = [
                (b["repeat"], [(str(rid), cnt) for rid, cnt in b["steps"]])
                for b in oracle["witness"]
            ]
            req, cost = modpack.prefix_summary(recipes, blocks, target_s, amount)
            if cost != oracle["witness_cost"] or any(stock.get(k, 0) < v for k, v in req.items()):
                raise ValueError(f"{case['dataset']}/{qkey}: invalid witness")
        elif expected == "infeasible":
            avail = sum(v * potential[k] for k, v in stock.items())
            dem = amount * potential[target_s]
            if avail >= dem or oracle["certificate"]["stock_potential"] != avail:
                raise ValueError(f"{case['dataset']}/{qkey}: invalid shortage certificate")

    for big in case.get("big_requests", ()):
        stock = {k: int(v) for k, v in big["stock"].items()}
        target_s = str(big["target"])
        amount = int(big["amount"])
        if big["expected"] == "feasible":
            blocks = [
                (int(b["repeat"]), [(str(rid), int(cnt)) for rid, cnt in b["steps"]])
                for b in big["witness"]
            ]
            req, cost = modpack.prefix_summary(recipes, blocks, target_s, amount)
            if str(cost) != big["witness_cost"] or any(stock.get(k, 0) < v for k, v in req.items()):
                raise ValueError(f"{case['dataset']}/{big['key']}: invalid big witness")
        elif big["expected"] == "infeasible":
            avail = sum(v * potential[k] for k, v in stock.items())
            dem = amount * potential[target_s]
            if avail >= dem or big["certificate"]["stock_potential"] != str(avail):
                raise ValueError(f"{case['dataset']}/{big['key']}: invalid big shortage certificate")


BUILDERS = {
    "tech-tree-dag": build_tech_tree_dag,
    "sparse-alternatives": build_sparse_alternatives,
    "compression-dag": build_compression_dag,
    "mixed-byproduct-tag": build_mixed_byproduct_tag,
}


def generate_suite(directory, seed=DEFAULT_SEED, families=FAMILIES):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=False)
    cases = [write_player_case(BUILDERS[f], directory, seed) for f in families]
    suite = {
        "schema": SCHEMA,
        "generator_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "kind": "player-realistic-awr-v3",
        "cases": cases,
    }
    (directory / "suite.json").write_text(
        json.dumps(suite, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )
    return suite


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="new output directory")
    parser.add_argument("--seed", type=int, default=DEFAULT_SEED)
    parser.add_argument("--families", nargs="+", choices=FAMILIES, default=FAMILIES)
    args = parser.parse_args()
    suite = generate_suite(args.output, args.seed, args.families)
    total_q = sum(len(c["query_oracles"]) for c in suite["cases"])
    total_big = sum(len(c.get("big_requests", ())) for c in suite["cases"])
    print(f"Generated {len(suite['cases'])} player graphs / {total_q} ordinary + {total_big} big queries: {args.output}")


if __name__ == "__main__":
    main()
