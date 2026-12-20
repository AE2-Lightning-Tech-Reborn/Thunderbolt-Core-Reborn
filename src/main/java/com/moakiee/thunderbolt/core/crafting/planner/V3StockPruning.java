package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * A startup relaxation over one complete ordinary primary closure. A recipe becomes
 * available when every aggregated input can fund its first batch from initial stock
 * or from an available producer. Every such output is then treated as unlimited.
 * This deliberately relaxes resource competition, batch counts and primary demand.
 * The projection is used only for candidates, which require original-graph replay.
 */
final class V3StockPruning {
    private static final int MAX_WORK = 65_536;

    record Projection<K>(CraftGraph<K> graph, PrimaryInputIndex.EntryScan<K> scan,
            int originalPatterns, int retainedPatterns, boolean targetUnreachable) {}

    private V3StockPruning() {}

    @SuppressWarnings("deprecation")
    static <K> Projection<K> compile(CraftGraph<K> graph, K target, PrimaryInputIndex<K> index,
            CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (index == null || index.hasStatefulInputs || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty()) return null;
        long baseWork = (long) index.keys.size() + index.patternCount + index.inputCount;
        if (baseWork > MAX_WORK || !budget.spend((int) Java17Compat.ceilDiv(baseWork, 16))) return null;
        int n = index.keys.size(), count = index.patternCount;
        var patterns = new ArrayList<CraftPattern<K>>(count);
        long[] stock = new long[n];
        int sides = 0;
        for (int key = 0; key < n; key++) {
            PlanningCancellation.check();
            stock[key] = graph.ordinaryStock(index.keys.get(key));
            if (stock[key] >= Sat.SAT) return null;
            for (var pattern : graph.patternsFor(index.keys.get(key))) {
                if (pattern.hasStatefulInputs() || !pattern.executionSlots().isEmpty()) return null;
                if (pattern.byproducts().size() > MAX_WORK - baseWork - sides) return null;
                sides += pattern.byproducts().size();
                for (var input : pattern.inputs())
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                patterns.add(pattern);
            }
        }
        if (patterns.size() != count) throw new IllegalArgumentException("index belongs to another graph");
        // Four linear passes include dependency construction, propagation, projection
        // and its new index. Each block of sixteen entries consumes one work unit.
        int work = (int) baseWork + sides;
        if (!budget.spend(Java17Compat.ceilDiv(4 * work, 16))) return null;
        int[] first = new int[n], next = new int[index.inputCount], dependent = new int[index.inputCount];
        int[] missing = new int[count], ready = new int[count], stamps = new int[n], touched = new int[n];
        long[] required = new long[n];
        boolean[] available = new boolean[n], active = new boolean[count];
        Arrays.fill(stamps, -1);
        int edges = 0, head = 0, tail = 0;
        for (int p = 0; p < count; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            int size = 0, slot = index.inputStarts[p];
            for (var input : patterns.get(p).inputs()) {
                int key = index.inputKeys[slot++];
                if (stamps[key] != p) {
                    stamps[key] = p;
                    touched[size++] = key;
                    required[key] = 0;
                }
                required[key] = Sat.add(required[key], input.amount());
            }
            for (int i = 0; i < size; i++) {
                int key = touched[i];
                if (stock[key] >= required[key]) continue;
                dependent[edges] = p;
                next[edges] = first[key];
                first[key] = ++edges;
                missing[p]++;
            }
            if (missing[p] == 0) ready[tail++] = p;
        }
        while (head < tail) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int p = ready[head++];
            active[p] = true;
            var pattern = patterns.get(p);
            int output = index.keyId(pattern.output());
            tail = supply(output, available, first, next, dependent, missing, ready, tail);
            for (var side : pattern.byproducts()) {
                int key = index.keyId(side.key());
                if (key >= 0) tail = supply(key, available, first, next, dependent, missing, ready, tail);
            }
        }
        if (tail == count) return null;
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        for (int key = 0; key < n; key++) {
            if ((key & 255) == 0) PlanningCancellation.check();
            List<CraftPattern<K>> choices = null;
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                if (!active[p]) continue;
                if (choices == null) choices = new ArrayList<>();
                choices.add(patterns.get(p));
            }
            if (choices != null) selected.put(index.keys.get(key), choices);
        }
        var reduced = graph.withPatterns(selected);
        var scan = PrimaryInputIndex.scanReachable(reduced, target, MAX_WORK);
        if (scan.work() > MAX_WORK) return null;
        return new Projection<>(reduced, scan, count, tail, !available[index.keyId(target)]);
    }

    private static int supply(int key, boolean[] available, int[] first, int[] next,
            int[] dependent, int[] missing, int[] ready, int tail) {
        if (available[key]) return tail;
        available[key] = true;
        for (int e = first[key] - 1; e >= 0; e = next[e] - 1) {
            int p = dependent[e];
            if (--missing[p] == 0) ready[tail++] = p;
        }
        return tail;
    }
}
