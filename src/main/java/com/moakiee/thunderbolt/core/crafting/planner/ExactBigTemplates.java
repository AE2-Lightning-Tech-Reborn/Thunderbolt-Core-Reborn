package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Internal entry points for the exact executor in the sibling big package. The common diagnostic
 * and seed accounting are independent of the selected solver. Only the bounded recovery templates
 * call the backup solver, and their results must still pass the executor's exact certificate.
 */
public final class ExactBigTemplates {
    private static final BigInteger SCARCE_QUOTA_CAP = BigInteger.valueOf(64L);

    private ExactBigTemplates() {}

    public static int recountWorkLimit() {
        return PlannerWork.DEFAULT_SEARCH_WORK_BUDGET;
    }

    public static <K> ExactCraftPlan<K> diagnose(CraftGraph<K> graph, K target, BigInteger amount) {
        return ExactDiagnosticPlanner.planWithSession(graph, target, amount, new PlannerSession<>(), Set.of());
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

    public static <K> Optional<CraftPlan<K>> findUnitTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        if (amount.signum() <= 0) throw new IllegalArgumentException("amount");
        ExactDiagnosticPlanner.checked(amount);
        Set<K> reachable = new HashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        var consumers = new HashMap<K, Integer>();
        reachable.add(target);
        queue.add(target);
        int work = 0;
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K key = queue.removeFirst();
            if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return Optional.empty();
            for (var pattern : graph.patternsFor(key)) {
                if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return Optional.empty();
                for (var input : pattern.inputs()) {
                    if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return Optional.empty();
                    K inKey = input.key();
                    if (reachable.add(inKey)) {
                        queue.addLast(inKey);
                    }
                    if (!Objects.equals(inKey, target)
                            && stock.getOrDefault(inKey, BigInteger.ZERO).compareTo(amount) >= 0) {
                        consumers.merge(inKey, 1, Integer::sum);
                    }
                }
            }
        }
        K bottleneck = null;
        int fanout = 1;
        for (var entry : consumers.entrySet()) {
            if (entry.getValue() > fanout) {
                bottleneck = entry.getKey();
                fanout = entry.getValue();
            }
        }
        var limits = new HashMap<K, Long>();
        for (K key : reachable) {
            if (Objects.equals(key, target)) continue;
            BigInteger avail = stock.get(key);
            if (avail == null || avail.signum() <= 0) continue;
            long graphCap = graph.stock(key);
            if (graphCap <= 0L) continue;
            if (avail.compareTo(amount) >= 0) {
                BigInteger perUnit = avail.divide(amount);
                if (perUnit.compareTo(SCARCE_QUOTA_CAP) <= 0) {
                    limits.put(key, perUnit.min(BigInteger.valueOf(graphCap)).longValueExact());
                    continue;
                }
            }
            limits.put(key, avail.min(BigInteger.valueOf(graphCap)).longValueExact());
        }
        if (bottleneck != null) {
            long graphCap = graph.stock(bottleneck);
            limits.put(bottleneck, stock.get(bottleneck).divide(amount)
                    .min(BigInteger.valueOf(graphCap)).longValueExact());
        }
        return CraftPlannerV2.planBoundedExactTemplate(graph, target, 1L, limits);
    }

    public static <K> long inferTemplateBatch(CraftGraph<K> graph, K target) {
        Set<K> reachable = collectReachableKeys(graph, target);
        if (reachable == null) return 1L;
        long batch = 1L;
        for (K key : reachable) {
            for (var pattern : graph.patternsFor(key)) {
                PlanningCancellation.check();
                long out = pattern.outputAmount();
                if (out > 1L && out <= 64L) {
                    long g = gcd(batch, out);
                    long next = (batch / g) * out;
                    if (next > 0L && next <= 256L) {
                        batch = next;
                    }
                }
            }
        }
        return batch;
    }

    public static <K> Optional<CraftPlan<K>> findScaledTemplate(
            CraftGraph<K> graph, K target, BigInteger totalAmount, long batchAmount,
            Map<K, BigInteger> stock, boolean keepSubBatchSeeds) {
        if (totalAmount.signum() <= 0 || batchAmount <= 0L) throw new IllegalArgumentException();
        ExactDiagnosticPlanner.checked(totalAmount);
        Set<K> reachable = collectReachableKeys(graph, target);
        if (reachable == null) return Optional.empty();
        BigInteger batchBig = BigInteger.valueOf(batchAmount);
        var limits = new HashMap<K, Long>();
        for (K key : reachable) {
            if (Objects.equals(key, target)) continue;
            BigInteger avail = stock.get(key);
            if (avail == null || avail.signum() <= 0) continue;
            long graphCap = graph.stock(key);
            if (graphCap <= 0L) continue;
            BigInteger quota = avail.multiply(batchBig).divide(totalAmount);
            if (quota.signum() > 0) {
                limits.put(key, quota.min(BigInteger.valueOf(graphCap)).longValueExact());
            } else if (keepSubBatchSeeds) {
                limits.put(key, avail.min(BigInteger.valueOf(graphCap)).longValueExact());
            }
        }
        return CraftPlannerV2.planBoundedExactTemplate(graph, target, batchAmount, limits);
    }

    public static <K> Optional<CraftPlan<K>> findResidualPlan(
            CraftGraph<K> graph, K target, long remainderAmount, Map<K, BigInteger> residualStock) {
        if (remainderAmount <= 0L) throw new IllegalArgumentException();
        Set<K> reachable = collectReachableKeys(graph, target);
        if (reachable == null) return Optional.empty();
        var limits = new HashMap<K, Long>();
        for (K key : reachable) {
            if (Objects.equals(key, target)) continue;
            BigInteger avail = residualStock.get(key);
            if (avail == null || avail.signum() <= 0) continue;
            long graphCap = graph.stock(key);
            if (graphCap > 0L) {
                limits.put(key, avail.min(BigInteger.valueOf(graphCap)).longValueExact());
            }
        }
        return CraftPlannerV2.planBoundedExactTemplate(graph, target, remainderAmount, limits);
    }

    private static <K> Set<K> collectReachableKeys(CraftGraph<K> graph, K target) {
        Set<K> reachable = new HashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        reachable.add(target);
        queue.add(target);
        int work = 0;
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K key = queue.removeFirst();
            if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return null;
            for (var pattern : graph.patternsFor(key)) {
                if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return null;
                for (var input : pattern.inputs()) {
                    if (++work > PlannerWork.MAX_REACHABLE_PLANNING_WORK) return null;
                    if (reachable.add(input.key())) {
                        queue.addLast(input.key());
                    }
                }
            }
        }
        return reachable;
    }

    private static long gcd(long a, long b) {
        while (b != 0L) {
            long t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1L, a);
    }
}
