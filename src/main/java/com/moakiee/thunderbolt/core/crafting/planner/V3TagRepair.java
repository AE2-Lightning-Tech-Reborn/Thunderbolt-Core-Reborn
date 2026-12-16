package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;
import com.moakiee.thunderbolt.core.crafting.planner.flow.UnitMaterialFlow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;

/** Hold physical batches fixed and reassign all tag members together, after direct draws. */
final class V3TagRepair {
    private V3TagRepair() {}

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlannerV3.Budget budget, BoundedIntegerLinearSolver.WorkBudget flowBudget) {
        if (preview.firings().isEmpty() || !preview.usedReusableStock().isEmpty()) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var demand = new HashMap<K, Long>();
        var supply = new HashMap<K, Long>();
        demand.put(target, amount);
        for (var entry : preview.firings().entrySet()) {
            PlanningCancellation.check();
            var pattern = entry.getKey();
            long times = entry.getValue();
            if (!budget.spend() || times <= 0 || pattern.hasStatefulInputs()) return null;
            if (pattern.executionCost() == 0) continue;
            if (!budget.spend(pattern.inputs().size() + pattern.byproducts().size())) return null;
            counts.put(pattern, times);
            if (supply.merge(pattern.output(), Sat.mul(times, pattern.outputAmount()), Sat::add) >= Sat.SAT)
                return null;
            for (var by : pattern.byproducts())
                if (supply.merge(by.key(), Sat.mul(times, by.amount()), Sat::add) >= Sat.SAT) return null;
            for (var slot : pattern.inputs())
                if (demand.merge(slot.key(), Sat.mul(times, slot.amount()), Sat::add) >= Sat.SAT) return null;
        }

        var items = new LinkedHashSet<K>();
        var conversions = new ArrayList<CraftPattern<K>>();
        for (var entry : demand.entrySet()) {
            PlanningCancellation.check();
            K key = entry.getKey();
            if (entry.getValue() <= Sat.add(graph.ordinaryStock(key), supply.getOrDefault(key, 0L))) continue;
            int start = conversions.size();
            for (var route : graph.patternsFor(key)) {
                if (!budget.spend()) return null;
                if (route.executionCost() != 0) continue;
                conversions.add(route);
                items.add(route.inputs().getFirst().key());
            }
            if (conversions.size() == start) return null;
            items.add(key);
        }
        if (conversions.isEmpty()) return null;
        var flow = UnitMaterialFlow.trySolve(graph, new ArrayList<>(items), conversions, demand, supply, flowBudget);
        if (flow == null || flow.firings() == null) return null;
        counts.putAll(flow.firings());
        return CraftPlannerV3.replay(graph, counts, target, amount);
    }
}
