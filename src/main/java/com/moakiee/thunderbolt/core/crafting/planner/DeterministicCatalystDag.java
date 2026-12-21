package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dedicated fast-path sweep for acyclic, single-route DAGs containing pure infinite-use catalysts.
 * Kept out of {@link CraftPlannerV2} so the common zero-catalyst path stays compact and avoids
 * inflating {@code CraftPlannerV2.class} past class-loader buffer boundaries.
 */
final class DeterministicCatalystDag {
    private DeterministicCatalystDag() {}

    @SuppressWarnings("unchecked")
    static <K> CraftPlan<K> tryPlan(
            CraftGraph<K> graph,
            K target,
            long amount,
            long rootStock,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag) {
        CraftPattern<K>[] patterns = dag.patterns;
        Object[] keys = dag.keys;
        int[] inputStarts = dag.inputStarts;
        int[] inputKeyIds = dag.inputKeyIds;
        int rootInCount = inputStarts[1];
        if (rootInCount >= 1 && rootInCount <= 16 && patterns[0] != null) {
            long firstStock = graph.stock((K) keys[inputKeyIds[0]]);
            if (firstStock > 0L) {
                CraftPlan<K> direct = tryCoveredDirectInputs(
                        graph, target, amount, rootStock, patterns[0], keys, inputKeyIds,
                        rootInCount, firstStock);
                if (direct != null) return direct;
            }
        }
        int n = keys.length;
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
                return finishShortage(graph, target, amount, dag,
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
                CraftInput<K> input = inputs.get(s);
                long inAmt = input.amount();
                if (inAmt >= Sat.SAT) return null;
                int inId = inputKeyIds[inStart + s];
                if (input.returned()) {
                    if (inAmt > need[inId]) need[inId] = inAmt;
                } else {
                    long req = Sat.mul(inAmt, times);
                    if (req >= Sat.SAT) return null;
                    long nextNeed = Sat.add(need[inId], req);
                    if (nextNeed >= Sat.SAT) return null;
                    need[inId] = nextNeed;
                }
            }
        }

        return assemblePlan(target, amount, keys, patterns, need, used, fired,
                Map.of(), true, done, usedCount, firedCount, onlyUsedIdx);
    }

    @SuppressWarnings("unchecked")
    private static <K> CraftPlan<K> tryCoveredDirectInputs(
            CraftGraph<K> graph,
            K target,
            long amount,
            long rootStock,
            CraftPattern<K> rootPattern,
            Object[] keys,
            int[] inputKeyIds,
            int rootInCount,
            long firstStock) {
        long outAmt = rootPattern.outputAmount();
        if (outAmt >= Sat.SAT) return null;
        long remaining = amount - rootStock;
        long times = Sat.ceilDiv(remaining, outAmt);
        if (times <= 0L || times >= Sat.SAT || Sat.mul(times, outAmt) >= Sat.SAT) return null;
        List<CraftInput<K>> inputs = rootPattern.inputs();
        for (int s = 0; s < rootInCount; s++) {
            if (inputKeyIds[s] != s + 1) return null;
            CraftInput<K> input = inputs.get(s);
            long inAmt = input.amount();
            if (inAmt >= Sat.SAT) return null;
            long req = input.returned() ? inAmt : Sat.mul(inAmt, times);
            if (req <= 0L || req >= Sat.SAT) return null;
            long inStock = s == 0 ? firstStock : graph.stock((K) keys[s + 1]);
            if (inStock < req) return null;
            BigInteger exactIn = input.exactAmount();
            if (exactIn.bitLength() > 62 || exactIn.longValue() != inAmt) return null;
        }
        Map<CraftPattern<K>, Long> firedMap = new IdentityHashMap<>(1);
        firedMap.put(rootPattern, times);
        Map<K, Long> usedMap = Maps.newHashMapWithExpectedSize(rootInCount + (rootStock > 0L ? 1 : 0));
        if (rootStock > 0L) usedMap.put(target, rootStock);
        Map<K, Long> grossMap = Maps.newHashMapWithExpectedSize(rootInCount + 1);
        grossMap.put(target, amount);
        for (int s = 0; s < rootInCount; s++) {
            CraftInput<K> input = inputs.get(s);
            long req = input.returned() ? input.amount() : input.amount() * times;
            K inKey = (K) keys[s + 1];
            usedMap.put(inKey, req);
            grossMap.put(inKey, req);
        }
        return new CraftPlan<>(
                true, true, firedMap, usedMap,
                Map.of(), Map.of(), grossMap, 1 + rootInCount, false);
    }

    @SuppressWarnings("unchecked")
    static <K> CraftPlan<K> finishOrdinaryShortage(
            CraftGraph<K> graph, K target, long amount, PrimaryInputIndex.DeterministicOrdinaryDag<K> dag,
            long[] need, long[] used, long[] fired, int missingStep, int missingId, long deficit,
            int done, int usedCount, int firedCount, int onlyUsedIdx) {
        Object[] keys = dag.keys;
        int n = keys.length;
        CraftPattern<K>[] patterns = dag.patterns;
        int[] inputStarts = dag.inputStarts;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        Map<K, Long> missing = null;

        for (int step = missingStep + 1; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            long d = need[i];
            if (d <= 0L) continue;
            if (d >= Sat.SAT) return null;
            done++;
            K key = (K) keys[i];
            long stock = graph.stock(key);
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
                if (missing == null) {
                    missing = new HashMap<>();
                    missing.put((K) keys[missingId], deficit);
                }
                missing.put(key, d);
                continue;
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

        for (int i = 0; i < n; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            if (fired[i] == 0L) continue;
            var inputs = patterns[i].inputs();
            for (int s = 0; s < inputs.size(); s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                var input = inputs.get(s);
                var exact = input.exactAmount();
                if (exact.bitLength() > 62 || exact.longValue() != input.amount()) return null;
            }
        }

        return assemblePlan(target, amount, keys, patterns, need, used, fired,
                missing == null ? Map.of((K) keys[missingId], deficit) : missing,
                false, done, usedCount, firedCount, onlyUsedIdx);
    }

    @SuppressWarnings("unchecked")
    private static <K> CraftPlan<K> finishShortage(
            CraftGraph<K> graph, K target, long amount, PrimaryInputIndex.DeterministicOrdinaryDag<K> dag,
            long[] need, long[] used, long[] fired, int missingStep, int missingId, long deficit,
            int done, int usedCount, int firedCount, int onlyUsedIdx) {
        if (dag.hasSharedSimpleCatalysts()) return null;
        Object[] keys = dag.keys;
        int n = keys.length;
        CraftPattern<K>[] patterns = dag.patterns;
        int[] inputStarts = dag.inputStarts;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        Map<K, Long> missing = null;

        for (int step = missingStep + 1; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            long d = need[i];
            if (d <= 0L) continue;
            if (d >= Sat.SAT) return null;
            done++;
            K key = (K) keys[i];
            long stock = graph.stock(key);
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
                if (missing == null) {
                    missing = new HashMap<>();
                    missing.put((K) keys[missingId], deficit);
                }
                missing.put(key, d);
                continue;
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
                CraftInput<K> input = inputs.get(s);
                long inAmt = input.amount();
                if (inAmt >= Sat.SAT) return null;
                int inId = inputKeyIds[inStart + s];
                if (input.returned()) {
                    if (inAmt > need[inId]) need[inId] = inAmt;
                } else {
                    long req = Sat.mul(inAmt, times);
                    if (req >= Sat.SAT) return null;
                    long nextNeed = Sat.add(need[inId], req);
                    if (nextNeed >= Sat.SAT) return null;
                    need[inId] = nextNeed;
                }
            }
        }

        for (int i = 0; i < n; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            if (fired[i] == 0L) continue;
            var inputs = patterns[i].inputs();
            for (int s = 0; s < inputs.size(); s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                var input = inputs.get(s);
                var exact = input.exactAmount();
                if (exact.bitLength() > 62 || exact.longValue() != input.amount()) return null;
            }
        }

        return assemblePlan(target, amount, keys, patterns, need, used, fired,
                missing == null ? Map.of((K) keys[missingId], deficit) : missing,
                false, done, usedCount, firedCount, onlyUsedIdx);
    }

    @SuppressWarnings("unchecked")
    private static <K> CraftPlan<K> assemblePlan(
            K target, long amount, Object[] keys, CraftPattern<K>[] patterns,
            long[] need, long[] used, long[] fired, Map<K, Long> missing, boolean feasible,
            int done, int usedCount, int firedCount, int onlyUsedIdx) {
        int n = keys.length;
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
        return new CraftPlan<>(true, feasible, firedMap, usedMap, Map.of(), missing, grossMap, done, false);
    }

    static PlanningDiagnostics deterministicDiagnostics(
            int reachableWorkEstimate,
            int configuredSearchBudget,
            int fallbackBudget,
            int reachableItems,
            int reachablePatterns,
            int inputEdges,
            int planRuns,
            int compiledOrientations,
            int reusedCompilations,
            long linearPassNanos,
            long totalNanos) {
        return new PlanningDiagnostics(
                reachableWorkEstimate,
                reachableItems,
                reachablePatterns,
                inputEdges,
                0,
                0,
                false,
                Math.max(1, configuredSearchBudget),
                0,
                fallbackBudget,
                0,
                fallbackBudget,
                0,
                planRuns,
                compiledOrientations,
                reusedCompilations,
                0, 0, 0, 0, 0,
                false, false, false,
                0L,
                linearPassNanos,
                0L,
                Math.max(0L, totalNanos),
                0, 0, 0, 0, 0, 0,
                0, 0, 0L,
                0, 0, 0L);
    }
}
