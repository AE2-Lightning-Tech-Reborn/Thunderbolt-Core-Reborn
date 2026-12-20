package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pick a small set of original recipes for joint batch allocation. A reverse
 * supply pass admits combinations of producers. A forward demand pass avoids
 * opening every alternative subtree. These estimates may count the same stock
 * twice, so only an exact replay can establish feasibility.
 */
final class V3BatchProjection<K> {
    enum Mode {
        /** Smallest projection on the compiled orientation. */
        STRICT,
        /** Include stocked tag bindings and allow mixed batch splits. */
        EXPANDED,
        /** Retain both routes at binary choices and round batches first. */
        PAIRED
    }

    private final CraftGraph<K> graph;
    private final PreparedGraph<K> prepared;
    private final CraftPlannerV3.Budget budget;
    private final Mode mode;
    private final boolean expandTags;
    private final Map<K, Long> supply = new HashMap<>();
    private final Map<K, List<CraftPattern<K>>> bindings = new HashMap<>();

    private V3BatchProjection(CraftGraph<K> graph, PreparedGraph<K> prepared,
            CraftPlannerV3.Budget budget, Mode mode) {
        this.graph = graph;
        this.prepared = prepared;
        this.budget = budget;
        this.mode = mode;
        this.expandTags = mode != Mode.STRICT;
    }

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            PreparedGraph<K> prepared, CraftPlannerV3.Budget budget, Mode mode) {
        if (prepared == null || prepared.graph != graph || !prepared.canRebindStock() || preview == null
                || preview.missing().isEmpty() || preview.firings().isEmpty() || preview.usedStock().isEmpty()
                || !preview.usedReusableStock().isEmpty()) return null;
        var model = new V3BatchProjection<>(graph, prepared, budget, mode);
        return model.capacity() ? model.project(target, amount, preview) : null;
    }

    private List<CraftPattern<K>> routes(K key) {
        var kept = prepared.patternsByOutput.getOrDefault(key, List.of());
        return kept.isEmpty() && expandTags ? bindings.getOrDefault(key, List.of()) : kept;
    }

    private boolean capacity() {
        var order = prepared.byproductSchedule.order();
        if (!budget.spend(order.size() + prepared.patternCount + prepared.inputCount)) return false;
        for (K key : com.google.common.collect.Lists.reverse(order)) {
            PlanningCancellation.check();
            // Cutting a cycle can strand a tag even after a real member arrives.
            // Reopen only existing direct bindings that can actually draw stock.
            if (expandTags && prepared.patternsByOutput.getOrDefault(key, List.of()).isEmpty()) {
                var original = graph.patternsFor(key);
                if (!original.isEmpty() && !budget.spend(original.size())) return false;
                for (var route : original) {
                    if (route.executionCost() == 0 && direct(route) > 0)
                        bindings.computeIfAbsent(key, k -> new ArrayList<>()).add(route);
                }
            }
            long available = graph.ordinaryStock(key);
            for (var route : routes(key)) {
                if (!route.byproducts().isEmpty() && !budget.spend(route.byproducts().size())) return false;
                if (!V3StockSupport.ordinary(route)) return false;
                available = Sat.add(available, Sat.mul(route.outputAmount(), batches(route)));
            }
            supply.put(key, available);
        }
        return true;
    }

    private CraftPlan<K> project(K target, long amount, CraftPlan<K> preview) {
        var need = new HashMap<K, Long>();
        need.put(target, amount);
        var options = new ArrayList<CraftPattern<K>>();
        var choices = new ArrayList<CraftPattern<K>>();
        for (K key : prepared.byproductSchedule.order()) {
            PlanningCancellation.check();
            long qty = need.getOrDefault(key, 0L) - graph.ordinaryStock(key);
            if (qty <= 0) continue;
            choices.clear();
            if (!select(key, qty, preview, choices)
                    || options.size() + choices.size() > V3CandidateBalance.MAX_PATTERNS) return null;
            options.addAll(choices);
            for (var route : choices) {
                long times = Math.min(Sat.ceilDiv(qty, route.outputAmount()), batches(route));
                for (var input : route.inputs()) need.merge(input.key(), Sat.mul(times, input.amount()), Sat::add);
            }
        }
        return V3CandidateBalance.allocateBatches(graph, options, target, amount, budget, mode == Mode.EXPANDED);
    }

    private boolean select(K key, long qty, CraftPlan<K> preview, List<CraftPattern<K>> choices) {
        CraftPattern<K> best = null;
        long capacity = 0, stocked = 0;
        boolean used = false, coupled = false, assembly = true, tags = true;
        for (var route : routes(key)) {
            if (!budget.spend(1 + route.inputs().size())) return false;
            long score = prepared.routeCapacity.score(route, null);
            if (expandTags && score == 0) score = Sat.mul(route.outputAmount(), batches(route));
            if (score <= 0) continue;
            choices.add(route);
            used |= preview.firings().containsKey(route);
            coupled |= !route.byproducts().isEmpty();
            assembly &= route.inputs().size() > 1;
            tags &= route.executionCost() == 0;
            if (expandTags && tags) stocked = Sat.add(stocked, direct(route));
            if (score > capacity) {
                best = route;
                capacity = score;
            }
        }
        if (best == null || choices.size() == 1) return true;
        if (expandTags && tags && stocked >= qty) {
            // Keep every funded member. They may also be consumed by fixed slots.
            choices.removeIf(p -> direct(p) == 0);
            return true;
        }
        if (used && !preview.firings().containsKey(best)) return true;
        boolean single = used && (coupled || assembly) && (!expandTags || capacity >= qty)
                || capacity >= qty && choices.size() > FeasibleConsumptionOptimizer.REGION_ALTERNATIVES;
        if (tags) single |= capacity >= qty || direct(best) > 0 && (!expandTags || choices.size() > 2);
        // A pair with equal capacity can have very different execution costs.
        if (single && (mode != Mode.PAIRED || choices.size() > 2)) {
            choices.clear();
            choices.add(best);
        }
        return true;
    }

    private long batches(CraftPattern<K> route) {
        long n = Sat.SAT;
        for (var input : route.inputs()) {
            var stock = supply.get(input.key());
            long available = stock != null ? stock : expandTags ? graph.ordinaryStock(input.key()) : 0;
            n = Math.min(n, available / input.amount());
        }
        return n;
    }

    private long direct(CraftPattern<K> binding) {
        var member = binding.inputs().get(0);
        return graph.ordinaryStock(member.key()) / member.amount();
    }
}
