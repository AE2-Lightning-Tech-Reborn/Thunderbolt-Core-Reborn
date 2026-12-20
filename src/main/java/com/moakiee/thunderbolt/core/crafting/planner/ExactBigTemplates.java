package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Exact BigInteger fast-path and bounded template builders used exclusively by super-long orders.
 * Kept separate from {@link CraftPlannerV2} so ordinary long-precision hot methods stay compact.
 */
final class ExactBigTemplates {
    private static final BigInteger SCARCE_QUOTA_CAP = BigInteger.valueOf(64L);

    private ExactBigTemplates() {}

    @SuppressWarnings("unchecked")
    static <K> ExactCraftPlan<K> planDeterministicOrdinaryDag(
            CraftGraph<K> graph,
            BigInteger amount,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag,
            Set<K> emitted) {
        PlanningCancellation.check();
        Object[] keys = dag.keys;
        CraftPattern<K>[] patterns = dag.patterns;
        int[] inputStarts = dag.inputStarts;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        boolean hasSimpleCatalysts = dag.hasSimpleCatalysts();
        int n = keys.length;
        BigInteger[] need = new BigInteger[n];
        need[0] = amount;

        boolean hasEmitted = emitted != null && !emitted.isEmpty();
        Map<CraftPattern<K>, BigInteger> fired = new IdentityHashMap<>();
        Map<K, BigInteger> used = new HashMap<>();
        Map<K, BigInteger> missing = new HashMap<>();
        Map<K, BigInteger> gross = new HashMap<>();

        for (int step = 0; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            BigInteger requested = need[i];
            if (requested == null || requested.signum() == 0) continue;
            K key = (K) keys[i];
            gross.put(key, requested);
            BigInteger remaining = requested;
            BigInteger available = graph.exactStock(key);
            long reserved = graph.seedOnlyStock(key);
            if (reserved > 0) available = available.subtract(BigInteger.valueOf(reserved)).max(BigInteger.ZERO);
            BigInteger fromStock = (hasEmitted && emitted.contains(key)) ? remaining : remaining.min(available);
            if (fromStock.signum() > 0) {
                used.put(key, fromStock);
                remaining = remaining.subtract(fromStock);
            }
            if (remaining.signum() == 0) continue;
            CraftPattern<K> pattern = i < patterns.length ? patterns[i] : null;
            if (pattern == null) {
                missing.put(key, remaining);
                continue;
            }
            BigInteger times = ExactDiagnosticPlanner.checked(
                    ExactDiagnosticPlanner.ceilDiv(remaining, pattern.exactOutputAmount()));
            fired.put(pattern, times);
            List<CraftInput<K>> inputs = pattern.inputs();
            int inStart = inputStarts[i];
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                CraftInput<K> input = inputs.get(s);
                int inId = inputKeyIds[inStart + s];
                BigInteger prev = need[inId];
                if (hasSimpleCatalysts && input.returned()) {
                    BigInteger req = ExactDiagnosticPlanner.checked(input.exactAmount());
                    need[inId] = prev == null ? req : prev.max(req);
                } else {
                    BigInteger req = ExactDiagnosticPlanner.checked(input.exactAmount().multiply(times));
                    need[inId] = prev == null ? req : ExactDiagnosticPlanner.checked(prev.add(req));
                }
            }
        }
        return new ExactCraftPlan<>(fired, used, missing, gross, false);
    }

    static <K> Optional<CraftPlan<K>> findUnitTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock, int maxWork) {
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
            if (++work > maxWork) return Optional.empty();
            for (var pattern : graph.patternsFor(key)) {
                if (++work > maxWork) return Optional.empty();
                for (var input : pattern.inputs()) {
                    if (++work > maxWork) return Optional.empty();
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

    static <K> long inferTemplateBatch(CraftGraph<K> graph, K target, int maxWork) {
        Set<K> reachable = collectReachableKeys(graph, target, maxWork);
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

    static <K> Optional<CraftPlan<K>> findScaledTemplate(
            CraftGraph<K> graph, K target, BigInteger totalAmount, long batchAmount,
            Map<K, BigInteger> stock, boolean keepSubBatchSeeds, int maxWork) {
        if (totalAmount.signum() <= 0 || batchAmount <= 0L) throw new IllegalArgumentException();
        ExactDiagnosticPlanner.checked(totalAmount);
        Set<K> reachable = collectReachableKeys(graph, target, maxWork);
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

    static <K> Optional<CraftPlan<K>> findResidualPlan(
            CraftGraph<K> graph, K target, long remainderAmount, Map<K, BigInteger> residualStock, int maxWork) {
        if (remainderAmount <= 0L) throw new IllegalArgumentException();
        Set<K> reachable = collectReachableKeys(graph, target, maxWork);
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

    private static <K> Set<K> collectReachableKeys(CraftGraph<K> graph, K target, int maxWork) {
        Set<K> reachable = new HashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        reachable.add(target);
        queue.add(target);
        int work = 0;
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K key = queue.removeFirst();
            if (++work > maxWork) return null;
            for (var pattern : graph.patternsFor(key)) {
                if (++work > maxWork) return null;
                for (var input : pattern.inputs()) {
                    if (++work > maxWork) return null;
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
