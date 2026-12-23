package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Extend a successful partial order by paying only the additional demand.
 * Existing batches keep their original input allocation. Their rounding
 * surplus and unreserved stock are spent at most once, then the combined
 * vector must still replay on the original snapshot.
 */
final class V3LotExtension {
    private V3LotExtension() {}

    private static <K> long available(CraftGraph<K> graph, CraftPlan<K> plan, Map<K, Long> free, K key) {
        Long balance = free.get(key);
        return balance != null ? balance : graph.ordinaryStock(key) - plan.usedStock().getOrDefault(key, 0L);
    }

    // Rank a whole bill by the bottleneck after pooling duplicate slots.
    // This is a proposal only: upstream production may raise this capacity.
    private static <K> long capacity(CraftGraph<K> graph, CraftPlan<K> plan, Map<K, Long> free,
            CraftPattern<K> route) {
        long batches = Sat.SAT;
        for (var e : V3BatchPresolve.bill(route).entrySet()) {
            long left = available(graph, plan, free, e.getKey());
            if (left <= 0 || e.getValue() >= Sat.SAT) return 0;
            batches = Math.min(batches, left / e.getValue());
        }
        return Sat.mul(batches, route.outputAmount());
    }

    private record Request<K>(K key, long amount) {}

    static <K> CraftPlan<K> extend(CraftGraph<K> graph, K target, long amount, long lower, CraftPlan<K> plan,
            CraftPlannerV3.Budget budget) {
        if (lower <= 0 || amount <= lower || amount >= Sat.SAT || !plan.feasible()
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return null;
        var firings = plan.firings();
        int size = firings.size();
        if (size == 0 || size > budget.remaining() / 2 || !budget.spend(size)) return null;
        var routes = new HashMap<K, CraftPattern<K>>();
        var split = new HashSet<K>();
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var free = new HashMap<K, Long>();
        for (var e : firings.entrySet()) {
            PlanningCancellation.check();
            var p = e.getKey();
            if (!p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) return null;
            K key = p.output();
            var registered = graph.patternsFor(key);
            if (!budget.spend(1 + registered.size() / 8) || !registered.contains(p)) return null;
            if (routes.putIfAbsent(key, p) != null) split.add(key);
            counts.put(p, e.getValue());
            if (free.merge(key, Sat.mul(e.getValue(), p.outputAmount()), Sat::add) >= Sat.SAT) return null;
        }
        for (var e : free.entrySet()) {
            K k = e.getKey();
            long made = e.getValue();
            long gross = plan.grossDemand().getOrDefault(k, 0L);
            e.setValue(Math.max(0, Sat.add(graph.ordinaryStock(k), made) - gross));
        }
        var pending = new ArrayDeque<Request<K>>();
        pending.add(new Request<>(target, amount - lower));
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            var due = pending.remove();
            K key = due.key;
            long need = due.amount - available(graph, plan, free, key);
            if (need <= 0) {
                free.put(key, -need);
                continue;
            }
            var route = routes.get(key);
            if (route == null) return null;
            if (split.contains(key)) {
                long best = -1;
                for (var candidate : graph.patternsFor(key)) {
                    PlanningCancellation.check();
                    if (!budget.spend()) return null;
                    if (!counts.containsKey(candidate)) continue;
                    if (!budget.spend(candidate.inputs().size())) return null;
                    long capacity = capacity(graph, plan, free, candidate);
                    if (capacity > best) {
                        route = candidate;
                        best = capacity;
                    }
                }
                // Pay for this lot before pricing the remaining quantity.
                // Shared inputs must be debited before the next choice.
                if (best > 0 && best < need) {
                    pending.addFirst(new Request<>(key, need - best));
                    need = best;
                }
            }
            if (!budget.spend(route.inputs().size())) return null;
            long batches = Sat.ceilDiv(need, route.outputAmount());
            if (counts.merge(route, batches, Sat::add) >= Sat.SAT) return null;
            long production = Sat.mul(batches, route.outputAmount());
            if (production >= Sat.SAT) return null;
            free.put(key, production - need);
            for (var input : route.inputs()) {
                PlanningCancellation.check();
                long units = Sat.mul(batches, input.amount());
                if (units >= Sat.SAT) return null;
                pending.addFirst(new Request<>(input.key(), units));
            }
        }
        if (!budget.spend(size)) return null;
        return CraftPlannerV3.replay(graph, counts, target, amount);
    }
}
