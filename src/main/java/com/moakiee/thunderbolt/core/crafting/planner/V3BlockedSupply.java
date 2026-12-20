package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A local proof on the original graph, independent of the route or preview that led here.
 * Find a set containing the target where every producer (including side outputs) needs
 * more of some member than is initially present. No first firing that supplies the set
 * is possible. A missing index, unsupported route or incomplete search proves nothing.
 */
final class V3BlockedSupply<K> {
    private static final int MAX_DEPTH = 48;
    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final Set<K> blocked = new HashSet<>();
    private final Set<K> unknown = new HashSet<>();
    private final ArrayList<K> trail = new ArrayList<>();

    private V3BlockedSupply(CraftGraph<K> graph, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.budget = budget;
    }

    static <K> boolean prove(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        if (amount >= Sat.SAT || graph.stock(target) >= amount || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty()) return false;
        return new V3BlockedSupply<>(graph, budget).blocked(target, 0) && !budget.refused;
    }

    private boolean blocked(K key, int depth) {
        if (blocked.contains(key)) return true;
        if (depth == MAX_DEPTH || unknown.contains(key) || !budget.spend()) return false;
        PlanningCancellation.check();
        var sides = graph.sideProducers(key);
        if (sides == null) return false;
        int mark = trail.size();
        blocked.add(key);
        trail.add(key);
        if (allBlocked(graph.patternsFor(key), depth) && allBlocked(sides, depth)) return true;

        // A cycle may refer back to the current tentative assumption. If it fails,
        // discard *all* descendants that might have used it, even completed ones.
        while (trail.size() > mark) blocked.remove(trail.removeLast());
        unknown.add(key);
        return false;
    }

    @SuppressWarnings("deprecation")
    private boolean allBlocked(List<CraftPattern<K>> routes, int depth) {
        for (var route : routes) {
            PlanningCancellation.check();
            if (route.hasStatefulInputs() || !route.executionSlots().isEmpty()
                    || route.inputs().size() >= budget.remaining()
                    || !budget.spend(1 + route.inputs().size())) return false;
            if (!needsBlockedInput(route.inputs(), depth)) return false;
        }
        return true;
    }

    private boolean needsBlockedInput(List<CraftInput<K>> inputs, int depth) {
        K first = null;
        long fewest = Long.MAX_VALUE;
        for (var slot : inputs) {
            K key = slot.key();
            if (graph.stock(key) >= slot.amount() || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())) continue;
            if (blocked.contains(key)) return true;
            var sides = graph.sideProducers(key);
            if (sides == null) continue;
            long size = (long) graph.patternsFor(key).size() + sides.size();
            if (size == 0) return true;
            if (size < fewest) {
                fewest = size;
                first = key;
            }
        }
        if (first == null) return false;
        if (blocked(first, depth + 1)) return true;
        for (var slot : inputs) {
            K key = slot.key();
            if (!key.equals(first) && graph.stock(key) < slot.amount()
                    && CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())
                    && blocked(key, depth + 1)) return true;
        }
        return false;
    }
}
