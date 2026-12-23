package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.DEFAULT;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.PRODUCIBLE;
import static com.moakiee.thunderbolt.core.crafting.planner.FeasibleConsumptionOptimizer.MAX_PROBES;
import static com.moakiee.thunderbolt.core.crafting.planner.FeasibleConsumptionOptimizer.REGION_ALTERNATIVES;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Local improvement of a certified order. The original allocation and the primary-price
 * policy can expose different withdrawals, including when one costs more to begin with.
 * Each completed result goes back to the request immediately, so cancellation of a later
 * pass cannot lose an earlier improvement. All seeds share one probe and work allowance.
 */
final class V3CostSearch<K> {
    @FunctionalInterface
    interface Region<K> {
        CraftPlan<K> solve(CraftGraph<K> graph, int reserve, boolean fixed);
    }

    private final CraftGraph<K> graph;
    private final K target;
    private final long amount;
    private final CraftPlannerV2.PlanningSession<K> cache;
    private final CraftPlannerV2.SharedCounterBudget shared;
    private final Set<Path> attempts;
    private final Region<K> region;
    private final BiFunction<Path, CraftPlan<K>, CraftPlan<K>> consider;
    private final FeasibleConsumptionOptimizer.PropagationCache propagation;
    private final int work, limit;
    private final boolean wide;
    private CraftPlan<K> best;
    int probes, improvements;

    V3CostSearch(CraftGraph<K> graph, K target, long amount, CraftPlannerV2.PlanningSession<K> cache,
            Set<Path> attempts, int limit, Region<K> region, BiFunction<Path, CraftPlan<K>, CraftPlan<K>> consider) {
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.cache = cache;
        this.attempts = attempts;
        this.limit = limit;
        this.region = region;
        this.consider = consider;
        shared = cache.searchWorkBudget;
        work = cache.reachableWork(graph, target);
        wide = work > V3Replenishment.MAX_WORK;
        propagation = graph.hasByproducts() && work > V3MaterialSearch.MAX_GRAPH_WORK
                ? new FeasibleConsumptionOptimizer.PropagationCache() : null;
    }

    void run(CraftPlan<K> incumbent, CraftPlan<K> seed, CraftPlan<K> priced, CraftPlan<K> original,
            Path path, boolean fixed, boolean hasPreview) {
        best = incumbent;
        // A warehouse order skipped ranking. Try both narrow substitutions and
        // different cuts against its own withdrawals, on the same shared counter.
        if (fixed && wide && priced != null && priced == seed
                && stockedIntermediates(graph, priced) >= REGION_ALTERNATIVES) {
            improve(priced, true, REGION_ALTERNATIVES);
            if (canContinue()) improve(priced, false, REGION_ALTERNATIVES);
            return;
        }
        if (work > V3MaterialSearch.MAX_GRAPH_WORK
                && tryOtherOrders(seed, priced, path, fixed, hasPreview)) return;
        boolean tight = shared.remaining < 3L * work;
        if (!fixed && wide && !tight && priced != null && prioritizeDetours(seed, priced)) {
            if (priced.firings().size() > seed.firings().size() && preferBufferedPrice(graph, seed, priced))
                improve(priced, true, 2);
            improve(priced, false, REGION_ALTERNATIVES);
            if (canContinue()) improve(seed, false, REGION_ALTERNATIVES);
        } else if (!fixed && wide && prioritizePrice(seed, priced, tight)) {
            improvePrice(seed, priced, tight);
        } else {
            improveOriginal(seed, priced, original, tight, fixed);
        }
    }

    /** Try to reduce an order that cannot fit one probe per active recipe into a pass. */
    private boolean tryOtherOrders(CraftPlan<K> seed, CraftPlan<K> priced, Path path, boolean fixed,
            boolean hasPreview) {
        int size = seed.firings().size();
        if (wide && priced != null && priced != seed && priced.firings().size() > MAX_PROBES
                && shared.remaining > work) {
            var alternative = allocation(DEFAULT);
            if (alternative != null && alternative.feasible() && alternative.firings().size() < size) {
                accept(Path.FIXED, alternative);
                improve(alternative, true, REGION_ALTERNATIVES);
            }
        }
        if (fixed || !graph.hasByproducts()) return false;
        if (wide && priced != null && size <= REGION_ALTERNATIVES / 2 && cheaper(seed, priced)
                && shared.remaining >= work) {
            attempts.add(Path.FRONTIER);
            accept(Path.FRONTIER, V3LargeFrontier.tryPlan(graph, target, amount,
                    new Budget(shared, V3MaterialSearch.MAX_GRAPH_WORK)));
        }
        if (hasPreview || shared.remaining <= 2L * work) return false;
        if (wide && seed == priced && size > MAX_PROBES) {
            accept(Path.RANKED, allocation(PRODUCIBLE));
            if (best != seed) {
                improve(best, true, REGION_ALTERNATIVES);
                return true;
            }
        } else if (wide && priced == null && path == Path.PRODUCIBILITY_ORIENTATION
                && size <= REGION_ALTERNATIVES) {
            // On a short cyclic route, a different cut may expose the whole substitution.
            var alternative = allocation(DEFAULT);
            if (alternative != null && !alternative.feasible()) improve(seed, true, REGION_ALTERNATIVES);
            else if (alternative != null && !sameFirings(seed, alternative)) {
                accept(Path.FIXED, alternative);
                improve(alternative, true, REGION_ALTERNATIVES);
            }
        } else if (!wide && seed == priced && shared.remaining > 4L * work && size > REGION_ALTERNATIVES
                && seed.executionCount().compareTo(BigInteger.valueOf(amount).shiftLeft(1)) > 0) {
            repriceFrontier();
        }
        return false;
    }

    private CraftPlan<K> allocation(CraftPlannerV2.AllocationOrder order) {
        if (!shared.tryConsume(cache.scannedPatterns())) return null;
        attempts.add(order == DEFAULT ? Path.FIXED : Path.RANKED);
        return CraftPlannerV2.allocateFixed(cache, amount, Math.min(CraftPlannerV3.FIXED_PROBE_WORK, shared.remaining), order).plan();
    }

    private void repriceFrontier() {
        attempts.add(Path.PRICED);
        var slice = new Budget(shared, shared.remaining / 3);
        int reserve = shared.remaining - slice.remaining();
        var plan = new V3LargePrices<>(graph, amount, slice).tryPlan(target, reduced -> {
            attempts.add(Path.REGION);
            int before = shared.remaining;
            var result = region.solve(reduced, reserve, false);
            slice.used += before - shared.remaining;
            return result;
        });
        accept(Path.PRICED, plan);
    }

    /**
     * A fixed pass can consume the whole probe allowance before trying a different cut.
     * Skip it for a substantially cheaper, long policy with similar stock requirements.
     * Shorter policies lose more route diversity, so require a larger cost gap.
     */
    private static boolean prioritizeDetours(CraftPlan<?> seed, CraftPlan<?> priced) {
        int size = priced.firings().size();
        if (size < seed.firings().size())
            return seed.executionCount().compareTo(priced.executionCount().shiftLeft(3)) > 0;
        return size > MAX_PROBES / 2 && priced.usedStock().size() <= 2L * seed.usedStock().size()
                && seed.executionCount().compareTo(priced.executionCount().shiftLeft(1)) > 0;
    }

    // Cheap withdrawals have the most leverage when several recipes share side outputs.
    // Avoid an expensive, longer detour if the original is already too big to revisit.
    private boolean prioritizePrice(CraftPlan<K> seed, CraftPlan<K> priced, boolean tight) {
        if (priced == null || seed == priced && shared.remaining < 2L * work) return false;
        int size = priced.firings().size();
        if (size < REGION_ALTERNATIVES / 2) return false;
        if (size > seed.firings().size() && (size < REGION_ALTERNATIVES || tight && size > 2 * REGION_ALTERNATIVES))
            return false;
        if (!tight && cheaper(seed, priced) && (seed.firings().size() > MAX_PROBES || seed.usedStock().isEmpty()
                || priced.executionCount().compareTo(seed.executionCount().shiftLeft(1)) > 0)) return false;
        for (var route : priced.firings().keySet()) {
            PlanningCancellation.check();
            if (!route.byproducts().isEmpty()) return true;
        }
        return false;
    }

    private void improvePrice(CraftPlan<K> seed, CraftPlan<K> priced, boolean tight) {
        int size = priced.firings().size();
        int kinds = priced.usedStock().size(), base = seed.usedStock().size();
        boolean diffuse = kinds > 2L * base;
        // Keep half a pass for the incumbent when a small, longer route adds more
        // stock dependencies or has few executions to amortize each substitution.
        boolean split = !tight && size > seed.firings().size() && size <= MAX_PROBES / 2 && kinds > 0
                && (kinds > base || priced.executionCount().compareTo(BigInteger.valueOf(2L * size * MAX_PROBES)) <= 0);
        improve(priced, true, diffuse && tight ? 2 : REGION_ALTERNATIVES, split ? MAX_PROBES / 2 : MAX_PROBES);
        if (!canContinue()) return;

        boolean productive = best.executionCount().multiply(BigInteger.valueOf(100)).compareTo(priced.executionCount()
                .multiply(BigInteger.valueOf(100 - FeasibleConsumptionOptimizer.MIN_GAIN_PERCENT))) <= 0;
        boolean widen = best != seed && size < seed.firings().size() && !tight && !diffuse
                && (kinds <= base || cheaper(best, priced));
        if ((seed != priced || probes > 0 && best == priced) && (!productive || tight || widen))
            improve(widen ? priced : seed, false, REGION_ALTERNATIVES);
        if (seed != priced && !widen && !productive && seed.firings().size() <= 2 * REGION_ALTERNATIVES
                && canContinue() && !sameFirings(priced, seed))
            improve(priced, false, REGION_ALTERNATIVES);
    }

    private void improveOriginal(CraftPlan<K> seed, CraftPlan<K> priced, CraftPlan<K> original,
            boolean tight, boolean fixed) {
        boolean compare = !fixed && priced != null && priced != seed;
        // Schedule a full-width fixed pass at most once for a given price.
        boolean triedPrice = compare && work > V3MaterialSearch.MAX_GRAPH_WORK
                && (preferBufferedPrice(graph, seed, priced) || !wide && cheaper(priced, seed)
                        && priced.firings().size() < seed.firings().size()
                        && priced.usedStock().size() == seed.usedStock().size());
        if (triedPrice) improve(priced, true, REGION_ALTERNATIVES);
        if (compare && tight && priced.firings().size() > seed.firings().size()) improve(priced, true, 2);
        improve(seed, fixed, REGION_ALTERNATIVES);
        // On a joint order, changing the number of retained producers can change
        // the cycle cuts. Revisit only productive withdrawals.
        if (fixed && attempts.contains(Path.JOINT_OUTPUT) && attempts.contains(Path.FIXED)
                && improvements > 0 && shared.remaining >= work && (priced == null || cheaper(best, priced)))
            improve(seed, true, REGION_ALTERNATIVES / (attempts.contains(Path.RANKED) ? 2 : 4));
        if (compare && !triedPrice && canContinue() && priced.firings().size() > 1
                && priced.firings().size() >= seed.firings().size() && cheaper(priced, best))
            improve(priced, true, REGION_ALTERNATIVES);
        var alternate = seed == priced ? original : priced;
        if (alternate != null && alternate != seed && canContinue() && alternate.firings().size() > 1
                && !sameFirings(seed, alternate))
            improve(alternate, false, REGION_ALTERNATIVES);
    }

    /**
     * Skip a second orientation only if there is an actual cycle in the
     * priced materials and every competing producer on those materials
     * would close a cycle. An acyclic bill, a choice of batch sizes or
     * another active tag member still benefits from independent ranking.
     * Local substitutions remain available. This is no optimality claim.
     */
    static <K> boolean forcedOrientation(CraftGraph<K> graph, K target, CraftPlan<K> priced, Budget budget) {
        if (priced.usedStock().isEmpty() || !budget.spend(priced.usedStock().size())
                || !budget.spend(priced.firings().size())) return false;
        for (K key : priced.usedStock().keySet()) {
            PlanningCancellation.check();
            if (!graph.patternsFor(key).isEmpty() || graph.maySupplyAsSide(key)) return false;
        }
        var chosen = new HashMap<K, CraftPattern<K>>();
        for (var route : priced.firings().keySet()) {
            PlanningCancellation.check();
            if (!route.byproducts().isEmpty() || chosen.put(route.output(), route) != null) return false;
        }
        // Charge in demand order, independent of the identity map's iteration order.
        var pending = new ArrayDeque<K>();
        var visited = new HashSet<K>();
        pending.add(target);
        boolean cycle = false;
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.remove();
            var route = chosen.get(key);
            if (route == null || !visited.add(key)) continue;
            var alternatives = graph.patternsFor(key);
            if (!budget.spend(alternatives.size()) || !budget.spend(route.inputs().size())) return false;
            routes: for (var other : alternatives) {
                if (other == route) continue;
                if (!budget.spend(other.inputs().size())) return false;
                for (var slot : other.inputs()) {
                    if (!priced.grossDemand().containsKey(slot.key())) continue routes;
                }
                if (!closesCycle(other, chosen, budget)) return false;
                cycle = true;
            }
            for (var slot : route.inputs()) pending.add(slot.key());
        }
        return cycle && visited.size() == chosen.size();
    }

    // A tag can include the target itself. If an alternative needs its
    // own output through the selected DAG it cannot replace that route
    // alone. Changing several routes together remains a local search.
    private static <K> boolean closesCycle(CraftPattern<K> other, Map<K, CraftPattern<K>> chosen, Budget budget) {
        var pending = new ArrayDeque<K>();
        var visited = new HashSet<K>();
        for (var slot : other.inputs()) pending.add(slot.key());
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.remove();
            if (key.equals(other.output())) return true;
            var next = chosen.get(key);
            if (next == null || !visited.add(key)) continue;
            if (!budget.spend(next.inputs().size())) return false;
            for (var slot : next.inputs()) pending.add(slot.key());
        }
        return false;
    }

    // This only decides which witness to improve first. A short price by itself
    // says nothing about how cheaply an alternative can use the remaining stock.
    static <K> boolean startWithPrice(CraftGraph<K> graph, CraftPlan<K> priced, int work) {
        int size = priced.firings().size();
        if (size > FeasibleConsumptionOptimizer.MAX_DETOUR_PROBES) return false;
        if (priced.executionCount().compareTo(BigInteger.TWO) <= 0) return true;
        if (work <= V3Replenishment.MAX_WORK) return false;
        int stocked = stockedIntermediates(graph, priced);
        return stocked >= REGION_ALTERNATIVES && 2L * stocked >= size;
    }

    // A buffer can be drawn or rebuilt. A cheaper price with several such choices
    // deserves a pass when it opens more substitutions or cuts the cost by more than half.
    static <K> boolean preferBufferedPrice(CraftGraph<K> graph, CraftPlan<K> seed, CraftPlan<K> priced) {
        if (priced.firings().size() > MAX_PROBES || !cheaper(priced, seed)) return false;
        int stocked = stockedIntermediates(graph, priced);
        return stocked >= 2 && (seed.executionCount().compareTo(priced.executionCount().shiftLeft(1)) > 0
                || stocked >= stockedIntermediates(graph, seed) + 2);
    }

    private static <K> int stockedIntermediates(CraftGraph<K> graph, CraftPlan<K> plan) {
        int count = 0;
        for (K key : plan.usedStock().keySet()) {
            PlanningCancellation.check();
            if (!graph.patternsFor(key).isEmpty()) count++;
        }
        return count;
    }

    private boolean canContinue() {
        return probes < limit && shared.remaining > work / 4;
    }

    private void improve(CraftPlan<K> seed, boolean fixed, int width) {
        improve(seed, fixed, width, MAX_PROBES);
    }

    private void improve(CraftPlan<K> seed, boolean fixed, int width, int cap) {
        if (probes >= limit || shared.remaining <= 0) return;
        var result = FeasibleConsumptionOptimizer.optimizeRegions(graph, target, amount, seed,
                Math.min(cap, limit - probes), reduced -> region.solve(reduced, 0, fixed),
                cache.consumptionIndex, shared::tryConsume, width, !fixed, propagation);
        probes += result.probes();
        improvements += result.improvements();
        accept(Path.OPTIMIZED, result.plan());
    }

    private void accept(Path source, CraftPlan<K> candidate) {
        if (candidate != null) best = consider.apply(source, candidate);
    }

    private static boolean cheaper(CraftPlan<?> first, CraftPlan<?> second) {
        return first.executionCount().compareTo(second.executionCount()) < 0;
    }

    private static <K> boolean sameFirings(CraftPlan<K> first, CraftPlan<K> second) {
        if (first.firings().size() != second.firings().size()) return false;
        // Some allocation maps use identity for both keys and boxed counts.
        for (var entry : first.firings().entrySet()) {
            PlanningCancellation.check();
            if (!entry.getValue().equals(second.firings().get(entry.getKey()))) return false;
        }
        return true;
    }
}
