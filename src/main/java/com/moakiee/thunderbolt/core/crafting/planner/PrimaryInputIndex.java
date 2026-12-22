package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Sets;

import com.google.common.collect.Maps;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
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
    final boolean primitiveKeyIds;
    final int[] distances;
    final int patternCount;
    final int inputCount;
    final int[] patternStarts, inputStarts, inputKeys;
    final boolean hasStatefulInputs;
    // A completed SCC pass can rule out DAG-only projections on this exact
    // index, even if a later allocation uses a different stock overlay.
    private boolean knownCycle;
    private int[] output;
    private Map<K, Integer> distancesMap;
    private Map<K, Integer> unmodifiableKeyIds;

    /**
     * Read-only topological snapshot for an acyclic, single-route ordinary DAG (no alternative
     * routes, no execution slots, no virtual tag edges; permits isolated unconsumed byproducts and
     * pure infinite-use catalysts that never mix with normal consumption or the target).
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
        /** Low 30 bits store patternCount; bits 30..31 store catalystMode (0=none, 1=independent, 2=shared). */
        final int patternCountAndFlags;
        final int inputCount;

        @SuppressWarnings("unchecked")
        DeterministicOrdinaryDag(Object[] keys, CraftPattern<?>[] patterns,
                int[] inputStarts, int[] inputKeyIds, int[] topoOrder,
                int patternCount, int inputCount, int catalystMode) {
            this.keys = keys;
            this.patterns = (CraftPattern<K>[]) patterns;
            this.inputStarts = inputStarts;
            this.inputKeyIds = inputKeyIds;
            this.topoOrder = topoOrder;
            this.patternCountAndFlags = (patternCount & 0x3FFF_FFFF) | (catalystMode << 30);
            this.inputCount = inputCount;
        }

        int patternCount() {
            return patternCountAndFlags & 0x3FFF_FFFF;
        }

        boolean hasSimpleCatalysts() {
            return (patternCountAndFlags >>> 30) != 0;
        }

        boolean hasSharedSimpleCatalysts() {
            return (patternCountAndFlags >>> 30) == 2;
        }

        static <K> DeterministicOrdinaryDag<K> singleLeaf(K target) {
            return new DeterministicOrdinaryDag<>(
                    new Object[] {target}, LEAF_PATTERNS, LEAF_INPUT_STARTS, EMPTY_INTS, null, 0, 0, 0);
        }
    }

    record EntryScan<K>(int work, int patternCount, int inputCount, int byproductCount, boolean hasStatefulInputs,
            boolean hasInputFreeProducer,
            Map<K, Integer> distances, PrimaryInputIndex<K> index,
            DeterministicOrdinaryDag<K> deterministicOrdinaryDag) {
        static <K> EntryScan<K> overLimit(int maxWork) {
            return new EntryScan<>(maxWork + 1, 0, 0, 0, false, false, null, null, null);
        }
    }

    private PrimaryInputIndex(List<K> keys, Map<K, Integer> keyIds, boolean primitiveKeyIds, int[] distances,
            int patternCount, int inputCount, int[] patternStarts, int[] inputStarts, int[] inputKeys,
            boolean hasStatefulInputs) {
        this.keys = keys;
        this.keyIds = keyIds;
        this.primitiveKeyIds = primitiveKeyIds;
        this.distances = distances;
        this.patternCount = patternCount;
        this.inputCount = inputCount;
        this.patternStarts = patternStarts;
        this.inputStarts = inputStarts;
        this.inputKeys = inputKeys;
        this.hasStatefulInputs = hasStatefulInputs;
    }

    int keyId(K key) {
        if (primitiveKeyIds) return PrimitiveMapOps.getKeyId(keyIds, key);
        Integer id = keyIds.get(key);
        return id == null ? -1 : id.intValue();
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
            view = new DistanceMap<>(keys, keyIds, primitiveKeyIds, distances);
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
                    : new EntryScan<>(1, 0, 0, 0, false, false, Map.of(target, 0), null,
                            DeterministicOrdinaryDag.singleLeaf(target));
        }
        HashMap<K, Integer> keyIds = new HashMap<>();
        var keys = new ArrayList<K>(16);
        var dists = new IntBuffer(16);
        keyIds.put(target, 0);
        keys.add(target);
        dists.add(0);

        boolean hasNonForward = false;
        boolean hasStateful = false;
        boolean hasInputFree = false;
        boolean deterministicDag = rootRoutes.size() <= 1;
        boolean fastHasSimpleCatalysts = false;
        ArrayList<K> fastByproducts = null;
        CraftPattern<?>[] singlePatterns = deterministicDag ? new CraftPattern<?>[16] : null;
        IntBuffer fastInputStarts = deterministicDag ? new IntBuffer(16) : null;
        IntBuffer fastInputKeys = deterministicDag ? new IntBuffer(16) : null;
        long work = 0L;
        int patCount = 0;
        int inCount = 0;
        int bpCount = 0;

        for (int k = 0; k < keys.size(); k++) {
            PlanningCancellation.check();
            int curDist = dists.data[k];
            int nextDist = curDist + 1;
            if (++work > maxWork) return EntryScan.overLimit(maxWork);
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
                    boolean stateful = only.hasStatefulInputs();
                    if (!only.executionSlots().isEmpty() || only.executionCost() <= 0
                            || (stateful && !onlySimpleCatalysts(only))) {
                        deterministicDag = false;
                        singlePatterns = null;
                        fastInputStarts = null;
                        fastInputKeys = null;
                    } else {
                        if (stateful) fastHasSimpleCatalysts = true;
                        if (!only.byproducts().isEmpty()) {
                            fastByproducts = collectByproductKeys(fastByproducts, only.byproducts());
                        }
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
                List<CraftInput<K>> inputs = pattern.inputs();
                int iLen = inputs.size();
                if (iLen == 0) hasInputFree = true;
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
            if (!deterministicDag && work > INDEX_MIN_WORK) {
                Map<K, Integer> primitiveMap = PrimitiveMapOps.upgradeKeyIdMap(keyIds, Math.max(64, keys.size() * 2));
                IntChunks patternStarts = new IntChunks(Math.max(64, keys.size() + 1));
                IntChunks inputStarts = new IntChunks(Math.max(64, patCount + 1));
                IntChunks inputKeys = new IntChunks(Math.max(256, inCount));
                backfillPrefix(graph, keys, primitiveMap, true, k, patternStarts, inputStarts, inputKeys);
                return scanReachableLarge(graph, maxWork, k + 1, keys, primitiveMap, dists,
                        patternStarts, inputStarts, inputKeys, work, patCount, inCount, bpCount, hasStateful, hasInputFree);
            }
        }

        int finalWork = Math.max(1, (int) work);
        DeterministicOrdinaryDag<K> fastDag = null;
        if (deterministicDag) {
            fastInputStarts.add(fastInputKeys.size);
            int catalystMode = (fastByproducts == null && !fastHasSimpleCatalysts)
                    ? 0
                    : validateExtraordinaryDeterministicDag(
                            keys.size(), keyIds, singlePatterns, fastInputStarts.data, fastInputKeys.data,
                            fastByproducts, fastHasSimpleCatalysts);
            if (catalystMode >= 0) {
                int[] topoOrder = hasNonForward
                        ? computeTopoOrder(keys.size(), fastInputStarts.data, fastInputKeys.data)
                        : null;
                if (!hasNonForward || topoOrder != null) {
                    fastDag = new DeterministicOrdinaryDag<>(
                            keys.toArray(), singlePatterns, fastInputStarts.data, fastInputKeys.data,
                            topoOrder, patCount, inCount, catalystMode);
                }
            }
        }
        Map<K, Integer> distMap = buildLightweightDistanceMap(keys, keyIds, false, dists.data);
        return new EntryScan<>(finalWork, patCount, inCount, bpCount, hasStateful, hasInputFree, distMap, null, fastDag);
    }

    private static <K> int validateExtraordinaryDeterministicDag(
            int n,
            HashMap<K, Integer> keyIds,
            CraftPattern<?>[] singlePatterns,
            int[] inputStarts,
            int[] inputKeys,
            ArrayList<K> fastByproducts,
            boolean fastHasSimpleCatalysts) {
        if (fastByproducts != null) {
            for (int b = 0, bSize = fastByproducts.size(); b < bSize; b++) {
                if (keyIds.containsKey(fastByproducts.get(b))) {
                    return -1;
                }
            }
        }
        return fastHasSimpleCatalysts
                ? classifyCatalystRoles(n, singlePatterns, inputStarts, inputKeys)
                : 0;
    }

    private static <K> ArrayList<K> collectByproductKeys(ArrayList<K> list, List<CraftOutput<K>> bps) {
        if (list == null) list = new ArrayList<>(bps.size());
        for (int b = 0, bSize = bps.size(); b < bSize; b++) {
            list.add(bps.get(b).key());
        }
        return list;
    }

    /** Admits only patterns whose stateful inputs are pure infinite-use catalysts without remainders or host pools. */
    private static <K> boolean onlySimpleCatalysts(CraftPattern<K> pattern) {
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            if (in.remainder() != null || in.reusableStockSource() != null) return false;
            if (in.returned() && in.uses() != CraftInput.INFINITE_USES) return false;
        }
        return true;
    }

    /**
     * Ensures every catalyst key is strictly disjoint from normal consumption and from the target
     * (id 0). Returns {@code -1} on role conflict, {@code 1} if every catalyst appears in a single
     * input slot, or {@code 2} if any catalyst is shared across multiple input slots.
     */
    private static int classifyCatalystRoles(
            int n, CraftPattern<?>[] patterns, int[] inputStarts, int[] inputKeys) {
        byte[] roles = new byte[n];
        roles[0] = 1; // target is always a normal demand
        int mode = 1;
        int pLimit = Math.min(n, patterns.length);
        for (int k = 0; k < pLimit; k++) {
            CraftPattern<?> p = patterns[k];
            if (p == null) continue;
            var inputs = p.inputs();
            int start = inputStarts[k];
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                int inId = inputKeys[start + s];
                if (inputs.get(s).returned()) {
                    byte prev = roles[inId];
                    if ((prev & 1) != 0) return -1;
                    if (prev == 2) {
                        roles[inId] = 4;
                        mode = 2;
                    } else if (prev == 0) {
                        roles[inId] = 2;
                    }
                } else {
                    byte prev = roles[inId];
                    if ((prev & 6) != 0) return -1;
                    roles[inId] = 1;
                }
            }
        }
        return mode;
    }

    /** Dedicated branch-free primitive-map continuation once a non-deterministic graph crosses {@link #INDEX_MIN_WORK}. */
    private static <K> EntryScan<K> scanReachableLarge(
            CraftGraph<K> graph, int maxWork, int startK,
            ArrayList<K> keys, Map<K, Integer> keyIds, IntBuffer dists,
            IntChunks patternStarts, IntChunks inputStarts, IntChunks inputKeys,
            long work, int patCount, int inCount, int bpCount, boolean hasStateful, boolean hasInputFree) {
        for (int k = startK; k < keys.size(); k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            int nextDist = dists.data[k] + 1;
            if (++work > maxWork) return EntryScan.overLimit(maxWork);
            patternStarts.add(patCount);
            List<CraftPattern<K>> routes = graph.patternsFor(keys.get(k));
            int rLen = routes.size();
            for (int r = 0; r < rLen; r++) {
                CraftPattern<K> pattern = routes.get(r);
                if (++work > maxWork) return EntryScan.overLimit(maxWork);
                if ((patCount & 1023) == 0) PlanningCancellation.check();
                if (!hasStateful && pattern.hasStatefulInputs()) hasStateful = true;
                inputStarts.add(inCount);
                List<CraftInput<K>> inputs = pattern.inputs();
                int iLen = inputs.size();
                if (iLen == 0) hasInputFree = true;
                for (int slot = 0; slot < iLen; slot++) {
                    if (++work > maxWork) return EntryScan.overLimit(maxWork);
                    if (((inCount + slot) & 4095) == 0) PlanningCancellation.check();
                    K inKey = inputs.get(slot).key();
                    int nextId = keys.size();
                    int id = PrimitiveMapOps.putKeyIdIfAbsent(keyIds, inKey, nextId);
                    if (id < 0) {
                        id = nextId;
                        keys.add(inKey);
                        dists.add(nextDist);
                    }
                    inputKeys.add(id);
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
        }
        int finalWork = Math.max(1, (int) work);
        patternStarts.add(patCount);
        inputStarts.add(inCount);
        var index = new PrimaryInputIndex<>(keys, keyIds, true, dists.data, patCount, inCount,
                patternStarts.toArray(), inputStarts.toArray(), inputKeys.toArray(), hasStateful);
        return new EntryScan<>(finalWork, patCount, inCount, bpCount, hasStateful, hasInputFree, index.distancesMap(), index, null);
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
            boolean primitiveKeyIds, int throughKey, IntChunks patternStarts, IntChunks inputStarts, IntChunks inputKeys) {
        int pIdx = 0;
        for (int bk = 0; bk <= throughKey; bk++) {
            if ((bk & 255) == 0) PlanningCancellation.check();
            patternStarts.add(pIdx);
            List<CraftPattern<K>> routes = graph.patternsFor(keys.get(bk));
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                inputStarts.add(inputKeys.size);
                List<CraftInput<K>> inputs = routes.get(r).inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    K key = inputs.get(s).key();
                    inputKeys.add(primitiveKeyIds ? PrimitiveMapOps.getKeyId(keyIds, key) : keyIds.get(key).intValue());
                }
                pIdx++;
            }
        }
    }

    private static <K> Map<K, Integer> buildLightweightDistanceMap(
            List<K> keys, Map<K, Integer> keyIds, boolean primitiveKeyIds, int[] distances) {
        return new DistanceMap<>(keys, keyIds, primitiveKeyIds, distances);
    }

    static <K> PrimaryInputIndex<K> build(CraftGraph<K> graph, K target) {
        return build(graph, target, 0);
    }

    static <K> PrimaryInputIndex<K> build(CraftGraph<K> graph, K target, int keyHint) {
        int keysCap = Math.max(16, keyHint);
        boolean primitiveIds = keyHint > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<K, Integer> ids = primitiveIds
                ? PrimitiveMapOps.newKeyIdMap(keysCap)
                : (keyHint > 16 ? Maps.<K, Integer>newHashMapWithExpectedSize(keyHint) : new HashMap<>());
        var keys = new ArrayList<K>(keysCap);
        var dists = new IntBuffer(keysCap);
        var patternStarts = new IntChunks(Math.max(64, keysCap + 1));
        var inputStarts = new IntChunks(Math.max(64, keysCap + 1));
        var inputKeys = new IntChunks(Math.max(256, Math.min(keysCap * 2, 1 << 22)));
        if (primitiveIds) PrimitiveMapOps.putKeyId(ids, target, 0);
        else ids.put(target, 0);
        keys.add(target);
        dists.add(0);
        int patCount = 0;
        boolean hasStateful = false;
        for (int k = 0; k < keys.size(); k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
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
                    int id;
                    if (primitiveIds) {
                        int nextId = keys.size();
                        id = PrimitiveMapOps.putKeyIdIfAbsent(ids, inKey, nextId);
                        if (id < 0) {
                            id = nextId;
                            keys.add(inKey);
                            dists.add(nextDist);
                        }
                    } else {
                        Integer idObj = ids.get(inKey);
                        if (idObj == null) {
                            id = keys.size();
                            ids.put(inKey, id);
                            keys.add(inKey);
                            dists.add(nextDist);
                            if (id == PrimitiveMapOps.LARGE_THRESHOLD) {
                                ids = PrimitiveMapOps.upgradeKeyIdMap(ids, id * 2);
                                primitiveIds = true;
                            }
                        } else {
                            id = idObj.intValue();
                        }
                    }
                    inputKeys.add(id);
                }
            }
        }
        patternStarts.add(patCount);
        inputStarts.add(inputKeys.size);
        return new PrimaryInputIndex<>(keys, ids, primitiveIds, dists.data, patCount, inputKeys.size,
                patternStarts.toArray(), inputStarts.toArray(), inputKeys.toArray(), hasStateful);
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
        knownCycle = nextComponent > 0;
        return componentIds;
    }

    /** False also covers indexes for which no SCC analysis has run. */
    boolean hasKnownCycle() {
        return knownCycle;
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
        private final boolean primitiveKeyIds;
        private final int[] distances;

        DistanceMap(List<K> keys, Map<K, Integer> keyIds, boolean primitiveKeyIds, int[] distances) {
            this.keys = keys;
            this.keyIds = keyIds;
            this.primitiveKeyIds = primitiveKeyIds;
            this.distances = distances;
        }

        @Override public int size() { return keys.size(); }
        @Override public boolean isEmpty() { return keys.isEmpty(); }
        @Override public boolean containsKey(Object key) { return keyIds.containsKey(key); }

        @Override
        public Integer get(Object key) {
            if (primitiveKeyIds) {
                int id = PrimitiveMapOps.getKeyId(keyIds, key);
                return id < 0 ? null : distances[id];
            }
            Integer id = keyIds.get(key);
            return id == null ? null : distances[id.intValue()];
        }

        @Override
        public Integer getOrDefault(Object key, Integer defaultValue) {
            if (primitiveKeyIds) {
                int id = PrimitiveMapOps.getKeyId(keyIds, key);
                return id < 0 ? defaultValue : distances[id];
            }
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

    /** Chunked int append buffer that avoids doubling copies during scan and trims exactly on commit. */
    private static final class IntChunks {
        private static final int MAX_CHUNK = 4096;
        private int[][] chunks;
        private int[] current;
        private int chunkCount;
        private int pos;
        int size;

        IntChunks(int initialCapacity) {
            int cap = Math.max(64, Math.min(MAX_CHUNK, initialCapacity));
            this.current = new int[cap];
            this.chunks = new int[8][];
            this.chunks[0] = this.current;
            this.chunkCount = 1;
        }

        void add(int value) {
            int[] cur = current;
            int p = pos;
            if (p == cur.length) {
                cur = grow(cur.length);
                p = 0;
            }
            cur[p] = value;
            pos = p + 1;
            size++;
        }

        private int[] grow(int prevLen) {
            int nextLen = Math.min(MAX_CHUNK, prevLen << 2);
            int[] next = new int[nextLen];
            if (chunkCount == chunks.length) chunks = Arrays.copyOf(chunks, chunks.length << 1);
            chunks[chunkCount++] = next;
            current = next;
            return next;
        }

        int[] toArray() {
            if (chunkCount == 1) return current;
            int[] out = new int[size];
            int offset = 0;
            for (int i = 0; i < chunkCount - 1; i++) {
                int[] c = chunks[i];
                System.arraycopy(c, 0, out, offset, c.length);
                offset += c.length;
            }
            System.arraycopy(current, 0, out, offset, pos);
            return out;
        }
    }
}
