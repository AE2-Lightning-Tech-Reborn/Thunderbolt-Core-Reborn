package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A productive firing consumes one seed and emits one successor. A simple chain of unary
 * transformations can return the successor to the seed. Only disjoint, single-consumer states
 * are eligible. The contracted batch needs one real seed from the surrounding material DAG.
 */
record V3TokenLoop<K>(CraftPattern<K> product, long count, K seed, List<CraftPattern<K>> returns) {
    private static final int MAX_STATES = 32;
    private static final int MAX_SEED_ROUTES = 8;

    static <K> V3TokenLoop<K> find(CraftGraph<K> graph, CraftPattern<K> product, long count,
            CraftPlannerV3.Budget budget) {
        if (product.byproducts().size() != 1) return null;
        var side = product.byproducts().getFirst();
        if (side.amount() != 1 || side.key().equals(product.output())) return null;
        for (var input : product.inputs()) {
            if (!budget.spend()) return null;
            K seed = input.key();
            if (input.amount() != 1 || seed.equals(product.output())) continue;
            if (seed.equals(side.key())) return new V3TokenLoop<>(product, count, seed, List.of());
            if (graph.patternsFor(seed).size() > MAX_SEED_ROUTES) continue;
            var chain = path(graph, side.key(), seed, budget);
            if (chain != null) return new V3TokenLoop<>(product, count, seed, chain);
        }
        return null;
    }

    /** Search backwards from the desired seed, following only exact, ordinary unit transfers. */
    @SuppressWarnings("deprecation")
    private static <K> List<CraftPattern<K>> path(CraftGraph<K> graph, K side, K seed,
            CraftPlannerV3.Budget budget) {
        var next = new HashMap<K, CraftPattern<K>>();
        var queue = new ArrayDeque<K>();
        queue.add(seed);
        while (!queue.isEmpty()) {
            K to = queue.removeFirst();
            for (var p : graph.patternsFor(to)) {
                if (!budget.spend()) return null;
                if (!p.output().equals(to) || p.executionCost() == 0 || p.hasStatefulInputs()
                        || !p.byproducts().isEmpty() || !p.executionSlots().isEmpty()
                        || p.outputAmount() != 1 || p.inputs().size() != 1) continue;
                var input = p.inputs().getFirst();
                K from = input.key();
                if (input.amount() != 1 || !BigInteger.ONE.equals(input.exactAmount())
                        || from.equals(seed) || next.putIfAbsent(from, p) != null) continue;
                if (from.equals(side)) {
                    var chain = new ArrayList<CraftPattern<K>>();
                    for (K k = side; !k.equals(seed); k = next.get(k).output()) chain.add(next.get(k));
                    return List.copyOf(chain);
                }
                if (next.size() >= MAX_STATES) return null;
                queue.addLast(from);
            }
        }
        return null;
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount,
            Map<CraftPattern<K>, V3TokenLoop<K>> loops) {
        return replay(graph, counts, target, amount, loops, false);
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount,
            Map<CraftPattern<K>, V3TokenLoop<K>> loops, boolean allowLeafMissing) {
        if (loops.isEmpty()) return CraftPlannerV3.replay(graph, counts, target, amount, allowLeafMissing);
        var contracted = new IdentityHashMap<CraftPattern<K>, V3TokenLoop<K>>();
        for (var shape : loops.values()) {
            PlanningCancellation.check();
            long times = counts.get(shape.product);
            if (times < 2 && !shape.returns.isEmpty()) continue;
            var loop = new V3TokenLoop<>(shape.product, times, shape.seed, shape.returns);
            var batch = loop.contract();
            if (batch == null) return null;
            contracted.put(batch, loop);
            counts.remove(shape.product);
            counts.put(batch, 1L);
        }
        return expand(CraftPlannerV3.replay(graph, counts, target, amount, allowLeafMissing), contracted);
    }

    private CraftPattern<K> contract() {
        if (Sat.mul(count, product.outputAmount()) >= Sat.SAT) return null;
        var inputs = new ArrayList<CraftInput<K>>();
        for (var slot : product.inputs()) {
            long units = slot.key().equals(seed) ? 1 : Sat.mul(count, slot.amount());
            if (units >= Sat.SAT) return null;
            inputs.add(CraftInput.of(slot.key(), units));
        }
        return new CraftPattern<>(product.output(), count * product.outputAmount(), inputs, null);
    }

    /**
     * Expand only after the contracted DAG passed replay. At a stall take its earliest unfinished
     * node. All external feed and the initial seed have arrived. After j < count productive
     * firings, the first return edge can have fired fewer than j times only if still enabled.
     * Inductively, at a stall every return edge fired at least j times (extra side supplies
     * can only help). Thus a seed is available. Once production finishes, the same argument
     * drains count - 1 returns. No outside consumer or overlapping loop may take any state.
     */
    private static <K> CraftPlan<K> expand(CraftPlan<K> plan, Map<CraftPattern<K>, V3TokenLoop<K>> loops) {
        if (plan == null || loops.isEmpty()) return plan;
        var counts = new IdentityHashMap<>(plan.firings());
        var gross = new HashMap<>(plan.grossDemand());
        var states = new HashSet<K>();
        for (var entry : loops.entrySet()) {
            PlanningCancellation.check();
            var loop = entry.getValue();
            K seed = loop.seed;
            long times = loop.count;
            if (!states.add(seed) || gross.getOrDefault(seed, 0L) != 1L
                    || gross.getOrDefault(loop.product.output(), 0L) <= (times - 1) * loop.product.outputAmount()
                    || counts.remove(entry.getKey()) != 1L || counts.put(loop.product, times) != null) return null;
            gross.put(seed, times);
            for (var p : loop.returns) {
                K from = p.inputs().getFirst().key();
                if (!states.add(from) || gross.putIfAbsent(from, times - 1) != null
                        || counts.put(p, times - 1) != null) return null;
            }
        }
        if (!CraftPlannerV3.boundedOutputs(counts)) return null;
        return new CraftPlan<>(true, plan.feasible(), Map.copyOf(counts), plan.usedStock(), Map.of(), plan.missing(),
                Map.copyOf(gross), gross.size(), false);
    }
}
