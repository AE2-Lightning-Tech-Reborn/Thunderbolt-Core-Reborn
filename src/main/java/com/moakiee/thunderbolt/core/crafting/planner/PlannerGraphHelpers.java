package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Shared graph traversal, distance ranking and diagnostic operations. */
public final class PlannerGraphHelpers {
    private static final Object[] EMPTY_SHARED_INPUTS = new Object[0];

    private PlannerGraphHelpers() {}

    public static <K> Map<K, Integer> shortestInputDistances(CraftGraph<K> graph, K target) {
        Map<K, Integer> distances = new HashMap<>();
        Deque<K> queue = new ArrayDeque<>();
        distances.put(target, 0);
        queue.addLast(target);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K output = queue.removeFirst();
            int nextDistance = distances.get(output) + 1;
            List<CraftPattern<K>> routes = graph.patternsFor(output);
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                List<CraftInput<K>> inputs = routes.get(r).inputs();
                for (int i = 0, iLen = inputs.size(); i < iLen; i++) {
                    K inKey = inputs.get(i).key();
                    if (distances.putIfAbsent(inKey, nextDistance) == null) {
                        queue.addLast(inKey);
                    }
                }
            }
        }
        return Collections.unmodifiableMap(distances);
    }

    public static int compareGraded(
            java.util.NavigableMap<Integer, Long> left,
            java.util.NavigableMap<Integer, Long> right,
            boolean deepestFirst) {
        java.util.NavigableSet<Integer> tiers = new java.util.TreeSet<>(left.keySet());
        tiers.addAll(right.keySet());
        Iterable<Integer> orderedTiers = deepestFirst ? tiers.descendingSet() : tiers;
        for (int tier : orderedTiers) {
            int comparison = Long.compare(
                    left.getOrDefault(tier, 0L), right.getOrDefault(tier, 0L));
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    /** Iterative Tarjan SCC on a dense integer CSR graph; returns component ID per vertex. */
    static int[] tarjanScc(int n, int[] head, int[] to) {
        int[] index = new int[n];
        int[] low = new int[n];
        int[] scc = new int[n];
        boolean[] onStack = new boolean[n];
        int[] tarjanStack = new int[n];
        int tarjanTop = 0;
        int[] dfsNode = new int[n];
        int[] dfsEdge = new int[n];
        int nextIndex = 1;
        int nextScc = 0;

        for (int root = 0; root < n; root++) {
            if (index[root] != 0) continue;
            int sp = 0;
            dfsNode[0] = root;
            dfsEdge[0] = head[root];
            index[root] = low[root] = nextIndex++;
            tarjanStack[tarjanTop++] = root;
            onStack[root] = true;

            while (sp >= 0) {
                PlanningCancellation.check();
                int u = dfsNode[sp];
                int e = dfsEdge[sp];
                if (e < head[u + 1]) {
                    dfsEdge[sp] = e + 1;
                    int v = to[e];
                    if (index[v] == 0) {
                        index[v] = low[v] = nextIndex++;
                        tarjanStack[tarjanTop++] = v;
                        onStack[v] = true;
                        sp++;
                        dfsNode[sp] = v;
                        dfsEdge[sp] = head[v];
                    } else if (onStack[v] && index[v] < low[u]) {
                        low[u] = index[v];
                    }
                } else {
                    if (low[u] == index[u]) {
                        while (true) {
                            int w = tarjanStack[--tarjanTop];
                            onStack[w] = false;
                            scc[w] = nextScc;
                            if (w == u) break;
                        }
                        nextScc++;
                    }
                    sp--;
                    if (sp >= 0) {
                        int parent = dfsNode[sp];
                        if (low[u] < low[parent]) low[parent] = low[u];
                    }
                }
            }
        }
        return scc;
    }

    static <K> Object[] computeSharedDiagnosticInputs(List<CraftPattern<K>> ordered) {
        int routeCount = ordered.size();
        if (routeCount < 2) return EMPTY_SHARED_INPUTS;
        if (routeCount == 2) {
            var inputs0 = ordered.get(0).inputs();
            var inputs1 = ordered.get(1).inputs();
            int len0 = inputs0.size();
            int len1 = inputs1.size();
            if (len0 == 0 || len1 == 0) return EMPTY_SHARED_INPUTS;
            if (len0 <= 8 && len1 <= 8) {
                Object[] shared = null;
                int count = 0;
                for (int i = 0; i < len0; i++) {
                    CraftInput<K> in0 = inputs0.get(i);
                    if (in0.returned()) continue;
                    K key = in0.key();
                    boolean matched = false;
                    for (int j = 0; j < len1; j++) {
                        CraftInput<K> in1 = inputs1.get(j);
                        if (!in1.returned() && key.equals(in1.key())) {
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) continue;
                    boolean dup = false;
                    for (int k = 0; k < count; k++) {
                        if (shared[k].equals(key)) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        if (shared == null) shared = new Object[Math.min(len0, len1)];
                        shared[count++] = key;
                    }
                }
                if (count == 0) return EMPTY_SHARED_INPUTS;
                return count == shared.length ? shared : Arrays.copyOf(shared, count);
            }
        }
        Set<K> seen = new HashSet<>();
        Set<K> shared = null;
        for (int route = 0; route < routeCount; route++) {
            var inputs = ordered.get(route).inputs();
            int len = inputs.size();
            Set<K> local = len > 8 ? new HashSet<>() : null;
            for (int slot = 0; slot < len; slot++) {
                CraftInput<K> input = inputs.get(slot);
                if (input.returned()) continue;
                K key = input.key();
                if (shared != null && shared.contains(key)) continue;
                if (local != null) {
                    if (local.add(key) && !seen.add(key)) {
                        if (shared == null) shared = new HashSet<>();
                        shared.add(key);
                    }
                    continue;
                }
                if (seen.add(key)) continue;
                // Repeated consumed slots in one recipe count as one route.
                boolean earlier = false;
                for (int prior = 0; prior < slot; prior++) {
                    CraftInput<K> previous = inputs.get(prior);
                    if (!previous.returned() && previous.key().equals(key)) {
                        earlier = true;
                        break;
                    }
                }
                if (!earlier) {
                    if (shared == null) shared = new HashSet<>();
                    shared.add(key);
                }
            }
        }
        return shared == null ? EMPTY_SHARED_INPUTS : shared.toArray();
    }

    static <K> Map<CraftPattern<K>, Map<K, Long>> buildDirectRawConsumables(
            List<CraftPattern<K>>[] orderPatternsById,
            Map<K, Integer> orderItemToId,
            boolean primitiveIds,
            Map<K, List<CraftPattern<K>>> patternsByOutput) {
        Map<CraftPattern<K>, Map<K, Long>> rawInputs = new IdentityHashMap<>();
        if (orderPatternsById != null && orderItemToId != null) {
            List<CraftPattern<K>>[] byId = orderPatternsById;
            Map<K, Integer> idMap = orderItemToId;
            for (int i = 0, len = byId.length; i < len; i++) {
                PlanningCancellation.check();
                List<CraftPattern<K>> patterns = byId[i];
                for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                    CraftPattern<K> pattern = patterns.get(p);
                    K firstKey = null;
                    long firstAmount = 0L;
                    Map<K, Long> perFiring = null;
                    List<CraftInput<K>> inputs = pattern.inputs();
                    for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                        CraftInput<K> input = inputs.get(slot);
                        if (input.returned() || input.reusableStockSource() != null) {
                            continue;
                        }
                        K key = input.key();
                        int iid = lookupId(idMap, primitiveIds, key);
                        if (iid >= 0 && !byId[iid].isEmpty()) {
                            continue;
                        }
                        if (perFiring != null) {
                            perFiring.merge(key, input.amount(), Sat::add);
                        } else if (firstKey == null) {
                            firstKey = key;
                            firstAmount = input.amount();
                        } else if (firstKey.equals(key)) {
                            firstAmount = Sat.add(firstAmount, input.amount());
                        } else {
                            perFiring = new HashMap<>();
                            perFiring.put(firstKey, firstAmount);
                            perFiring.put(key, input.amount());
                        }
                    }
                    if (perFiring != null) {
                        rawInputs.put(pattern, Map.copyOf(perFiring));
                    } else if (firstKey != null) {
                        rawInputs.put(pattern, Map.of(firstKey, firstAmount));
                    }
                }
            }
            return rawInputs.isEmpty() ? Map.of() : Collections.unmodifiableMap(rawInputs);
        }
        for (List<CraftPattern<K>> patterns : patternsByOutput.values()) {
            PlanningCancellation.check();
            for (int p = 0; p < patterns.size(); p++) {
                CraftPattern<K> pattern = patterns.get(p);
                K firstKey = null;
                long firstAmount = 0L;
                Map<K, Long> perFiring = null;
                List<CraftInput<K>> inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    if (input.returned() || input.reusableStockSource() != null
                            || !patternsByOutput.getOrDefault(input.key(), List.of()).isEmpty()) {
                        continue;
                    }
                    if (perFiring != null) {
                        perFiring.merge(input.key(), input.amount(), Sat::add);
                    } else if (firstKey == null) {
                        firstKey = input.key();
                        firstAmount = input.amount();
                    } else if (firstKey.equals(input.key())) {
                        firstAmount = Sat.add(firstAmount, input.amount());
                    } else {
                        perFiring = new HashMap<>();
                        perFiring.put(firstKey, firstAmount);
                        perFiring.put(input.key(), input.amount());
                    }
                }
                if (perFiring != null) {
                    rawInputs.put(pattern, Map.copyOf(perFiring));
                } else if (firstKey != null) {
                    rawInputs.put(pattern, Map.of(firstKey, firstAmount));
                }
            }
        }
        return rawInputs.isEmpty() ? Map.of() : Collections.unmodifiableMap(rawInputs);
    }

    private static <K> int lookupId(Map<K, Integer> map, boolean primitive, Object key) {
        if (primitive) return PrimitiveMapOps.getKeyId(map, key);
        Integer id = map.get(key);
        return id == null ? -1 : id.intValue();
    }
}
