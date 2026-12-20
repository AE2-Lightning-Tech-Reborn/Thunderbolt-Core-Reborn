package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;
import com.moakiee.thunderbolt.core.crafting.planner.flow.RawResourcePotential;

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
    private Map<K, List<CraftPattern<K>>> lazyPatternsForWeights;
    private Map<K, BigInteger> resourceWeights;
    private BigInteger stockCost;
    private final boolean ignoresByproducts;

    private ConservativeReplenishment(
            CraftGraph<K> graph, List<K> order, CraftPattern<K>[] routesById,
            Map<K, List<CraftPattern<K>>> lazyPatternsForWeights,
            Map<K, BigInteger> eagerWeights, boolean ignoresByproducts) {
        this.graph = graph;
        this.order = order;
        this.routesById = routesById;
        this.lazyPatternsForWeights = lazyPatternsForWeights;
        this.ignoresByproducts = ignoresByproducts;
        if (lazyPatternsForWeights == null) {
            this.resourceWeights = Map.copyOf(eagerWeights);
            this.stockCost = computeStockCost(graph, this.resourceWeights);
        }
    }

    private static <K> BigInteger computeStockCost(CraftGraph<K> graph, Map<K, BigInteger> weights) {
        BigInteger total = BigInteger.ZERO;
        for (var entry : weights.entrySet()) {
            long s = graph.ordinaryStock(entry.getKey());
            if (s != 0L) {
                total = total.add(BigInteger.valueOf(s).multiply(entry.getValue()));
            }
        }
        return total;
    }

    private void ensureResourceWeights() {
        if (resourceWeights != null) return;
        Map<K, List<CraftPattern<K>>> source = lazyPatternsForWeights;
        Map<K, BigInteger> computed = source == null ? Map.of() : RawResourcePotential.weights(order, source);
        Map<K, BigInteger> frozen = Map.copyOf(computed);
        this.stockCost = computeStockCost(graph, frozen);
        this.resourceWeights = frozen;
        this.lazyPatternsForWeights = null;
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
        boolean primitiveIds = n > PrimitiveMapOps.LARGE_THRESHOLD && PrimitiveMapOps.isPrimitiveKeyIdMap(itemToId);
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
                long cost = primitiveIds
                        ? patternUnitCostPrimitive(pattern, i, itemToId, costs, true, false)
                        : patternUnitCost(pattern, i, itemToId, costs, true, false);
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
        // Defer RawResourcePotential.weights until provesMinimumMissing / minimumSupply is actually queried.
        // Callers pass PreparedGraph.patternsByOutput (frozen read-only); order is frozen via List.copyOf.
        return new ConservativeReplenishment<>(graph, List.copyOf(order), routesById,
                sawByproduct ? null : patterns, Map.of(), sawByproduct);
    }

    /** Fixed-DAG proposal whose state inputs must be certified by the caller. */
    static <K> ConservativeReplenishment<K> compileIgnoringByproductsWithStateInputs(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns) {
        return compile(graph, order, patterns, false, true, true);
    }

    private static <K> ConservativeReplenishment<K> compile(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns,
            boolean resourceBound, boolean ignoreByproducts) {
        return compile(graph, order, patterns, resourceBound, ignoreByproducts, false);
    }

    @SuppressWarnings("unchecked")
    private static <K> ConservativeReplenishment<K> compile(
            CraftGraph<K> graph, List<K> order, Map<K, List<CraftPattern<K>>> patterns,
            boolean resourceBound, boolean ignoreByproducts, boolean allowStateInputs) {
        int n = order.size();
        boolean primitiveIds = n > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<K, Integer> position = primitiveIds ? PrimitiveMapOps.newKeyIdMap(n) : Maps.newHashMapWithExpectedSize(n);
        if (primitiveIds) {
            for (int i = 0; i < n; i++) PrimitiveMapOps.putKeyId(position, order.get(i), i);
        } else {
            for (int i = 0; i < n; i++) position.put(order.get(i), i);
        }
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
                long cost = primitiveIds
                        ? patternUnitCostPrimitive(pattern, i, position, costs, ignoreByproducts, allowStateInputs)
                        : patternUnitCost(pattern, i, position, costs, ignoreByproducts, allowStateInputs);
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
        return new ConservativeReplenishment<>(graph, List.copyOf(order), routesById, null,
                resourceBound ? RawResourcePotential.weights(order, patterns) : Map.of(), ignoreByproducts);
    }

    private static <K> long patternUnitCostPrimitive(
            CraftPattern<K> pattern, int outputPos, Map<K, Integer> position, long[] costs,
            boolean ignoreByproducts, boolean allowStateInputs) {
        if (!isExecutableOutput(pattern.exactOutputAmount())) {
            return -1L;
        }
        long cost = 0L;
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if ((!allowStateInputs && input.returned() && input.uses() == CraftInput.INFINITE_USES)
                    || (!ignoreByproducts && input.remainder() != null)
                    || (!allowStateInputs && input.reusableStockSource() != null)
                    || !isExecutableInput(input.exactAmount(), input.amount())) {
                return -1L;
            }
            int pos = PrimitiveMapOps.getKeyId(position, input.key());
            if (pos <= outputPos) {
                return -1L;
            }
            cost = Sat.add(cost, Sat.mul(costs[pos], input.amount()));
        }
        return Sat.ceilDiv(cost, pattern.outputAmount());
    }

    private static <K> long patternUnitCost(
            CraftPattern<K> pattern, int outputPos, Map<K, Integer> position, long[] costs,
            boolean ignoreByproducts, boolean allowStateInputs) {
        if (!isExecutableOutput(pattern.exactOutputAmount())) {
            return -1L;
        }
        long cost = 0L;
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if ((!allowStateInputs && input.returned() && input.uses() == CraftInput.INFINITE_USES)
                    || (!ignoreByproducts && input.remainder() != null)
                    || (!allowStateInputs && input.reusableStockSource() != null)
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
        ensureResourceWeights();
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
        ensureResourceWeights();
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
        return plan(target, amount, additionalStock, false, null);
    }

    /** Quantity-local proposal only; unlike the fixed policy it makes no monotonicity claim. */
    CraftPlan<K> planBatchAware(K target, long amount, BoundedIntegerLinearSolver.WorkBudget budget) {
        return plan(target, amount, Map.of(), true, budget);
    }

    CraftPlan<K> planBatchAware(K target, long amount, Map<K, Long> additionalStock,
            BoundedIntegerLinearSolver.WorkBudget budget) {
        return plan(target, amount, additionalStock, true, budget);
    }

    private CraftPlan<K> plan(K target, long amount, Map<K, Long> additionalStock, boolean batchAware,
            BoundedIntegerLinearSolver.WorkBudget budget) {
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
            BigInteger available = BigInteger.valueOf(graph.ordinaryStock(item))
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
            if (batchAware) {
                // Reserve demands already queued for other branches before allocating a route.
                // These are proposals inside an ordinary DAG, never local stock certificates.
                for (int attempt = 0; demand.signum() > 0 && attempt <= graph.patternsFor(item).size(); attempt++) {
                    PlanningCancellation.check();
                    CraftPattern<K> selected = null;
                    BigInteger selectedTimes = BigInteger.ZERO, largestSupply = BigInteger.ZERO, leastDraw = null;
                    for (var alternative : graph.patternsFor(item)) {
                        PlanningCancellation.check();
                        if (!budget.tryConsume(4L * (1L + alternative.inputs().size()))) return null;
                        var merged = new HashMap<K, BigInteger>();
                        for (var input : alternative.inputs()) merged.merge(input.key(), input.exactAmount(), BigInteger::add);
                        BigInteger times = ceilDivide(demand, alternative.outputAmount());
                        for (var input : merged.entrySet()) {
                            BigInteger availableInput = BigInteger.valueOf(graph.stock(input.getKey()))
                                    .add(BigInteger.valueOf(additionalStock.getOrDefault(input.getKey(), 0L)))
                                    .subtract(need.getOrDefault(input.getKey(), BigInteger.ZERO)).max(BigInteger.ZERO);
                            times = times.min(availableInput.divide(input.getValue()));
                        }
                        BigInteger supply = times.multiply(alternative.exactOutputAmount()).min(demand);
                        BigInteger draw = BigInteger.ZERO;
                        for (var input : merged.values()) draw = draw.add(input.multiply(times));
                        if (supply.signum() > 0 && (supply.compareTo(largestSupply) > 0
                                || supply.equals(largestSupply) && (leastDraw == null || draw.compareTo(leastDraw) < 0))) {
                            selected = alternative;
                            selectedTimes = times;
                            largestSupply = supply;
                            leastDraw = draw;
                        }
                    }
                    if (selected == null) break;
                    fired.merge(selected, selectedTimes.longValueExact(), Math::addExact);
                    for (var input : selected.inputs()) {
                        BigInteger next = need.getOrDefault(input.key(), BigInteger.ZERO)
                                .add(requiredUnits(input, selectedTimes));
                        if (!isExecutableOutput(next)) return null;
                        need.put(input.key(), next);
                    }
                    demand = demand.subtract(largestSupply);
                }
                if (demand.signum() == 0) continue;
            }
            BigInteger times = ceilDivide(demand, route.outputAmount());
            fired.merge(route, times.longValueExact(), Math::addExact);
            for (var input : route.inputs()) {
                BigInteger next = need.getOrDefault(input.key(), BigInteger.ZERO)
                        .add(requiredUnits(input, times));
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

    private static <K> BigInteger requiredUnits(CraftInput<K> input, BigInteger firings) {
        if (!input.returned()) return input.exactAmount().multiply(firings);
        BigInteger uses = BigInteger.valueOf(input.uses());
        return input.exactAmount().multiply(firings.add(uses).subtract(BigInteger.ONE).divide(uses));
    }

}
