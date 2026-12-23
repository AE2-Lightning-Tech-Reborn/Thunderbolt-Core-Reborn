package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A wide family of single-input batches. The integer model sees one inventory
 * bound per output. Only real, disjoint stocks back that bound. The accepted
 * vector contains exactly the original routes, including their other outputs.
 */
final class V3SupplyPool<K> {
    private final List<CraftPattern<K>> direct = new ArrayList<>();
    private final Map<K, Long> capacity = new HashMap<>();
    private long available;

    private V3SupplyPool() {}

    long available() { return available; }

    private static double ratio(CraftPattern<?> p) {
        return (double) p.inputs().getFirst().amount() / p.outputAmount();
    }

    /** Prefer material yield first, then fewer weighted operations per unit. */
    private static final Comparator<CraftPattern<?>> ORDER = Comparator
            .<CraftPattern<?>>comparingDouble(V3SupplyPool::ratio)
            .thenComparingDouble(p -> (double) p.executionCost() / p.outputAmount());

    static <K> V3SupplyPool<K> compress(CraftGraph<K> graph, List<CraftPattern<K>> choices,
            CraftPlannerV3.Budget budget) {
        if (choices.size() <= V3LargePrices.MAX_CHOICES) return null;
        var pool = new V3SupplyPool<K>();
        for (var route : choices) {
            PlanningCancellation.check();
            if (route.inputs().size() != 1) continue;
            var in = route.inputs().getFirst();
            long times = graph.ordinaryStock(in.key()) / in.amount();
            if (times == 0) continue;
            pool.direct.add(route);
            // Different pack sizes using the same member are not separate stocks.
            pool.capacity.merge(in.key(), Sat.mul(times, route.outputAmount()), Math::max);
        }
        if (pool.capacity.size() < FeasibleConsumptionOptimizer.REGION_ALTERNATIVES) return null;
        if (!budget.spend(pool.direct.size())) return null;
        for (long n : pool.capacity.values()) pool.available = Sat.add(pool.available, n);
        // An empty member can still be manufactured. Preserve one efficient batch
        // for each such member in the ordinary integer model.
        choices.removeIf(p -> {
            PlanningCancellation.check();
            if (p.inputs().size() != 1) return true;
            var input = p.inputs().getFirst();
            return graph.patternsFor(input.key()).isEmpty() || graph.ordinaryStock(input.key()) >= input.amount();
        });
        choices.sort(ORDER);
        var unique = new HashSet<K>();
        choices.removeIf(p -> !unique.add(p.inputs().getFirst().key()));
        return pool;
    }

    /**
     * If the uncompressed family fits the small model, expose just the shared
     * routes as columns. A single balance row then constrains every consumer,
     * including explicit slots and members with different unit sizes. Reserve
     * room for one auxiliary variable per batch. On larger models assign each
     * stock to at most one pool, leaving all explicit draws untouched.
     */
    static <K> void reserve(Map<K, V3SupplyPool<K>> allocations, Set<K> explicit, List<CraftPattern<K>> columns) {
        var pools = allocations.values();
        int width = columns.size();
        for (var pool : pools) width += pool.direct.size();
        Set<K> shared = null;
        if (width <= V3CandidateBalance.MAX_PATTERNS / 2) {
            shared = new HashSet<>();
            for (var pool : pools) {
                for (var key : pool.capacity.keySet()) {
                    PlanningCancellation.check();
                    if (!explicit.add(key)) shared.add(key);
                }
            }
        }
        for (var entry : allocations.entrySet())
            entry.setValue(entry.getValue().partition(explicit, shared, columns));
    }

    // Keep the capacity table on the index. A request only needs its exclusive
    // routes and a scalar capacity after resolving competition for members.
    private V3SupplyPool<K> partition(Set<K> occupied, Set<K> shared, List<CraftPattern<K>> columns) {
        var allocation = new V3SupplyPool<K>();
        var conflicts = shared;
        for (var entry : capacity.entrySet()) {
            PlanningCancellation.check();
            K member = entry.getKey();
            if (shared != null ? !shared.contains(member) : occupied.add(member)) {
                allocation.available = Sat.add(allocation.available, entry.getValue());
            } else if (shared == null) {
                if (conflicts == null) conflicts = new HashSet<>();
                conflicts.add(member);
            }
        }
        for (var route : direct) {
            PlanningCancellation.check();
            if (conflicts == null || !conflicts.contains(route.inputs().getFirst().key()))
                allocation.direct.add(route);
            else if (shared != null) columns.add(route);
        }
        allocation.direct.sort(ORDER);
        return allocation;
    }

    boolean expand(CraftGraph<K> graph, long need, Map<CraftPattern<K>, Long> firings,
            CraftPlannerV3.Budget budget) {
        if (need <= 0) return true;
        if (need > available || !budget.spend(direct.size())) return false;
        var left = new HashMap<K, Long>();
        for (var p : direct) {
            PlanningCancellation.check();
            var in = p.inputs().getFirst();
            long have = left.getOrDefault(in.key(), graph.ordinaryStock(in.key()));
            long times = Math.min(have / in.amount(), Sat.ceilDiv(need, p.outputAmount()));
            if (times == 0) continue;
            if (!budget.spend(2 + p.byproducts().size())) return false;
            firings.put(p, times);
            left.put(in.key(), have - times * in.amount());
            need -= Sat.mul(times, p.outputAmount());
            if (need <= 0) return true;
        }
        return false;
    }
}
