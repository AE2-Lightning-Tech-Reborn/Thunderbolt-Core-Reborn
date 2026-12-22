package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Replay order and the safe, speculative and excluded side-output credits for that order. */
record ByproductSchedule<K>(
        List<K> order,
        Map<CraftPattern<K>, Set<K>> reusableByproducts,
        Map<CraftPattern<K>, Set<K>> speculativeByproducts,
        Set<K> unsafeItems) {

    boolean reuses(CraftPattern<K> pattern, K key) {
        if (reusableByproducts.isEmpty()) return false;
        Set<K> keys = reusableByproducts.get(pattern);
        return keys != null && keys.contains(key);
    }

    boolean models(CraftPattern<K> pattern, K key) {
        return reuses(pattern, key)
                || isSpeculative(pattern, key);
    }

    boolean isSpeculative(CraftPattern<K> pattern, K key) {
        if (speculativeByproducts.isEmpty()) return false;
        Set<K> keys = speculativeByproducts.get(pattern);
        return keys != null && keys.contains(key);
    }

    boolean hasSpeculativeByproduct(CraftPattern<K> pattern) {
        return !speculativeByproducts.isEmpty() && speculativeByproducts.containsKey(pattern);
    }

    boolean hasRelevantByproducts() {
        return !reusableByproducts.isEmpty()
                || !speculativeByproducts.isEmpty()
                || !unsafeItems.isEmpty();
    }

    static <K> ByproductSchedule<K> empty(List<K> order) {
        return new ByproductSchedule<>(List.copyOf(order), Map.of(), Map.of(), Set.of());
    }

    static <K> boolean addByproductKey(
            IdentityHashMap<CraftPattern<K>, Set<K>> map, CraftPattern<K> pattern, K key) {
        Set<K> existing = map.get(pattern);
        if (existing == null) {
            map.put(pattern, Set.of(key));
            return false;
        }
        if (existing instanceof HashSet<K> mutable) {
            mutable.add(key);
            return false;
        }
        if (existing.contains(key)) {
            return false;
        }
        if (existing.size() == 1) {
            map.put(pattern, Set.of(existing.iterator().next(), key));
            return false;
        }
        HashSet<K> upgraded = Sets.newHashSetWithExpectedSize(existing.size() + 2);
        upgraded.addAll(existing);
        upgraded.add(key);
        map.put(pattern, upgraded);
        return true;
    }

    static <K> Map<CraftPattern<K>, Set<K>> freezeByproductMap(
            IdentityHashMap<CraftPattern<K>, Set<K>> mutable, boolean needsFreeze) {
        if (mutable.isEmpty()) return Map.of();
        if (needsFreeze) {
            mutable.replaceAll((pattern, keys) -> keys instanceof HashSet<K>
                    ? java.util.Collections.unmodifiableSet(keys)
                    : keys);
        }
        return java.util.Collections.unmodifiableMap(mutable);
    }

    /**
     * Builds one stable material-flow order that places a reusable byproduct producer before the
     * corresponding item row whenever that precedence is acyclic. Candidate byproduct precedences
     * that participate in an SCC are omitted as a group: finding a maximum acyclic subset would turn
     * this linear preprocessing step into another combinatorial problem. Omitted outputs remain in the
     * established shared pool and may still be consumed by recursive execution; the integer solver
     * simply does not claim them as guaranteed supply.
     */
    static <K> ByproductSchedule<K> build(CraftGraph<K> graph, List<K> order,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Object[] orderItems, Map<K, Integer> orderItemToId, boolean orderItemToIdPrimitive,
            List<CraftPattern<K>>[] orderPatternsById, Map<CraftPattern<K>, Set<K>> suppressed,
            long maxWork) {
        PlanningCancellation.check();
        if (!graph.hasByproducts()) return empty(order);
        int orderSize = order.size();
        boolean reuseOrderIndex = orderItemToId != null && orderPatternsById != null
                && orderPatternsById.length == orderSize
                && (orderSize == 0 || orderItems[0] == order.get(0));
        Map<K, Integer> itemIds;
        boolean itemIdsPrimitive;
        if (reuseOrderIndex) {
            itemIds = orderItemToId;
            itemIdsPrimitive = orderItemToIdPrimitive;
        } else {
            itemIds = Maps.newHashMapWithExpectedSize(orderSize);
            itemIdsPrimitive = false;
            for (int i = 0; i < orderSize; i++) {
                itemIds.put(order.get(i), i);
            }
        }

        int consCap = Math.max(16, orderSize * 2);
        int[] consIn = new int[consCap];
        int[] consOut = new int[consCap];
        int consCount = 0;

        int candCap = 16;
        @SuppressWarnings("unchecked")
        CraftPattern<K>[] candPattern = (CraftPattern<K>[]) new CraftPattern<?>[candCap];
        int[] candOutId = new int[candCap];
        int[] candBpId = new int[candCap];
        int candCount = 0;
        boolean[] hasBarrier = new boolean[orderSize];

        long work = 0L;
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            List<CraftPattern<K>> patterns = reuseOrderIndex
                    ? orderPatternsById[i]
                    : patternsByOutput.getOrDefault(order.get(i), List.of());
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                if (++work > maxWork) {
                    return empty(order);
                }
                CraftPattern<K> pattern = patterns.get(p);
                var inputs = pattern.inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    if (++work > maxWork) {
                        return empty(order);
                    }
                    int inId = lookupId(itemIds, itemIdsPrimitive, inputs.get(s).key());
                    if (inId >= 0) {
                        if (consCount == consIn.length) {
                            int newCap = consIn.length << 1;
                            consIn = Arrays.copyOf(consIn, newCap);
                            consOut = Arrays.copyOf(consOut, newCap);
                        }
                        consIn[consCount] = inId;
                        consOut[consCount] = i;
                        consCount++;
                    }
                }
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    if (++work > maxWork) {
                        return empty(order);
                    }
                    K bpKey = byproducts.get(b).key();
                    int bpId = lookupId(itemIds, itemIdsPrimitive, bpKey);
                    if (bpId < 0) continue;
                    if (bpId == i || suppressed.getOrDefault(pattern, Set.of()).contains(bpKey)) continue;
                    if (candCount == candPattern.length) {
                        int newCap = candPattern.length << 1;
                        candPattern = Arrays.copyOf(candPattern, newCap);
                        candOutId = Arrays.copyOf(candOutId, newCap);
                        candBpId = Arrays.copyOf(candBpId, newCap);
                    }
                    candPattern[candCount] = pattern;
                    candOutId[candCount] = i;
                    candBpId[candCount] = bpId;
                    candCount++;
                    hasBarrier[bpId] = true;
                }
            }
        }
        if (candCount == 0) {
            return empty(order);
        }

        // Assign stable integer node IDs: for each item in order, its barrier (if any) precedes it.
        int[] barrierNodeOf = new int[orderSize];
        int[] itemNodeOf = new int[orderSize];
        int barrierCount = 0;
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) barrierCount++;
        }
        int nodeCount = orderSize + barrierCount;
        int[] itemOfNode = new int[nodeCount];
        int[] barrierKeyOfNode = new int[nodeCount];
        int nextNode = 0;
        for (int i = 0; i < orderSize; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            if (hasBarrier[i]) {
                barrierNodeOf[i] = nextNode;
                itemOfNode[nextNode] = -1;
                barrierKeyOfNode[nextNode] = i;
                nextNode++;
            } else {
                barrierNodeOf[i] = -1;
            }
            itemNodeOf[i] = nextNode;
            itemOfNode[nextNode] = i;
            barrierKeyOfNode[nextNode] = -1;
            nextNode++;
        }

        // Count raw outgoing degree for CSR construction:
        // 1) ordinary edges item(out) -> item(in) for out != in (from consOut/consIn)
        // 2) barrier edges barrier(k) -> item(k) and barrier(k) -> item(consumer)
        // 3) candidate edges item(out) -> barrier(bp)
        int[] rawDeg = new int[nodeCount];
        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            int outItem = consOut[e];
            if (outItem != inItem) rawDeg[itemNodeOf[outItem]]++;
            if (hasBarrier[inItem]) rawDeg[barrierNodeOf[inItem]]++;
        }
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) rawDeg[barrierNodeOf[i]]++;
        }
        for (int c = 0; c < candCount; c++) {
            rawDeg[itemNodeOf[candOutId[c]]]++;
        }

        int[] rawHead = new int[nodeCount + 1];
        for (int u = 0; u < nodeCount; u++) rawHead[u + 1] = rawHead[u] + rawDeg[u];
        int totalRawEdges = rawHead[nodeCount];
        int[] writePos = Arrays.copyOf(rawHead, nodeCount);
        int[] rawTo = new int[totalRawEdges];

        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            int outItem = consOut[e];
            if (outItem != inItem) {
                int from = itemNodeOf[outItem];
                rawTo[writePos[from]++] = itemNodeOf[inItem];
            }
        }
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) {
                int bNode = barrierNodeOf[i];
                rawTo[writePos[bNode]++] = itemNodeOf[i];
            }
        }
        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            if (hasBarrier[inItem]) {
                int bNode = barrierNodeOf[inItem];
                rawTo[writePos[bNode]++] = itemNodeOf[consOut[e]];
            }
        }
        for (int c = 0; c < candCount; c++) {
            int from = itemNodeOf[candOutId[c]];
            rawTo[writePos[from]++] = barrierNodeOf[candBpId[c]];
        }

        // Deduplicate outgoing edges per vertex in-place while preserving first-seen neighbor order.
        int[] head = rawHead;
        int[] to = rawTo;
        compactOutgoingEdgesInPlace(nodeCount, head, to);

        int[] scc = PlannerGraphHelpers.tarjanScc(nodeCount, head, to);

        IdentityHashMap<CraftPattern<K>, Set<K>> reusable = new IdentityHashMap<>();
        IdentityHashMap<CraftPattern<K>, Set<K>> speculative = new IdentityHashMap<>();
        boolean reusableNeedsFreeze = false;
        boolean speculativeNeedsFreeze = false;
        boolean[] acceptedBarrier = new boolean[orderSize];
        boolean[] unsafeScc = new boolean[nodeCount];
        boolean hasUnsafe = false;
        for (int c = 0; c < candCount; c++) {
            PlanningCancellation.check();
            int outItem = candOutId[c];
            int bpItem = candBpId[c];
            int producerScc = scc[itemNodeOf[outItem]];
            if (producerScc == scc[barrierNodeOf[bpItem]]) {
                unsafeScc[producerScc] = true;
                hasUnsafe = true;
                speculativeNeedsFreeze |= addByproductKey(speculative, candPattern[c], order.get(bpItem));
                continue;
            }
            reusableNeedsFreeze |= addByproductKey(reusable, candPattern[c], order.get(bpItem));
            acceptedBarrier[bpItem] = true;
        }

        Set<K> unsafeItems = hasUnsafe ? new HashSet<>() : Set.of();
        if (hasUnsafe) {
            for (int i = 0; i < orderSize; i++) {
                if (unsafeScc[scc[itemNodeOf[i]]]) {
                    unsafeItems.add(order.get(i));
                }
            }
        }
        if (reusable.isEmpty()) {
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(),
                    freezeByproductMap(speculative, speculativeNeedsFreeze),
                    hasUnsafe ? Set.copyOf(unsafeItems) : Set.of());
        }

        // Compute indegrees on the pruned graph (dropping intra-SCC item->barrier edges and
        // all outgoing edges of unaccepted barriers).
        int[] indegree = new int[nodeCount];
        for (int u = 0; u < nodeCount; u++) {
            int bKey = barrierKeyOfNode[u];
            if (bKey >= 0 && !acceptedBarrier[bKey]) continue;
            boolean uIsItem = itemOfNode[u] >= 0;
            int uScc = scc[u];
            for (int e = head[u], end = head[u + 1]; e < end; e++) {
                int v = to[e];
                if (uIsItem && itemOfNode[v] < 0 && uScc == scc[v]) {
                    to[e] = -1;
                    continue;
                }
                indegree[v]++;
            }
        }

        // Stable Kahn topological sort using a primitive int min-heap over stable node IDs.
        int[] heap = new int[nodeCount];
        int heapSize = 0;
        for (int u = 0; u < nodeCount; u++) {
            if (indegree[u] == 0) {
                // Inserting u in strictly ascending order already satisfies the min-heap invariant.
                heap[heapSize++] = u;
            }
        }
        List<K> replayOrder = new ArrayList<>(orderSize);
        int visitedCount = 0;
        while (heapSize > 0) {
            PlanningCancellation.check();
            int u = heap[0];
            int last = heap[--heapSize];
            if (heapSize > 0) {
                int idx = 0, half = heapSize >>> 1;
                while (idx < half) {
                    int child = (idx << 1) + 1;
                    int right = child + 1;
                    if (right < heapSize && heap[right] < heap[child]) child = right;
                    if (last <= heap[child]) break;
                    heap[idx] = heap[child];
                    idx = child;
                }
                heap[idx] = last;
            }
            visitedCount++;
            int itemIdx = itemOfNode[u];
            if (itemIdx >= 0) {
                replayOrder.add(order.get(itemIdx));
            }
            int bKey = barrierKeyOfNode[u];
            if (bKey >= 0 && !acceptedBarrier[bKey]) continue;
            for (int e = head[u], end = head[u + 1]; e < end; e++) {
                int v = to[e];
                if (v >= 0 && --indegree[v] == 0) {
                    int idx = heapSize++;
                    while (idx > 0) {
                        int parent = (idx - 1) >>> 1;
                        int pv = heap[parent];
                        if (pv <= v) break;
                        heap[idx] = pv;
                        idx = parent;
                    }
                    heap[idx] = v;
                }
            }
        }

        if (visitedCount != nodeCount) {
            // Defensive fail-closed path. Normal edges are already acyclic and inter-SCC candidate
            // edges cannot form a cycle, so this should be unreachable unless graph equality changed.
            Set<K> allUnsafe = new HashSet<>(unsafeItems);
            IdentityHashMap<CraftPattern<K>, Set<K>> allSpeculative =
                    new IdentityHashMap<>();
            boolean allSpeculativeNeedsFreeze = false;
            for (int c = 0; c < candCount; c++) {
                K outKey = order.get(candOutId[c]);
                K bpKey = order.get(candBpId[c]);
                allUnsafe.add(outKey);
                allUnsafe.add(bpKey);
                allSpeculativeNeedsFreeze |= addByproductKey(allSpeculative, candPattern[c], bpKey);
            }
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(),
                    freezeByproductMap(allSpeculative, allSpeculativeNeedsFreeze),
                    Set.copyOf(allUnsafe));
        }
        return new ByproductSchedule<>(
                List.copyOf(replayOrder), freezeByproductMap(reusable, reusableNeedsFreeze),
                freezeByproductMap(speculative, speculativeNeedsFreeze),
                hasUnsafe ? Set.copyOf(unsafeItems) : Set.of());
    }

    /** Compacts and deduplicates CSR outgoing edges in-place, preserving first-seen neighbor order. */
    static int compactOutgoingEdgesInPlace(int nodeCount, int[] head, int[] to) {
        int[] stamp = new int[nodeCount];
        int uniqueEdges = 0;
        int rowStart = head[0];
        for (int u = 0; u < nodeCount; u++) {
            int rowEnd = head[u + 1];
            head[u] = uniqueEdges;
            int mark = u + 1;
            for (int e = rowStart; e < rowEnd; e++) {
                int v = to[e];
                if (stamp[v] != mark) {
                    stamp[v] = mark;
                    to[uniqueEdges++] = v;
                }
            }
            rowStart = rowEnd;
        }
        head[nodeCount] = uniqueEdges;
        return uniqueEdges;
    }
}
