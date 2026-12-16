package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

/**
 * Compare certified proposals against one incumbent. Stateful firings and private stock
 * constrain every proposal. At equal execution cost, no material draw or positive net
 * loss may increase. Reuse the baseline across probes, computing losses only on ties.
 */
final class PlanImprovement<K> {
    final CraftPlan<K> incumbent;
    private Map<CraftPattern<K>, Long> stateful;
    private BigInteger executions;
    private Map<K, BigInteger> losses;

    PlanImprovement(CraftPlan<K> incumbent) {
        this.incumbent = incumbent;
    }

    /** Return the new exact cost on improvement, or null to keep the incumbent. */
    BigInteger improvedCost(CraftPlan<K> candidate) {
        if (!candidate.supported() || !candidate.feasible() || !candidate.missing().isEmpty()
                || !noMore(candidate.usedReusableStock(), incumbent.usedReusableStock())) return null;
        if (stateful == null) stateful = statefulFirings(incumbent);
        if (!stateful.equals(statefulFirings(candidate))) return null;
        var cost = candidate.executionCount();
        int cmp = cost.compareTo(executionCount());
        if (cmp != 0) return cmp < 0 ? cost : null;
        if (!noMore(candidate.usedStock(), incumbent.usedStock())) return null;
        // Assign only complete results: a cancellation during netLoss must leave no partial cache.
        if (losses == null) losses = netLoss(incumbent);
        var next = netLoss(candidate);
        for (var entry : next.entrySet())
            if (entry.getValue().compareTo(losses.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0) return null;
        if (MissingRefinement.strictlyDominates(candidate.usedStock(), incumbent.usedStock())
                || MissingRefinement.strictlyDominates(candidate.usedReusableStock(), incumbent.usedReusableStock()))
            return cost;
        for (var entry : losses.entrySet())
            if (next.getOrDefault(entry.getKey(), BigInteger.ZERO).compareTo(entry.getValue()) < 0) return cost;
        return null;
    }

    BigInteger executionCount() {
        if (executions == null) executions = incumbent.executionCount();
        return executions;
    }

    private static <K> boolean noMore(Map<K, Long> candidate, Map<K, Long> best) {
        for (var entry : candidate.entrySet())
            if (entry.getValue() < 0 || entry.getValue() > best.getOrDefault(entry.getKey(), 0L)) return false;
        return true;
    }

    private static <K> Map<CraftPattern<K>, Long> statefulFirings(CraftPlan<K> plan) {
        Map<CraftPattern<K>, Long> result = null;
        for (var entry : plan.firings().entrySet()) {
            if (entry.getKey().hasStatefulInputs()) {
                if (result == null) result = new HashMap<>();
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result == null ? Map.of() : result;
    }

    private static <K> Map<K, BigInteger> netLoss(CraftPlan<K> plan) {
        var loss = new HashMap<K, BigInteger>();
        plan.firings().forEach((pattern, count) -> {
            PlanningCancellation.check();
            var times = BigInteger.valueOf(count);
            for (var input : pattern.inputs()) if (!input.returned())
                loss.merge(input.key(), input.exactAmount().multiply(times), BigInteger::add);
            loss.merge(pattern.output(), pattern.exactOutputAmount().multiply(times).negate(), BigInteger::add);
            for (var side : pattern.byproducts())
                loss.merge(side.key(), side.exactAmount().multiply(times).negate(), BigInteger::add);
        });
        loss.entrySet().removeIf(e -> e.getValue().signum() <= 0);
        return loss;
    }
}
