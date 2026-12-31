package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.moakiee.thunderbolt.core.crafting.planner.FixedOrderAllocator.FeedbackSeedBootstrap;
import com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.IndexedLongMap;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stock-dependent route scores for one orientation. A stock rebind builds a fresh table
 * against the same DAG. Only the caller's per-replay memo may change after construction.
 */
final class RouteCapacity<K> {
    private final CraftGraph<K> graph;
    private final Map<K, List<CraftPattern<K>>> routes;
    private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstraps;
    final Object[] items;
    final Map<K, Integer> ids;
    final boolean primitive;
    final List<CraftPattern<K>>[] byId;
    final long[] values;
    final Map<K, Long> capacity;

    RouteCapacity(CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> routes,
            Object[] items, Map<K, Integer> ids, boolean primitive, List<CraftPattern<K>>[] byId,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstraps) {
        this.graph = graph;
        this.routes = routes;
        this.bootstraps = bootstraps;
        this.items = items;
        this.ids = ids;
        this.primitive = primitive;
        this.byId = byId;
        int n = order.size();
        boolean indexed = items != null && ids != null && byId != null && byId.length == n;
        var sparse = indexed ? null : com.google.common.collect.Maps.<K, Long>newHashMapWithExpectedSize(n);
        values = indexed ? new long[n] : null;
        // A converter's auxiliary input may not have been visited yet. In that case its
        // original stock, rather than a computed zero capacity, is the fallback.
        if (indexed && !bootstraps.isEmpty()) Arrays.fill(values, -1L);
        capacity = indexed ? new IndexedLongMap<>(items, ids, primitive, values)
                : Collections.unmodifiableMap(sparse);
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            var patterns = indexed ? byId[i] : routes.getOrDefault(key, List.of());
            long best = 0;
            for (int j = 0; j < patterns.size(); j++) {
                best = Math.max(best, score(patterns.get(j), null));
                if (Sat.isSaturated(best)) break;
            }
            long total = Sat.add(graph.stock(key), best);
            if (indexed) values[i] = total;
            else sparse.put(key, total);
        }
    }

    RouteCapacity<K> rebind(CraftGraph<K> next, List<K> order) {
        return new RouteCapacity<>(next, order, routes, items, ids, primitive, byId, bootstraps);
    }

    long score(CraftPattern<K> pattern, Map<CraftPattern<K>, Long> memo) {
        if (memo != null) {
            Long cached = memo.get(pattern);
            if (cached != null) return cached;
        }
        long bound = Sat.SAT;
        boolean stateful = pattern.hasStatefulInputs();
        boolean bootstrap = stateful && canBootstrapAllFeedbackSeeds(pattern);
        var inputs = pattern.inputs();
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            K key = input.key();
            long available;
            if (stateful && input.reusableStockSource() != null) {
                available = Sat.add(graph.reusableStock(input.reusableStockSource(), key), available(key));
                if (bootstrap && bestBootstrap(graph, bootstraps, pattern, input, capacity) != null)
                    available = Math.max(available, input.amount());
            } else if (stateful && isSelfReturnedSeed(pattern, input)) {
                available = graph.stock(key);
                int id = values == null ? -1 : lookupId(ids, primitive, key);
                var alternatives = id >= 0 ? byId[id] : routes.getOrDefault(key, List.of());
                for (int j = 0; j < alternatives.size() && available < input.amount(); j++) {
                    var other = alternatives.get(j);
                    if (other != pattern && !hasSelfReturnedSeed(other))
                        available = Sat.add(available, score(other, memo));
                }
            } else {
                available = available(key);
            }
            bound = Math.min(bound, input.firingsFrom(available));
            if (bound == 0) break;
        }
        long result = Sat.mul(bound, pattern.outputAmount());
        if (memo != null) memo.put(pattern, result);
        return result;
    }

    private long available(K key) {
        if (values == null) return capacity.getOrDefault(key, 0L);
        int id = lookupId(ids, primitive, key);
        return id < 0 ? 0L : Math.max(0L, values[id]);
    }

    long fromStock(CraftPattern<K> pattern) {
        long bound = Sat.SAT;
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
            CraftInput<K> input = inputs.get(slot);
            bound = Math.min(bound, input.firingsFrom(graph.stock(input.key())));
            if (bound == 0) return 0L;
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    static <K> boolean isSelfReturnedSeed(CraftPattern<K> pattern, CraftInput<K> input) {
        return input.returned()
                && input.uses() == CraftInput.INFINITE_USES
                && pattern.output().equals(input.key());
    }

    static <K> boolean hasSelfReturnedSeed(CraftPattern<K> pattern) {
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            if (isSelfReturnedSeed(pattern, inputs.get(s))) return true;
        }
        return false;
    }

    /** All seeds must be affordable together, counting each private storage scope once. */
    private boolean canBootstrapAllFeedbackSeeds(CraftPattern<K> pattern) {
        var candidates = bootstraps.get(pattern);
        if (candidates == null || candidates.isEmpty()) return false;
        long requiredOutput = 0L;
        long availableOutput = graph.stock(pattern.output());
        Set<Object> countedStorageScopes = new HashSet<>();
        boolean foundSeed = false;
        for (CraftInput<K> seed : pattern.inputs()) {
            FeedbackSeedBootstrap<K> bootstrap =
                    bestBootstrap(graph, bootstraps, pattern, seed, capacity);
            if (bootstrap == null) continue;
            foundSeed = true;
            long hostAvailable = graph.reusableStock(seed.reusableStockSource(), seed.key());
            long seedShortfall = Math.max(0L, seed.amount() - hostAvailable);
            if (seedCapacity(graph, bootstrap, capacity) < seedShortfall) {
                return false;
            }
            requiredOutput = Sat.add(
                    requiredOutput, bootstrap.outputUnitsFor(seedShortfall));
            Object storageScope = seed.reusableStockSource().storageScope();
            if (countedStorageScopes.add(storageScope)) {
                availableOutput = Sat.add(
                        availableOutput, graph.reusableStock(storageScope, pattern.output()));
            }
        }
        return foundSeed && availableOutput >= requiredOutput;
    }

    static <K> FeedbackSeedBootstrap<K> bestBootstrap(
            CraftGraph<K> graph,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
            CraftPattern<K> pattern,
            CraftInput<K> input,
            Map<K, Long> materialCapacity) {
        FeedbackSeedBootstrap<K> best = null;
        long bestCapacity = -1L;
        long bestStateCost = Long.MAX_VALUE;
        List<FeedbackSeedBootstrap<K>> bootstraps = bootstrapsByPattern.get(pattern);
        if (bootstraps == null) return null;
        for (int i = 0; i < bootstraps.size(); i++) {
            FeedbackSeedBootstrap<K> bootstrap = bootstraps.get(i);
            if (bootstrap.seedInput() != input) continue;
            long candidateCapacity =
                    seedCapacity(graph, bootstrap, materialCapacity);
            long candidateStateCost = bootstrap.outputUnitsFor(input.amount());
            if (best == null
                    || candidateCapacity > bestCapacity
                    || (candidateCapacity == bestCapacity
                    && candidateStateCost < bestStateCost)) {
                best = bootstrap;
                bestCapacity = candidateCapacity;
                bestStateCost = candidateStateCost;
            }
        }
        return best;
    }

    /**
     * Seed output supported by a converter's non-loop inputs. The loop-state input is reserved
     * separately, so including it here would make the feedback edge prove its own capacity.
     */
    private static <K> long seedCapacity(
            CraftGraph<K> graph, FeedbackSeedBootstrap<K> bootstrap, Map<K, Long> materialCapacity) {
        CraftInput<K> seed = bootstrap.seedInput();
        long availableLoopState = graph.stock(bootstrap.loopPattern().output());
        if (seed.reusableStockSource() != null) {
            availableLoopState = Sat.add(
                    availableLoopState,
                    graph.reusableStock(
                            seed.reusableStockSource().storageScope(),
                            bootstrap.loopPattern().output()));
        }
        long firings = bootstrap.converterInput().firingsFrom(availableLoopState);
        for (CraftInput<K> auxiliary : bootstrap.converter().inputs()) {
            if (auxiliary == bootstrap.converterInput()) continue;
            long available = materialCapacity == null
                    ? graph.stock(auxiliary.key())
                    : materialCapacity.getOrDefault(
                            auxiliary.key(), graph.stock(auxiliary.key()));
            firings = Math.min(firings, auxiliary.firingsFrom(available));
            if (firings == 0) return 0L;
        }
        return Sat.mul(firings, bootstrap.converter().outputAmount());
    }
}
