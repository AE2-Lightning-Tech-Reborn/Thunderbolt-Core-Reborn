package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Certify an incumbent's execution cost by pricing only its active material cone.
 * Every stocked item starts at zero. When increasing one price, charge the
 * other outputs of every producer at their current prices. Thus the total
 * value gain of any firing is at most its cost, even through cycles and with
 * joint outputs. A failed test says nothing about feasibility or optimality.
 */
final class V3ExecutionBound<K> {
    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final HashMap<K, Long> prices = new HashMap<>();
    private final long scale;

    private V3ExecutionBound(CraftGraph<K> graph, CraftPlannerV3.Budget budget, long scale) {
        this.graph = graph;
        this.budget = budget;
        this.scale = scale;
    }

    // The large frontier normally prunes competing joint-output assemblies
    // after the first productive offer. A partially funded sibling may close
    // much earlier. A local proposal is decisive only with a matching bound.
    static <K> CraftPlan<K> local(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        if (!contested(graph, target, amount, budget)) return null;
        var plan = V3DeepFrontier.tryPlan(graph, target, amount, budget);
        return tight(graph, target, amount, plan, budget) ? plan : null;
    }

    private static <K> boolean contested(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        var roots = graph.patternsFor(target);
        if (roots.size() <= 1 || roots.size() > V3LargePrices.MAX_CHOICES) return false;
        for (var p : roots) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (p.byproducts().isEmpty() || p.inputs().size() < 2 || !V3StockSupport.ordinary(p)) continue;
            long count = Sat.ceilDiv(amount, p.outputAmount());
            boolean stocked = false, shortfall = false;
            for (var slot : p.inputs()) {
                if (!budget.spend()) return false;
                long available = graph.ordinaryStock(slot.key());
                if (available >= Sat.mul(count, slot.amount())) stocked = true;
                else shortfall = true;
                if (stocked && shortfall) return true;
            }
        }
        return false;
    }

    static <K> boolean tight(CraftGraph<K> graph, K target, long amount, CraftPlan<K> plan,
            CraftPlannerV3.Budget budget) {
        if (plan == null || !plan.feasible() || !plan.supported() || !plan.missing().isEmpty()
                || amount <= 0 || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty() || !graph.reusableStock().isEmpty()
                || !budget.spend(plan.firings().size())) return false;
        var cost = plan.executionCount();
        if (cost.signum() == 0) return true;
        if (cost.compareTo(java.math.BigInteger.valueOf(Sat.SAT)) >= 0) return false;
        long units = cost.longValueExact();
        // All lower bounds round down. The largest representable scale
        // leaves (units - 1) * scale strictly below the saturation sentinel.
        long scale = Sat.SAT / units;
        var solver = new V3ExecutionBound<>(graph, budget, scale);
        long value = solver.price(target, plan);
        return !budget.refused && Sat.mul(amount, value) > (units - 1) * scale;
    }

    // Visit ingredients before their consumers when possible. Unpriced and
    // partially explored branches stay at zero, weakening the bound safely.
    private long price(K target, CraftPlan<K> plan) {
        var order = new ArrayList<K>();
        order.add(target);
        prices.put(target, 0L);
        for (int i = 0; i < order.size(); i++) {
            PlanningCancellation.check();
            K key = order.get(i);
            if (graph.stock(key) != 0) continue;
            var routes = graph.patternsFor(key);
            if (!budget.spend(1 + routes.size())) return 0;
            for (var route : routes) {
                if (i != 0 && !plan.firings().containsKey(route)) continue;
                if (!budget.spend(route.inputs().size())) return 0;
                for (var slot : route.inputs()) {
                    if (prices.putIfAbsent(slot.key(), 0L) == null) order.add(slot.key());
                }
            }
        }
        for (int i = order.size() - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            if (graph.stock(key) != 0) continue;
            var sides = graph.sideProducers(key);
            if (sides == null) return 0;
            long price = limit(key, graph.patternsFor(key), Sat.SAT);
            price = limit(key, sides, price);
            if (budget.refused) return 0;
            prices.put(key, price);
        }
        return prices.get(target);
    }

    private long limit(K key, List<CraftPattern<K>> routes, long value) {
        for (var p : routes) {
            PlanningCancellation.check();
            if (value == 0 || !budget.spend(1 + p.inputs().size() + p.byproducts().size())
                    || !V3StockSupport.ordinary(p)) return 0;
            // Capping the input credit can only lower the proposed price.
            // Saturated competing outputs leave no room for another raise.
            long available = Sat.mul(p.executionCost(), scale);
            for (var input : p.inputs())
                available = Sat.add(available, Sat.mul(input.amount(), prices.getOrDefault(input.key(), 0L)));
            long drawn = Sat.mul(p.outputAmount(), prices.getOrDefault(p.output(), 0L));
            long made = key.equals(p.output()) ? p.outputAmount() : 0;
            for (var output : p.byproducts()) {
                drawn = Sat.add(drawn, Sat.mul(output.amount(), prices.getOrDefault(output.key(), 0L)));
                if (key.equals(output.key())) made = Sat.add(made, output.amount());
            }
            if (made == 0 || made >= Sat.SAT || drawn >= available) return 0;
            value = Math.min(value, (available - drawn) / made);
        }
        return value;
    }
}
