package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * One wide alternative can block the scan of an otherwise small assembly. Search a bounded
 * subset after the first policy fails. Never report a projected shortage or negative proof.
 */
final class V3CompactProjection<K> {
    private static final int MAX_WIDTH = 256;
    private static final int MAX_KEYS = 24;
    private static final int MAX_LAYERS = 4;

    private final CraftGraph<K> graph;
    private final PrimaryInputIndex<K> index;
    private final V3MaterialSearch<K> material;
    private final V3CompactBatches<K> batches;
    private final int width;

    private V3CompactProjection(CraftGraph<K> graph, K target, int width) {
        this.graph = graph;
        this.width = width;
        index = PrimaryInputIndex.build(graph, target);
        material = V3MaterialSearch.compileAdmitted(graph, target, index);
        batches = V3CompactBatches.compile(graph, index);
    }

    @SuppressWarnings("deprecation")
    static <K> V3CompactProjection<K> compile(CraftGraph<K> graph, K target, CraftPlannerV3.Budget budget) {
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        var queue = new ArrayList<K>();
        var seen = new HashSet<K>();
        var columns = new IdentityHashMap<CraftPattern<K>, Boolean>();
        queue.add(target);
        seen.add(target);
        int width = 0, depth = 0, end = 1;
        for (int cursor = 0; cursor < queue.size(); cursor++) {
            if (cursor == end) {
                if (++depth == MAX_LAYERS) break;
                end = queue.size();
            }
            K key = queue.get(cursor);
            var choices = graph.patternsFor(key);
            boolean many = choices.size() > V3LargePrices.MAX_CHOICES;
            for (var p : choices) {
                if (!budget.spend()) return null;
                long size = 1L + p.inputs().size() + p.byproducts().size();
                if (size > MAX_WIDTH - width || p.inputs().size() > MAX_KEYS || p.hasStatefulInputs()
                        || !p.executionSlots().isEmpty() || !p.output().equals(key)
                        || columns.put(p, Boolean.TRUE) != null) continue;
                if (!budget.spend(p.inputs().size())) return null;
                // A ranking heuristic for crowded choices. A skipped input may have other
                // sources on the full graph, especially a co-product of another assembly.
                if (many && lacksDirectInput(graph, p)) continue;
                width += (int) size;
                selected.computeIfAbsent(key, ignored -> new ArrayList<>()).add(p);
                for (var slot : p.inputs()) {
                    if (seen.add(slot.key())) queue.add(slot.key());
                    if (queue.size() > MAX_KEYS) return null;
                }
            }
        }
        if (!selected.containsKey(target) || !budget.spend(2 * width)) return null;
        // Only stock or another retained output can fund an input. Include co-products,
        // even when a key has no primary producer. Quantities are checked by the solver.
        var available = new HashSet<K>();
        for (K key : queue) if (graph.ordinaryStock(key) > 0) available.add(key);
        boolean changed;
        do {
            if (!budget.spend(width)) return null;
            changed = false;
            for (var row : selected.values()) for (var p : row) {
                if (!funded(available, p)) continue;
                changed |= available.add(p.output());
                for (var side : p.byproducts()) changed |= available.add(side.key());
            }
        } while (changed);
        if (!budget.spend(width)) return null;
        for (var row : selected.values()) row.removeIf(p -> !funded(available, p));
        if (selected.get(target).isEmpty()) return null;
        return new V3CompactProjection<>(graph.withPatterns(selected), target, width);
    }

    private static <K> boolean lacksDirectInput(CraftGraph<K> graph, CraftPattern<K> p) {
        for (var slot : p.inputs())
            if (graph.ordinaryStock(slot.key()) < slot.amount() && graph.patternsFor(slot.key()).isEmpty()) return true;
        return false;
    }

    private static <K> boolean funded(Set<K> available, CraftPattern<K> p) {
        for (var slot : p.inputs()) if (!available.contains(slot.key())) return false;
        return true;
    }

    // The joint integer search already reserves half of its slice. Let the first
    // request spend more on co-products while leaving room for later quantity probes.
    int searchLimit(int remaining, boolean first, boolean retry, boolean finalBit) {
        // A final probe has no later bits to fund. Keep the usual half slice when
        // that already covers the full minimum search budget, even on wide DAGs.
        if (finalBit && remaining / 2 < 16_384) return Math.min(remaining, 16_384);
        // Without a witness, allow a half slice up to 512 work short of the
        // 4,096 joint admission floor to borrow the difference from later probes.
        if (retry && material == null && remaining >= 7_168 && remaining < 8_192) return 4_096;
        // The ordinary quantity solve and a truncated supply table can both run on
        // a crowded projection. Reserve at least 2,048 work for later quantity bits.
        boolean extend = material == null ? remaining >= 12_288
                : batches != null && batches.crowded() && remaining >= 8_192;
        return Math.min(131_072, first && extend ? remaining - remaining / 4 : remaining / 2);
    }

    // A cached supply table needs no new enumeration. The ordinary half slice
    // must cover setup, original-graph replay and at least one search step.
    int minimumWork(long amount) {
        return batches != null && batches.hasRows() && amount <= V3CompactBatches.MAX_UNITS
                ? 4 * width + 2 : 2_048;
    }

    CraftPlan<K> tryPlan(CraftGraph<K> original, K target, long amount, CraftPlannerV3.Budget budget) {
        if (batches != null && amount <= V3CompactBatches.MAX_UNITS && budget.remaining() > 2 * width
                && budget.spend(width)) {
            // When the supply table would be truncated, an ordinary DAG can benefit
            // from an exact quantity solve before committing to a subset of suppliers.
            if (batches.crowded() && material != null) {
                var exact = V3BulkMix.exact(graph, target, amount, index, budget);
                if (exact != null && budget.spend(width))
                    return CraftPlannerV3.replay(original, exact.plan().firings(), target, amount);
            }
            var mix = batches.select(amount, budget, width);
            if (mix != null) {
                if (!mix.counts().isEmpty() && budget.spend(width)) {
                    var result = CraftPlannerV3.replay(original, mix.counts(), target, amount);
                    if (result != null) return result;
                }
                // Without useful co-products a minimal cover suffices. Do not repeat an
                // exhausted search on this subset. No conclusion applies to omitted routes.
                if (mix.exhausted() && material != null) return null;
            }
        }
        var plan = material == null ? V3BulkMix.tryJoint(graph, target, amount, index, budget)
                : material.solve(amount, budget).plan();
        if (plan == null || !budget.spend(width)) return null;
        return CraftPlannerV3.replay(original, plan.firings(), target, amount);
    }

    // The dictionary itself may spend half its slice. Retry only near that ceiling,
    // allowing for the two linear scans on either side of the integer search.
    boolean canRepair(CraftPlannerV3.Budget slice) {
        return material == null && graph.hasTagConversions() && graph.hasByproducts()
                && slice.used + 2 * width >= slice.remaining();
    }

    // Keep the preview's assembly and tag choices. Reopen raw producers so the
    // solver can use a different batch or cover the missing input with a co-product.
    CraftPlan<K> repair(CraftGraph<K> original, K target, long amount, CraftPlan<K> preview,
            CraftPlannerV3.Budget budget) {
        if (preview.missing().size() != 1 || preview.firings().isEmpty()) return null;
        var deficit = preview.missing().entrySet().iterator().next();
        // Spend the extra slice only when existing stock is at least as large
        // as the leaf deficit. Other probes share the same counter.
        if (!original.patternsFor(deficit.getKey()).isEmpty()
                || original.ordinaryStock(deficit.getKey()) < deficit.getValue()) return null;
        if (budget.remaining() < 4_096 + 2 * width || !budget.spend(2 * width)) return null;
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        boolean changed = false;
        for (var key : index.keys) {
            for (var route : graph.patternsFor(key)) {
                if (!preview.firings().containsKey(route) && !rawProducer(route)) {
                    changed = true;
                    continue;
                }
                selected.computeIfAbsent(key, ignored -> new ArrayList<>()).add(route);
            }
        }
        if (!changed || !selected.containsKey(target)) return null;
        var reduced = graph.withPatterns(selected);
        var result = V3BulkMix.tryJoint(reduced, target, amount, PrimaryInputIndex.build(reduced, target), budget);
        if (result == null || !budget.spend(width)) return null;
        return CraftPlannerV3.replay(original, result.firings(), target, amount);
    }

    private boolean rawProducer(CraftPattern<K> route) {
        if (route.executionCost() == 0) return false;
        for (var input : route.inputs()) if (!graph.patternsFor(input.key()).isEmpty()) return false;
        return true;
    }
}
