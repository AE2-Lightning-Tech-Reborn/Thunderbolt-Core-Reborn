package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Sets;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Stock-supported derivation depths. Used for candidate selection, never a shortage proof. */
final class V3StockSupport<K> {
    private static final int MAX_REACHABLE_KEYS = 16_384;
    private final CraftGraph<K> graph;
    private final Map<K, Integer> depth = new LinkedHashMap<>();
    private final Map<K, List<CraftPattern<K>>> routes = new LinkedHashMap<>();

    private V3StockSupport(CraftGraph<K> graph) { this.graph = graph; }

    Iterable<List<CraftPattern<K>>> candidateRoutes() { return routes.values(); }

    static <K> V3StockSupport<K> build(CraftGraph<K> graph, K target, CraftPlannerV3.Budget budget) {
        var result = new V3StockSupport<>(graph);
        var dependents = new HashMap<K, List<CraftPattern<K>>>();
        var seen = new HashSet<K>();
        var pending = new ArrayDeque<K>();
        var ready = new ArrayDeque<K>();
        var queued = new HashSet<K>();
        var sources = new ArrayList<CraftPattern<K>>();
        pending.add(target);
        seen.add(target);
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.removeFirst();
            if (!budget.spend() || seen.size() > MAX_REACHABLE_KEYS) return null;
            if (graph.ordinaryStock(key) > 0) {
                result.depth.put(key, 0);
                ready.addLast(key);
                queued.add(key);
            }
            var routes = graph.patternsFor(key);
            if (routes.isEmpty()) continue;
            var distinct = routes.size() > 1
                    ? Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>(Math.min(routes.size(), 32))) : null;
            var choices = new ArrayList<CraftPattern<K>>(Math.min(routes.size(), 32));
            result.routes.put(key, choices);
            for (int ri = 0, rLen = routes.size(); ri < rLen; ri++) {
                var pattern = routes.get(ri);
                var inputs = pattern.inputs();
                int inSize = inputs.size();
                if (!budget.spend(1 + inSize + pattern.byproducts().size())) return null;
                if (distinct != null && !distinct.add(pattern) || !ordinary(pattern) || !key.equals(pattern.output())) continue;
                choices.add(pattern);
                if (inSize == 0) sources.add(pattern);
                for (int si = 0; si < inSize; si++) {
                    K inKey = inputs.get(si).key();
                    dependents.computeIfAbsent(inKey, ignored -> new ArrayList<>()).add(pattern);
                    if (seen.add(inKey)) pending.addLast(inKey);
                }
            }
        }
        for (int i = 0, n = sources.size(); i < n; i++) {
            var pattern = sources.get(i);
            result.offer(pattern.output(), 1, ready, queued);
            var sides = pattern.byproducts();
            for (int b = 0, bLen = sides.size(); b < bLen; b++) result.offer(sides.get(b).key(), 1, ready, queued);
        }
        while (!ready.isEmpty()) {
            PlanningCancellation.check();
            K key = ready.removeFirst();
            queued.remove(key);
            var deps = dependents.get(key);
            if (deps == null) continue;
            for (int di = 0, dLen = deps.size(); di < dLen; di++) {
                var route = deps.get(di);
                var sides = route.byproducts();
                if (!budget.spend(1 + route.inputs().size() + sides.size())) return null;
                int level = result.depth(route);
                result.offer(route.output(), level, ready, queued);
                for (int b = 0, bLen = sides.size(); b < bLen; b++) result.offer(sides.get(b).key(), level, ready, queued);
            }
        }
        return result;
    }

    private void offer(K key, int level, ArrayDeque<K> ready, HashSet<K> queued) {
        if (level >= depth.getOrDefault(key, Integer.MAX_VALUE)) return;
        // A side output establishes possible reachability, never permission to fire its
        // producer. The candidate model and original-primary verifier settle that separately.
        depth.put(key, level);
        if (queued.add(key)) ready.addLast(key);
    }

    int depth(CraftPattern<K> pattern) {
        int level = 0;
        var inputs = pattern.inputs();
        for (int i = 0, n = inputs.size(); i < n; i++) {
            var d = depth.get(inputs.get(i).key());
            if (d == null) return Integer.MAX_VALUE;
            if (d > level) level = d;
        }
        return level + 1;
    }

    CraftPlan<K> repair(V3TokenCycles<K> cycles, K target, long amount, CraftPlannerV3.Budget budget) {
        var macros = cycles.macros();
        if (macros == null) return null;
        // Without token cycles the original support already describes exactly these routes.
        var quotas = cycles.quotas();
        var support = this;
        if (!quotas.isEmpty()) {
            var projected = new LinkedHashMap<K, List<CraftPattern<K>>>();
            for (var entry : routes.entrySet()) {
                var choices = new ArrayList<CraftPattern<K>>();
                for (var p : entry.getValue()) {
                    if (!budget.spend(1 + p.inputs().size())) return null;
                    if (!cycles.consumesState(p)) choices.add(p);
                }
                if (!choices.isEmpty()) projected.put(entry.getKey(), choices);
            }
            for (var macro : macros)
                projected.computeIfAbsent(macro.output(), ignored -> new ArrayList<>()).add(macro);
            support = build(graph.withPatterns(projected), target, budget);
        }
        if (support == null || !support.depth.containsKey(target)) return null;
        // Keep all equally short alternatives variable. Shared inventory must be allocated
        // jointly instead of fixing the greedy policy's ordinary co-product counts.
        // If the short routes compete for one raw item, a substantially longer chain can be
        // the only way around it. Widen to all supported producers within the same model limits.
        var tried = new ArrayList<List<CraftPattern<K>>>();
        for (int pass = 0; pass < 5 && !budget.refused; pass++) {
            int extraDepth = pass == 4 ? Integer.MAX_VALUE : pass % 2;
            var selected = support.projection(target, extraDepth, pass >= 2, budget);
            if (selected == null) return null;
            if (tried.contains(selected)) continue;
            tried.add(selected);
            var plan = V3CandidateBalance.tryPlan(support.graph, selected, target, amount, quotas, budget,
                    counts -> cycles.expand(CraftPlannerV3.replay(graph, counts, target, amount), target, amount));
            if (plan != null) return plan;
        }
        return null;
    }

    // All three stages draw from the same order. Failure to fund a larger
    // lot never invalidates an earlier quantity.
    record PartialWork(CraftPlannerV3.Budget scan, CraftPlannerV3.Budget completion, CraftPlannerV3.Budget improvement) {
        static PartialWork reserve(CraftPlannerV3.Budget order, int scanLimit) {
            var initial = order.slice(order.remaining() / 2);
            return new PartialWork(initial.slice(scanLimit), initial, order);
        }
    }

    // An integral order can survive on the stock-backed part of a fractional
    // solution even when its full feedback cycle was rejected. Take the
    // shortest productive routes in that support before adding raw outlets:
    // otherwise a single cheap unit can hide the bulk producer altogether.
    static <K> V3QuantitySearch.Batch<K> partial(CraftGraph<K> graph, K target, long amount,
            List<CraftPattern<K>> support, CraftPlannerV3.Budget budget) {
        return partial(graph, target, amount, support, budget, budget);
    }

    static <K> V3QuantitySearch.Batch<K> partial(CraftGraph<K> graph, K target, long amount,
            List<CraftPattern<K>> support, CraftPlannerV3.Budget budget, CraftPlannerV3.Budget completion) {
        return partial(graph, target, amount, support, new PartialWork(budget, completion, completion));
    }

    static <K> V3QuantitySearch.Batch<K> partial(CraftGraph<K> graph, K target, long amount,
            List<CraftPattern<K>> support, PartialWork work) {
        PlanningCancellation.check();
        var budget = work.scan;
        if (support.isEmpty() || support.size() > V3CandidateBalance.MAX_PATTERNS
                || amount <= graph.ordinaryStock(target)) return null;
        var routes = new LinkedHashMap<K, List<CraftPattern<K>>>();
        for (var p : support) {
            PlanningCancellation.check();
            if (!budget.spend(V3ResidualProof.slots(p))) return null;
            routes.computeIfAbsent(p.output(), k -> new ArrayList<>()).add(p);
        }
        var projected = build(graph.withPatterns(routes), target, budget);
        if (projected == null) return null;
        var core = projected.projection(target, 0, true, budget);
        if (core == null || core.isEmpty()) return null;
        var choices = new LinkedHashSet<>(core);
        var covered = new LinkedHashSet<K>();
        var inputs = new LinkedHashSet<K>();
        for (var p : core) {
            covered.add(p.output());
            for (var in : p.inputs()) inputs.add(in.key());
        }
        var direct = new HashMap<K, List<CraftPattern<K>>>();
        for (K k : inputs) {
            choices.addAll(stocked(graph, k, direct, budget));
            if (budget.refused || choices.size() > V3CandidateBalance.MAX_PATTERNS) return null;
        }
        // Reopen one omitted alternative at a time. Keep its connection
        // to the core, and admit new inputs only with a direct stock route.
        for (K k : covered) {
            for (var p : graph.patternsFor(k)) {
                PlanningCancellation.check();
                if (p.inputs().size() >= budget.remaining() || !budget.spend(1 + p.inputs().size())) return null;
                if (choices.contains(p) || !ordinary(p) || !p.byproducts().isEmpty()) continue;
                boolean connected = false;
                var additions = new ArrayList<CraftPattern<K>>();
                for (var in : p.inputs()) {
                    if (covered.contains(in.key()) || inputs.contains(in.key())) {
                        connected = true;
                    } else if (graph.ordinaryStock(in.key()) < in.amount()) {
                        var suppliers = stocked(graph, in.key(), direct, budget);
                        if (budget.refused) return null;
                        if (suppliers.isEmpty()) {
                            additions.clear();
                            break;
                        }
                        if (!budget.spend(suppliers.size())) return null;
                        additions.addAll(suppliers);
                    }
                }
                if (!connected || additions.isEmpty()) continue;
                choices.add(p);
                choices.addAll(additions);
                if (choices.size() > V3CandidateBalance.MAX_PATTERNS) return null;
            }
        }
        var batch = V3CandidateBalance.partialSupply(graph::ordinaryStock, List.copyOf(choices), target, amount, budget,
                (counts, n) -> CraftPlannerV3.replay(graph, counts, target, n));
        if (batch != null && batch.amount() >= amount || !graph.hasByproducts()) return batch;
        var joined = V3FeedbackQuantity.search(graph, target, amount, routes, inputs, direct, work);
        return joined != null && (batch == null || joined.amount() > batch.amount()) ? joined : batch;
    }

    static <K> List<CraftPattern<K>> stocked(CraftGraph<K> graph, K key,
            Map<K, List<CraftPattern<K>>> cache, CraftPlannerV3.Budget budget) {
        var known = cache.get(key);
        if (known != null) return known;
        var direct = new ArrayList<CraftPattern<K>>();
        for (var p : graph.patternsFor(key)) {
            PlanningCancellation.check();
            if (p.inputs().size() >= budget.remaining() || !budget.spend(1 + p.inputs().size())) return List.of();
            if (!ordinary(p) || !p.byproducts().isEmpty()) continue;
            boolean ready = true;
            for (var in : p.inputs()) {
                if (in.amount() > graph.ordinaryStock(in.key())) {
                    ready = false;
                    break;
                }
            }
            if (ready) {
                direct.add(p);
                if (direct.size() > V3CandidateBalance.MAX_PATTERNS) break;
            }
        }
        cache.put(key, direct);
        return direct;
    }

    private List<CraftPattern<K>> projection(K target, int extraDepth, boolean replenish,
            CraftPlannerV3.Budget budget) {
        var seen = new HashSet<K>();
        var pending = new ArrayDeque<K>();
        var patterns = new ArrayList<CraftPattern<K>>();
        seen.add(target);
        pending.add(target);
        while (!pending.isEmpty()) {
            K key = pending.removeFirst();
            PlanningCancellation.check();
            if (!budget.spend() || seen.size() > V3CandidateBalance.MAX_KEYS) return null;
            int limit = depth.getOrDefault(key, Integer.MAX_VALUE);
            if (limit == Integer.MAX_VALUE) return null;
            if (replenish && graph.ordinaryStock(key) > 0) {
                int manufacturing = Integer.MAX_VALUE;
                for (var p : routes.getOrDefault(key, List.of())) {
                    if (!budget.spend(1 + p.inputs().size())) return null;
                    manufacturing = Math.min(manufacturing, depth(p));
                }
                // Stock establishes existence, but its quantity may need replenishing.
                // Wider retries retain the shortest manufacturing routes as well.
                if (manufacturing != Integer.MAX_VALUE) limit = Math.max(limit, manufacturing);
            }
            for (var p : routes.getOrDefault(key, List.of())) {
                if (!budget.spend(1 + p.inputs().size())) return null;
                int routeDepth = depth(p);
                if (routeDepth == Integer.MAX_VALUE || routeDepth - limit > extraDepth) continue;
                if (patterns.size() == V3CandidateBalance.MAX_PATTERNS) return null;
                patterns.add(p);
                for (var input : p.inputs()) if (seen.add(input.key())) pending.addLast(input.key());
            }
        }
        return patterns;
    }

    /** A direct return through a side output needs a seed-aware solver, even
     * when the primary-only projection looks acyclic. */
    static <K> boolean returnsInput(CraftPattern<K> pattern) {
        var sides = pattern.byproducts();
        var inputs = pattern.inputs();
        int sLen = sides.size();
        int iLen = inputs.size();
        if (sLen == 0 || iLen == 0) return false;
        if (sLen * iLen <= 32) {
            for (int si = 0; si < sLen; si++) {
                K side = sides.get(si).key();
                for (int ii = 0; ii < iLen; ii++) {
                    if (side.equals(inputs.get(ii).key())) return true;
                }
            }
            return false;
        }
        var keys = Sets.<K>newHashSetWithExpectedSize(sLen);
        for (int si = 0; si < sLen; si++) keys.add(sides.get(si).key());
        for (int ii = 0; ii < iLen; ii++) if (keys.contains(inputs.get(ii).key())) return true;
        return false;
    }

    static boolean ordinary(CraftPattern<?> pattern) {
        return pattern.isOrdinaryBounded();
    }
}
