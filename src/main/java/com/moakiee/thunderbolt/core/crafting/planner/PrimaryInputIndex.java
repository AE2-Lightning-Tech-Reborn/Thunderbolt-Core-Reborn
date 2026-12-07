package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Sets;

import com.google.common.collect.Maps;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * One stable BFS index for structural cycles, cycle classification and production readiness. Every
 * registered primary input slot is retained, including duplicate, returned and host-backed inputs.
 * Readiness may ignore some slots later; structural SCC membership must still see the original graph.
 */
final class PrimaryInputIndex<K> {
    /** Small graphs stay on the lightweight admission path and build this index only if needed. */
    static final int INDEX_MIN_WORK = 256;

    final List<K> keys;
    final Map<K, Integer> keyIds;
    final int[] distances;
    final int patternCount;
    final int inputCount;
    final int[] patternStarts, inputStarts, inputKeys;
    final boolean hasStatefulInputs;
    private int[] output;
    private Map<K, Integer> distancesMap;
    private Map<K, Integer> unmodifiableKeyIds;

    /**
     * Read-only topological snapshot for an acyclic, single-route ordinary DAG (no alternative
     * routes, no stateful inputs, no byproducts, no execution slots, and no virtual tag edges).
     * When all edges go to strictly deeper BFS layers, {@code topoOrder} is {@code null} and BFS
     * index order {@code 0..keys.length-1} is already a valid topological order.
     */
    static final class DeterministicOrdinaryDag<K> {
        private static final CraftPattern<?>[] LEAF_PATTERNS = new CraftPattern<?>[1];
        private static final int[] LEAF_INPUT_STARTS = new int[] {0, 0};
        private static final int[] EMPTY_INTS = new int[0];

        final Object[] keys;
        final CraftPattern<K>[] patterns;
        final int[] inputStarts;
        final int[] inputKeyIds;
        final int[] topoOrder;
        final int patternCount;
        final int inputCount;

        @SuppressWarnings("unchecked")
        DeterministicOrdinaryDag(Object[] keys, CraftPattern<?>[] patterns,
                int[] inputStarts, int[] inputKeyIds, int[] topoOrder,
                int patternCount, int inputCount) {
            this.keys = keys;
            this.patterns = (CraftPattern<K>[]) patterns;
            this.inputStarts = inputStarts;
            this.inputKeyIds = inputKeyIds;
            this.topoOrder = topoOrder;
            this.patternCount = patternCount;
            this.inputCount = inputCount;
        }

        static <K> DeterministicOrdinaryDag<K> singleLeaf(K target) {
            return new DeterministicOrdinaryDag<>(
                    new Object[] {target}, LEAF_PATTERNS, LEAF_INPUT_STARTS, EMPTY_INTS, null, 0, 0);
        }
    }

    record EntryScan<K>(int work, int patternCount, int inputCount, int byproductCount,
            Map<K, Integer> distances, PrimaryInputIndex<K> index,
            DeterministicOrdinaryDag<K> deterministicOrdinaryDag) {
        static <K> EntryScan<K> overLimit(int maxWork) {
            return new EntryScan<>(maxWork + 1, 0, 0, 0, null, null, null);
        }
    }

    private PrimaryInputIndex(List<K> keys, Map<K, Integer> keyIds, int[] distances,
            int patternCount, int inputCount, int[] patternStarts, int[] inputStarts, int[] inputKeys,
            boolean hasStatefulInputs) {
        this.keys = keys;
        this.keyIds = keyIds;
        this.distances = distances;
        this.patternCount = patternCount;
        this.inputCount = inputCount;
        this.patternStarts = patternStarts;
        this.inputStarts = inputStarts;
        this.inputKeys = inputKeys;
        this.hasStatefulInputs = hasStatefulInputs;
    }

    int[] output() {
        int[] out = output;
        if (out == null) {
            out = new int[patternCount];
            for (int k = 0, n = keys.size(); k < n; k++) {
                Arrays.fill(out, patternStarts[k], patternStarts[k + 1], k);
            }
            output = out;
        }
        return out;
    }

    Map<K, Integer> distancesMap() {
        Map<K, Integer> view = distancesMap;
        if (view == null) {
            view = new DistanceMap<>(keys, keyIds, distances);
            distancesMap = view;
        }
        return view;
    }

    Map<K, Integer> distancesMapIfCreated() {
        return distancesMap;
    }

    Map<K, Integer> unmodifiableKeyIds() {
        Map<K, Integer> view = unmodifiableKeyIds;
        if (view == null) {
            view = Collections.unmodifiableMap(keyIds);
            unmodifiableKeyIds = view;
        }
        return view;
    }

    /**
     * Unified admission work estimate and primary-input BFS. Small graphs and strictly layered
     * acyclic DAGs stay on the lightweight path without allocating edge tables; cyclic graphs above
     * {@link #INDEX_MIN_WORK} upgrade in place and publish the index only after passing {@code maxWork}.
     */
    static <K> EntryScan<K> scanReachable(CraftGraph<K> graph, K target, int maxWork) {
        PlanningCancellation.check();
        List<CraftPattern<K>> rootRoutes = graph.patternsFor(target);
        if (rootRoutes.isEmpty()) {
            return maxWork < 1 ? EntryScan.overLimit(maxWork)
                    : new EntryScan<>(1, 0, 0, 0, Map.of(target, 0), null,
                            DeterministicOrdinaryDag.singleLeaf(target));
        }
        var keyIds = new HashMap<K, Integer>();
        var keys = new ArrayList<K>(16);
        var dists = new IntBuffer(16);
        keyIds.put(target, 0);
        keys.add(target);
        dists.add(0);

        boolean recording = false;
        boolean hasNonForward = false;
        boolean hasStateful = false;
        boolean deterministicDag = rootRoutes.size() <= 1;
        CraftPattern<?>[] singlePatterns = deterministicDag ? new CraftPattern<?>[16] : null;
        IntBuffer fastInputStarts = deterministicDag ? new IntBuffer(16) : null;
        IntBuffer fastInputKeys = deterministicDag ? new IntBuffer(16) : null;
        IntBuffer patternStarts = null;
        IntBuffer inputStarts = null;
        IntBuffer inputKeys = null;
        long work = 0L;
        int patCount = 0;
        int inCount = 0;
        int bpCount = 0;

        for (int k = 0; k < keys.size(); k++) {
            PlanningCancellation.check();
            int curDist = dists.data[k];
            int nextDist = curDist + 1;
            if (++work > maxWork) return EntryScan.overLimit(maxWork);
            if (recording) patternStarts.add(patCount);
            if (deterministicDag) fastInputStarts.add(fastInputKeys.size);
            List<CraftPattern<K>> routes = k == 0 ? rootRoutes : graph.patternsFor(keys.get(k));
            int rLen = routes.size();
            if (deterministicDag) {
                if (rLen > 1) {
                    deterministicDag = false;
                    singlePatterns = null;
                    fastInputStarts = null;
                    fastInputKeys = null;
                } else if (rLen == 1) {
                    CraftPattern<K> only = routes.get(0);
                    if (only.hasStatefulInputs() || !only.byproducts().isEmpty()
                            || !only.executionSlots().isEmpty() || only.executionCost() <= 0) {
                        deterministicDag = false;
                        singlePatterns = null;
                        fastInputStarts = null;
                        fastInputKeys = null;
                    } else {
                        if (k >= singlePatterns.length) {
                            singlePatterns = Arrays.copyOf(
                                    singlePatterns, Math.max(k + 1, Math.multiplyExact(singlePatterns.length, 2)));
                        }
                        singlePatterns[k] = only;
                    }
                }
            }
            for (int r = 0; r < rLen; r++) {
                CraftPattern<K> pattern = routes.get(r);
                if (++work > maxWork) return EntryScan.overLimit(maxWork);
                if ((patCount & 1023) == 0) PlanningCancellation.check();
                if (!hasStateful && pattern.hasStatefulInputs()) hasStateful = true;
                if (recording) inputStarts.add(inCount);
                List<CraftInput<K>> inputs = pattern.inputs();
                int iLen = inputs.size();
                for (int slot = 0; slot < iLen; slot++) {
                    if (++work > maxWork) return EntryScan.overLimit(maxWork);
                    if (((inCount + slot) & 4095) == 0) PlanningCancellation.check();
                    K inKey = inputs.get(slot).key();
                    Integer idObj = keyIds.get(inKey);
                    int id;
                    if (idObj == null) {
                        id = keys.size();
                        keyIds.put(inKey, id);
                        keys.add(inKey);
                        dists.add(nextDist);
                    } else {
                        id = idObj.intValue();
                        if (!hasNonForward && dists.data[id] <= curDist) hasNonForward = true;
                    }
                    if (deterministicDag) {
                        fastInputKeys.add(id);
                    }
                    if (recording) inputKeys.add(id);
                }
                patCount++;
                inCount += iLen;
                int bLen = pattern.byproducts().size();
                if (bLen > 0) {
                    bpCount += bLen;
                    work += bLen;
                    if (work > maxWork) return EntryScan.overLimit(maxWork);
                }
            }
            if (!recording && hasNonForward && work > INDEX_MIN_WORK) {
                patternStarts = new IntBuffer(Math.max(64, keys.size() + 1));
                inputStarts = new IntBuffer(Math.max(64, patCount + 1));
                inputKeys = new IntBuffer(Math.max(64, inCount));
                backfillPrefix(graph, keys, keyIds, k, patternStarts, inputStarts, inputKeys);
                recording = true;
            }
        }

        int finalWork = Math.max(1, (int) work);
        DeterministicOrdinaryDag<K> fastDag = null;
        if (deterministicDag) {
            fastInputStarts.add(fastInputKeys.size);
            int[] topoOrder = hasNonForward
                    ? computeTopoOrder(keys.size(), fastInputStarts.data, fastInputKeys.data)
                    : null;
            if (!hasNonForward || topoOrder != null) {
                fastDag = new DeterministicOrdinaryDag<>(
                        keys.toArray(), singlePatterns, fastInputStarts.data, fastInputKeys.data,
                        topoOrder, patCount, inCount);
            }
        }
        if (recording) {
            patternStarts.add(patCount);
            inputStarts.add(inCount);
            var index = new PrimaryInputIndex<>(keys, keyIds, dists.data, patCount, inCount,
                    patternStarts.data, inputStarts.data, inputKeys.data, hasStateful);
            return new EntryScan<>(finalWork, patCount, inCount, bpCount, index.distancesMap(), index, fastDag);
        }
        Map<K, Integer> distMap = buildLightweightDistanceMap(keys, keyIds, dists.data);
        return new EntryScan<>(finalWork, patCount, inCount, bpCount, distMap, null, fastDag);
    }

    /** Kahn topological sort over compact single-route edges; returns {@code null} iff cyclic. */
    private static int[] computeTopoOrder(int n, int[] inputStarts, int[] inputKeys) {
        int[] indeg = new int[n];
        int totalEdges = inputStarts[n];
        for (int e = 0; e < totalEdges; e++) {
            indeg[inputKeys[e]]++;
        }
        int[] queue = new int[n];
        int head = 0, tail = 0;
        for (int i = 0; i < n; i++) {
            if (indeg[i] == 0) queue[tail++] = i;
        }
        while (head < tail) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int u = queue[head++];
            for (int e = inputStarts[u], end = inputStarts[u + 1]; e < end; e++) {
                int v = inputKeys[e];
                if (--indeg[v] == 0) queue[tail++] = v;
            }
        }
        return tail == n ? queue : null;
    }

    private static <K> void backfillPrefix(CraftGraph<K> graph, List<K> keys, Map<K, Integer> keyIds,
            int throughKey, IntBuffer patternStarts, IntBuffer inputStarts, IntBuffer inputKeys) {
        int pIdx = 0;
        for (int bk = 0; bk <= throughKey; bk++) {
            if ((bk & 255) == 0) PlanningCancellation.check();
            patternStarts.add(pIdx);
            List<CraftPattern<K>> routes = graph.patternsFor(keys.get(bk));
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                inputStarts.add(inputKeys.size);
                List<CraftInput<K>> inputs = routes.get(r).inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    inputKeys.add(keyIds.get(inputs.get(s).key()).intValue());
                }
                pIdx++;
            }
        }
    }

    private static <K> Map<K, Integer> buildLightweightDistanceMap(
            List<K> keys, Map<K, Integer> keyIds, int[] distances) {
        int n = keys.size();
        if (n <= 16) {
            var copy = Maps.<K, Integer>newHashMapWithExpectedSize(n);
            for (int k = 0; k < n; k++) copy.put(keys.get(k), distances[k]);
            return Map.copyOf(copy);
        }
        return new DistanceMap<>(keys, keyIds, distances);
    }

    static <K> PrimaryInputIndex<K> build(CraftGraph<K> graph, K target) {
        return build(graph, target, 0);
    }

    static <K> PrimaryInputIndex<K> build(CraftGraph<K> graph, K target, int keyHint) {
        int keysCap = Math.max(16, keyHint);
        var ids = keyHint > 16 ? Maps.<K, Integer>newHashMapWithExpectedSize(keyHint) : new HashMap<K, Integer>();
        var keys = new ArrayList<K>(keysCap);
        var dists = new IntBuffer(keysCap);
        var patternStarts = new IntBuffer(Math.max(64, keysCap + 1));
        var inputStarts = new IntBuffer(Math.max(64, keysCap + 1));
        var inputKeys = new IntBuffer(Math.max(64, Math.min(keysCap * 2, 1 << 22)));
        ids.put(target, 0);
        keys.add(target);
        dists.add(0);
        int patCount = 0;
        boolean hasStateful = false;
        for (int k = 0; k < keys.size(); k++) {
            PlanningCancellation.check();
            int nextDist = dists.data[k] + 1;
            patternStarts.add(patCount);
            var routes = graph.patternsFor(keys.get(k));
            for (int p = 0, rLen = routes.size(); p < rLen; p++) {
                var pattern = routes.get(p);
                if ((patCount & 1023) == 0) PlanningCancellation.check();
                if (!hasStateful && pattern.hasStatefulInputs()) hasStateful = true;
                patCount++;
                inputStarts.add(inputKeys.size);
                var inputs = pattern.inputs();
                for (int slot = 0, iLen = inputs.size(); slot < iLen; slot++) {
                    var input = inputs.get(slot);
                    if ((inputKeys.size & 4095) == 0) PlanningCancellation.check();
                    K inKey = input.key();
                    Integer id = ids.get(inKey);
                    if (id == null) {
                        id = keys.size();
                        ids.put(inKey, id);
                        keys.add(inKey);
                        dists.add(nextDist);
                    }
                    inputKeys.add(id.intValue());
                }
            }
        }
        patternStarts.add(patCount);
        inputStarts.add(inputKeys.size);
        return new PrimaryInputIndex<>(keys, ids, dists.data, patCount, inputKeys.size,
                patternStarts.data, inputStarts.data, inputKeys.data, hasStateful);
    }

    /**
     * Iterative Tarjan traversal returning a compact component id per key ({@code -1} for acyclic
     * keys, {@code >= 0} for keys participating in a self-loop or multi-node SCC).
     */
    int[] cyclicComponentIds() {
        int n = keys.size();
        int[] discovered = new int[n], low = new int[n], cursor = new int[n];
        int[] frames = new int[n], active = new int[n], componentIds = new int[n];
        boolean[] onStack = new boolean[n];
        Arrays.fill(discovered, -1);
        Arrays.fill(componentIds, -1);
        for (int k = 0; k < n; k++) cursor[k] = inputStarts[patternStarts[k]];
        int serial = 0, activeSize = 0, visits = 0, nextComponent = 0;
        for (int root = 0; root < n; root++) {
            if (discovered[root] >= 0) continue;
            int depth = 0;
            discovered[root] = low[root] = serial++;
            frames[depth++] = root;
            active[activeSize++] = root;
            onStack[root] = true;
            while (depth > 0) {
                if ((visits++ & 4095) == 0) PlanningCancellation.check();
                int node = frames[depth - 1];
                int end = inputStarts[patternStarts[node + 1]];
                if (cursor[node] < end) {
                    int next = inputKeys[cursor[node]++];
                    if (discovered[next] < 0) {
                        discovered[next] = low[next] = serial++;
                        frames[depth++] = next;
                        active[activeSize++] = next;
                        onStack[next] = true;
                    } else if (onStack[next]) {
                        low[node] = Math.min(low[node], discovered[next]);
                    }
                    continue;
                }
                depth--;
                if (depth > 0) {
                    int parent = frames[depth - 1];
                    low[parent] = Math.min(low[parent], low[node]);
                }
                if (low[node] != discovered[node]) continue;
                if (active[activeSize - 1] == node) {
                    activeSize--;
                    onStack[node] = false;
                    for (int at = inputStarts[patternStarts[node]]; at < end; at++) {
                        if ((at & 4095) == 0) PlanningCancellation.check();
                        if (inputKeys[at] == node) {
                            componentIds[node] = nextComponent++;
                            break;
                        }
                    }
                } else {
                    int sccEnd = activeSize;
                    int sccStart = activeSize;
                    while (active[--sccStart] != node) {
                        if ((sccStart & 4095) == 0) PlanningCancellation.check();
                    }
                    int cid = nextComponent++;
                    for (int idx = sccStart; idx < sccEnd; idx++) {
                        if ((idx & 4095) == 0) PlanningCancellation.check();
                        int member = active[idx];
                        onStack[member] = false;
                        componentIds[member] = cid;
                    }
                    activeSize = sccStart;
                }
            }
        }
        return componentIds;
    }

    /** Materializes frozen per-SCC membership sets from compact component ids. */
    Map<K, Set<K>> cyclicMembershipFromIds(int[] componentIds) {
        int n = componentIds.length;
        int maxCid = -1;
        int cyclicKeys = 0;
        for (int k = 0; k < n; k++) {
            int cid = componentIds[k];
            if (cid >= 0) {
                cyclicKeys++;
                if (cid > maxCid) maxCid = cid;
            }
        }
        if (maxCid < 0) return Map.of();
        int compCount = maxCid + 1;
        int[] counts = new int[compCount];
        for (int k = 0; k < n; k++) {
            int cid = componentIds[k];
            if (cid >= 0) counts[cid]++;
        }
        int[] heads = new int[compCount + 1];
        for (int c = 0; c < compCount; c++) heads[c + 1] = heads[c] + counts[c];
        int[] fill = Arrays.copyOf(heads, compCount);
        int[] members = new int[cyclicKeys];
        for (int k = 0; k < n; k++) {
            int cid = componentIds[k];
            if (cid >= 0) members[fill[cid]++] = k;
        }
        HashMap<K, Set<K>> result = Maps.newHashMapWithExpectedSize(cyclicKeys);
        for (int c = 0; c < compCount; c++) {
            int start = heads[c], end = heads[c + 1], size = end - start;
            if (size == 0) continue;
            if (size == 1) {
                K key = keys.get(members[start]);
                result.put(key, Set.of(key));
            } else {
                var set = Sets.<K>newHashSetWithExpectedSize(size);
                for (int i = start; i < end; i++) set.add(keys.get(members[i]));
                Set<K> frozen = Set.copyOf(set);
                for (int i = start; i < end; i++) result.put(keys.get(members[i]), frozen);
            }
        }
        return result;
    }

    /** Iterative Tarjan traversal over existing slot storage; no reverse graph or object frames. */
    Map<K, Set<K>> cyclicMembership() {
        return cyclicMembershipFromIds(cyclicComponentIds());
    }

    private static final class DistanceMap<K> extends AbstractMap<K, Integer> {
        private final List<K> keys;
        private final Map<K, Integer> keyIds;
        private final int[] distances;

        DistanceMap(List<K> keys, Map<K, Integer> keyIds, int[] distances) {
            this.keys = keys;
            this.keyIds = keyIds;
            this.distances = distances;
        }

        @Override public int size() { return keys.size(); }
        @Override public boolean isEmpty() { return keys.isEmpty(); }
        @Override public boolean containsKey(Object key) { return keyIds.containsKey(key); }

        @Override
        public Integer get(Object key) {
            Integer id = keyIds.get(key);
            return id == null ? null : distances[id.intValue()];
        }

        @Override
        public Integer getOrDefault(Object key, Integer defaultValue) {
            Integer id = keyIds.get(key);
            return id == null ? defaultValue : distances[id.intValue()];
        }

        @Override
        public Set<Entry<K, Integer>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return keys.size(); }

                @Override
                public Iterator<Entry<K, Integer>> iterator() {
                    return new Iterator<>() {
                        private int index;

                        @Override public boolean hasNext() { return index < keys.size(); }

                        @Override
                        public Entry<K, Integer> next() {
                            if (index >= keys.size()) throw new NoSuchElementException();
                            int i = index++;
                            return new SimpleImmutableEntry<>(keys.get(i), distances[i]);
                        }
                    };
                }
            };
        }
    }

    private static final class IntBuffer {
        private int[] data;
        private int size;

        IntBuffer(int capacity) {
            this.data = new int[Math.max(16, capacity)];
        }

        void add(int value) {
            if (size == data.length) data = Arrays.copyOf(data, Math.multiplyExact(size, 2));
            data[size++] = value;
        }
    }
}
