package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A stock-independent recipe policy for an ordinary material DAG. It supplies a reproducible
 * replenishment witness when optional route optimization cannot finish. Side outputs are either absent
 * or ignored surplus: substituting additional stock for a producer must never remove promised supply.
 * For this policy, increasing any inventory can only decrease upstream demand.
 *
 * <p>Stateful recipes retain the planner's existing ordered bootstrap path. This class never treats
 * a catalyst, host-private pool or cut feedback arc as an ordinary consumable.
 */
final class ConservativeReplenishment<K> {
    private final CraftGraph<K> graph;
    private final List<K> order;
    private final CraftPattern<K>[] routesById;
    private final Map<K, BigInteger> resourceWeights;
    private final BigInteger stockCost;
    private final boolean ignoresByproducts;

    private ConservativeReplenishment(
            CraftGraph<K> graph, List<K> order, CraftPattern<K>[] routesById,
            Map<K, BigInteger> resourceWeights, boolean ignoresByproducts) {
        this.graph = graph;
        this.order = order;
        this.routesById = routesById;
        this.resourceWeights = Map.copyOf(resourceWeights);
        this.ignoresByproducts = ignoresByproducts;
        BigInteger stockCost = BigInteger.ZERO;
        for (var entry : resourceWeights.entrySet()) {
            stockCost = stockCost.add(BigInteger.valueOf(graph.stock(entry.getKey()))
                    .multiply(entry.getValue()));
        }
        this.stockCost = stockCost;
    }

    static <K> ConservativeReplenishment<K> compile(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns) {
        return compile(graph, order, patterns, true, false);
    }

    static <K> ConservativeReplenishment<K> compileFixed(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns) {
        return compile(graph, order, patterns, false, false);
    }

    /** Monotone fallback: real side outputs are harmless surplus, never promised as supply. */
    static <K> ConservativeReplenishment<K> compileIgnoringByproducts(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns) {
        return compile(graph, order, patterns, false, true);
    }

    /**
     * Single-pass compilation for a prepared orientation: reuses {@code itemToId} and
     * {@code patternsById} for {@code order}, checks every retained candidate for byproducts, and
     * computes {@link RawResourcePotential} only when no retained candidate carries byproducts.
     */
    @SuppressWarnings("unchecked")
    static <K> ConservativeReplenishment<K> compileOrIgnoreByproducts(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns,
            Map<K, Integer> itemToId, List<CraftPattern<K>>[] patternsById) {
        int n = order.size();
        if (itemToId == null || patternsById == null || patternsById.length != n) {
            ConservativeReplenishment<K> strict = compile(graph, order, patterns, true, false);
            return strict != null ? strict : compile(graph, order, patterns, false, true);
        }
        long[] costs = new long[n];
        CraftPattern<K>[] routesById = (CraftPattern<K>[]) new CraftPattern<?>[n];
        boolean sawByproduct = false;
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            List<CraftPattern<K>> alternatives = patternsById[i];
            if (alternatives == null || alternatives.isEmpty()) {
                costs[i] = 1L;
                continue;
            }
            CraftPattern<K> best = null;
            long bestCost = Long.MAX_VALUE;
            for (int p = 0, pLen = alternatives.size(); p < pLen; p++) {
                CraftPattern<K> pattern = alternatives.get(p);
                if (!pattern.byproducts().isEmpty()) {
                    sawByproduct = true;
                }
                long cost = patternUnitCost(pattern, i, itemToId, costs);
                if (cost < 0L) {
                    return null;
                }
                if (best == null || cost < bestCost) {
                    best = pattern;
                    bestCost = cost;
                }
            }
            routesById[i] = best;
            costs[i] = bestCost;
        }
        Map<K, BigInteger> weights = sawByproduct ? Map.of() : RawResourcePotential.weights(order, patterns);
        return new ConservativeReplenishment<>(graph, List.copyOf(order), routesById, weights, sawByproduct);
    }

    @SuppressWarnings("unchecked")
    private static <K> ConservativeReplenishment<K> compile(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns,
            boolean resourceBound, boolean ignoreByproducts) {
        int n = order.size();
        Map<K, Integer> position = HashMap.newHashMap(n);
        for (int i = 0; i < n; i++) position.put(order.get(i), i);
        long[] costs = new long[n];
        CraftPattern<K>[] routesById = (CraftPattern<K>[]) new CraftPattern<?>[n];
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K output = order.get(i);
            List<CraftPattern<K>> alternatives = patterns.getOrDefault(output, List.of());
            if (alternatives.isEmpty()) {
                costs[i] = 1L;
                continue;
            }
            CraftPattern<K> best = null;
            long bestCost = Long.MAX_VALUE;
            for (int p = 0, pLen = alternatives.size(); p < pLen; p++) {
                CraftPattern<K> pattern = alternatives.get(p);
                if (!ignoreByproducts && !pattern.byproducts().isEmpty()) {
                    return null;
                }
                long cost = patternUnitCost(pattern, i, position, costs);
                if (cost < 0L) {
                    return null;
                }
                if (best == null || cost < bestCost) {
                    best = pattern;
                    bestCost = cost;
                }
            }
            routesById[i] = best;
            costs[i] = bestCost;
        }
        return new ConservativeReplenishment<>(graph, List.copyOf(order), routesById,
                resourceBound ? RawResourcePotential.weights(order, patterns) : Map.of(), ignoreByproducts);
    }

    private static <K> long patternUnitCost(
            CraftPattern<K> pattern, int outputPos, Map<K, Integer> position, long[] costs) {
        if (!isExecutableOutput(pattern.exactOutputAmount())) {
            return -1L;
        }
        long cost = 0L;
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.remainder() != null || input.reusableStockSource() != null
                    || !isExecutableInput(input.exactAmount(), input.amount())) {
                return -1L;
            }
            Integer posObj = position.get(input.key());
            if (posObj == null) {
                return -1L;
            }
            int pos = posObj.intValue();
            if (pos <= outputPos) {
                return -1L;
            }
            cost = Sat.add(cost, Sat.mul(costs[pos], input.amount()));
        }
        // Stable integer cost is only a heuristic; the policy's execution is checked exactly.
        return Sat.ceilDiv(cost, pattern.outputAmount());
    }

    private static boolean isExecutableOutput(BigInteger exact) {
        return exact.bitLength() <= 62 && exact.longValue() < Sat.SAT;
    }

    private static boolean isExecutableInput(BigInteger exact, long bounded) {
        return bounded < Sat.SAT && exact.bitLength() <= 62 && exact.longValue() == bounded;
    }

    boolean ignoresByproducts() { return ignoresByproducts; }

    /**
     * The scaled weights satisfy c(output) * batch <= sum c(inputs) for every recipe. Stock + supply
     * must cover the target's weight. Matching this lower bound excludes any componentwise smaller
     * supply when every reported key has positive weight. Callers must exclude cut orientations.
     */
    boolean provesMinimumMissing(K target, long amount, Map<K, Long> missing) {
        if (resourceWeights.isEmpty()) return false;
        BigInteger supplyCost = BigInteger.ZERO;
        for (var entry : missing.entrySet()) {
            BigInteger cost = resourceWeights.getOrDefault(entry.getKey(), BigInteger.ZERO);
            if (cost.signum() <= 0) return false;
            supplyCost = supplyCost.add(cost.multiply(BigInteger.valueOf(entry.getValue())));
        }
        BigInteger required = resourceWeights.getOrDefault(target, BigInteger.ZERO)
                .multiply(BigInteger.valueOf(amount)).subtract(stockCost).max(BigInteger.ZERO);
        return supplyCost.equals(required);
    }

    /** Necessary supply for one coordinate when every other supplied quantity stays fixed. */
    long minimumSupply(K target, long amount, Map<K, Long> supplied, K coordinate) {
        BigInteger weight = resourceWeights.getOrDefault(coordinate, BigInteger.ZERO);
        if (resourceWeights.isEmpty() || weight.signum() <= 0) return -1L;
        BigInteger needed = resourceWeights.getOrDefault(target, BigInteger.ZERO)
                .multiply(BigInteger.valueOf(amount)).subtract(stockCost);
        for (var entry : supplied.entrySet()) if (!entry.getKey().equals(coordinate)) {
            needed = needed.subtract(resourceWeights.getOrDefault(entry.getKey(), BigInteger.ZERO)
                    .multiply(BigInteger.valueOf(entry.getValue())));
        }
        if (needed.signum() <= 0) return 0L;
        return needed.subtract(BigInteger.ONE).divide(weight).add(BigInteger.ONE)
                .min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact();
    }

    CraftPlan<K> plan(K target, long amount, Map<K, Long> additionalStock) {
        if (amount >= Sat.SAT) return null;
        var need = new HashMap<K, BigInteger>();
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        var used = new HashMap<K, Long>();
        var missing = new HashMap<K, Long>();
        var gross = new HashMap<K, Long>();
        need.put(target, BigInteger.valueOf(amount));
        int processed = 0;
        for (int i = 0, len = order.size(); i < len; i++) {
            PlanningCancellation.check();
            K item = order.get(i);
            BigInteger demand = need.getOrDefault(item, BigInteger.ZERO);
            if (demand.signum() <= 0) continue;
            processed++;
            gross.put(item, demand.longValueExact());
            BigInteger available = BigInteger.valueOf(graph.stock(item))
                    .add(BigInteger.valueOf(additionalStock.getOrDefault(item, 0L)));
            BigInteger drawn = demand.min(available);
            if (drawn.signum() > 0) used.put(item, drawn.longValueExact());
            demand = demand.subtract(drawn);
            if (demand.signum() == 0) continue;
            CraftPattern<K> route = routesById[i];
            if (route == null) {
                missing.put(item, demand.longValueExact());
                continue;
            }
            BigInteger times = ceilDivide(demand, route.outputAmount());
            fired.put(route, times.longValueExact());
            for (var input : route.inputs()) {
                BigInteger next = need.getOrDefault(input.key(), BigInteger.ZERO)
                        .add(times.multiply(input.exactAmount()));
                if (!isExecutableOutput(next)) return null;
                need.put(input.key(), next);
            }
        }
        return new CraftPlan<>(true, missing.isEmpty(), fired, used, Map.of(), missing, gross, processed, false);
    }

    private static BigInteger ceilDivide(BigInteger amount, long divisor) {
        return amount.signum() == 0 ? BigInteger.ZERO
                : amount.subtract(BigInteger.ONE).divide(BigInteger.valueOf(divisor)).add(BigInteger.ONE);
    }

}
