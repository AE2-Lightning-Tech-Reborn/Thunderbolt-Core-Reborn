package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import com.moakiee.thunderbolt.core.crafting.planner.CraftGraph;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftOutput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds direct byproduct feedback whose material state grows after one balanced round, for example
 * {@code A -> B + C; C -> 2 A}. Such a loop is intentionally not a capability of the ordinary
 * planner: it must first be compiled into one closed-loop macro pattern. We therefore keep the raw
 * member recipes visible, but do not let the growing feedback byproduct enter the shared pool.
 * Existing stock of the returned state remains usable, so finite non-feedback crafts still work.
 *
 * <p>This deliberately local guard indexes actual feedback edges; arbitrary SCC coefficient
 * solving remains exclusively in the closed-loop analyzer.
 */
public final class PositiveFeedbackIndex<K> {
    private final CraftGraph<K> graph;
    private final Map<K, List<CraftPattern<K>>> patternsByOutput;
    private final Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs;

    private PositiveFeedbackIndex(CraftGraph<K> graph, Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs) {
        this.graph = graph;
        this.patternsByOutput = patternsByOutput;
        this.suppressedPositiveFeedbackOutputs = suppressedPositiveFeedbackOutputs;
    }

    private static final class PositiveFeedbackScratch {
        Object[] inKeys;
        long[] inAmts;
        Object[] retKeys;
        long[] retAmts;

        void ensureInputs() {
            if (inKeys == null) {
                inKeys = new Object[8];
                inAmts = new long[8];
            }
        }

        void ensureByproducts() {
            if (retKeys == null) {
                retKeys = new Object[4];
                retAmts = new long[4];
            }
        }
    }

    public static <K> void scan(CraftGraph<K> graph, K target,
            Map<CraftPattern<K>, Set<K>> suppressed) {
        if (graph.hasByproducts()) new PositiveFeedbackIndex<>(graph, null, suppressed).visitReachable(target);
    }

    /** Cutting routes can only remove witnesses, so only the original consumers need a recheck. */
    public static <K> void recheck(Map<K, List<CraftPattern<K>>> retained,
            Map<CraftPattern<K>, Set<K>> original, Map<CraftPattern<K>, Set<K>> suppressed) {
        var index = new PositiveFeedbackIndex<>(null, retained, suppressed);
        var refillsByInput = new HashMap<K, RefillIndex<K>>();
        var scratch = new PositiveFeedbackScratch();
        for (CraftPattern<K> consumer : original.keySet()) {
            PlanningCancellation.check();
            index.identifyPositiveFeedbackReturns(consumer, refillsByInput, scratch);
        }
    }

    private void visitReachable(K target) {
        Map<K, RefillIndex<K>> refillsByInput = new HashMap<>();
        PositiveFeedbackScratch scratch = new PositiveFeedbackScratch();
        Set<K> seen = new LinkedHashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        seen.add(target);
        queue.add(target);

        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K output = queue.remove();
            var routes = graph.patternsFor(output);
            for (int r = 0, rSize = routes.size(); r < rSize; r++) {
                CraftPattern<K> consumer = routes.get(r);
                PlanningCancellation.check();
                var inputs = consumer.inputs();
                for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                    PlanningCancellation.check();
                    if (seen.add(inputs.get(s).key())) queue.add(inputs.get(s).key());
                }
                var byproducts = consumer.byproducts();
                for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                    PlanningCancellation.check();
                    if (seen.add(byproducts.get(s).key())) queue.add(byproducts.get(s).key());
                }

                identifyPositiveFeedbackReturns(consumer, refillsByInput, scratch);
            }
        }
    }

    private void identifyPositiveFeedbackReturns(CraftPattern<K> consumer,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch) {
        var byproducts = consumer.byproducts();
        int bpCount = byproducts.size();
        if (bpCount == 0) return;
        var inputs = consumer.inputs();
        int inputCount = inputs.size();
        // Zero-allocation fast path: single ordinary input + single byproduct.
        if (inputCount == 1 && bpCount == 1) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(0);
            if (input.returned() || input.remainder() != null) return;
            long consumedAmount = input.amount();
            if (consumedAmount <= 0) return;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    input.key(), this::feedbackRefills);
            if (refills.isEmpty()) return;
            CraftOutput<K> outputEntry = byproducts.get(0);
            long returnedAmount = outputEntry.amount();
            if (returnedAmount <= 0) return;
            K byproduct = outputEntry.key();
            int slot = refills.findSlot(byproduct);
            if (slot >= 0) {
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
            return;
        }
        // Fast path for small recipes: reuse analysis-scoped scratch arrays instead of per-recipe allocation.
        if (inputCount <= 8) {
            identifyPositiveFeedbackReturnsSmall(consumer, refillsByInput, scratch, inputs, inputCount,
                    byproducts, bpCount);
            return;
        }
        identifyPositiveFeedbackReturnsWide(consumer, refillsByInput, inputs, inputCount, byproducts, bpCount);
    }

    private void identifyPositiveFeedbackReturnsSmall(CraftPattern<K> consumer,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch,
            List<CraftInput<K>> inputs, int inputCount, List<CraftOutput<K>> byproducts, int bpCount) {
        scratch.ensureInputs();
        Object[] inKeys = scratch.inKeys;
        long[] inAmts = scratch.inAmts;
        int inSize = 0;
        for (int s = 0; s < inputCount; s++) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(s);
            if (!input.returned() && input.remainder() == null) {
                K k = input.key();
                int at = -1;
                for (int i = 0; i < inSize; i++) {
                    if (inKeys[i].equals(k)) { at = i; break; }
                }
                if (at >= 0) inAmts[at] = Sat.add(inAmts[at], input.amount());
                else { inKeys[inSize] = k; inAmts[inSize] = input.amount(); inSize++; }
            }
        }
        if (inSize == 0) return;
        if (bpCount == 1) {
            checkSingleByproductSmall(consumer, refillsByInput, inKeys, inAmts, inSize, byproducts.get(0));
            return;
        }
        checkMultiByproductSmall(consumer, refillsByInput, scratch, inKeys, inAmts, inSize,
                byproducts, bpCount);
    }

    @SuppressWarnings("unchecked")
    private void checkSingleByproductSmall(CraftPattern<K> consumer,
            Map<K, RefillIndex<K>> refillsByInput, Object[] inKeys, long[] inAmts, int inSize,
            CraftOutput<K> outputEntry) {
        K byproduct = outputEntry.key();
        long returnedAmount = outputEntry.amount();
        for (int idx = 0; idx < inSize; idx++) {
            PlanningCancellation.check();
            K consumedKey = (K) inKeys[idx];
            long consumedAmount = inAmts[idx];
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, this::feedbackRefills);
            if (refills.isEmpty() || returnedAmount <= 0) continue;
            int slot = refills.findSlot(byproduct);
            if (slot >= 0) {
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void checkMultiByproductSmall(CraftPattern<K> consumer,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch,
            Object[] inKeys, long[] inAmts, int inSize, List<CraftOutput<K>> byproducts, int bpCount) {
        Object[] retKeys = null;
        long[] retAmts = null;
        int retSize = 0;
        Map<K, Long> returnedMap = null;
        for (int idx = 0; idx < inSize; idx++) {
            PlanningCancellation.check();
            K consumedKey = (K) inKeys[idx];
            long consumedAmount = inAmts[idx];
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, this::feedbackRefills);
            if (refills.isEmpty()) continue;
            if (retKeys == null && returnedMap == null) {
                if (bpCount <= 4) {
                    scratch.ensureByproducts();
                    retKeys = scratch.retKeys;
                    retAmts = scratch.retAmts;
                    retSize = aggregateSmallByproducts(byproducts, bpCount, retKeys, retAmts);
                } else {
                    returnedMap = aggregateWideByproducts(byproducts, bpCount);
                }
            }
            if (retKeys != null) {
                for (int bIdx = 0; bIdx < retSize; bIdx++) {
                    PlanningCancellation.check();
                    K byproduct = (K) retKeys[bIdx];
                    long returnedAmount = retAmts[bIdx];
                    if (returnedAmount <= 0) continue;
                    int slot = refills.findSlot(byproduct);
                    if (slot < 0) continue;
                    checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
                }
            } else {
                checkPositiveFeedbackReturnsMap(consumer, consumedAmount, returnedMap, refills);
            }
        }
    }

    private int aggregateSmallByproducts(List<CraftOutput<K>> byproducts, int bpCount,
            Object[] retKeys, long[] retAmts) {
        int retSize = 0;
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            K bk = outputEntry.key();
            int at = -1;
            for (int i = 0; i < retSize; i++) {
                if (retKeys[i].equals(bk)) { at = i; break; }
            }
            if (at >= 0) retAmts[at] = Sat.add(retAmts[at], outputEntry.amount());
            else { retKeys[retSize] = bk; retAmts[retSize] = outputEntry.amount(); retSize++; }
        }
        return retSize;
    }

    private Map<K, Long> aggregateWideByproducts(List<CraftOutput<K>> byproducts, int bpCount) {
        Map<K, Long> returnedMap = new LinkedHashMap<>();
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            returnedMap.merge(outputEntry.key(), outputEntry.amount(), Sat::add);
        }
        return returnedMap;
    }

    private void identifyPositiveFeedbackReturnsWide(CraftPattern<K> consumer,
            Map<K, RefillIndex<K>> refillsByInput, List<CraftInput<K>> inputs, int inputCount,
            List<CraftOutput<K>> byproducts, int bpCount) {
        // Aggregate once: scanning the whole input list again for every key makes a wide
        // root quadratic, even when there is no feedback edge to inspect.
        Map<K, Long> ordinaryInputs = new LinkedHashMap<>();
        for (int s = 0; s < inputCount; s++) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(s);
            if (!input.returned() && input.remainder() == null)
                ordinaryInputs.merge(input.key(), input.amount(), Sat::add);
        }
        Map<K, Long> returnedOutputs = new LinkedHashMap<>();
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            returnedOutputs.merge(outputEntry.key(), outputEntry.amount(), Sat::add);
        }
        for (var consumed : ordinaryInputs.entrySet()) {
            PlanningCancellation.check();
            K consumedKey = consumed.getKey();
            long consumedAmount = consumed.getValue();
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, this::feedbackRefills);
            // Join only the smaller key set. Wide multi-output recipes often have few
            // actual refill edges; walking every side output per input is quadratic.
            // Suppression is a membership set, so intersection traversal order is immaterial.
            if (refills.isEmpty()) continue;
            checkPositiveFeedbackReturnsMap(consumer, consumedAmount, returnedOutputs, refills);
        }
    }

    @SuppressWarnings("unchecked")
    private void checkPositiveFeedbackReturnsMap(CraftPattern<K> consumer, long consumedAmount,
            Map<K, Long> returnedOutputs, RefillIndex<K> refills) {
        if (refills.size < returnedOutputs.size()) {
            Object[] ks = refills.keys;
            for (int slot = 0, len = ks.length; slot < len; slot++) {
                K byproduct = (K) ks[slot];
                if (byproduct == null) continue;
                PlanningCancellation.check();
                long returnedAmount = returnedOutputs.getOrDefault(byproduct, 0L);
                if (returnedAmount <= 0) continue;
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        } else {
            for (var entry : returnedOutputs.entrySet()) {
                PlanningCancellation.check();
                long returnedAmount = entry.getValue();
                if (returnedAmount <= 0) continue;
                K byproduct = entry.getKey();
                int slot = refills.findSlot(byproduct);
                if (slot < 0) continue;
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        }
    }

    private void checkPositiveFeedbackGain(CraftPattern<K> consumer, K byproduct, long consumedAmount,
            long returnedAmount, RefillIndex<K> refills, int slot) {
        long bestIn = refills.firstIn[slot];
        long bestOut = refills.firstOut[slot];
        // Saturating a common-factor round cannot turn a non-gain into a gain.
        // The largest exact output/input ratio proves all refills non-growing at once.
        if (!positiveProductGreater(bestOut, returnedAmount, consumedAmount, bestIn)) return;
        PlanningCancellation.check();
        if (isStrictPositiveFeedbackGain(consumedAmount, returnedAmount, bestIn, bestOut)) {
            suppressedPositiveFeedbackOutputs
                    .computeIfAbsent(consumer, ignored -> new LinkedHashSet<>())
                    .add(byproduct);
            return; // This is an existence predicate, not a count of gain routes.
        }
        RefillOverflow extra = refills.overflow == null ? null : refills.overflow[slot];
        if (extra == null) return;
        long[] pairs = extra.pairs;
        for (int i = 0, end = extra.pairCount << 1; i < end; i += 2) {
            PlanningCancellation.check();
            if (isStrictPositiveFeedbackGain(consumedAmount, returnedAmount, pairs[i], pairs[i + 1])) {
                suppressedPositiveFeedbackOutputs
                        .computeIfAbsent(consumer, ignored -> new LinkedHashSet<>())
                        .add(byproduct);
                return;
            }
        }
    }

    private static boolean isStrictPositiveFeedbackGain(
            long consumedAmount, long returnedAmount, long refillInput, long refillOutput) {
        long common = gcd(returnedAmount, refillInput);
        long consumerBatch = refillInput / common;
        long refillBatch = returnedAmount / common;
        long consumedPerRound = Sat.mul(consumedAmount, consumerBatch);
        long recoveredPerRound = Sat.mul(refillOutput, refillBatch);
        return recoveredPerRound > consumedPerRound;
    }

    @SuppressWarnings("unchecked")
    private RefillIndex<K> feedbackRefills(K output) {
        var routes = patternsByOutput == null
                ? graph.patternsFor(output) : patternsByOutput.getOrDefault(output, List.of());
        int rSize = routes.size();
        if (rSize == 0) return RefillIndex.empty();
        int initCap;
        if (rSize == 1) {
            int inCount = routes.get(0).inputs().size();
            initCap = inCount <= 2 ? 4 : (inCount <= 5 ? 8 : 16);
        } else if (rSize <= 4) {
            initCap = 8;
        } else if (rSize <= 10) {
            initCap = 16;
        } else {
            initCap = 32;
        }
        var index = new RefillIndex<K>(initCap);
        Object[] smallKeys = null;
        long[] smallAmts = null;
        for (int r = 0; r < rSize; r++) {
            CraftPattern<K> pattern = routes.get(r);
            PlanningCancellation.check();
            var inputs = pattern.inputs();
            int inputCount = inputs.size();
            long outAmt = pattern.outputAmount();
            if (inputCount == 1) {
                PlanningCancellation.check();
                CraftInput<K> input = inputs.get(0);
                if (!input.returned() && input.remainder() == null) {
                    long amount = Sat.add(0L, input.amount());
                    if (amount > 0) index.add(input.key(), amount, outAmt);
                }
            } else if (inputCount <= 8) {
                if (smallKeys == null) {
                    smallKeys = new Object[8];
                    smallAmts = new long[8];
                }
                int size = 0;
                for (int s = 0; s < inputCount; s++) {
                    PlanningCancellation.check();
                    CraftInput<K> input = inputs.get(s);
                    if (!input.returned() && input.remainder() == null) {
                        K key = input.key();
                        long amt = Sat.add(0L, input.amount());
                        int at = -1;
                        for (int i = 0; i < size; i++) {
                            if (smallKeys[i].equals(key)) { at = i; break; }
                        }
                        if (at >= 0) smallAmts[at] = Sat.add(smallAmts[at], amt);
                        else { smallKeys[size] = key; smallAmts[size] = amt; size++; }
                    }
                }
                for (int i = 0; i < size; i++) {
                    long amount = smallAmts[i];
                    if (amount <= 0) continue;
                    index.add((K) smallKeys[i], amount, outAmt);
                }
            } else {
                var amounts = new HashMap<K, Long>();
                for (int s = 0; s < inputCount; s++) {
                    PlanningCancellation.check();
                    CraftInput<K> input = inputs.get(s);
                    if (!input.returned() && input.remainder() == null)
                        // The former per-key scan saturated from zero, including its first slot.
                        amounts.merge(input.key(), Sat.add(0L, input.amount()), Sat::add);
                }
                for (var entry : amounts.entrySet()) {
                    long amount = entry.getValue();
                    if (amount <= 0) continue;
                    index.add(entry.getKey(), amount, outAmt);
                }
            }
        }
        return index.isEmpty() ? RefillIndex.empty() : index;
    }

    /**
     * Compact open-addressing map from refill input key to candidate batch pairs (input, output).
     * Stores the single / maximum-ratio candidate inline in primitive arrays with zero per-entry
     * object allocation; additional batches for the same key spill into a paired long[] bucket.
     */
    private static final class RefillIndex<K> {
        private static final RefillIndex<?> EMPTY = new RefillIndex<>();

        Object[] keys;
        long[] firstIn;
        long[] firstOut;
        RefillOverflow[] overflow;
        int size;
        private int threshold;

        private RefillIndex() {
            this.keys = new Object[0];
            this.firstIn = new long[0];
            this.firstOut = new long[0];
            this.size = 0;
            this.threshold = 0;
        }

        RefillIndex(int capacity) {
            this.keys = new Object[capacity];
            this.firstIn = new long[capacity];
            this.firstOut = new long[capacity];
            this.threshold = (capacity * 3) >>> 2;
        }

        @SuppressWarnings("unchecked")
        static <K> RefillIndex<K> empty() {
            return (RefillIndex<K>) EMPTY;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int findSlot(K key) {
            if (size == 0) return -1;
            Object[] ks = this.keys;
            int mask = ks.length - 1;
            int pos = spread(key.hashCode()) & mask;
            while (true) {
                Object existing = ks[pos];
                if (existing == null) return -1;
                if (existing == key || existing.equals(key)) return pos;
                pos = (pos + 1) & mask;
            }
        }

        void add(K key, long amount, long outAmt) {
            Object[] ks = this.keys;
            int mask = ks.length - 1;
            int pos = spread(key.hashCode()) & mask;
            while (true) {
                Object existing = ks[pos];
                if (existing == null) {
                    ks[pos] = key;
                    firstIn[pos] = amount;
                    firstOut[pos] = outAmt;
                    if (++size > threshold) grow();
                    return;
                }
                if (existing == key || existing.equals(key)) {
                    // Only the maximum ratio must stay in firstIn/firstOut. Retain every other
                    // batch size: the maximum-ratio round can saturate while a smaller round
                    // remains a strict gain.
                    long spillIn = amount;
                    long spillOut = outAmt;
                    if (positiveProductGreater(outAmt, firstIn[pos], firstOut[pos], amount)) {
                        spillIn = firstIn[pos];
                        spillOut = firstOut[pos];
                        firstIn[pos] = amount;
                        firstOut[pos] = outAmt;
                    }
                    RefillOverflow[] ov = this.overflow;
                    if (ov == null) {
                        ov = new RefillOverflow[ks.length];
                        this.overflow = ov;
                    }
                    RefillOverflow bucket = ov[pos];
                    if (bucket == null) {
                        ov[pos] = new RefillOverflow(spillIn, spillOut);
                    } else {
                        bucket.add(spillIn, spillOut);
                    }
                    return;
                }
                pos = (pos + 1) & mask;
            }
        }

        private void grow() {
            Object[] oldKeys = this.keys;
            long[] oldIn = this.firstIn;
            long[] oldOut = this.firstOut;
            RefillOverflow[] oldOv = this.overflow;
            int newCap = oldKeys.length << 1;
            int mask = newCap - 1;
            Object[] newKeys = new Object[newCap];
            long[] newIn = new long[newCap];
            long[] newOut = new long[newCap];
            RefillOverflow[] newOv = oldOv != null ? new RefillOverflow[newCap] : null;
            for (int i = 0, len = oldKeys.length; i < len; i++) {
                Object k = oldKeys[i];
                if (k == null) continue;
                int pos = spread(k.hashCode()) & mask;
                while (newKeys[pos] != null) pos = (pos + 1) & mask;
                newKeys[pos] = k;
                newIn[pos] = oldIn[i];
                newOut[pos] = oldOut[i];
                if (newOv != null) newOv[pos] = oldOv[i];
            }
            this.keys = newKeys;
            this.firstIn = newIn;
            this.firstOut = newOut;
            this.overflow = newOv;
            this.threshold = (newCap * 3) >>> 2;
        }

        private static int spread(int h) {
            return h ^ (h >>> 16);
        }
    }

    private static final class RefillOverflow {
        long[] pairs;
        int pairCount;

        RefillOverflow(long inputAmount, long outputAmount) {
            this.pairs = new long[] { inputAmount, outputAmount };
            this.pairCount = 1;
        }

        void add(long inputAmount, long outputAmount) {
            int pos = pairCount << 1;
            if (pos == pairs.length) {
                pairs = Arrays.copyOf(pairs, pos << 1);
            }
            pairs[pos] = inputAmount;
            pairs[pos + 1] = outputAmount;
            pairCount++;
        }
    }

    /** Exact unsigned 128-bit product comparison for non-negative long factors. */
    static boolean positiveProductGreater(long a, long b, long c, long d) {
        long leftHigh = Math.multiplyHigh(a, b), rightHigh = Math.multiplyHigh(c, d);
        return leftHigh > rightHigh || leftHigh == rightHigh
                && Long.compareUnsigned(a * b, c * d) > 0;
    }

    private static long gcd(long a, long b) {
        a = Math.max(1L, a);
        b = Math.max(1L, b);
        while (b != 0) {
            long next = a % b;
            a = b;
            b = next;
        }
        return a;
    }
}
