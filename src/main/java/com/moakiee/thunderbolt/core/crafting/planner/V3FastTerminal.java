package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/** Solve wide one-to-one terminal portfolios without pricing or orienting the entire graph. */
final class V3FastTerminal {
    private V3FastTerminal() {}

    @SuppressWarnings("deprecation")
    static <K> BatchOptimizationResult<K> solve(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget) {
        var routes = graph.patternsFor(target);
        if (routes.size() < 2 || routes.size() > WeightedSingleLeafBatchOptimizer.MAX_ROUTES
                || amount <= 0 || amount >= Sat.SAT || graph.stock(target) != 0 || graph.hasByproducts()
                || !graph.seedOnlyKeys().isEmpty() || graph.hasHostFeedbackSeeds()) return null;
        var first = routes.getFirst();
        if (first.inputs().isEmpty()) return null;
        K leaf = first.inputs().getFirst().key();
        long stock = graph.stock(leaf);
        if (!graph.patternsFor(leaf).isEmpty() || stock < amount || stock >= Sat.SAT
                || !budget.spend(routes.size())) return null;
        var base = first;
        CraftPattern<K> cheapest = null;
        CraftPattern<K> single = null;
        for (var pattern : routes) {
            PlanningCancellation.check();
            long size = pattern.outputAmount();
            if (size >= Sat.SAT || pattern.executionCost() <= 0 || pattern.hasStatefulInputs()
                    || !pattern.executionSlots().isEmpty()) return null;
            long draw = 0;
            var slots = pattern.inputs();
            for (int i = 0; i < slots.size(); i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                // Charge each repeated slot once for inspection and twice for replay.
                if (i > 0 && !budget.spend(3)) return null;
                var input = slots.get(i);
                if (!input.key().equals(leaf) || !CraftPlannerV3.bounded(input.exactAmount(), input.amount()))
                    return null;
                draw = Sat.add(draw, input.amount());
            }
            if (draw != size) return null;
            if (size > stock) continue;
            // With int-sized stock, all size, count and price products below fit in long.
            if (stock <= Integer.MAX_VALUE && (cheapest == null || pattern.executionCost() * cheapest.outputAmount()
                    < cheapest.executionCost() * size)) cheapest = pattern;
            if (size < base.outputAmount()) base = pattern;
            if (single == null && Sat.ceilDiv(amount, size) <= stock / size) single = pattern;
        }
        if (!budget.spend(3)) return null;
        if (single == null) return mix(graph, target, amount, stock, routes, base, budget);
        if (cheapest != null && Sat.ceilDiv(amount, cheapest.outputAmount()) <= stock / cheapest.outputAmount())
            single = cheapest;
        var counts = Map.of(single, Sat.ceilDiv(amount, single.outputAmount()));
        var seed = CraftPlannerV3.replay(graph, counts, target, amount);
        if (seed == null) return null;
        if (cheapest != null) {
            var result = solveWithinRoundingCost(graph, target, amount, stock, cheapest, single, seed, budget);
            if (result != null) return result;
        }
        return WeightedSingleLeafBatchOptimizer.solve(graph, target, amount, seed, budget::spend);
    }

    // A rounded run of the best unit-price batch sets a trial cost ceiling. Even if
    // it overdraws tight stock, any witness at or below it excludes all routes
    // whose individual reduced cost exceeds the entire rounding allowance.
    private static <K> BatchOptimizationResult<K> solveWithinRoundingCost(CraftGraph<K> graph, K target,
            long demand, long stock, CraftPattern<K> cheapest, CraftPattern<K> single,
            CraftPlan<K> seed, CraftPlannerV3.Budget budget) {
        var routes = graph.patternsFor(target);
        long unit = cheapest.outputAmount();
        long price = cheapest.executionCost();
        long count = Sat.ceilDiv(demand, unit);
        long slack = (count * unit - demand) * price;
        if (slack == 0) return BatchOptimizationResult.complete(seed);
        if (!budget.spend(routes.size())) return BatchOptimizationResult.exhausted(seed);
        var candidates = new ArrayList<CraftPattern<K>>();
        for (var pattern : routes) {
            PlanningCancellation.check();
            if (pattern == single || pattern.outputAmount() <= stock
                    && pattern.executionCost() * unit - pattern.outputAmount() * price <= slack)
                candidates.add(pattern);
        }
        if (candidates.size() == 1) return BatchOptimizationResult.complete(seed);
        if (candidates.size() > routes.size() / 2) return null;
        var reduced = graph.withSinglePatternOverride(target, candidates, false, false, graph.hasTagConversions());
        var result = WeightedSingleLeafBatchOptimizer.solve(reduced, target, demand, seed, budget::spend);
        if (result.status() != BatchOptimizationResult.Status.COMPLETE
                || result.plan().executionCount().compareTo(BigInteger.valueOf(count * price)) > 0) return null;
        if (result.plan() == seed) return result;
        if (!budget.spend(1 + 2 * result.plan().firings().size())) return BatchOptimizationResult.exhausted(seed);
        var verified = CraftPlannerV3.replay(graph, result.plan().firings(), target, demand);
        return verified == null ? null : BatchOptimizationResult.complete(verified);
    }

    private record Step<K>(long amount, long cost, CraftPattern<K> route, Step<K> previous) {}

    // No single batch size can meet inventory. For identical output totals every future
    // continuation has identical stock, so only retain the cheapest prefix. Positive
    // weights rule out further improvements when the queue reaches the incumbent cost.
    private static <K> BatchOptimizationResult<K> mix(CraftGraph<K> graph, K target, long demand, long stock,
            List<CraftPattern<K>> routes, CraftPattern<K> base, CraftPlannerV3.Budget budget) {
        long unit = base.outputAmount();
        if (unit > stock) return null;
        var seen = new HashMap<Long, Step<K>>();
        var order = Comparator.<Step<K>>comparingLong(Step::cost).thenComparingLong(Step::amount);
        var pending = new PriorityQueue<>(order);
        var start = new Step<K>(0, 0, null, null);
        seen.put(0L, start);
        pending.add(start);
        Step<K> best = null;
        long bestCost = Sat.SAT, drawn = Sat.SAT, topUp = 0;
        boolean complete = true;
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            var from = pending.remove();
            if (from.cost() >= bestCost) break;
            if (seen.get(from.amount()) != from) continue;
            // Reserve predecessor reconstruction and replay for one more step in the
            // eventual witness. A cutoff must still allow that witness to be checked.
            if (!budget.spend(routes.size() + 4)) {
                complete = false;
                break;
            }
            for (int i = 0; i < routes.size(); i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                var route = routes.get(i);
                if (route.outputAmount() > stock - from.amount()) continue;
                long cost = Sat.add(from.cost(), route.executionCost());
                if (cost > bestCost) continue;
                long made = from.amount() + route.outputAmount();
                // Check a whole run of the smallest batch without one state per firing.
                long extra = made >= demand ? 0 : Sat.ceilDiv(demand - made, unit);
                if (extra <= (stock - made) / unit) {
                    long total = Sat.add(cost, Sat.mul(extra, base.executionCost()));
                    long used = made + extra * unit;
                    if (total < bestCost || total == bestCost && used < drawn) {
                        best = new Step<>(made, cost, route, from);
                        bestCost = total;
                        drawn = used;
                        topUp = extra;
                    }
                }
                if (made >= demand || cost >= bestCost) continue;
                var prior = seen.get(made);
                if (prior != null && prior.cost() <= cost) continue;
                var step = new Step<>(made, cost, route, from);
                seen.put(made, step);
                pending.add(step);
            }
        }
        if (best == null) return null;
        var counts = new HashMap<CraftPattern<K>, Long>();
        if (topUp > 0) counts.put(base, topUp);
        for (var step = best; step.route() != null; step = step.previous()) {
            PlanningCancellation.check();
            counts.merge(step.route(), 1L, Long::sum);
        }
        var plan = CraftPlannerV3.replay(graph, counts, target, demand);
        if (plan == null) return null;
        return complete && bestCost < Sat.SAT
                ? BatchOptimizationResult.complete(plan) : BatchOptimizationResult.exhausted(plan);
    }
}
