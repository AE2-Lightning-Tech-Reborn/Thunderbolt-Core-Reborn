package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compiles conservative material equivalence for one frozen graph, dependency order and selected
 * producer table. Direct inventory and possible surplus keep an intermediate's concrete identity.
 *
 * <p>Ids are local to one build and cannot be compared across stock or producer projections. The
 * returned table is immutable and keyed by pattern identity; no graph or mutable request state is
 * retained. It supports local pruning in the planner's bounded long arithmetic only and must never
 * replace the selected producer table: distinct exact amounts can share the same bounded amount,
 * and exact continuation still needs every original producer. Cancellation checks run before the
 * completed table is published by the caller.
 */
final class MaterialFootprintIndex {
    private MaterialFootprintIndex() {
    }

    /**
     * Gives simple deterministic recipe trees a canonical material-transformation id. Intermediate
     * item names disappear from the shape, so {@code E→C→A1} and {@code E→D→A2} receive the same id,
     * while exact batch sizes and branching structure remain part of it.
     *
     * <p>This is deliberately a proof, not a heuristic. A craftable intermediate with direct stock or
     * possible dynamic pool credit keeps its own identity, and patterns with returned inputs,
     * remainders, reusable hosts or byproducts are left unclassified. Those routes still search
     * normally; only a pair with identical classified ids may skip a repeated failed expansion.
     */
    static <K> Map<CraftPattern<K>, Integer> build(
            CraftGraph<K> graph, List<K> order,
            Map<K, List<CraftPattern<K>>> patternsByOutput) {
        Map<CraftPattern<K>, Integer> footprints = new IdentityHashMap<>();
        Set<K> dynamicPoolKeys = new HashSet<>();
        int metadataWork = 0;
        for (Map.Entry<K, List<CraftPattern<K>>> entry : patternsByOutput.entrySet()) {
            PlanningCancellation.check();
            var routes = entry.getValue();
            for (int p = 0; p < routes.size(); p++) {
                CraftPattern<K> pattern = routes.get(p);
                if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                if (pattern.outputAmount() > 1) {
                    dynamicPoolKeys.add(pattern.output());
                }
                var byproducts = pattern.byproducts();
                for (int slot = 0; slot < byproducts.size(); slot++) {
                    CraftOutput<K> output = byproducts.get(slot);
                    if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                    dynamicPoolKeys.add(output.key());
                }
                var inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                    if (input.returned() || input.remainder() != null
                            || input.reusableStockSource() != null) {
                        dynamicPoolKeys.add(input.key());
                        if (input.remainder() != null) {
                            dynamicPoolKeys.add(input.remainder());
                        }
                    }
                }
            }
        }

        FootprintInterner interner = new FootprintInterner(order.size() * 2);
        int[] scratchIds = new int[8];
        long[] scratchAmounts = new long[8];
        Map<K, Integer> footprintByKey = Maps.newHashMapWithExpectedSize(order.size());
        int patternsVisited = 0;
        for (int i = order.size() - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(key, List.of());
            if (patterns.isEmpty()) {
                footprintByKey.put(key, interner.intern(new MaterialLeaf(key)));
                continue;
            }

            Integer common = null;
            boolean allEquivalent = true;
            for (int p = 0; p < patterns.size(); p++) {
                CraftPattern<K> pattern = patterns.get(p);
                if ((++patternsVisited & 255) == 0) PlanningCancellation.check();
                Integer footprint = materialFootprint(pattern, footprintByKey, interner, scratchIds, scratchAmounts);
                if (footprint != null) {
                    footprints.put(pattern, footprint);
                }
                if (footprint == null) {
                    allEquivalent = false;
                } else if (common == null) {
                    common = footprint;
                } else if (!common.equals(footprint)) {
                    allEquivalent = false;
                }
            }

            // Direct stock and dynamic surplus/byproduct credit belong to this concrete intermediate,
            // not merely to its production tree. Keep its identity when it is used by a parent.
            if (graph.stock(key) > 0 || dynamicPoolKeys.contains(key)
                    || !allEquivalent || common == null) {
                footprintByKey.put(key, interner.intern(new MaterialLeaf(key)));
            } else {
                footprintByKey.put(key, common);
            }
        }
        PlanningCancellation.check();
        return java.util.Collections.unmodifiableMap(footprints);
    }

    /**
     * Indexed build over a prepared orientation whose {@code order} keys are unique and mapped to
     * dense ids {@code 0..order.size()-1}. Avoids {@code MaterialLeaf} interning, per-key HashMap
     * nodes, and IdentityHashMap resizes while preserving identical equivalence classes and
     * cancellation checkpoints.
     */
    static <K> Map<CraftPattern<K>, Integer> build(
            CraftGraph<K> graph,
            List<K> order,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<K, Integer> itemToId,
            List<CraftPattern<K>>[] patternsById,
            int patternCount) {
        int n = order.size();
        if (itemToId == null || patternsById == null || patternsById.length != n
                || itemToId.size() != n || patternsByOutput.size() > n) {
            return build(graph, order, patternsByOutput);
        }
        boolean[] dynamicPoolById = new boolean[n];
        boolean primitiveIds = n > PrimitiveMapOps.LARGE_THRESHOLD && PrimitiveMapOps.isPrimitiveKeyIdMap(itemToId);
        int metadataWork = 0;
        int singleCandidates = 0;
        int multiCandidates = 0;
        int totalPatterns = 0;
        for (int i = 0; i < n; i++) {
            List<CraftPattern<K>> routes = patternsById[i];
            int routeCount = routes.size();
            if (routeCount == 0) continue;
            PlanningCancellation.check();
            totalPatterns += routeCount;
            for (int p = 0; p < routeCount; p++) {
                CraftPattern<K> pattern = routes.get(p);
                if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                if (pattern.outputAmount() > 1) {
                    dynamicPoolById[i] = true;
                }
                var byproducts = pattern.byproducts();
                int bpLen = byproducts.size();
                for (int slot = 0; slot < bpLen; slot++) {
                    CraftOutput<K> output = byproducts.get(slot);
                    if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                    int bpId = lookupId(itemToId, primitiveIds, output.key());
                    if (bpId >= 0) {
                        dynamicPoolById[bpId] = true;
                    }
                }
                var inputs = pattern.inputs();
                int inLen = inputs.size();
                boolean stateful = false;
                for (int slot = 0; slot < inLen; slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    if ((++metadataWork & 255) == 0) PlanningCancellation.check();
                    if (input.returned() || input.remainder() != null
                            || input.reusableStockSource() != null) {
                        stateful = true;
                        int inId = lookupId(itemToId, primitiveIds, input.key());
                        if (inId >= 0) {
                            dynamicPoolById[inId] = true;
                        }
                        if (input.remainder() != null) {
                            int remId = lookupId(itemToId, primitiveIds, input.remainder());
                            if (remId >= 0) {
                                dynamicPoolById[remId] = true;
                            }
                        }
                    }
                }
                if (!stateful && bpLen == 0) {
                    if (inLen == 1) singleCandidates++;
                    else multiCandidates++;
                }
            }
        }

        int expectedPatterns = Math.max(patternCount, totalPatterns);
        boolean primitiveFootprints = expectedPatterns > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<CraftPattern<K>, Integer> footprints = primitiveFootprints
                ? PrimitiveMapOps.newFootprintMap(expectedPatterns)
                : (expectedPatterns > 0 ? new IdentityHashMap<>(expectedPatterns) : new IdentityHashMap<>(16));
        FootprintInterner interner = new FootprintInterner(multiCandidates, singleCandidates);
        int[] scratchIds = new int[8];
        long[] scratchAmounts = new long[8];
        int[] footprintById = new int[n];
        int patternsVisited = 0;
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            List<CraftPattern<K>> patterns = patternsById[i];
            int pLen = patterns.size();
            if (pLen == 0) {
                // Every key in order is distinct, so each concrete leaf gets a fresh unique id
                // without allocating or hashing a MaterialLeaf wrapper.
                footprintById[i] = interner.allocateLeafId();
                continue;
            }

            int common = 0;
            boolean allEquivalent = true;
            for (int p = 0; p < pLen; p++) {
                CraftPattern<K> pattern = patterns.get(p);
                if ((++patternsVisited & 255) == 0) PlanningCancellation.check();
                int fp = materialFootprint(
                        pattern, itemToId, primitiveIds, footprintById, interner, scratchIds, scratchAmounts);
                if (fp != 0) {
                    if (primitiveFootprints) PrimitiveMapOps.putPatternId(footprints, pattern, fp);
                    else footprints.put(pattern, fp);
                    if (common == 0) {
                        common = fp;
                    } else if (common != fp) {
                        allEquivalent = false;
                    }
                } else {
                    allEquivalent = false;
                }
            }

            if (graph.stock(key) > 0 || dynamicPoolById[i] || !allEquivalent || common == 0) {
                footprintById[i] = interner.allocateLeafId();
            } else {
                footprintById[i] = common;
            }
        }
        PlanningCancellation.check();
        return primitiveFootprints
                ? PrimitiveMapOps.unmodifiableFootprintMap(footprints)
                : java.util.Collections.unmodifiableMap(footprints);
    }

    private static <K> int lookupId(Map<K, Integer> itemToId, boolean primitiveIds, K key) {
        if (primitiveIds) {
            return PrimitiveMapOps.getKeyId(itemToId, key);
        }
        Integer id = itemToId.get(key);
        return id == null ? -1 : id.intValue();
    }

    private static final int[] EMPTY_INTS = new int[0];
    private static final long[] EMPTY_LONGS = new long[0];

    private static <K> int materialFootprint(
            CraftPattern<K> pattern,
            Map<K, Integer> itemToId,
            boolean primitiveIds,
            int[] footprintById,
            FootprintInterner interner, int[] scratchIds, long[] scratchAmounts) {
        if (!pattern.byproducts().isEmpty()) {
            return 0;
        }
        var inputs = pattern.inputs();
        int inputCount = inputs.size();
        if (inputCount == 1) {
            CraftInput<K> input = inputs.get(0);
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) return 0;
            int id = lookupId(itemToId, primitiveIds, input.key());
            int fp = id < 0 ? 0 : footprintById[id];
            if (fp == 0) return 0;
            return interner.internSingleInt(pattern.outputAmount(), fp, input.amount());
        }
        if (inputCount <= scratchIds.length) {
            return narrowMaterialFootprintIndexedInt(
                    pattern, inputs, inputCount, itemToId, primitiveIds, footprintById, interner, scratchIds, scratchAmounts);
        }
        return wideMaterialFootprintIndexedInt(pattern, inputs, itemToId, primitiveIds, footprintById, interner);
    }

    private static <K> int narrowMaterialFootprintIndexedInt(
            CraftPattern<K> pattern,
            List<CraftInput<K>> inputs,
            int inputCount,
            Map<K, Integer> itemToId,
            boolean primitiveIds,
            int[] footprintById,
            FootprintInterner interner, int[] scratchIds, long[] scratchAmounts) {
        int size = 0;
        for (int slot = 0; slot < inputCount; slot++) {
            CraftInput<K> input = inputs.get(slot);
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) return 0;
            int id = lookupId(itemToId, primitiveIds, input.key());
            int fp = id < 0 ? 0 : footprintById[id];
            if (fp == 0) return 0;
            int at = 0;
            while (at < size && scratchIds[at] < fp) at++;
            if (at < size && scratchIds[at] == fp) {
                if (Long.MAX_VALUE - scratchAmounts[at] < input.amount()) return 0;
                scratchAmounts[at] += input.amount();
            } else {
                System.arraycopy(scratchIds, at, scratchIds, at + 1, size - at);
                System.arraycopy(scratchAmounts, at, scratchAmounts, at + 1, size - at);
                scratchIds[at] = fp;
                scratchAmounts[at] = input.amount();
                size++;
            }
        }
        if (size == 1) {
            return interner.internSingleInt(pattern.outputAmount(), scratchIds[0], scratchAmounts[0]);
        }
        if (size == 0) {
            return interner.internInt(new MaterialRecipe(pattern.outputAmount(), EMPTY_INTS, EMPTY_LONGS));
        }
        return interner.internInt(new MaterialRecipe(pattern.outputAmount(),
                Arrays.copyOf(scratchIds, size), Arrays.copyOf(scratchAmounts, size)));
    }

    private static <K> int wideMaterialFootprintIndexedInt(
            CraftPattern<K> pattern,
            List<CraftInput<K>> inputs,
            Map<K, Integer> itemToId,
            boolean primitiveIds,
            int[] footprintById,
            FootprintInterner interner) {
        Map<Integer, Long> amounts = new HashMap<>();
        int inputIndex = 0;
        for (int slot = 0, inputCount = inputs.size(); slot < inputCount; slot++) {
            CraftInput<K> input = inputs.get(slot);
            if ((++inputIndex & 255) == 0) PlanningCancellation.check();
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) {
                return 0;
            }
            int id = lookupId(itemToId, primitiveIds, input.key());
            int fp = id < 0 ? 0 : footprintById[id];
            if (fp == 0) {
                return 0;
            }
            Integer fpBoxed = Integer.valueOf(fp);
            long previous = amounts.getOrDefault(fpBoxed, 0L);
            if (Long.MAX_VALUE - previous < input.amount()) {
                return 0;
            }
            amounts.put(fpBoxed, previous + input.amount());
        }
        if (amounts.size() == 1) {
            Map.Entry<Integer, Long> only = amounts.entrySet().iterator().next();
            return interner.internSingleInt(pattern.outputAmount(), only.getKey().intValue(), only.getValue().longValue());
        }
        return internWideMulti(pattern.outputAmount(), amounts, inputIndex, interner).intValue();
    }

    private static <K> Integer materialFootprint(
            CraftPattern<K> pattern,
            Map<K, Integer> footprintByKey,
            FootprintInterner interner, int[] scratchIds, long[] scratchAmounts) {
        if (!pattern.byproducts().isEmpty()) {
            return null;
        }
        var inputs = pattern.inputs();
        int inputCount = inputs.size();
        if (inputCount == 1) {
            CraftInput<K> input = inputs.get(0);
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) return null;
            Integer footprint = footprintByKey.get(input.key());
            if (footprint == null) return null;
            return interner.internSingle(pattern.outputAmount(), footprint.intValue(), input.amount());
        }
        if (inputCount <= scratchIds.length) {
            return narrowMaterialFootprint(pattern, inputs, inputCount, footprintByKey, interner, scratchIds, scratchAmounts);
        }
        return wideMaterialFootprint(pattern, inputs, footprintByKey, interner);
    }

    private static <K> Integer narrowMaterialFootprint(
            CraftPattern<K> pattern,
            List<CraftInput<K>> inputs,
            int inputCount,
            Map<K, Integer> footprintByKey,
            FootprintInterner interner, int[] scratchIds, long[] scratchAmounts) {
        int size = 0;
        // Small recipes share sorted scratch storage; size limits all reads to this recipe.
        for (int slot = 0; slot < inputCount; slot++) {
            CraftInput<K> input = inputs.get(slot);
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) return null;
            Integer footprint = footprintByKey.get(input.key());
            if (footprint == null) return null;
            int fp = footprint.intValue();
            int at = 0;
            while (at < size && scratchIds[at] < fp) at++;
            if (at < size && scratchIds[at] == fp) {
                if (Long.MAX_VALUE - scratchAmounts[at] < input.amount()) return null;
                scratchAmounts[at] += input.amount();
            } else {
                System.arraycopy(scratchIds, at, scratchIds, at + 1, size - at);
                System.arraycopy(scratchAmounts, at, scratchAmounts, at + 1, size - at);
                scratchIds[at] = fp;
                scratchAmounts[at] = input.amount();
                size++;
            }
        }
        if (size == 1) {
            return interner.internSingle(pattern.outputAmount(), scratchIds[0], scratchAmounts[0]);
        }
        if (size == 0) {
            return interner.intern(new MaterialRecipe(pattern.outputAmount(), EMPTY_INTS, EMPTY_LONGS));
        }
        return interner.intern(new MaterialRecipe(pattern.outputAmount(),
                Arrays.copyOf(scratchIds, size), Arrays.copyOf(scratchAmounts, size)));
    }

    private static <K> Integer wideMaterialFootprint(
            CraftPattern<K> pattern,
            List<CraftInput<K>> inputs,
            Map<K, Integer> footprintByKey,
            FootprintInterner interner) {
        Map<Integer, Long> amounts = new HashMap<>();
        int inputIndex = 0;
        for (int slot = 0, inputCount = inputs.size(); slot < inputCount; slot++) {
            CraftInput<K> input = inputs.get(slot);
            if ((++inputIndex & 255) == 0) PlanningCancellation.check();
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) {
                return null;
            }
            Integer inputFootprint = footprintByKey.get(input.key());
            if (inputFootprint == null) {
                return null;
            }
            long previous = amounts.getOrDefault(inputFootprint, 0L);
            if (Long.MAX_VALUE - previous < input.amount()) {
                return null; // exact proof only; never merge two different saturated totals
            }
            amounts.put(inputFootprint, previous + input.amount());
        }
        if (amounts.size() == 1) {
            Map.Entry<Integer, Long> only = amounts.entrySet().iterator().next();
            return interner.internSingle(pattern.outputAmount(), only.getKey().intValue(), only.getValue().longValue());
        }
        return internWideMulti(pattern.outputAmount(), amounts, inputIndex, interner);
    }

    private static Integer internWideMulti(
            long outputAmount, Map<Integer, Long> amounts, int inputIndex, FootprintInterner interner) {
        int size = amounts.size();
        int[] ids = new int[size];
        int k = 0;
        for (Integer id : amounts.keySet()) ids[k++] = id;
        Arrays.sort(ids);
        long[] amts = new long[size];
        for (int i = 0; i < size; i++) {
            if ((++inputIndex & 255) == 0) PlanningCancellation.check();
            amts[i] = amounts.get(ids[i]);
        }
        return interner.intern(new MaterialRecipe(outputAmount, ids, amts));
    }

    private record MaterialLeaf(Object key) {
    }

    private record MaterialTerm(int footprint, long amount) {
    }

    private static final class MaterialRecipe {
        final long outputAmount;
        final int[] ids;
        final long[] amounts;
        final int hash;

        MaterialRecipe(long outputAmount, int[] ids, long[] amounts) {
            this.outputAmount = outputAmount;
            this.ids = ids;
            this.amounts = amounts;
            int h = Long.hashCode(outputAmount);
            h = 31 * h + Arrays.hashCode(ids);
            h = 31 * h + Arrays.hashCode(amounts);
            this.hash = h;
        }

        MaterialRecipe(long outputAmount, List<MaterialTerm> inputs) {
            this(outputAmount, toIds(inputs), toAmounts(inputs));
        }

        private static int[] toIds(List<MaterialTerm> inputs) {
            int[] result = new int[inputs.size()];
            for (int i = 0; i < result.length; i++) result[i] = inputs.get(i).footprint();
            return result;
        }

        private static long[] toAmounts(List<MaterialTerm> inputs) {
            long[] result = new long[inputs.size()];
            for (int i = 0; i < result.length; i++) result[i] = inputs.get(i).amount();
            return result;
        }

        @Override
        public int hashCode() { return hash; }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof MaterialRecipe other
                    && hash == other.hash
                    && outputAmount == other.outputAmount
                    && Arrays.equals(ids, other.ids)
                    && Arrays.equals(amounts, other.amounts);
        }
    }

    private static final class FootprintInterner {
        private final Map<Object, Integer> ids;
        private final SingleInputTable singleTable;
        private int nextId = 1;

        FootprintInterner() {
            this(16);
        }

        FootprintInterner(int expected) {
            this(expected, expected >>> 1);
        }

        FootprintInterner(int expectedMulti, int expectedSingle) {
            this.ids = Maps.newHashMapWithExpectedSize(Math.max(16, expectedMulti));
            this.singleTable = new SingleInputTable(Math.max(16, expectedSingle));
        }

        int allocateLeafId() {
            return nextId++;
        }

        private int internInt(Object shape) {
            Integer existing = ids.get(shape);
            if (existing != null) {
                return existing.intValue();
            }
            int id = nextId++;
            ids.put(shape, Integer.valueOf(id));
            return id;
        }

        private Integer intern(Object shape) {
            return Integer.valueOf(internInt(shape));
        }

        private int internSingleInt(long outputAmount, int inputId, long inputAmount) {
            return singleTable.intern(outputAmount, inputId, inputAmount, this);
        }

        private Integer internSingle(long outputAmount, int inputId, long inputAmount) {
            return Integer.valueOf(singleTable.intern(outputAmount, inputId, inputAmount, this));
        }

        Integer lookup(Object shape) {
            if (shape instanceof MaterialRecipe recipe && recipe.ids.length == 1) {
                int found = singleTable.get(recipe.outputAmount, recipe.ids[0], recipe.amounts[0]);
                return found == 0 ? null : Integer.valueOf(found);
            }
            return ids.get(shape);
        }
    }

    /** Primitive open-addressing table for single-input canonical signatures. */
    private static final class SingleInputTable {
        private final int initialCapacity;
        private long[] outAmounts;
        private int[] inIds;
        private long[] inAmounts;
        private int[] values;
        private int size;
        private int resizeThreshold;

        SingleInputTable(int expectedEntries) {
            this.initialCapacity = tableSizeFor(expectedEntries);
        }

        private static int tableSizeFor(int expectedEntries) {
            long needed = Math.max(16L, ((long) expectedEntries * 3L) / 2L + 1L);
            if (needed >= (1L << 30)) return 1 << 30;
            int cap = 16;
            while (cap < needed) cap <<= 1;
            return cap;
        }

        private static int mixHash(long outputAmount, int inputId, long inputAmount) {
            long h = outputAmount * 0x9E3779B97F4A7C15L;
            h ^= (inputAmount + 0x9E3779B97F4A7C15L) * 0xBF58476D1CE4E5B9L;
            h ^= (inputId * 0x94D049BB133111EBL);
            h ^= (h >>> 32);
            int x = (int) h;
            return x ^ (x >>> 16);
        }

        private void init(int capacity) {
            this.outAmounts = new long[capacity];
            this.inIds = new int[capacity];
            this.inAmounts = new long[capacity];
            this.values = new int[capacity];
            this.resizeThreshold = (int) (((long) capacity * 2L) / 3L);
        }

        int intern(long outputAmount, int inputId, long inputAmount, FootprintInterner owner) {
            if (values == null) {
                init(initialCapacity);
            }
            int mask = values.length - 1;
            int slot = mixHash(outputAmount, inputId, inputAmount) & mask;
            while (true) {
                int existing = values[slot];
                if (existing == 0) {
                    int id = owner.allocateLeafId();
                    outAmounts[slot] = outputAmount;
                    inIds[slot] = inputId;
                    inAmounts[slot] = inputAmount;
                    values[slot] = id;
                    if (++size > resizeThreshold) {
                        rehash();
                    }
                    return id;
                }
                if (inIds[slot] == inputId
                        && outAmounts[slot] == outputAmount
                        && inAmounts[slot] == inputAmount) {
                    return existing;
                }
                slot = (slot + 1) & mask;
            }
        }

        int get(long outputAmount, int inputId, long inputAmount) {
            if (values == null) {
                return 0;
            }
            int mask = values.length - 1;
            int slot = mixHash(outputAmount, inputId, inputAmount) & mask;
            while (true) {
                int existing = values[slot];
                if (existing == 0) {
                    return 0;
                }
                if (inIds[slot] == inputId
                        && outAmounts[slot] == outputAmount
                        && inAmounts[slot] == inputAmount) {
                    return existing;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void rehash() {
            long[] oldOut = outAmounts;
            int[] oldIn = inIds;
            long[] oldAmt = inAmounts;
            int[] oldVal = values;
            int newCap = oldVal.length << 1;
            init(newCap);
            int mask = newCap - 1;
            for (int i = 0; i < oldVal.length; i++) {
                int v = oldVal[i];
                if (v == 0) continue;
                int slot = mixHash(oldOut[i], oldIn[i], oldAmt[i]) & mask;
                while (values[slot] != 0) {
                    slot = (slot + 1) & mask;
                }
                outAmounts[slot] = oldOut[i];
                inIds[slot] = oldIn[i];
                inAmounts[slot] = oldAmt[i];
                values[slot] = v;
            }
        }
    }
}
