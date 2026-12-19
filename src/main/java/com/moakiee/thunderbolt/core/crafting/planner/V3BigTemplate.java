package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.IntPredicate;

/** One optional unit template for exact orders with a large primary closure. */
public final class V3BigTemplate {
    private V3BigTemplate() {}

    /**
     * Keep a single work limit across the stock projection, route choices, replay and
     * seed recovery. Only the exact executor can accept the repeated physical order.
     */
    public static <K, R> Optional<R> tryUnit(CraftGraph<K> graph, K target, BigInteger amount,
            Map<K, BigInteger> stock, BiFunction<CraftPlan<K>, IntPredicate, Optional<R>> certify) {
        if (!CraftPlannerV3.enabled() || amount.signum() <= 0 || amount.bitLength() <= 63
                || graph.outputKeys().size() <= V3MaterialSearch.MAX_GRAPH_WORK
                || !V3LargeFrontier.admits(graph, target, 1)) return Optional.empty();
        int limit = Math.min(CraftPlannerV2.bigTemplateSearchBudget(), CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
        var budget = new CraftPlannerV3.Budget(Math.min(262_144, limit));
        // Limit speculative route selection. Once it has a replayed witness, exact verification
        // uses the remaining work counter and the caller's deadline.
        long slice = PlanningCancellation.remainingNanos(4_000_000_000L) / 4;
        if (slice < 1_000_000L) return Optional.empty();
        CraftPlan<K> plan;
        try (var ignored = PlanningCancellation.limitOptionalWork(slice)) {
            plan = search(graph, target, amount, stock, budget);
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            PlanningCancellation.check();
            return Optional.empty();
        }
        return plan == null ? Optional.empty() : certify.apply(plan, budget::spend);
    }

    static <K> CraftPlan<K> search(CraftGraph<K> graph, K target, BigInteger amount,
            Map<K, BigInteger> stock, CraftPlannerV3.Budget budget) {
        // An unrelated large catalog must not divert a compact ordinary order.
        int small = V3MaterialSearch.MAX_GRAPH_WORK;
        if (budget.remaining() <= small || stock.size() > budget.remaining() / 4) return null;
        var scan = PrimaryInputIndex.scanReachable(graph, target, small);
        if (!budget.spend(scan.work()) || scan.work() <= small) return null;
        var limits = new HashMap<K, Long>();
        for (var entry : stock.entrySet()) {
            PlanningCancellation.check();
            var available = entry.getValue();
            if (!budget.spend(3 + Math.ceilDiv(available.bitLength(), 64))) return null;
            K key = entry.getKey();
            if (target.equals(key) || available.signum() <= 0) continue;
            long cap = graph.stock(key);
            if (cap <= 0) continue;
            var each = available.divide(amount);
            // A sub-unit stock can be a reusable seed. A non-returning input cannot
            // pass the exact prefix proof for all repetitions on this allowance.
            var quota = each.signum() == 0 ? available : each;
            limits.put(key, quota.min(BigInteger.valueOf(cap)).longValueExact());
        }
        var plan = V3LargeFrontier.tryPlan(graph.withStockLimits(limits), target, 1, budget);
        if (plan == null) return null;
        for (var route : plan.firings().keySet()) {
            if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) return null;
        }
        return plan;
    }

    /** A physical order may borrow a startup reserve but may not consume it as ordinary stock. */
    public static <K> Map<K, BigInteger> seedShortages(CraftGraph<K> graph, Map<K, BigInteger> delta) {
        if (graph.seedOnlyKeys().isEmpty()) return Map.of();
        var missing = new HashMap<K, BigInteger>();
        for (K key : graph.seedOnlyKeys()) {
            PlanningCancellation.check();
            var change = delta.get(key);
            if (change == null || change.signum() >= 0) continue;
            var ordinary = graph.exactStock(key).subtract(BigInteger.valueOf(graph.seedOnlyStock(key)));
            var shortfall = change.negate().subtract(ordinary.max(BigInteger.ZERO));
            if (shortfall.signum() > 0) missing.put(key, shortfall);
        }
        return Map.copyOf(missing);
    }
}
