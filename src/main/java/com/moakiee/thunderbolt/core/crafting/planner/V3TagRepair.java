package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver.WorkBudget;
import com.moakiee.thunderbolt.core.crafting.planner.flow.UnitMaterialFlow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/** Reassign tag members together, after reserving direct draws. Only a full replay can succeed. */
final class V3TagRepair {
    private V3TagRepair() {}

    private enum Binding { REASSIGN, EXTEND_AND_TRIM, REASSIGN_AND_TRIM }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlannerV3.Budget budget, WorkBudget flowBudget) {
        if (preview.firings().isEmpty() || !preview.usedReusableStock().isEmpty()) return null;
        return bind(graph, target, amount, preview.firings(), budget, flowBudget, Binding.REASSIGN);
    }

    // A direct input may have consumed the only usable member of a missing tag. Leave that
    // stock aside in the fixed policy, allowing it to produce a replacement for the direct use.
    // The final allocation sees the original inventory, including the reserved stock, once.
    static <K> CraftPlan<K> reserveMembers(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            ConservativeReplenishment<K> policy, int work, CraftPlannerV3.Budget budget, WorkBudget flowBudget) {
        for (var missing : preview.missing().entrySet()) {
            PlanningCancellation.check();
            for (var route : graph.patternsFor(missing.getKey())) {
                if (!budget.spend()) return null;
                if (route.executionCost() != 0) continue;
                var input = route.inputs().getFirst();
                K key = input.key();
                if (!preview.usedStock().containsKey(key) || graph.patternsFor(key).isEmpty()) continue;
                long reserve = Math.min(graph.ordinaryStock(key), Sat.mul(missing.getValue(), input.amount()));
                if (reserve <= 0 || reserve >= Sat.SAT) continue;
                if (!budget.spend(work)) return null;
                var alternate = policy.plan(target, amount, Map.of(key, -reserve));
                if (alternate == null) continue;
                var candidate = tryPlan(graph, target, amount, alternate, budget, flowBudget);
                if (candidate != null) return candidate;
            }
        }
        return null;
    }

    /** Try moving a competing consumer to an alternative fully covered by spare inventory. */
    @SuppressWarnings("deprecation")
    static <K> CraftPlan<K> substitute(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlannerV3.Budget budget, WorkBudget flowBudget) {
        if (!preview.usedReusableStock().isEmpty()) return null;
        for (var entry : preview.firings().entrySet()) {
            PlanningCancellation.check();
            var old = entry.getKey();
            if (!budget.spend(1 + old.inputs().size())) return null;
            if (old.executionCost() == 0 || !old.byproducts().isEmpty() || old.hasStatefulInputs()
                    || old.inputs().stream().noneMatch(slot -> preview.missing().containsKey(slot.key()))) continue;
            long need = Math.min(Sat.mul(entry.getValue(), old.outputAmount()),
                    preview.grossDemand().getOrDefault(old.output(), 0L));
            if (need <= 0 || need >= Sat.SAT) continue;
            next: for (var alt : graph.patternsFor(old.output())) {
                if (!budget.spend(1 + alt.inputs().size())) return null;
                if (old == alt || alt.executionCost() == 0 || !alt.executionSlots().isEmpty()
                        || !OrdinaryBatchOptimizer.ordinary(alt)) continue;
                long times = Sat.ceilDiv(need, alt.outputAmount());
                var draws = new HashMap<K, Long>();
                for (var input : alt.inputs()) {
                    long draw = draws.merge(input.key(), Sat.mul(times, input.amount()), Sat::add);
                    if (draw >= Sat.SAT || draw > graph.ordinaryStock(input.key())
                            - preview.usedStock().getOrDefault(input.key(), 0L)) continue next;
                }
                if (!budget.spend(preview.firings().size())) return null;
                var changed = new IdentityHashMap<>(preview.firings());
                changed.remove(old);
                if (changed.merge(alt, times, Sat::add) >= Sat.SAT) continue;
                // Preserve existing conversions first. Freely rebinding a chain of overlapping tags
                // may close a cycle even though only one additional conversion was needed.
                var plan = bind(graph, target, amount, changed, budget, flowBudget, Binding.EXTEND_AND_TRIM);
                if (plan == null) plan = bind(graph, target, amount, changed, budget, flowBudget, Binding.REASSIGN_AND_TRIM);
                if (plan != null) return plan;
            }
        }
        return null;
    }

    private static <K> CraftPlan<K> bind(CraftGraph<K> graph, K target, long amount,
            Map<CraftPattern<K>, Long> proposed, CraftPlannerV3.Budget budget, WorkBudget flowBudget,
            Binding binding) {
        boolean trim = binding != Binding.REASSIGN;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var demand = new HashMap<K, Long>();
        var supply = new HashMap<K, Long>();
        var sides = trim ? new HashMap<K, Long>() : null;
        demand.put(target, amount);
        int slots = 0;
        for (var entry : proposed.entrySet()) {
            PlanningCancellation.check();
            var pattern = entry.getKey();
            long times = entry.getValue();
            if (!budget.spend() || times <= 0 || pattern.hasStatefulInputs()) return null;
            if (binding != Binding.EXTEND_AND_TRIM && pattern.executionCost() == 0) continue;
            if (!budget.spend(pattern.inputs().size() + pattern.byproducts().size())) return null;
            counts.put(pattern, times);
            if (supply.merge(pattern.output(), Sat.mul(times, pattern.outputAmount()), Sat::add) >= Sat.SAT)
                return null;
            for (var by : pattern.byproducts()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                long units = Sat.mul(times, by.amount());
                if (supply.merge(by.key(), units, Sat::add) >= Sat.SAT) return null;
                if (trim) sides.merge(by.key(), units, Sat::add);
            }
            for (var slot : pattern.inputs()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                if (demand.merge(slot.key(), Sat.mul(times, slot.amount()), Sat::add) >= Sat.SAT) return null;
            }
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
        if (!conversions.isEmpty()) {
            var flow = UnitMaterialFlow.trySolve(graph, new ArrayList<>(items), conversions, demand, supply, flowBudget);
            if (flow == null || flow.firings() == null) return null;
            for (var flowEntry : flow.firings().entrySet())
                if (counts.merge(flowEntry.getKey(), flowEntry.getValue(), Sat::add) >= Sat.SAT) return null;
        } else if (!trim) return null;
        if (trim) {
            // A substitution can save an upstream batch. Side credits are only a hint when
            // trimming: removing a producer also removes every one of its credits at replay.
            if (!budget.spend(counts.size() + slots)) return null;
            for (K key : items) demand.putIfAbsent(key, 0L);
            for (K key : demand.keySet()) sides.merge(key, graph.ordinaryStock(key), Sat::add);
            counts = OrdinaryBatchOptimizer.trim(counts, sides, target, amount, graph);
            if (counts == null) return null;
        }
        return CraftPlannerV3.replay(graph, counts, target, amount);
    }
}
