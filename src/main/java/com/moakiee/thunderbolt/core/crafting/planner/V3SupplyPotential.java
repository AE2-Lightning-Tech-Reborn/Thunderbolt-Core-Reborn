package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A sparse nonnegative material potential on the original primary and side producers. */
final class V3SupplyPotential<K> {
    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final Map<K, Long> weights = new HashMap<>();
    private final ArrayDeque<K> pending = new ArrayDeque<>();
    private long deficit;

    private V3SupplyPotential(CraftGraph<K> graph, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.budget = budget;
    }

    static <K> boolean provesShortage(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || graph.stock(target) >= amount
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return false;
        // Unit weights close many exchange cycles exactly. A finer scale can represent
        // fractional input costs without spending the whole slice on a growing cycle.
        return new V3SupplyPotential<>(graph, budget.slice(budget.remaining() / 2)).prove(target, amount, 1)
                || new V3SupplyPotential<>(graph, budget).prove(target, amount, 1L << 20);
    }

    private boolean prove(K target, long amount, long scale) {
        deficit = Sat.mul(amount - graph.stock(target), scale);
        if (deficit >= Sat.SAT) return false;
        weights.put(target, scale);
        pending.add(target);
        // Raising a weight can only invalidate producers of that key. At quiescence
        // no firing increases total weight, and initial stock is still below demand.
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.removeFirst();
            var sides = graph.sideProducers(key);
            if (sides == null || !budget.spend() || !cover(graph.patternsFor(key)) || !cover(sides)) return false;
        }
        return true;
    }

    private boolean cover(List<CraftPattern<K>> routes) {
        for (var route : routes) {
            PlanningCancellation.check();
            long work = 1L + route.byproducts().size() + 2L * route.inputs().size();
            if (work > budget.remaining() || !budget.spend((int) work) || !V3StockSupport.ordinary(route)) return false;
            long made = Sat.mul(route.outputAmount(), weights.getOrDefault(route.output(), 0L));
            for (var side : route.byproducts())
                made = Sat.add(made, Sat.mul(side.amount(), weights.getOrDefault(side.key(), 0L)));
            if (made >= Sat.SAT) return false;
            long paid = 0;
            for (var input : route.inputs())
                paid = Sat.add(paid, Sat.mul(input.amount(), weights.getOrDefault(input.key(), 0L)));
            if (paid < made && !raise(route.inputs(), made - paid)) return false;
        }
        return true;
    }

    // Prefer a leaf, then the smallest weight increase. A poor choice only loses a proof.
    private boolean raise(List<CraftInput<K>> inputs, long gap) {
        K chosen = null;
        long increase = Sat.SAT;
        boolean leaf = false;
        for (var input : inputs) {
            K key = input.key();
            long extra = Sat.ceilDiv(gap, input.amount());
            if (Sat.mul(extra, graph.stock(key)) >= deficit) continue;
            boolean raw = graph.patternsFor(key).isEmpty() && !graph.maySupplyAsSide(key);
            if (chosen == null || raw && !leaf || raw == leaf && extra < increase) {
                chosen = key;
                increase = extra;
                leaf = raw;
            }
        }
        if (chosen == null || weights.merge(chosen, increase, Sat::add) >= Sat.SAT) return false;
        deficit -= increase * graph.stock(chosen);
        pending.addLast(chosen);
        return true;
    }
}
