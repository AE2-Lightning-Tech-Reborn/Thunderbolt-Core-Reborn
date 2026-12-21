package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Comparator;
import java.util.HashMap;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Price a single outstanding bill through whole-lot conversions, paying
 * from real inventory at each stop. Costs are nonnegative, so open cheaper
 * paths first. Reopen an ingredient only when fewer units are requested.
 */
record V3StockPurchase<K>(K key, long amount, V3StockPurchase<K> parent,
        CraftPattern<K> recipe, long batches, int depth, long cost) {
    private boolean uses(K input) {
        for (var v = this; v != null; v = v.parent) if (input.equals(v.key)) return true;
        return false;
    }

    static <K> boolean unary(CraftPattern<K> p) {
        return p.inputs().size() == 1 && p.byproducts().isEmpty() && V3StockSupport.ordinary(p);
    }

    static <K> V3StockPurchase<K> find(CraftGraph<K> graph, K key, long need, Set<K> excluded,
            ToLongFunction<K> available, long limit, CraftPlannerV3.Budget budget) {
        var open = new PriorityQueue<>(Comparator.<V3StockPurchase<K>>comparingLong(V3StockPurchase::cost)
                .thenComparingInt(V3StockPurchase::depth));
        var closed = new HashMap<K, Long>();
        V3StockPurchase<K> paid = null;
        open.add(new V3StockPurchase<>(key, need, null, null, 0, 0, 0));
        while (!open.isEmpty()) {
            PlanningCancellation.check();
            var request = open.remove();
            if (request.cost >= limit) break;
            if (request.depth >= V3ResidualProof.MAX_RECIPES
                    || request.amount >= closed.getOrDefault(request.key, Sat.SAT)) continue;
            closed.put(request.key, request.amount);
            var routes = graph.patternsFor(request.key);
            if (!budget.spend(1 + routes.size())) return null;
            int visits = 0;
            for (var p : routes) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                if (!unary(p)) continue;
                var slot = p.inputs().getFirst();
                K from = slot.key();
                if (excluded.contains(from) || request.uses(from)) continue;
                long copies = Sat.ceilDiv(request.amount, p.outputAmount());
                long cost = Sat.add(request.cost, Sat.mul(copies, p.executionCost()));
                long wanted = Sat.mul(copies, slot.amount());
                if (cost >= limit || wanted >= Sat.SAT) continue;
                long missing = wanted - available.applyAsLong(from);
                if (missing >= closed.getOrDefault(from, Sat.SAT)) continue;
                var next = new V3StockPurchase<>(from, missing, request, p, copies, request.depth + 1, cost);
                if (missing > 0) open.add(next);
                else {
                    paid = next;
                    limit = cost;
                }
            }
        }
        return paid;
    }
}
