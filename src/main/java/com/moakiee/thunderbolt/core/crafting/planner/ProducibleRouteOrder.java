package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/** Stable hyperedge readiness order with one indexed queue entry per material. */
final class ProducibleRouteOrder {
    private ProducibleRouteOrder() {}

    record Ranked<K>(Map<K, Integer> ordinals, Map<K, Set<K>> cycleMembers) {}

    record RankedIndexed(int[] ordinals, int rankedCount) {}

    /** Reusable read-only primary-input graph and SCC ids shared across stock-seeding modes. */
    static final class StructuralIndex<K> {
        private final PrimaryInputIndex<K> index;
        private final int[] cycleComponentIds;
        private final boolean hasCycles;
        private Map<K, Set<K>> cycleMembers;

        StructuralIndex(PrimaryInputIndex<K> index, int[] cycleComponentIds) {
            this.index = index;
            this.cycleComponentIds = cycleComponentIds;
            boolean cyclic = false;
            for (int cid : cycleComponentIds) {
                if (cid >= 0) {
                    cyclic = true;
                    break;
                }
            }
            this.hasCycles = cyclic;
        }

        PrimaryInputIndex<K> index() { return index; }

        int[] cycleComponentIds() { return cycleComponentIds; }

        boolean hasCycles() { return hasCycles; }

        Map<K, Set<K>> cycleMembers() {
            Map<K, Set<K>> cached = cycleMembers;
            if (cached == null) {
                cached = hasCycles ? index.cyclicMembershipFromIds(cycleComponentIds) : Map.of();
                cycleMembers = cached;
            }
            return cached;
        }
    }

    static <K> StructuralIndex<K> buildStructuralIndex(CraftGraph<K> graph, K target, Map<K, Integer> distances) {
        var index = PrimaryInputIndex.build(graph, target, distances == null ? 0 : distances.size());
        return buildStructuralIndex(index);
    }

    static <K> StructuralIndex<K> buildStructuralIndex(PrimaryInputIndex<K> index) {
        return new StructuralIndex<>(index, index.cyclicComponentIds());
    }

    static <K> Ranked<K> rankWithMembership(CraftGraph<K> graph, K target, Map<K, Integer> distances,
            boolean stockSeeded, BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        return rankWithMembership(graph, buildStructuralIndex(graph, target, distances),
                distances, stockSeeded, dependency);
    }

    static <K> Ranked<K> rankWithMembership(CraftGraph<K> graph, StructuralIndex<K> structural,
            Map<K, Integer> distances, boolean stockSeeded,
            BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        return new Ranked<>(rank(graph, structural.index(), distances, stockSeeded, dependency),
                structural.cycleMembers());
    }

    static <K> RankedIndexed rankIndexed(CraftGraph<K> graph, StructuralIndex<K> structural,
            Map<K, Integer> distances, boolean stockSeeded,
            BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        return rankIndexed(graph, structural.index(), distances, stockSeeded, dependency);
    }

    static <K> Map<K, Integer> rank(CraftGraph<K> graph, K target, Map<K, Integer> distances,
            boolean stockSeeded, BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        return rank(graph, PrimaryInputIndex.build(graph, target, distances == null ? 0 : distances.size()),
                distances, stockSeeded, dependency);
    }

    private static <K> Map<K, Integer> rank(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            Map<K, Integer> distances, boolean stockSeeded,
            BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        RankedIndexed indexed = rankIndexed(graph, index, distances, stockSeeded, dependency);
        int[] ordinals = indexed.ordinals();
        var keys = index.keys;
        var result = Maps.<K, Integer>newHashMapWithExpectedSize(indexed.rankedCount());
        for (int k = 0, n = ordinals.length; k < n; k++) {
            int ord = ordinals[k];
            if (ord >= 0) result.put(keys.get(k), ord);
        }
        return result;
    }

    private static <K> RankedIndexed rankIndexed(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            Map<K, Integer> distances, boolean stockSeeded,
            BiPredicate<CraftPattern<K>, CraftInput<K>> dependency) {
        var keys = index.keys;
        int n = keys.size(), m = index.patternCount;
        int[] pending = new int[m], starts = new int[m + 1];
        int[] heads = new int[n + 1], stamps = new int[n];
        int[] inputData = new int[index.inputCount];
        int inputSize = 0;
        int p = 0;
        for (int k = 0; k < n; k++) {
            var routes = graph.patternsFor(keys.get(k));
            for (int r = 0, rLen = routes.size(); r < rLen; r++, p++) {
                if ((p & 1023) == 0) PlanningCancellation.check();
                var pattern = routes.get(r);
                starts[p] = inputSize;
                int slot = index.inputStarts[p];
                var patternInputs = pattern.inputs();
                int mark = p + 1;
                int depCount = 0;
                for (int inputIndex = 0, iLen = patternInputs.size(); inputIndex < iLen; inputIndex++) {
                    var input = patternInputs.get(inputIndex);
                    int key = index.inputKeys[slot++];
                    if (!dependency.test(pattern, input)) continue;
                    // Multiple slots for the same material wait for one readiness event.
                    if (stamps[key] == mark) continue;
                    stamps[key] = mark;
                    inputData[inputSize++] = key;
                    heads[key + 1]++;
                    depCount++;
                }
                pending[p] = depCount;
            }
        }
        starts[m] = inputSize;
        boolean hasDistances = distances != null && !distances.isEmpty();
        int[] distance;
        if (!hasDistances) {
            distance = new int[n];
            for (int k = 0; k < n; k++) heads[k + 1] += heads[k];
        } else if (distances == index.distancesMapIfCreated()) {
            distance = index.distances;
            for (int k = 0; k < n; k++) heads[k + 1] += heads[k];
        } else {
            distance = new int[n];
            for (int k = 0; k < n; k++) {
                heads[k + 1] += heads[k];
                Integer d = distances.get(keys.get(k));
                if (d != null) distance[k] = d.intValue();
            }
        }
        int[] consumers = new int[inputSize], fill = Arrays.copyOf(heads, n);
        for (int pat = 0; pat < m; pat++) {
            if ((pat & 4095) == 0) PlanningCancellation.check();
            for (int at = starts[pat], end = starts[pat + 1]; at < end; at++) consumers[fill[inputData[at]]++] = pat;
        }
        return settle(graph, index, stockSeeded, distance, pending, heads, consumers);
    }

    /** All primary slots participate. Duplicate slots receive matching notifications when
     * their material settles, so no per-pattern deduplication or route lookups are needed. */
    static final class PrimaryDependencies<K> {
        private final PrimaryInputIndex<K> index;
        private final int[] heads, consumers;

        PrimaryDependencies(PrimaryInputIndex<K> index) {
            this.index = index;
            int n = index.keys.size();
            heads = new int[n + 1];
            for (int s = 0; s < index.inputCount; s++) {
                if ((s & 4095) == 0) PlanningCancellation.check();
                heads[index.inputKeys[s] + 1]++;
            }
            for (int k = 0; k < n; k++) heads[k + 1] += heads[k];
            consumers = new int[index.inputCount];
            int[] fill = Arrays.copyOf(heads, n);
            for (int p = 0; p < index.patternCount; p++) {
                if ((p & 1023) == 0) PlanningCancellation.check();
                for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++)
                    consumers[fill[index.inputKeys[s]]++] = p;
            }
        }

        RankedIndexed rank(CraftGraph<K> graph, boolean stockSeeded) {
            int[] pending = new int[index.patternCount];
            for (int p = 0; p < pending.length; p++)
                pending[p] = index.inputStarts[p + 1] - index.inputStarts[p];
            return settle(graph, index, stockSeeded, index.distances, pending, heads, consumers);
        }
    }

    private static <K> RankedIndexed settle(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            boolean stockSeeded, int[] distance, int[] pending, int[] heads, int[] consumers) {
        var keys = index.keys;
        int n = keys.size(), m = index.patternCount;
        int[] output = index.output();
        var queue = new ReadyQueue(n, distance);
        for (int k = 0; k < n; k++) {
            K key = keys.get(k);
            if (index.patternStarts[k] == index.patternStarts[k + 1])
                queue.offer(k, stockSeeded && graph.stock(key) > 0 ? 0 : 2, 0);
            else if (stockSeeded && graph.stock(key) > 0) queue.offer(k, 1, 0);
        }
        for (int pat = 0; pat < m; pat++) if (pending[pat] == 0) queue.offer(output[pat], 0, 1);
        int[] ordinals = new int[n];
        Arrays.fill(ordinals, -1);
        int ordinal = 0;
        while (queue.size > 0) {
            PlanningCancellation.check();
            int key = queue.remove();
            ordinals[key] = ordinal++;
            for (int at = heads[key], end = heads[key + 1]; at < end; at++) {
                int pat = consumers[at];
                if (queue.settled(output[pat])) continue;
                // Queue pops are monotone in (tier, level), so this is the latest dependency.
                if (--pending[pat] == 0) queue.offer(output[pat], queue.tier[key], queue.level[key] + 1);
            }
        }
        return new RankedIndexed(ordinals, ordinal);
    }

    /** Decreasing a pending key's label repairs its one heap position in place. */
    private static final class ReadyQueue {
        final int[] heap, position, tier, level, distance;
        int size;

        ReadyQueue(int n, int[] distance) {
            this.distance = distance;
            heap = new int[n]; position = new int[n]; tier = new int[n]; level = new int[n];
            Arrays.fill(position, -1);
        }

        boolean settled(int key) { return position[key] == -2; }

        void offer(int key, int candidateTier, int candidateLevel) {
            int at = position[key];
            if (at == -2 || at >= 0 && (tier[key] < candidateTier
                    || tier[key] == candidateTier && level[key] <= candidateLevel)) return;
            tier[key] = candidateTier;
            level[key] = candidateLevel;
            if (at == -1) at = size++;
            while (at > 0) {
                int parent = (at - 1) >>> 1;
                int other = heap[parent];
                if (!before(key, other)) break;
                heap[at] = other;
                position[other] = at;
                at = parent;
            }
            heap[at] = key;
            position[key] = at;
        }

        int remove() {
            int first = heap[0], last = heap[--size];
            position[first] = -2;
            if (size == 0) return first;
            int at = 0;
            while (at < size / 2) {
                int child = 2 * at + 1;
                if (child + 1 < size && before(heap[child + 1], heap[child])) child++;
                int other = heap[child];
                if (!before(other, last)) break;
                heap[at] = other;
                position[other] = at;
                at = child;
            }
            heap[at] = last;
            position[last] = at;
            return first;
        }

        private boolean before(int left, int right) {
            if (tier[left] != tier[right]) return tier[left] < tier[right];
            if (level[left] != level[right]) return level[left] < level[right];
            if (distance[left] != distance[right]) return distance[left] > distance[right];
            return left < right;
        }
    }
}
