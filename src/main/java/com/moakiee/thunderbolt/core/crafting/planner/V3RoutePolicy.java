package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Construct a candidate one demand layer at a time. Prefer routes supplying another requested
 * material and try stock-ready alternatives on a second pass. The choices here never prove
 * infeasibility. Only the independent material replay may publish a plan.
 */
final class V3RoutePolicy<K> {
    private static final int MAX_LAYERS = 96;
    private final CraftPlannerV3.Budget budget;
    private final CraftGraph<K> graph;
    private final Map<K, Long> stock = new HashMap<>();
    private final Map<K, Long> gross = new HashMap<>();
    private final Map<CraftPattern<K>, Long> firings = new IdentityHashMap<>();
    private final Map<K, CraftPattern<K>> selected = new LinkedHashMap<>();
    private final Map<CraftPattern<K>, V3TokenLoop<K>> loops = new IdentityHashMap<>();
    private boolean preferReady;
    private V3StockSupport<K> support;
    private V3TokenCycles<K> cycles;

    private V3RoutePolicy(CraftGraph<K> graph, CraftPlannerV3.Budget budget) {
        this.budget = budget;
        this.graph = graph;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        var candidate = tryGreedy(graph, target, amount, budget);
        if (candidate != null || budget.refused) return candidate;
        return trySupported(graph, target, amount, budget);
    }

    private static boolean admitted(CraftGraph<?> graph, long amount) {
        PlanningCancellation.check();
        return amount > 0 && amount < Sat.SAT && graph.hasByproducts()
                && !graph.hasHostFeedbackSeeds() && graph.seedOnlyKeys().isEmpty();
    }

    static <K> CraftPlan<K> tryGreedy(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        if (!admitted(graph, amount)) return null;
        var attempt = new V3RoutePolicy<>(graph, budget);
        var first = attempt.run(target, amount);
        if (first != null || budget.refused) return first;
        attempt.stock.clear();
        attempt.gross.clear();
        attempt.firings.clear();
        attempt.selected.clear();
        attempt.loops.clear();
        attempt.preferReady = true;
        return attempt.run(target, amount);
    }

    static <K> CraftPlan<K> trySupported(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        if (!admitted(graph, amount)) return null;
        // Keep the two inexpensive policies unchanged. The wider candidate model is used
        // only after both failed, and it must pass the same exact material certificate.
        var support = V3StockSupport.build(graph, target, budget);
        if (support == null) return null;
        var supported = new V3RoutePolicy<>(graph, budget);
        supported.preferReady = true;
        supported.support = support;
        supported.cycles = new V3TokenCycles<>(graph, support, budget);
        return supported.run(target, amount);
    }

    private CraftPlan<K> run(K target, long amount) {
        Map<K, Long> pending = Map.of(target, amount);
        gross.put(target, amount);
        for (int depth = 0; !pending.isEmpty() && depth < MAX_LAYERS; depth++) {
            var next = new LinkedHashMap<K, Long>();
            Map<K, Long> deferred = null;
            var entries = ordered(pending);
            if (budget.refused) return null;
            for (var entry : entries) {
                if (!budget.spend()) return null;
                K key = entry.getKey();
                long available = available(key);
                if (available >= Sat.SAT) return null;
                long need = entry.getValue() - available;
                if (need <= 0) {
                    stock.put(key, -need);
                    continue;
                }
                // A stocked boundary may be oversubscribed while discovering a policy.
                // The integer model, built afterwards, settles the shared inventory exactly.
                if (support != null && graph.ordinaryStock(key) > 0) {
                    stock.put(key, -need);
                    continue;
                }
                var route = selected.get(key);
                if (route == null) {
                    if (graph.patternsFor(key).isEmpty()) {
                        // No primary route. A sibling later in this layer may supply the entire deficit.
                        if (deferred == null) deferred = new HashMap<>();
                        deferred.put(key, entry.getValue());
                        continue;
                    }
                    route = select(key, need, pending);
                    if (route == null) {
                        if (support == null) return null;
                        stock.put(key, -need);
                        continue;
                    }
                    selected.put(key, route);
                }
                if (!expand(key, need, route, pending, next)) return null;
            }
            if (deferred != null) {
                boolean shortfall = false;
                for (var entry : deferred.entrySet()) {
                    if (!budget.spend()) return null;
                    long left = available(entry.getKey()) - entry.getValue();
                    if (left < 0 && cycles != null) {
                        var supplied = cycles.supplyProduct(entry.getKey(), -left, stock, gross, next);
                        if (supplied == V3TokenCycles.Supply.FAILED) return null;
                        if (supplied == V3TokenCycles.Supply.ADDED) continue;
                    }
                    shortfall |= left < 0;
                    stock.put(entry.getKey(), left);
                }
                if (shortfall && support == null) {
                    if (!V3LeafRepair.cover(graph, selected, stock, gross, firings, budget)) return null;
                    for (K key : deferred.keySet()) if (available(key) < 0) return null;
                }
            }
            pending = next;
        }
        if (!pending.isEmpty()) return null;
        if (support != null) return support.repair(cycles, target, amount, budget);
        return V3TokenLoop.replay(graph, firings, target, amount, loops);
    }

    /** On retry, spend shared inputs on joint production before single-output siblings. */
    private Iterable<Map.Entry<K, Long>> ordered(Map<K, Long> pending) {
        if (!preferReady || pending.size() <= 1) return pending.entrySet();
        var first = new ArrayList<Map.Entry<K, Long>>();
        var rest = new ArrayList<Map.Entry<K, Long>>();
        for (var entry : pending.entrySet()) {
            boolean joint = false;
            for (var pattern : graph.patternsFor(entry.getKey())) {
                if (!budget.spend()) return first;
                for (var by : pattern.byproducts()) {
                    if (!budget.spend()) return first;
                    if (pending.containsKey(by.key())) {
                        joint = true;
                        break;
                    }
                }
                if (joint) break;
            }
            (joint ? first : rest).add(entry);
        }
        first.addAll(rest);
        return first;
    }

    private boolean expand(K key, long need, CraftPattern<K> route, Map<K, Long> pending, Map<K, Long> next) {
        if (cycles != null) {
            var supplied = cycles.supply(key, need, route, stock, gross, next);
            if (supplied != V3TokenCycles.Supply.SKIPPED) return supplied == V3TokenCycles.Supply.ADDED;
        }
        long times = Sat.ceilDiv(need, route.outputAmount());
        long made = Sat.mul(times, route.outputAmount());
        if (made >= Sat.SAT) return false;
        stock.put(key, made - need);
        long total = firings.merge(route, times, Sat::add);
        if (total >= Sat.SAT) return false;
        var loop = loops.get(route);
        if (support == null && total == times && route.byproducts().size() == 1
                && !pending.containsKey(route.byproducts().getFirst().key())) {
            loop = V3TokenLoop.find(graph, route, times, budget);
            if (budget.refused) return false;
            if (loop != null) loops.put(route, loop);
        }
        for (var by : route.byproducts()) {
            if (loop != null) break;
            if (!budget.spend()) return false;
            long units = Sat.mul(times, by.amount());
            long extra = support == null ? Sat.add(available(by.key()), units) : available(by.key()) + units;
            if (units >= Sat.SAT) return false;
            if (extra >= Sat.SAT) return false;
            stock.put(by.key(), extra);
        }
        var inputs = route.inputs();
        for (int si = 0, iLen = inputs.size(); si < iLen; si++) {
            if (!budget.spend()) return false;
            var slot = inputs.get(si);
            long units = Sat.mul(times, slot.amount());
            if (loop != null && slot.key().equals(loop.seed())) {
                if (total != times) continue; // Already requested the one initial seed.
                units = 1;
            }
            if (gross.merge(slot.key(), units, Sat::add) >= Sat.SAT) return false;
            next.merge(slot.key(), units, Sat::add);
        }
        return true;
    }

    private long available(K key) {
        var value = stock.get(key);
        return value != null ? value : graph.ordinaryStock(key);
    }

    @SuppressWarnings("deprecation")
    private CraftPattern<K> select(K key, long need, Map<K, Long> pending) {
        CraftPattern<K> best = null;
        Rank rank = null;
        Map<K, Long> draws = null;
        var routes = graph.patternsFor(key);
        int rLen = routes.size();
        candidate:
        for (int ri = 0; ri < rLen; ri++) {
            var route = routes.get(ri);
            if (!budget.spend()) return null;
            if (support != null && (cycles.internalSeedRoute(route)
                    || support.depth(route) == Integer.MAX_VALUE || closesCycle(key, route))) continue;
            if (budget.refused) return null;
            if (route.hasStatefulInputs() || !route.executionSlots().isEmpty()
                    || !CraftPlannerV3.bounded(route.exactOutputAmount(), route.outputAmount())
                    || !route.output().equals(key)) continue;
            if (rLen == 1) return validateOnlyRoute(route);
            long times = Sat.ceilDiv(need, route.outputAmount());
            int joint = 0;
            double pressure = 0;
            double inputUnits = 0;
            boolean ready = true;
            if (draws != null) draws.clear();
            boolean ordinaryBounded = route.isOrdinaryBounded();
            var byproducts = route.byproducts();
            for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                if (!budget.spend()) return null;
                var by = byproducts.get(bi);
                if (!ordinaryBounded && !CraftPlannerV3.bounded(by.exactAmount(), by.amount())) continue candidate;
                if (pending.containsKey(by.key())) joint++;
            }
            var inputs = route.inputs();
            int iLen = inputs.size();
            for (int si = 0; si < iLen; si++) {
                if (!budget.spend()) return null;
                var input = inputs.get(si);
                if (!ordinaryBounded && !CraftPlannerV3.bounded(input.exactAmount(), input.amount())) continue candidate;
                inputUnits += input.amount();
                long required = Sat.mul(input.amount(), times);
                long available = available(input.key());
                if (available < required) ready = false;
                if (ready && iLen > 1) {
                    // Repeated slots draw from one inventory even when each fits on its own.
                    if (draws == null) draws = new HashMap<>();
                    if (draws.merge(input.key(), required, Sat::add) > available) ready = false;
                }
                // A raw-only route has a comparable cost across different materials and units.
                // This score only orders candidates. All withdrawals and proofs stay exact.
                // Retry without it so a scarce leaf cannot hide a craftable intermediate.
                if (!preferReady) {
                    if (available <= 0 || !graph.patternsFor(input.key()).isEmpty())
                        pressure = Double.POSITIVE_INFINITY;
                    else pressure += (double) required / available;
                }
                if (route.executionCost() == 0 && pending.containsKey(input.key())) joint++;
            }
            // Several intermediate routes have no raw-stock price. Ranking them by waste alone
            // can multiply demand at every layer. Estimate the immediate fan-in per output;
            // leave unary conversions unpriced so they cannot crowd out a productive assembly.
            // This heuristic (including unlike units) affects ordering only, never feasibility.
            if (!Double.isFinite(pressure) && route.inputs().size() > 1)
                pressure = inputUnits / route.outputAmount();
            if (support != null) joint = 0;
            var candidate = new Rank(joint, preferReady && ready,
                    support == null ? 0 : support.depth(route), pressure, times * route.outputAmount() - need,
                    route.outputAmount(), route.byproducts().size(), ready, route.executionCost());
            int order = rank == null ? 1 : candidate.compareTo(rank);
            // Keep stable tag order on the first pass. Scanning every member's producers
            // repeatedly can consume the entire budget before reaching the raw inputs.
            if (preferReady && order == 0 && route.executionCost() == 0 && best.executionCost() == 0) {
                var current = supportCost(route, pending);
                var previous = supportCost(best, pending);
                if (current == null || previous == null) return null;
                order = previous.compareTo(current);
            }
            if (order > 0) {
                best = route;
                rank = candidate;
            }
        }
        return best; // Stable pattern order breaks any remaining tie.
    }

    // Stock pressure and readiness only break ties. A sole route still pays
    // for every slot and must satisfy the same exact quantity bounds.
    private CraftPattern<K> validateOnlyRoute(CraftPattern<K> route) {
        for (var by : route.byproducts()) {
            if (!budget.spend() || !CraftPlannerV3.bounded(by.exactAmount(), by.amount())) return null;
        }
        for (var input : route.inputs()) {
            if (!budget.spend() || !CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
        }
        return route;
    }

    private boolean closesCycle(K key, CraftPattern<K> route) {
        var seen = new HashSet<K>();
        var pending = new ArrayDeque<K>();
        for (var input : route.inputs()) pending.addLast(input.key());
        while (!pending.isEmpty()) {
            K input = pending.removeFirst();
            if (!budget.spend()) return true;
            if (key.equals(input)) return true;
            if (!seen.add(input)) continue;
            var producer = selected.get(input);
            if (producer != null) for (var slot : producer.inputs()) pending.addLast(slot.key());
        }
        return false;
    }

    // For a tag tie, prefer members with fewer competing co-product obligations, then cheaper support.
    private record Support(int conflicts, long cost) {
        int compareTo(Support other) {
            int order = Integer.compare(conflicts, other.conflicts);
            return order != 0 ? order : Long.compare(cost, other.cost);
        }
    }

    private Support supportCost(CraftPattern<K> route, Map<K, Long> pending) {
        K key = route.inputs().getFirst().key();
        int conflicts = 0;
        long cost = 0;
        for (var p : graph.patternsFor(key)) {
            if (!budget.spend()) return null;
            for (var by : p.byproducts()) {
                if (!budget.spend()) return null;
                if (pending.containsKey(by.key())) conflicts++;
            }
            cost += p.executionCost();
        }
        return new Support(conflicts, cost);
    }

    private record Rank(int joint, boolean fromStock, int depth, double pressure, long waste, long batch,
            int sides, boolean ready, int cost) {
        int compareTo(Rank other) {
            int order = Integer.compare(joint, other.joint);
            if (order == 0) order = Boolean.compare(fromStock, other.fromStock);
            if (order == 0) order = Integer.compare(other.depth, depth);
            if (order == 0) order = Double.compare(other.pressure, pressure);
            if (order == 0) order = Long.compare(other.waste, waste);
            if (order == 0) order = Long.compare(other.batch, batch);
            if (order == 0) order = Integer.compare(sides, other.sides);
            if (order == 0) order = Boolean.compare(ready, other.ready);
            return order == 0 ? Integer.compare(other.cost, cost) : order;
        }
    }
}
