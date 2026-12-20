package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.math.BigInteger;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Closed-form demand propagation for the single-route graph recognized during entry scanning. */
final class OrdinaryDagPlanner {
    private OrdinaryDagPlanner() {}

    // A deterministic DAG cannot use a catalyst as a consumed input or a target.
    // Keep the startup stock visible only on keys known to be returned unchanged.
    private static <K> CraftGraph<K> dagStock(CraftGraph<K> graph,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag) {
        if (graph.seedOnlyKeys().isEmpty()) return graph;
        var reserved = new HashMap<K, Long>();
        for (K key : graph.seedOnlyKeys()) {
            PlanningCancellation.check();
            reserved.put(key, graph.seedOnlyStock(key));
        }
        if (dag.hasSimpleCatalysts()) {
            for (var route : dag.patterns) {
                if (route == null) continue;
                PlanningCancellation.check();
                for (var input : route.inputs())
                    if (input.returned()) reserved.remove(input.key());
            }
        }
        return reserved.isEmpty() ? graph : graph.withoutStock(reserved);
    }

    /**
     * Direct topological demand sweep for an acyclic, single-route ordinary DAG admitted
     * during entry scanning. Writes only private local arrays and publishes a plan only when every
     * quantity and intermediate value stays below {@link Sat#SAT}. Uncovered raw leaves form
     * a replenishment witness for the same recipe counts; saturation falls back to general planning.
     */
    @SuppressWarnings("unchecked")
    static <K> CraftPlan<K> tryPlan(
            CraftGraph<K> graph,
            K target,
            long amount,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag) {
        PlanningCancellation.check();
        graph = dagStock(graph, dag);
        long rootStock = graph.stock(target);
        if (rootStock >= amount) {
            Map<K, Long> single = Map.of(target, amount);
            return new CraftPlan<>(true, true, Map.of(), single, Map.of(), Map.of(), single, 1, false);
        }
        if (dag.hasSimpleCatalysts()) {
            return DeterministicCatalystDag.tryPlan(graph, target, amount, rootStock, dag);
        }
        CraftPattern<K>[] patterns = dag.patterns;
        Object[] keys = dag.keys;
        int[] inputStarts = dag.inputStarts;
        if (rootStock == 0L && inputStarts[1] == 1) {
            long inStock = graph.stock((K) keys[1]);
            if (inStock > 0L) {
                CraftPlan<K> direct = tryCoveredSingleDirectInput(
                        target, amount, patterns[0], (K) keys[1], inStock);
                if (direct != null) return direct;
            }
        }
        int n = keys.length;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        long[] need = new long[n];
        long[] used = null;
        long[] fired = new long[n];
        need[0] = amount;
        int done = 0;
        int usedCount = 0;
        int firedCount = 0;
        int onlyUsedIdx = -1;

        for (int step = 0; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            long d = need[i];
            if (d <= 0L) continue;
            if (d >= Sat.SAT) return null;
            done++;
            K key = (K) keys[i];
            long stock = i == 0 ? rootStock : graph.stock(key);
            if (stock > 0L) {
                long fromStock = Math.min(d, stock);
                if (used == null) used = new long[n];
                used[i] = fromStock;
                usedCount++;
                onlyUsedIdx = i;
                d -= fromStock;
                if (d == 0L) continue;
            }
            CraftPattern<K> pattern = i < patterns.length ? patterns[i] : null;
            if (pattern == null) {
                return DeterministicCatalystDag.finishOrdinaryShortage(graph, target, amount, dag,
                        need, used, fired, step, i, d, done, usedCount, firedCount, onlyUsedIdx);
            }
            long outAmt = pattern.outputAmount();
            if (outAmt >= Sat.SAT) return null;
            long times = Sat.ceilDiv(d, outAmt);
            if (times <= 0L || times >= Sat.SAT || Sat.mul(times, outAmt) >= Sat.SAT) return null;
            fired[i] = times;
            firedCount++;
            List<CraftInput<K>> inputs = pattern.inputs();
            int inStart = inputStarts[i];
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                long inAmt = inputs.get(s).amount();
                if (inAmt >= Sat.SAT) return null;
                long req = Sat.mul(inAmt, times);
                if (req >= Sat.SAT) return null;
                int inId = inputKeyIds[inStart + s];
                long nextNeed = Sat.add(need[inId], req);
                if (nextNeed >= Sat.SAT) return null;
                need[inId] = nextNeed;
            }
        }

        Map<CraftPattern<K>, Long> firedMap;
        if (firedCount == 0) {
            firedMap = Map.of();
        } else {
            firedMap = new IdentityHashMap<>(firedCount);
            for (int i = 0; i < n; i++) {
                long t = fired[i];
                if (t > 0L) firedMap.put(patterns[i], t);
            }
        }
        Map<K, Long> usedMap;
        if (usedCount == 0) {
            usedMap = Map.of();
        } else if (usedCount == 1) {
            usedMap = Map.of((K) keys[onlyUsedIdx], used[onlyUsedIdx]);
        } else {
            usedMap = Maps.newHashMapWithExpectedSize(usedCount);
            for (int i = 0; i < n; i++) {
                long u = used[i];
                if (u > 0L) usedMap.put((K) keys[i], u);
            }
        }
        Map<K, Long> grossMap;
        if (done == 1) {
            grossMap = Map.of(target, amount);
        } else {
            grossMap = Maps.newHashMapWithExpectedSize(done);
            for (int i = 0; i < n; i++) {
                long g = need[i];
                if (g > 0L) grossMap.put((K) keys[i], g);
            }
        }
        return new CraftPlan<>(true, true, firedMap, usedMap, Map.of(), Map.of(), grossMap, done, false);
    }

    /** Completes a zero-target-stock, single-input root pattern before allocating whole-DAG scratch arrays. */
    private static <K> CraftPlan<K> tryCoveredSingleDirectInput(
            K target, long amount, CraftPattern<K> rootPattern, K inKey, long inStock) {
        long outAmt = rootPattern.outputAmount();
        CraftInput<K> input = rootPattern.inputs().get(0);
        long inAmt = input.amount();
        if (outAmt >= Sat.SAT || inAmt >= Sat.SAT) return null;
        long times = Sat.ceilDiv(amount, outAmt);
        if (times <= 0L || times >= Sat.SAT || Sat.mul(times, outAmt) >= Sat.SAT) return null;
        long req = Sat.mul(inAmt, times);
        if (req <= 0L || req >= Sat.SAT || inStock < req) return null;
        BigInteger exactIn = input.exactAmount();
        if (exactIn.bitLength() > 62 || exactIn.longValue() != inAmt) return null;
        Map<CraftPattern<K>, Long> firedMap = new IdentityHashMap<>(1);
        firedMap.put(rootPattern, times);
        Map<K, Long> grossMap = Maps.newHashMapWithExpectedSize(2);
        grossMap.put(target, amount);
        grossMap.put(inKey, req);
        return new CraftPlan<>(
                true, true, firedMap, Map.of(inKey, req),
                Map.of(), Map.of(), grossMap, 2, false);
    }
}
