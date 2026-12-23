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
    private final boolean checkBatches;
    private final Set<K> blocked = new HashSet<>();
    private final Set<K> unknown = new HashSet<>();
    private final ArrayList<K> trail = new ArrayList<>();

    V3BlockedSupply(CraftGraph<K> graph, CraftPlannerV3.Budget budget) {
        this(graph, budget, false);
    }

    private V3BlockedSupply(CraftGraph<K> graph, CraftPlannerV3.Budget budget, boolean checkBatches) {
        this.graph = graph;
        this.budget = budget;
        this.checkBatches = checkBatches;
    }

    static <K> boolean prove(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        return prove(graph, target, amount, budget, false);
    }

    static <K> boolean prove(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            boolean checkBatches) {
        if (amount >= Sat.SAT || graph.stock(target) >= amount || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty()) return false;
        return new V3BlockedSupply<>(graph, budget, checkBatches).blocked(target, 0, 0) && !budget.refused;
    }

    static <K> int workLimit(CraftGraph<K> graph, K target, int remaining) {
        var sides = graph.sideProducers(target);
        if (sides == null) return 0;
        // Expand the check only when even one missing slot per producer
        // would not fit. Preserve at least three quarters for planning.
        long routes = (long) graph.patternsFor(target).size() + sides.size();
        int limit = 1_024;
        if (2 * routes >= limit) limit = CraftPlannerV3.FIXED_PROBE_WORK;
        return Math.min(limit, remaining / 4);
    }

    private boolean blocked(K key, int depth, int reserve) {
        if (blocked.contains(key)) return true;
        if (budget.remaining() <= reserve || depth == MAX_DEPTH || unknown.contains(key) || !budget.spend()) return false;
        PlanningCancellation.check();
        var sides = graph.sideProducers(key);
        if (sides == null) return false;
        // Proving every producer blocked costs at least one visit and one
        // missing slot per route. Skip an unaffordable input before following it.
        var primary = graph.patternsFor(key);
        if ((long) primary.size() + sides.size() > (budget.remaining() - reserve) / 2) return false;
        int mark = trail.size();
        blocked.add(key);
        trail.add(key);
        if (allBlocked(primary, depth, reserve) && allBlocked(sides, depth, reserve)) return true;

        // A cycle may refer back to the current tentative assumption. If it fails,
        // discard *all* descendants that might have used it, even completed ones.
        while (trail.size() > mark) blocked.remove(trail.remove(trail.size() - 1));
        unknown.add(key);
        return false;
    }

    @SuppressWarnings("deprecation")
    private boolean allBlocked(List<CraftPattern<K>> routes, int depth, int reserve) {
        for (var route : routes) {
            PlanningCancellation.check();
            if (route.hasStatefulInputs() || !route.executionSlots().isEmpty()
                    || route.inputs().size() >= budget.remaining() - reserve
                    || !budget.spend(1 + route.inputs().size())) return false;
            if (needsBlockedInput(route.inputs(), depth, reserve)) continue;
            if (!checkBatches || !unfundedBatch(route.inputs(), reserve)) return false;
        }
        return true;
    }

    // An input can be producible yet never reach the quantity needed to
    // start one firing. Price that slot on the full graph, independently of
    // all tentative blocked keys. A bound excludes only this recipe, never
    // another consumer that can start with a smaller batch.
    private boolean unfundedBatch(List<CraftInput<K>> inputs, int reserve) {
        for (var slot : inputs) {
            PlanningCancellation.check();
            if (budget.remaining() <= reserve || !budget.spend()) return false;
            if (slot.amount() > 1 && graph.stock(slot.key()) < slot.amount()
                    && CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())
                    && V3SupplyPotential.provesShortage(graph, slot.key(), slot.amount(),
                            budget.slice(budget.remaining() - reserve))) return true;
        }
        return false;
    }

    // Caller has charged the input scan. Only completed blocked sets are
    // shared across recipes. An interrupted proof cannot exclude a supplier.
    boolean cannotStart(CraftPattern<K> pattern) {
        return needsBlockedInput(pattern.inputs(), 0, 0) && !budget.refused;
    }

    private boolean needsBlockedInput(List<CraftInput<K>> inputs, int depth, int reserve) {
        K first = null;
        long fewest = Long.MAX_VALUE;
        int choices = 0;
        for (var slot : inputs) {
            K key = slot.key();
            if (graph.stock(key) >= slot.amount() || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())) continue;
            if (blocked.contains(key)) return true;
            var sides = graph.sideProducers(key);
            if (sides == null) continue;
            long size = (long) graph.patternsFor(key).size() + sides.size();
            if (size == 0) return true;
            // Duplicate slots of the preferred input share one recursive check.
            if (!key.equals(first)) choices++;
            if (size < fewest) {
                fewest = size;
                first = key;
            }
        }
        if (first == null) return false;
        // One unavailable input suffices. Try the narrowest branch first,
        // keeping half of the remaining allowance for the other candidates.
        if (blocked(first, depth + 1, reserveForOthers(reserve, choices))) return true;
        if (choices == 1) return false;
        for (var slot : inputs) {
            K key = slot.key();
            if (key.equals(first) || graph.stock(key) >= slot.amount()
                    || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())) continue;
            choices--;
            if (blocked(key, depth + 1, reserveForOthers(reserve, choices))) return true;
        }
        return false;
    }

    private int reserveForOthers(int reserve, int choices) {
        if (choices <= 1) return reserve;
        int remaining = budget.remaining();
        return reserve + (remaining - reserve) / 2;
    }
}
