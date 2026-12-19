package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Direct batches paid entirely by visible inventory. A failed split leaves the full search available. */
final class V3StockInputs<K> {
    private final CraftGraph<K> graph;
    private final Map<K, Long> used = new HashMap<>();
    private final Map<K, Long> gross = new HashMap<>();
    private final Map<CraftPattern<K>, Long> fired = new IdentityHashMap<>();

    private V3StockInputs(CraftGraph<K> graph) {
        this.graph = graph;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount) {
        var routes = graph.patternsFor(target);
        if (routes.isEmpty() || routes.size() > 64) return null;
        var first = routes.getFirst();
        long output = first.outputAmount();
        long remaining = Sat.ceilDiv(amount, output);
        if (Sat.mul(remaining, output) >= Sat.SAT) return null;
        // Reject a mandatory unstocked input before allocating the withdrawal maps.
        if (routes.size() == 1 && !graph.hasTagConversions() && !first.inputs().isEmpty()
                && graph.stock(first.inputs().getFirst().key()) == 0) return null;
        var allocation = new V3StockInputs<>(graph);
        allocation.gross.put(target, amount);
        if (routes.size() == 1) {
            if (!allocation.pay(first, remaining)) return null;
        } else {
            // A split across equal-yield expansions still reaches the target-only firing bound.
            if (graph.hasByproducts() || graph.hasTagConversions()) return null;
            for (var route : routes) {
                if (route.outputAmount() != output || route.executionCost() != first.executionCost()
                        || route.hasStatefulInputs() || !route.executionSlots().isEmpty()) return null;
                if (remaining == 0) continue;
                PlanningCancellation.check();
                long copies = remaining;
                for (var input : route.inputs()) {
                    long available = graph.stock(input.key()) - allocation.used.getOrDefault(input.key(), 0L);
                    copies = Math.min(copies, available / input.amount());
                }
                if (copies == 0) continue;
                if (!allocation.pay(route, copies)) return null;
                remaining -= copies;
            }
            if (remaining > 0) return null;
        }
        return new CraftPlan<>(true, true, allocation.fired, allocation.used, Map.of(), Map.of(),
                allocation.gross, allocation.gross.size(), false);
    }

    private boolean pay(CraftPattern<K> route, long copies) {
        if (route.executionCost() <= 0 || !route.executionSlots().isEmpty()) return false;
        if (graph.maySupplyAsSide(route.output())) return false;
        for (var input : route.inputs()) {
            PlanningCancellation.check();
            if (input.reusableStockSource() != null || input.returned() && input.uses() != CraftInput.INFINITE_USES)
                return false;
            K key = input.key();
            long need = input.unitsFor(copies);
            if (need >= Sat.SAT || graph.maySupplyAsSide(key)) return false;
            var sources = graph.patternsFor(key);
            if (!sources.isEmpty() && sources.getFirst().executionCost() == 0) {
                if (input.returned() || !payTag(key, sources, need)) return false;
            } else if (!draw(key, need)) return false;
        }
        fired.put(route, copies);
        return true;
    }

    private boolean payTag(K tag, List<CraftPattern<K>> members, long need) {
        if (gross.merge(tag, need, Sat::add) >= Sat.SAT) return false;
        for (var member : members) {
            PlanningCancellation.check();
            if (member.executionCost() != 0) return false;
            var input = member.inputs().getFirst();
            K key = input.key();
            if (graph.maySupplyAsSide(key)) return false;
            long available = graph.stock(key) - used.getOrDefault(key, 0L);
            long units = Math.min(need, available / input.amount());
            if (units == 0) continue;
            if (!draw(key, units * input.amount())) return false;
            fired.merge(member, units, Sat::add);
            need -= units;
            if (need == 0) return true;
        }
        return false;
    }

    private boolean draw(K key, long count) {
        long total = used.merge(key, count, Sat::add);
        if (total >= Sat.SAT || total > graph.stock(key)) return false;
        gross.put(key, total);
        return true;
    }
}
