package com.moakiee.thunderbolt.core.crafting.planner;
import java.math.BigInteger;

import com.google.common.collect.Maps;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Integer view of the reachable graph, built once per request. */
final class ConsumptionIndex<K> {
    /** Read-only consumer adjacency in original pattern order, independent of stock and amount. */
    record Topology(int[] patterns, int[] consumerStart, int[] consumer, int[] consumerMeta) {}

    /** 4-bit pattern-shape code in bits 28..31 of {@link Topology#consumerMeta}; output key id in bits 0..27. */
    private static final int CONSUMER_META_MIN_EDGES = 4_096;
    static final int META_OUT_MASK = 0x0FFFFFFF;
    static final int META_SHIFT = 28;
    static final int META_GENERAL = 0;
    static final int META_TAG = 1;
    static final int META_1IN_1OUT = 2;
    static final int META_1IN_AMT1 = 3;
    static final int META_MULTI_1OUT = 4;
    static final int META_ORDINARY = 5;

    private static final int LINEAR_SLOT_LIMIT = 32;
    private static final int[] EMPTY_INT = new int[0];
    final List<K> keys;
    final Map<K, Integer> ids;
    final boolean primitiveIds;
    final ArrayList<CraftPattern<K>> patterns;
    private Map<K, Map<CraftPattern<K>, Integer>> widePatternIds;
    boolean choices;
    // Counts distinct producer choices after filtering and deduplication for all quantity probes.
    int choiceCount;
    int[] out;
    int[] executionCost;
    double[] outAmount;
    boolean[] stateful;
    /** Inputs that must be present to fire: all but host-owned reusable stock. */
    int[] needStart, needKey;
    /** Consumed (non-returned) inputs, merged per key. */
    int[] useStart, useKey;
    double[] useAmount;
    /** Consumed amount of the pattern's own output key (null when no self-consuming patterns exist). */
    double[] selfUseAmount;
    /** Patterns with no consumed inputs other than their own output key. */
    int[] zeroExternalUsePatterns;
    /** Byproducts other than the output key. */
    int[] sideStart, sideKey;
    int[] producerStart, producer;
    private boolean producersInOrder;
    final boolean primaryOnly;
    private Topology fullTopology;

        private BigInteger potentialScale;

        BigInteger potentialScale() {
            if (potentialScale != null) return potentialScale;
            var scale = BigInteger.ONE;
            for (var pattern : patterns) {
                PlanningCancellation.check();
                var output = pattern.exactOutputAmount();
                scale = scale.divide(scale.gcd(output)).multiply(output);
                // This is a certificate proposal, not an admission or numeric domain limit.
                // Large denominators retain the existing floating bounds and optional search.
                if (scale.bitLength() > 20) { scale = BigInteger.ONE; break; }
            }
            potentialScale = scale;
            return scale;
        }

    private ConsumptionIndex(int keys, int patterns, PrimaryInputIndex<K> sharedKeys, boolean primaryOnly) {
        this.primaryOnly = primaryOnly;
        this.keys = sharedKeys != null ? sharedKeys.keys
                : keys == 0 ? new ArrayList<>() : new ArrayList<>(keys);
        if (sharedKeys != null) {
            this.ids = sharedKeys.keyIds;
            this.primitiveIds = sharedKeys.primitiveKeyIds;
        } else if (keys > PrimitiveMapOps.LARGE_THRESHOLD) {
            this.ids = PrimitiveMapOps.newKeyIdMap(keys);
            this.primitiveIds = true;
        } else {
            this.ids = keys == 0 ? new HashMap<>() : com.google.common.collect.Maps.newHashMapWithExpectedSize(keys);
            this.primitiveIds = false;
        }
        this.patterns = patterns == 0 ? new ArrayList<>() : new ArrayList<>(patterns);
    }

    Topology fullTopology() {
        if (fullTopology != null) return fullTopology;
        PlanningCancellation.check();
        int[] all = producer;
        if (!producersInOrder) {
            all = new int[patterns.size()];
            for (int p = 0; p < all.length; p++) {
                if ((p & 4095) == 0) PlanningCancellation.check();
                all[p] = p;
            }
        }
        fullTopology = buildTopology(all, true);
        return fullTopology;
    }

    /** Subset consumers refer to positions in the supplied array, never global recipe IDs. */
    Topology topologyFor(int[] selected) {
        return fullTopology != null && selected == fullTopology.patterns()
                ? fullTopology : buildTopology(selected, false);
    }

    boolean isFull(Topology topology) {
        return topology == fullTopology;
    }

    private Topology buildTopology(int[] selected, boolean full) {
        int n = keys.size(), m = selected.length;
        int[] head = new int[n + 1];
        for (int pos = 0; pos < m; pos++) {
            if ((pos & 4095) == 0) PlanningCancellation.check();
            int p = selected[pos];
            for (int j = needStart[p]; j < needStart[p + 1]; j++) head[needKey[j] + 1]++;
        }
        for (int k = 0; k < n; k++) head[k + 1] += head[k];
        int[] consumer = new int[head[n]];
        int[] consumerMeta = full && !primaryOnly && head[n] >= CONSUMER_META_MIN_EDGES && n <= META_OUT_MASK
                ? new int[head[n]] : null;
        int[] fill = Arrays.copyOf(head, n);
        double[] selfArr = selfUseAmount;
        for (int pos = 0; pos < m; pos++) {
            if ((pos & 4095) == 0) PlanningCancellation.check();
            int p = selected[pos];
            int ns = needStart[p], ne = needStart[p + 1];
            int meta = 0;
            if (consumerMeta != null) {
                int o = out[p];
                int ec = executionCost[p];
                boolean noSelf = selfArr == null || selfArr[p] == 0.0;
                int us = useStart[p], ue = useStart[p + 1];
                int kind;
                if (ec == 0 && ne - ns == 1 && ue - us == 1 && useKey[us] == needKey[ns] && noSelf) {
                    kind = META_TAG;
                } else if (ec == 1 && noSelf) {
                    if (ne - ns == 1 && ue - us == 1 && useKey[us] == needKey[ns] && useAmount[us] == 1.0) {
                        kind = outAmount[p] == 1.0 ? META_1IN_1OUT : META_1IN_AMT1;
                    } else if (!stateful[p] && outAmount[p] == 1.0 && ue > us) {
                        kind = META_MULTI_1OUT;
                    } else {
                        kind = META_ORDINARY;
                    }
                } else {
                    kind = META_GENERAL;
                }
                meta = o | (kind << META_SHIFT);
            }
            for (int j = ns; j < ne; j++) {
                int edge = fill[needKey[j]]++;
                consumer[edge] = pos;
                if (consumerMeta != null) consumerMeta[edge] = meta;
            }
        }
        PlanningCancellation.check();
        return new Topology(selected, head, consumer, consumerMeta);
    }

    int keyId(K key) {
        if (primitiveIds) return PrimitiveMapOps.getKeyId(ids, key);
        Integer id = ids.get(key);
        return id == null ? -1 : id.intValue();
    }

    int patternId(CraftPattern<K> pattern) {
        int key = keyId(pattern.output());
        if (key < 0) return -1;
        int start = producerStart[key], end = producerStart[key + 1];
        if (end - start > LINEAR_SLOT_LIMIT) {
            // Most producers never occur in a witness. Index only queried wide outputs.
            if (widePatternIds == null) widePatternIds = new HashMap<>();
            var ids = widePatternIds.get(pattern.output());
            if (ids == null) {
                ids = PrimitiveMapOps.newPatternIdMap(end - start);
                for (int j = start; j < end; j++) {
                    if ((j & 1023) == 0) PlanningCancellation.check();
                    int id = producer[j];
                    PrimitiveMapOps.putPatternId(ids, patterns.get(id), id);
                }
                widePatternIds.put(pattern.output(), ids);
            }
            return PrimitiveMapOps.getPatternId(ids, pattern);
        }
        for (int j = start; j < end; j++) {
            int id = producer[j];
            if (patterns.get(id) == pattern) return id;
        }
        return -1;
    }

    private int id(K key) {
        if (primitiveIds) {
            int next = keys.size();
            int id = PrimitiveMapOps.putKeyIdIfAbsent(ids, key, next);
            if (id < 0) {
                keys.add(key);
                return next;
            }
            return id;
        }
        Integer id = ids.get(key);
        if (id == null) {
            int next = keys.size();
            ids.put(key, next);
            keys.add(key);
            return next;
        }
        return id.intValue();
    }

    static <K> ConsumptionIndex<K> build(CraftGraph<K> graph, K target) {
        return build(graph, target, 0, 0, 0, 0);
    }

    static <K> ConsumptionIndex<K> build(CraftGraph<K> graph, K target,
            int keysHint, int patternsHint, int inputsHint, int sidesHint) {
        return build(graph, target, keysHint, patternsHint, inputsHint, sidesHint, false);
    }
    static <K> ConsumptionIndex<K> build(CraftGraph<K> graph, K target,
            int keysHint, int patternsHint, int inputsHint, int sidesHint, boolean primary) {
        return build(graph, target, keysHint, patternsHint, inputsHint, sidesHint, primary, null);
    }

    static <K> ConsumptionIndex<K> build(CraftGraph<K> graph, K target,
            int keysHint, int patternsHint, int inputsHint, int sidesHint, boolean primary,
            PrimaryInputIndex<K> entry) {
        var builder = new IndexBuilder<>(entry, primary, keysHint, patternsHint, inputsHint, sidesHint);
        return builder.scan(graph, target) ? builder.finish() : null;
    }

    private void finishProducers() {
        int n = keys.size();
        producerStart = new int[n + 1];
        // Side outputs can number keys ahead of their primary BFS visit. Otherwise the
        // producer table is also the full propagation order, including after deduplication.
        producersInOrder = true;
        int previous = -1;
        for (int key : out) {
            producerStart[key + 1]++;
            if (key < previous) producersInOrder = false;
            previous = key;
        }
        for (int k = 0; k < n; k++) {
            if (producerStart[k + 1] > 1) choiceCount++;
            producerStart[k + 1] += producerStart[k];
        }
        producer = new int[out.length];
        if (producersInOrder) {
            for (int p = 0; p < out.length; p++) producer[p] = p;
            return;
        }
        int[] fill = Arrays.copyOf(producerStart, n);
        for (int p = 0; p < out.length; p++) producer[fill[out[p]]++] = p;
    }

    private void finishSelfAndZeroUse() {
        int m = out.length;
        double[] selfArr = null;
        var zeroExt = new IntBuf();
        for (int p = 0; p < m; p++) {
            int from = useStart[p], end = useStart[p + 1];
            int o = out[p];
            double selfAmt = 0.0;
            for (int j = from; j < end; j++) {
                if (useKey[j] == o) {
                    selfAmt = useAmount[j];
                    break;
                }
            }
            if (selfAmt > 0.0) {
                if (selfArr == null) selfArr = new double[m];
                selfArr[p] = selfAmt;
            }
            if ((end - from) - (selfAmt > 0.0 ? 1 : 0) == 0) zeroExt.add(p);
        }
        this.selfUseAmount = selfArr;
        this.zeroExternalUsePatterns = zeroExt.toArray();
    }

    private static final class IndexBuilder<K> {
        private final ConsumptionIndex<K> index;
        private final PrimaryInputIndex<K> entry;
        private final boolean primary;
        private final boolean sharedKeys;
        private final boolean ordinaryInputs;
        private final IntBuf pending;
        private final BitSet enqueued;
        private final int[] entryToIndex;
        private final IntBuf outs, executionCosts, needStart, needKey, useStart, useKey, sideStart, sideKey;
        private final DoubleBuf outAmounts, useAmount;
        private final BoolBuf states;
        private long[] slotTotals = new long[4];
        private int[] sideStamp;
        private int sideEpoch;

        IndexBuilder(PrimaryInputIndex<K> entry, boolean primary, int keys, int patterns, int inputs, int sides) {
            this.entry = entry;
            this.primary = primary;
            // Full pricing indexes each side key before the inputs. Primary-only skips whole
            // stateful routes. Either can change key numbering relative to the admission BFS.
            sharedKeys = entry != null && (primary ? !entry.hasStatefulInputs : sides == 0);
            ordinaryInputs = primary || (entry != null && !entry.hasStatefulInputs);
            int keyCap = !sharedKeys && sides > 0
                    ? keys + Math.min(sides, Math.max(64, keys))
                    : keys;
            index = new ConsumptionIndex<>(keyCap, patterns, sharedKeys ? entry : null, primary);
            pending = sharedKeys ? null : new IntBuf(keys);
            enqueued = sharedKeys || entry != null ? null : new BitSet(keys);
            entryToIndex = entry != null && !sharedKeys ? new int[entry.keys.size()] : null;
            outs = new IntBuf(patterns);
            executionCosts = new IntBuf(patterns);
            outAmounts = new DoubleBuf(patterns);
            states = new BoolBuf(patterns);
            useStart = new IntBuf(patterns + 1);
            useKey = new IntBuf(inputs);
            useAmount = new DoubleBuf(inputs);
            needStart = ordinaryInputs ? useStart : new IntBuf(patterns + 1);
            needKey = ordinaryInputs ? useKey : new IntBuf(inputs);
            sideStart = primary ? null : new IntBuf(patterns + 1);
            sideKey = primary ? null : new IntBuf(sides);
            useStart.add(0);
            if (!ordinaryInputs) needStart.add(0);
            if (sideStart != null) sideStart.add(0);
        }

        boolean scan(CraftGraph<K> graph, K target) {
            Map<Integer, IdentityHashMap<CraftPattern<K>, Boolean>> scratch = null;
            if (!sharedKeys) {
                int targetId = index.id(target);
                if (entry == null) enqueued.set(targetId);
                else entryToIndex[0] = targetId + 1;
                pending.add(0);
            }
            for (int cursor = 0; cursor < (sharedKeys ? entry.keys.size() : pending.size); cursor++) {
                if ((cursor & 255) == 0) PlanningCancellation.check();
                int position = sharedKeys ? cursor : pending.data[cursor];
                int keyId = entryToIndex == null ? position : entryToIndex[position] - 1;
                var routes = graph.patternsFor(index.keys.get(keyId));
                index.choices |= routes.size() > 1;
                int firstPosition = entry == null ? 0 : entry.patternStarts[position];
                int firstId = index.patterns.size();
                // Each output is visited once. Deduplicate in its contiguous range, using
                // size-bucketed scratch for wide tags so clearing stays linear in route count.
                IdentityHashMap<CraftPattern<K>, Boolean> wide = null;
                if (routes.size() > ConsumptionIndex.LINEAR_SLOT_LIMIT) {
                    if (scratch == null) scratch = new HashMap<>();
                    wide = scratch.computeIfAbsent(Integer.numberOfLeadingZeros(routes.size()),
                            ignored -> new IdentityHashMap<>(routes.size()));
                    wide.clear();
                }
                for (int route = 0; route < routes.size(); route++) {
                    if ((route & 1023) == 1023) PlanningCancellation.check();
                    var pattern = routes.get(route);
                    if (primary && pattern.hasStatefulInputs()) continue;
                    if (wide == null ? registered(pattern, firstId) : wide.put(pattern, Boolean.TRUE) != null) continue;
                    if (!append(pattern, keyId, firstPosition + route)) return false;
                }
            }
            return true;
        }

        private boolean registered(CraftPattern<K> pattern, int firstId) {
            for (int id = firstId; id < index.patterns.size(); id++)
                if (index.patterns.get(id) == pattern) return true;
            return false;
        }

        private boolean append(CraftPattern<K> pattern, int keyId, int routePosition) {
            long produced = pattern.outputAmount();
            if (produced >= Sat.SAT) return false;
            produced = appendSides(pattern, keyId, produced);
            if (produced < 0 || !appendInputs(pattern, routePosition)) return false;
            index.patterns.add(pattern);
            outs.add(keyId);
            executionCosts.add(pattern.executionCost());
            outAmounts.add(produced);
            states.add(pattern.hasStatefulInputs());
            if (!ordinaryInputs) needStart.add(needKey.size);
            useStart.add(useKey.size);
            if (sideStart != null) sideStart.add(sideKey.size);
            return true;
        }

        private long appendSides(CraftPattern<K> pattern, int keyId, long produced) {
            var byproducts = pattern.byproducts();
            int bLen = byproducts.size();
            if (bLen == 0) return produced;
            if (primary) {
                for (int slot = 0; slot < bLen; slot++) {
                    if ((slot & 255) == 255) PlanningCancellation.check();
                    if (byproducts.get(slot).amount() >= Sat.SAT) return -1;
                }
                return produced;
            }
            int from = sideKey.size;
            boolean stamped = bLen > ConsumptionIndex.LINEAR_SLOT_LIMIT;
            int epoch = 0;
            if (stamped) {
                if (++sideEpoch == 0) {
                    if (sideStamp != null) Arrays.fill(sideStamp, 0);
                    sideEpoch = 1;
                }
                epoch = sideEpoch;
            }
            for (int slot = 0; slot < bLen; slot++) {
                if ((slot & 255) == 255) PlanningCancellation.check();
                var side = byproducts.get(slot);
                long value = side.amount();
                if (value >= Sat.SAT) return -1;
                int sideId = index.id(side.key());
                if (sideId == keyId) {
                    produced = Sat.add(produced, value);
                } else if (stamped) {
                    if (sideStamp == null || sideId >= sideStamp.length) {
                        int cap = Math.max(sideId + 1, Math.max(64, index.keys.size() * 2));
                        sideStamp = sideStamp == null ? new int[cap] : Arrays.copyOf(sideStamp, cap);
                    }
                    if (sideStamp[sideId] != epoch) {
                        sideStamp[sideId] = epoch;
                        sideKey.add(sideId);
                    }
                } else if (sideKey.indexOf(sideId, from) < 0) {
                    sideKey.add(sideId);
                }
            }
            return produced;
        }

        private boolean appendInputs(CraftPattern<K> pattern, int routePosition) {
            var inputs = pattern.inputs();
            int start = entry == null ? 0 : entry.inputStarts[routePosition];
            int needFrom = needKey.size, useFrom = useKey.size;
            // Only duplicate slots of this recipe need an exact running sum. Widen
            // each distinct input once, after saturation, directly into the price table.
            if (inputs.size() > slotTotals.length)
                slotTotals = new long[Math.max(inputs.size(), slotTotals.length * 2)];
            boolean wide = inputs.size() > ConsumptionIndex.LINEAR_SLOT_LIMIT;
            var wideNeed = wide && !ordinaryInputs ? new HashSet<Integer>() : null;
            var wideUse = wide ? new HashMap<Integer, Integer>() : null;
            for (int slot = 0; slot < inputs.size(); slot++) {
                if ((slot & 255) == 255) PlanningCancellation.check();
                var input = inputs.get(slot);
                long value = input.amount();
                if (value >= Sat.SAT) return false;
                int inputId = inputId(input, start + slot);
                if (!ordinaryInputs && input.reusableStockSource() == null
                        && (wideNeed == null ? needKey.indexOf(inputId, needFrom) < 0 : wideNeed.add(inputId)))
                    needKey.add(inputId);
                // CraftPattern includes consumed-container remainders in the side outputs.
                if (ordinaryInputs || !input.returned()) appendUse(inputId, value, useFrom, wideUse);
            }
            for (int i = 0; i < useKey.size - useFrom; i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                useAmount.add(slotTotals[i]);
            }
            return true;
        }

        private int inputId(CraftInput<K> input, int slot) {
            if (entry != null) {
                int rawId = entry.inputKeys[slot];
                if (sharedKeys) return rawId;
                int id = entryToIndex[rawId];
                if (id != 0) return id - 1;
                id = index.id(entry.keys.get(rawId));
                entryToIndex[rawId] = id + 1;
                pending.add(rawId);
                return id;
            }
            int id = index.id(input.key());
            if (!enqueued.get(id)) {
                enqueued.set(id);
                pending.add(id);
            }
            return id;
        }

        private void appendUse(int id, long value, int from, HashMap<Integer, Integer> wide) {
            int at = wide == null ? useKey.indexOf(id, from) : wide.getOrDefault(id, -1);
            if (at >= 0) {
                slotTotals[at - from] = Sat.add(slotTotals[at - from], value);
            } else {
                if (wide != null) wide.put(id, useKey.size);
                slotTotals[useKey.size - from] = value;
                useKey.add(id);
            }
        }

        ConsumptionIndex<K> finish() {
            index.out = outs.toArray();
            index.executionCost = executionCosts.toArray();
            index.outAmount = outAmounts.toArray();
            index.stateful = states.toArray();
            index.useStart = useStart.toArray();
            index.useKey = useKey.toArray();
            index.useAmount = useAmount.toArray();
            index.needStart = ordinaryInputs ? index.useStart : needStart.toArray();
            index.needKey = ordinaryInputs ? index.useKey : needKey.toArray();
            index.sideStart = sideStart == null ? null : sideStart.toArray();
            index.sideKey = sideKey == null ? EMPTY_INT : sideKey.toArray();
            index.finishProducers();
            index.finishSelfAndZeroUse();
            return index;
        }
    }

    static final class IntBuf {
        int[] data;
        int size;

        IntBuf() { this(16); }
        IntBuf(int capacity) { data = new int[Math.max(16, capacity)]; }

        void add(int value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        int indexOf(int value, int from) {
            for (int i = from; i < size; i++) if (data[i] == value) return i;
            return -1;
        }

        int[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    private static final class BoolBuf {
        boolean[] data;
        int size;

        BoolBuf(int capacity) { data = new boolean[Math.max(16, capacity)]; }

        void add(boolean value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        boolean[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    private static final class DoubleBuf {
        double[] data;
        int size;

        DoubleBuf(int capacity) { data = new double[Math.max(16, capacity)]; }

        void add(double value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        double[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }
}
