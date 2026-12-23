package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftOutput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;
import com.moakiee.thunderbolt.core.crafting.planner.PrimitiveMapOps;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds ordinary, non-growing feedback state machines before any aggregate planning pass runs.
 *
 * <p>The exact tier recognizes marked cycles: every state has one internal producer and consumer,
 * while every transition moves one weighted state to the next. Arbitrary arc weights are compiled
 * into primitive non-growing firing ratios; actual plans are decomposed into repeated weighted rounds
 * plus a bounded residual. This covers balanced raw catalysts such as
 * {@code A -> 2B; 2B + C -> E + D; D -> A} and lossy feedback such as
 * {@code 3A -> 2B; 2B -> D + 2A}, without admitting gain loops such as {@code A -> 2A}.
 * More complicated SCCs are admitted only after finding a positive integer place potential
 * {@code w} for which {@code w * C_t <= 0} for every internal transition. They use a bounded
 * canonical replay that extracts repeatable seed/loss prefixes in closed form; it may overstate the
 * initial marking but never reports an unexecutable firing multiset as ready.
 */
public final class ConservativeFeedbackAnalysis<K> {

    /** Exact per-firing replay is limited to one primitive weighted round, never the request size. */
    private static final int MAX_PRIMITIVE_ROUND_FIRINGS = 4_096;
    private static final int MAX_SCHEDULE_OPTIONS = 4_096;
    private static final int MAX_FALLBACK_STARTS = 16;
    private static final int MAX_FALLBACK_REPLAY_STEPS = 4_096;
    private static final int MAX_FALLBACK_PATTERN_PROBES = 65_536;
    private static final int MAX_POTENTIAL_STATES = 32;
    private static final int MAX_POTENTIAL_PATTERNS = 64;
    // Weight magnitude is not a work dimension: the exact relaxation branches on coordinates, not
    // on every integer in their domain. Keep the full positive-long range and bound only model shape
    // and branch count, so large recipe ratios do not silently lose this certificate.
    private static final long MAX_POTENTIAL_WEIGHT = Long.MAX_VALUE;
    private static final int MAX_POTENTIAL_INTEGER_NODES = 512;
    private static final long MAX_POTENTIAL_TABLEAU_CELLS = 16_384L;
    private static final long MAX_POTENTIAL_CELL_WORK = 16_777_216L;

    /** Prefix marking and net change of one deterministic execution block. */
    public record ScheduleOption<K>(Map<K, BigInteger> required, Map<K, BigInteger> delta) {
        public ScheduleOption {
            required = Map.copyOf(required);
            delta = Map.copyOf(delta);
        }
    }

    public record RoundVector<K>(Map<CraftPattern<K>, Long> firings) {
        public RoundVector {
            firings = Map.copyOf(firings);
        }
    }

    public record Component<K>(Set<K> states,
                        List<K> stateOrder,
                        List<CraftPattern<K>> patterns,
                        List<Transition<K>> cycle,
                        List<RoundVector<K>> firingVectors,
                        boolean hasExternalProducer) {
        public Component {
            states = Set.copyOf(states);
            stateOrder = List.copyOf(stateOrder);
            patterns = List.copyOf(patterns);
            cycle = List.copyOf(cycle);
            firingVectors = List.copyOf(firingVectors);
        }
    }

    /** Any proven non-growing ordinary SCC that is not a strict marked cycle. */
    public record FallbackComponent<K>(Set<K> states,
                                List<K> stateOrder,
                                List<CraftPattern<K>> patterns,
                                Map<K, Long> placePotential) {
        public FallbackComponent {
            states = Set.copyOf(states);
            stateOrder = List.copyOf(stateOrder);
            patterns = List.copyOf(patterns);
            placePotential = Map.copyOf(placePotential);
        }
    }

    public record Analysis<K>(List<Component<K>> components,
                       List<FallbackComponent<K>> fallbacks,
                       List<Set<K>> cyclicComponents) {
        public Analysis {
            components = List.copyOf(components);
            fallbacks = List.copyOf(fallbacks);
            cyclicComponents = cyclicComponents.stream().map(Set::copyOf).toList();
        }
    }

    public record Transition<K>(CraftPattern<K> pattern, K input, long inputAmount,
                         K output, long outputAmount) {
    }

    /** Only the physical marking and cursor identify a repeatable prefix. */
    private static final class FallbackCheckpoint {
        private final int cursor;
        private final BigInteger[] balance;
        private final int hash;
        private final long[] remaining;
        private final BigInteger[] required;

        private FallbackCheckpoint(int cursor, BigInteger[] balance, long[] remaining, BigInteger[] required) {
            this.cursor = cursor;
            this.balance = balance.clone();
            this.hash = 31 * cursor + Arrays.hashCode(balance);
            this.remaining = remaining.clone();
            this.required = required;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FallbackCheckpoint that)) return false;
            return cursor == that.cursor && Arrays.equals(balance, that.balance);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** Flat open-addressed checkpoint table reused across starting rotations on the primitive long replay path. */
    private static final class LongReplayScratch {
        final int stateCount;
        final int patternCount;
        final long[] remaining;
        final long[] balance;
        final long[] baseRequired;
        private int[] slots;
        private int[] usedSlots;
        private int[] cursors;
        private int[] hashes;
        private long[] balancePool;
        private long[] remainingPool;
        private long[][] reqRefs;
        int entryCount;
        private int mask;
        private int threshold;

        LongReplayScratch(int stateCount, int patternCount, boolean allocateCheckpoints, int initialEntries) {
            this.stateCount = stateCount;
            this.patternCount = patternCount;
            this.remaining = new long[patternCount];
            this.balance = new long[stateCount];
            this.baseRequired = new long[stateCount];
            if (allocateCheckpoints) {
                int entryCap = Math.max(16, initialEntries);
                int tableCap = Integer.highestOneBit(Math.max(32, entryCap * 2 - 1)) << 1;
                this.slots = new int[tableCap];
                this.usedSlots = new int[entryCap];
                this.cursors = new int[entryCap];
                this.hashes = new int[entryCap];
                this.balancePool = new long[entryCap * stateCount];
                this.remainingPool = new long[entryCap * patternCount];
                this.reqRefs = new long[entryCap][];
                this.mask = tableCap - 1;
                this.threshold = (tableCap * 3) >>> 2;
            }
        }

        void reset(long[] initialFirings) {
            System.arraycopy(initialFirings, 0, remaining, 0, patternCount);
            Arrays.fill(balance, 0L);
            Arrays.fill(baseRequired, 0L);
            if (entryCount > 0) {
                for (int i = 0; i < entryCount; i++) slots[usedSlots[i]] = 0;
                Arrays.fill(reqRefs, 0, entryCount, null);
                entryCount = 0;
            }
        }

        /** Returns existing entry index ({@code >= 0}) on hit, or {@code -1} after inserting a new entry. */
        int findOrPut(int cursor, long[] bal, long[] rem, long[] req) {
            int hash = 31 * cursor + Arrays.hashCode(bal);
            int spread = hash ^ (hash >>> 16);
            int idx = spread & mask;
            int sc = stateCount;
            while (true) {
                int encoded = slots[idx];
                if (encoded == 0) break;
                int e = encoded - 1;
                if (hashes[e] == hash && cursors[e] == cursor
                        && Arrays.equals(balancePool, e * sc, (e + 1) * sc, bal, 0, sc)) {
                    return e;
                }
                idx = (idx + 1) & mask;
            }
            if (entryCount >= threshold) {
                rehash();
                idx = spread & mask;
                while (slots[idx] != 0) idx = (idx + 1) & mask;
            }
            int e = entryCount;
            if (e == cursors.length) growEntries();
            cursors[e] = cursor;
            hashes[e] = hash;
            System.arraycopy(bal, 0, balancePool, e * sc, sc);
            System.arraycopy(rem, 0, remainingPool, e * patternCount, patternCount);
            reqRefs[e] = req;
            slots[idx] = e + 1;
            usedSlots[e] = idx;
            entryCount = e + 1;
            return -1;
        }

        void updateEntry(int e, long[] rem, long[] req) {
            System.arraycopy(rem, 0, remainingPool, e * patternCount, patternCount);
            reqRefs[e] = req;
        }

        private void growEntries() {
            int newCap = cursors.length << 1;
            usedSlots = Arrays.copyOf(usedSlots, newCap);
            cursors = Arrays.copyOf(cursors, newCap);
            hashes = Arrays.copyOf(hashes, newCap);
            balancePool = Arrays.copyOf(balancePool, newCap * stateCount);
            remainingPool = Arrays.copyOf(remainingPool, newCap * patternCount);
            reqRefs = Arrays.copyOf(reqRefs, newCap);
        }

        private void rehash() {
            int newCap = slots.length << 1;
            int[] nextSlots = new int[newCap];
            int newMask = newCap - 1;
            for (int e = 0; e < entryCount; e++) {
                int h = hashes[e];
                int idx = (h ^ (h >>> 16)) & newMask;
                while (nextSlots[idx] != 0) idx = (idx + 1) & newMask;
                nextSlots[idx] = e + 1;
                usedSlots[e] = idx;
            }
            slots = nextSlots;
            mask = newMask;
            threshold = (newCap * 3) >>> 2;
        }
    }

    /** Precompiled state-indexed arcs for one pattern during fallback replay and potential checks. */
    private static final class CompiledFallbackPattern {
        private final int[] consumedIds;
        private final long[] consumedLongs;
        private final int[] reqIds;
        private final long[] reqLongs;
        private final int[] outIds;
        private final long[] outLongs;
        private final long[] seqLossLongs;
        private final boolean fitsLong;
        private BigInteger[] consumedAmts;
        private BigInteger[] reqAmts;
        private BigInteger[] outAmts;
        private BigInteger[] seqLoss;

        private CompiledFallbackPattern(
                int[] consumedIds, long[] consumedLongs,
                int[] reqIds, long[] reqLongs,
                int[] outIds, long[] outLongs,
                long[] seqLossLongs) {
            this.consumedIds = consumedIds;
            this.consumedLongs = consumedLongs;
            this.reqIds = reqIds;
            this.reqLongs = reqLongs;
            this.outIds = outIds;
            this.outLongs = outLongs;
            this.seqLossLongs = seqLossLongs;
            this.fitsLong = true;
        }

        private CompiledFallbackPattern(
                int[] consumedIds, BigInteger[] consumedAmts,
                int[] reqIds, BigInteger[] reqAmts,
                int[] outIds, BigInteger[] outAmts,
                BigInteger[] seqLoss) {
            this.consumedIds = consumedIds;
            this.consumedLongs = null;
            this.reqIds = reqIds;
            this.reqLongs = null;
            this.outIds = outIds;
            this.outLongs = null;
            this.seqLossLongs = null;
            this.fitsLong = false;
            this.consumedAmts = consumedAmts;
            this.reqAmts = reqAmts;
            this.outAmts = outAmts;
            this.seqLoss = seqLoss;
        }

        private void ensureBig() {
            if (consumedAmts != null) return;
            consumedAmts = toBigArray(consumedLongs);
            reqAmts = toBigArray(reqLongs);
            outAmts = toBigArray(outLongs);
            seqLoss = toBigArray(seqLossLongs);
        }

        private static BigInteger[] toBigArray(long[] values) {
            BigInteger[] out = new BigInteger[values.length];
            for (int i = 0; i < values.length; i++) out[i] = BigInteger.valueOf(values[i]);
            return out;
        }
    }

    private ConservativeFeedbackAnalysis() {
    }

    public static <K> Analysis<K> analyzeAll(
            List<K> itemOrder,
            Map<K, List<CraftPattern<K>>> patternsByOutput) {
        int orderSize = itemOrder.size();
        Map<K, Integer> itemRank = Maps.newHashMapWithExpectedSize(orderSize);
        for (int i = 0; i < orderSize; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            itemRank.putIfAbsent(itemOrder.get(i), i);
        }
        return analyzeAll(itemOrder, patternsByOutput, itemRank);
    }

    /** Internal overload reusing a caller-supplied read-only rank map aligned with {@code itemOrder}. */
    public static <K> Analysis<K> analyzeAll(
            List<K> itemOrder,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<K, Integer> itemRank) {
        return analyzeAll(itemOrder, patternsByOutput, itemRank, null);
    }

    public static <K> Analysis<K> analyzeAll(
            List<K> itemOrder,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<K, Integer> itemRank,
            List<CraftPattern<K>>[] patternsById) {
        if (obeysReverseTopologicalOrder(itemOrder, patternsByOutput, itemRank, patternsById)) {
            return new Analysis<>(List.of(), List.of(), List.of());
        }
        List<CraftPattern<K>> patterns = stablePatterns(itemOrder, patternsByOutput);
        List<Component<K>> result = new ArrayList<>();
        List<FallbackComponent<K>> fallbacks = new ArrayList<>();
        List<Set<K>> cyclicComponents = cyclicComponents(patterns);
        List<List<CraftPattern<K>>> componentPatterns = cyclicComponents.size() > 1
                ? patternsByComponent(cyclicComponents, patterns) : List.of(patterns);
        for (int i = 0; i < cyclicComponents.size(); i++) {
            Set<K> states = cyclicComponents.get(i);
            List<CraftPattern<K>> touching = componentPatterns.get(i);
            Component<K> component = classify(states, touching, itemRank);
            if (component != null) {
                result.add(component);
            } else {
                FallbackComponent<K> fallback = classifyFallback(states, touching, itemRank);
                if (fallback != null) fallbacks.add(fallback);
            }
        }
        return new Analysis<>(result, fallbacks, cyclicComponents);
    }

    /** Index incidence once instead of rescanning the complete recipe table for every SCC. */
    private static <K> List<List<CraftPattern<K>>> patternsByComponent(
            List<Set<K>> components, List<CraftPattern<K>> patterns) {
        int totalStates = 0;
        for (int i = 0, n = components.size(); i < n; i++) totalStates += components.get(i).size();
        Map<K, List<CraftPattern<K>>> byState = Maps.newHashMapWithExpectedSize(totalStates);
        List<List<CraftPattern<K>>> result = new ArrayList<>(components.size());
        for (int i = 0, n = components.size(); i < n; i++) {
            PlanningCancellation.check();
            Set<K> states = components.get(i);
            List<CraftPattern<K>> touching = new ArrayList<>();
            result.add(touching);
            for (K state : states) byState.put(state, touching);
        }
        for (int i = 0, n = patterns.size(); i < n; i++) {
            PlanningCancellation.check();
            CraftPattern<K> pattern = patterns.get(i);
            // Include read/returned inputs and external producers too: even a non-flow contact
            // can reject a certificate or establish that a feedback seed is craftable.
            addTouchingPattern(byState, pattern.output(), pattern);
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++)
                addTouchingPattern(byState, inputs.get(s).key(), pattern);
            var byproducts = pattern.byproducts();
            for (int s = 0, sLen = byproducts.size(); s < sLen; s++)
                addTouchingPattern(byState, byproducts.get(s).key(), pattern);
        }
        return result;
    }

    private static <K> void addTouchingPattern(
            Map<K, List<CraftPattern<K>>> byState, K key, CraftPattern<K> pattern) {
        List<CraftPattern<K>> touching = byState.get(key);
        // Patterns arrive once in stable identity order. Multiple incident slots only need the
        // last identity check; no per-recipe set or duplicate component list is required.
        if (touching != null && (touching.isEmpty() || touching.get(touching.size() - 1) != pattern))
            touching.add(pattern);
    }

    /**
     * Proves that every material edge strictly decreases the supplied rank before building an SCC
     * graph. All primary and normalized side outputs must be ranked, including container remainders.
     * Missing ranks, backward edges and self-loops simply leave the existing SCC path in charge.
     */
    private static <K> boolean obeysReverseTopologicalOrder(
            List<K> itemOrder, Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<K, Integer> itemRank, List<CraftPattern<K>>[] patternsById) {
        int orderSize = itemOrder.size();
        boolean primitiveRank = orderSize > PrimitiveMapOps.LARGE_THRESHOLD
                && PrimitiveMapOps.isPrimitiveKeyIdMap(itemRank);
        boolean useById = patternsById != null && patternsById.length == orderSize;
        // A successful order proof needs no flattened identity set. Preserve stable
        // deduplication for the SCC path when any material edge fails this proof.
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            var patterns = useById ? patternsById[i] : patternsByOutput.getOrDefault(itemOrder.get(i), List.of());
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                PlanningCancellation.check();
                CraftPattern<K> pattern = patterns.get(p);
                int latestOutput;
                if (primitiveRank) {
                    int primaryRank = PrimitiveMapOps.getKeyId(itemRank, pattern.output());
                    if (primaryRank < 0) return false;
                    latestOutput = primaryRank;
                } else {
                    Integer primaryRank = itemRank.get(pattern.output());
                    if (primaryRank == null) return false;
                    latestOutput = primaryRank;
                }
                var byproducts = pattern.byproducts();
                for (int slot = 0, bpLen = byproducts.size(); slot < bpLen; slot++) {
                    if ((slot & 255) == 255) PlanningCancellation.check();
                    int rank;
                    if (primitiveRank) {
                        rank = PrimitiveMapOps.getKeyId(itemRank, byproducts.get(slot).key());
                        if (rank < 0) return false;
                    } else {
                        Integer rObj = itemRank.get(byproducts.get(slot).key());
                        if (rObj == null) return false;
                        rank = rObj;
                    }
                    if (rank > latestOutput) latestOutput = rank;
                }
                var inputs = pattern.inputs();
                for (int slot = 0, inLen = inputs.size(); slot < inLen; slot++) {
                    if ((slot & 255) == 255) PlanningCancellation.check();
                    CraftInput<K> input = inputs.get(slot);
                    // Match cyclicComponents exactly: returned/private reusable inputs are not flow.
                    if (!isConsumedArc(input)) continue;
                    int rank;
                    if (primitiveRank) {
                        rank = PrimitiveMapOps.getKeyId(itemRank, input.key());
                        if (rank < 0 || rank <= latestOutput) return false;
                    } else {
                        Integer rObj = itemRank.get(input.key());
                        if (rObj == null || rObj <= latestOutput) return false;
                    }
                }
            }
        }
        return true;
    }

    /** Structural membership alone never admits cyclic execution or a growing feedback route. */
    static <K> List<Set<K>> cyclicComponents(List<CraftPattern<K>> patterns) {
        int patternCount = patterns.size();
        if (patternCount == 0) return List.of();
        int cap = Math.min(Math.max(16, patternCount), 65_536);
        ArrayList<K> nodeList = new ArrayList<>(cap);
        boolean primitiveIds = patternCount > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<K, Integer> nodeIds = primitiveIds
                ? PrimitiveMapOps.newKeyIdMap(cap)
                : Maps.newHashMapWithExpectedSize(cap);
        int edgeCap = Math.max(16, patternCount * 2);
        int[] rawFrom = new int[edgeCap];
        int[] rawTo = new int[edgeCap];
        int rawEdgeCount = 0;
        int[] outBuf = new int[8];

        for (int p = 0; p < patternCount; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            CraftPattern<K> pattern = patterns.get(p);
            int primaryId = internNode(pattern.output(), nodeIds, nodeList, primitiveIds);
            var byproducts = pattern.byproducts();
            int bpSize = byproducts.size();
            int outCount = 1;
            outBuf[0] = primaryId;
            if (bpSize > 0) {
                if (outBuf.length < bpSize + 1) outBuf = new int[bpSize + 1];
                for (int b = 0; b < bpSize; b++) {
                    int bid = internNode(byproducts.get(b).key(), nodeIds, nodeList, primitiveIds);
                    boolean dup = false;
                    for (int k = 0; k < outCount; k++) {
                        if (outBuf[k] == bid) { dup = true; break; }
                    }
                    if (!dup) outBuf[outCount++] = bid;
                }
            }
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                int inId = internNode(input.key(), nodeIds, nodeList, primitiveIds);
                if (!isConsumedArc(input)) continue;
                int needed = rawEdgeCount + outCount;
                if (needed > rawFrom.length) {
                    int newLen = Math.max(needed, rawFrom.length << 1);
                    rawFrom = Arrays.copyOf(rawFrom, newLen);
                    rawTo = Arrays.copyOf(rawTo, newLen);
                }
                for (int o = 0; o < outCount; o++) {
                    rawFrom[rawEdgeCount] = inId;
                    rawTo[rawEdgeCount] = outBuf[o];
                    rawEdgeCount++;
                }
            }
        }

        int n = nodeList.size();
        if (n == 0 || rawEdgeCount == 0) return List.of();

        int[] rawDeg = new int[n];
        for (int e = 0; e < rawEdgeCount; e++) rawDeg[rawFrom[e]]++;
        int[] head = new int[n + 1];
        for (int i = 0; i < n; i++) head[i + 1] = head[i] + rawDeg[i];
        int[] writePos = Arrays.copyOf(head, n);
        int[] bucketTo = new int[rawEdgeCount];
        for (int e = 0; e < rawEdgeCount; e++) {
            int u = rawFrom[e];
            bucketTo[writePos[u]++] = rawTo[e];
        }

        // Deduplicate outgoing edges per vertex in-place while preserving first-seen neighbor order.
        int[] dedupHead = head;
        int[] dedupTo = bucketTo;
        boolean[] selfLoop = new boolean[n];
        int[] revDeg = new int[n];
        int uniqueEdges = compactOutgoingEdgesInPlace(n, dedupHead, dedupTo, revDeg, selfLoop);

        // Iterative Kosaraju on dense integer IDs, preserving exact SCC order and member order.
        int[] finished = new int[n];
        int finishedCount = 0;
        boolean[] visited = new boolean[n];
        int[] dfsNode = new int[n];
        int[] dfsEdge = new int[n];
        int dfsSteps = 0;
        for (int root = 0; root < n; root++) {
            if (visited[root]) continue;
            visited[root] = true;
            int sp = 0;
            dfsNode[0] = root;
            dfsEdge[0] = dedupHead[root];
            while (sp >= 0) {
                if ((dfsSteps++ & 1023) == 0) PlanningCancellation.check();
                int u = dfsNode[sp];
                int e = dfsEdge[sp];
                if (e < dedupHead[u + 1]) {
                    dfsEdge[sp] = e + 1;
                    int child = dedupTo[e];
                    if (!visited[child]) {
                        visited[child] = true;
                        sp++;
                        dfsNode[sp] = child;
                        dfsEdge[sp] = dedupHead[child];
                    }
                } else {
                    finished[finishedCount++] = u;
                    sp--;
                }
            }
        }

        int[] revHead = new int[n + 1];
        for (int i = 0; i < n; i++) revHead[i + 1] = revHead[i] + revDeg[i];
        int[] revPos = Arrays.copyOf(revHead, n);
        int[] revTo = new int[uniqueEdges];
        for (int u = 0; u < n; u++) {
            for (int e = dedupHead[u], end = dedupHead[u + 1]; e < end; e++) {
                int v = dedupTo[e];
                revTo[revPos[v]++] = u;
            }
        }

        List<Set<K>> cyclicComponents = new ArrayList<>();
        boolean[] assigned = new boolean[n];
        int[] revStack = dfsNode;
        int[] compBuf = dfsEdge;
        for (int i = finishedCount - 1; i >= 0; i--) {
            int root = finished[i];
            if (assigned[root]) continue;
            assigned[root] = true;
            int sp = 0;
            revStack[0] = root;
            int compSize = 0;
            while (sp >= 0) {
                if ((dfsSteps++ & 1023) == 0) PlanningCancellation.check();
                int u = revStack[sp--];
                compBuf[compSize++] = u;
                for (int e = revHead[u], end = revHead[u + 1]; e < end; e++) {
                    int prev = revTo[e];
                    if (!assigned[prev]) {
                        assigned[prev] = true;
                        revStack[++sp] = prev;
                    }
                }
            }
            if (compSize <= 1 && !selfLoop[root]) continue;
            // Keep structural membership even when non-growth cannot be proved. Such a component
            // still admits external cut leaves; membership itself never admits cyclic execution.
            Set<K> component = Sets.newLinkedHashSetWithExpectedSize(compSize);
            for (int c = 0; c < compSize; c++) component.add(nodeList.get(compBuf[c]));
            cyclicComponents.add(component);
        }
        return List.copyOf(cyclicComponents);
    }

    /** Compacts CSR outgoing edges in-place while recording reverse degrees and self-loops. */
    static int compactOutgoingEdgesInPlace(int n, int[] head, int[] to, int[] revDeg, boolean[] selfLoop) {
        int[] stamp = new int[n];
        int uniqueEdges = 0;
        int rowStart = head[0];
        for (int u = 0; u < n; u++) {
            int rowEnd = head[u + 1];
            head[u] = uniqueEdges;
            int mark = u + 1;
            for (int idx = rowStart; idx < rowEnd; idx++) {
                int v = to[idx];
                if (stamp[v] != mark) {
                    stamp[v] = mark;
                    to[uniqueEdges++] = v;
                    revDeg[v]++;
                    if (v == u) selfLoop[u] = true;
                }
            }
            rowStart = rowEnd;
        }
        head[n] = uniqueEdges;
        return uniqueEdges;
    }

    private static <K> int internNode(
            K key, Map<K, Integer> nodeIds, ArrayList<K> nodeList, boolean primitiveIds) {
        if (primitiveIds) {
            int next = nodeList.size();
            int existing = PrimitiveMapOps.putKeyIdIfAbsent(nodeIds, key, next);
            if (existing >= 0) return existing;
            nodeList.add(key);
            return next;
        }
        Integer existing = nodeIds.get(key);
        if (existing != null) return existing.intValue();
        int id = nodeList.size();
        nodeIds.put(key, id);
        nodeList.add(key);
        return id;
    }

    private static <K> List<CraftPattern<K>> stablePatterns(
            List<K> itemOrder,
            Map<K, List<CraftPattern<K>>> patternsByOutput) {
        int n = itemOrder.size();
        int total = 0;
        for (int i = 0; i < n; i++) {
            var patterns = patternsByOutput.get(itemOrder.get(i));
            if (patterns != null) total += patterns.size();
        }
        if (total == 0) return List.of();
        IdentityHashMap<CraftPattern<K>, Boolean> seen = new IdentityHashMap<>(total);
        List<CraftPattern<K>> result = new ArrayList<>(total);
        int step = 0;
        for (int i = 0; i < n; i++) {
            var patterns = patternsByOutput.get(itemOrder.get(i));
            if (patterns == null) continue;
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                if ((step++ & 255) == 0) PlanningCancellation.check();
                CraftPattern<K> pattern = patterns.get(p);
                if (seen.put(pattern, Boolean.TRUE) == null) result.add(pattern);
            }
        }
        return result;
    }

    /** A Petri pre-arc. A container remainder is represented as a matching post-arc below. */
    private static <K> boolean isConsumedArc(CraftInput<K> input) {
        return !input.returned() && input.reusableStockSource() == null;
    }

    /** An unchanged, graph-owned catalyst is a Petri read arc rather than material flow. */
    private static <K> boolean isReadArc(CraftInput<K> input) {
        return input.returned()
                && input.uses() == CraftInput.INFINITE_USES
                && input.remainder() == null
                && input.reusableStockSource() == null;
    }

    private static <K> Component<K> classify(
            Set<K> states,
            List<CraftPattern<K>> patterns,
            Map<K, Integer> itemRank) {
        List<Transition<K>> transitions = new ArrayList<>();
        boolean hasExternalProducer = false;
        for (CraftPattern<K> pattern : patterns) {
            Map<K, Long> inputs = new LinkedHashMap<>();
            boolean invalidInternalInput = false;
            for (CraftInput<K> input : pattern.inputs()) {
                if (!states.contains(input.key())) continue;
                if (!isConsumedArc(input)) {
                    invalidInternalInput = true;
                    break;
                }
                if (!mergeExact(inputs, input.key(), input.amount())) return null;
            }
            if (invalidInternalInput) return null;

            Map<K, Long> outputs = new LinkedHashMap<>();
            if (states.contains(pattern.output())
                    && !mergeExact(outputs, pattern.output(), pattern.outputAmount())) {
                return null;
            }
            for (CraftOutput<K> byproduct : pattern.byproducts()) {
                if (states.contains(byproduct.key())
                        && !mergeExact(outputs, byproduct.key(), byproduct.amount())) {
                    return null;
                }
            }
            // An acyclic producer may inject the first state and a sink may consume the final state.
            // Neither is a transition of the feedback machine itself.
            if (inputs.isEmpty() && !outputs.isEmpty()) {
                hasExternalProducer = true;
                continue;
            }
            if (inputs.isEmpty() || outputs.isEmpty()) continue;
            if (inputs.size() != 1 || outputs.size() != 1) return null;
            Map.Entry<K, Long> input = inputs.entrySet().iterator().next();
            Map.Entry<K, Long> output = outputs.entrySet().iterator().next();
            transitions.add(new Transition<>(
                    pattern, input.getKey(), input.getValue(), output.getKey(), output.getValue()));
        }
        if (transitions.isEmpty()) return null;

        Map<K, Transition<K>> consumerByState = new HashMap<>();
        Map<K, Transition<K>> producerByState = new HashMap<>();
        for (Transition<K> transition : transitions) {
            if (consumerByState.putIfAbsent(transition.input(), transition) != null
                    || producerByState.putIfAbsent(transition.output(), transition) != null) {
                return null;
            }
        }
        if (!consumerByState.keySet().equals(states)
                || !producerByState.keySet().equals(states)) {
            return null;
        }
        List<Transition<K>> cycle = new ArrayList<>(transitions.size());
        Set<CraftPattern<K>> visited = new HashSet<>();
        Transition<K> current = stableStart(transitions, itemRank);
        while (visited.add(current.pattern())) {
            cycle.add(current);
            current = consumerByState.get(current.output());
            if (current == null) return null;
        }
        if (current.pattern() != cycle.get(0).pattern() || cycle.size() != transitions.size()) {
            return null;
        }

        List<RoundVector<K>> firingVectors = primitiveFiringVectors(cycle);
        if (firingVectors.isEmpty()) return null; // strict gain or unrepresentable weighted round
        List<CraftPattern<K>> cyclePatterns = new ArrayList<>(cycle.size());
        for (Transition<K> transition : cycle) cyclePatterns.add(transition.pattern());
        List<K> stateOrder = new ArrayList<>(states);
        if (stateOrder.size() > 1) {
            stateOrder.sort((a, b) -> {
                Integer ra = itemRank.get(a);
                Integer rb = itemRank.get(b);
                return Integer.compare(ra != null ? ra : Integer.MAX_VALUE, rb != null ? rb : Integer.MAX_VALUE);
            });
        }
        return new Component<>(
                states, stateOrder, cyclePatterns, cycle, firingVectors, hasExternalProducer);
    }

    private static <K> Transition<K> stableStart(
            List<Transition<K>> transitions, Map<K, Integer> itemRank) {
        Transition<K> result = transitions.get(0);
        int resultRank = itemRank.getOrDefault(result.input(), Integer.MAX_VALUE);
        for (int i = 1; i < transitions.size(); i++) {
            Transition<K> candidate = transitions.get(i);
            int rank = itemRank.getOrDefault(candidate.input(), Integer.MAX_VALUE);
            if (rank < resultRank) {
                result = candidate;
                resultRank = rank;
            }
        }
        return result;
    }

    /**
     * Fallback for ordinary Petri SCCs with a positive integer place potential. The proof is
     * {@code sum(weight[input] * consumed) >= sum(weight[output] * produced)} for every internal
     * transition. This strictly generalizes the old unit-token test: for example
     * {@code 2A -> 3B + C} is conservative under {@code w(A)=2,w(B)=w(C)=1} even though its raw item
     * count grows. A returned infinite-use catalyst is a read arc and participates in enabling, but
     * not in the state equation.
     */
    private static <K> FallbackComponent<K> classifyFallback(
            Set<K> states,
            List<CraftPattern<K>> patterns,
            Map<K, Integer> itemRank) {
        List<CraftPattern<K>> internalPatterns = new ArrayList<>();
        for (int pi = 0, pLen = patterns.size(); pi < pLen; pi++) {
            CraftPattern<K> pattern = patterns.get(pi);
            boolean hasConsumedInput = false;
            boolean hasReadInput = false;
            boolean hasOutput = states.contains(pattern.output());
            var inputs = pattern.inputs();
            for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                CraftInput<K> input = inputs.get(si);
                if (!states.contains(input.key())) continue;
                if (isConsumedArc(input)) {
                    hasConsumedInput = true;
                } else if (isReadArc(input)) {
                    hasReadInput = true;
                } else {
                    return null;
                }
            }
            if (!hasOutput) {
                var byproducts = pattern.byproducts();
                for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                    if (states.contains(byproducts.get(bi).key())) {
                        hasOutput = true;
                        break;
                    }
                }
            }
            if (!hasOutput || (!hasConsumedInput && !hasReadInput)) continue;
            // A read arc cannot pay for newly produced state. Such a transition is a catalytic gain
            // source and belongs to the positive-feedback path, not this conservative certificate.
            if (!hasConsumedInput) return null;
            internalPatterns.add(pattern);
        }
        if (internalPatterns.isEmpty()) return null;
        List<K> stateOrder = new ArrayList<>(states);
        if (stateOrder.size() > 1) {
            stateOrder.sort((a, b) -> {
                Integer ra = itemRank.get(a);
                Integer rb = itemRank.get(b);
                return Integer.compare(ra != null ? ra : Integer.MAX_VALUE, rb != null ? rb : Integer.MAX_VALUE);
            });
        }
        Map<K, Long> potential = positiveNonGrowingPotential(stateOrder, internalPatterns);
        if (potential == null) return null;
        return new FallbackComponent<>(states, stateOrder, internalPatterns, potential);
    }

    /**
     * Finds a bounded positive integer solution of {@code w * C_t <= 0}. Writing
     * {@code w_i = u_i + 1} turns positivity into the solver's native non-negative domain and each
     * transition into one exact integer inequality. Failure is conservative: a large or difficult
     * SCC is simply not certified by this path.
     */
    private static <K> Map<K, Long> positiveNonGrowingPotential(
            List<K> states, List<CraftPattern<K>> patterns) {
        if (states.size() > MAX_POTENTIAL_STATES || patterns.size() > MAX_POTENTIAL_PATTERNS) {
            return null;
        }
        Map<K, Integer> stateIndex = Maps.newHashMapWithExpectedSize(states.size());
        for (int state = 0; state < states.size(); state++) {
            stateIndex.put(states.get(state), state);
        }
        int stateCount = states.size();
        CompiledFallbackPattern[] compiled = compileFallbackPatterns(patterns, stateIndex, stateCount);
        List<BoundedIntegerLinearSolver.Constraint> constraints = new ArrayList<>(patterns.size());
        boolean unitPotential = true;
        BigInteger[] difference = new BigInteger[stateCount];
        for (int p = 0; p < compiled.length; p++) {
            CompiledFallbackPattern cp = compiled[p];
            cp.ensureBig();
            Arrays.fill(difference, BigInteger.ZERO);
            for (int j = 0; j < cp.consumedIds.length; j++) {
                int idx = cp.consumedIds[j];
                difference[idx] = difference[idx].add(cp.consumedAmts[j]);
            }
            for (int j = 0; j < cp.outIds.length; j++) {
                int idx = cp.outIds[j];
                difference[idx] = difference[idx].subtract(cp.outAmts[j]);
            }

            BigInteger unitDifference = BigInteger.ZERO;
            long[] coefficients = new long[stateCount];
            for (int state = 0; state < stateCount; state++) {
                BigInteger coefficient = difference[state];
                if (coefficient.bitLength() > 63) return null;
                coefficients[state] = coefficient.longValueExact();
                unitDifference = unitDifference.add(coefficient);
            }
            if (unitDifference.signum() < 0) unitPotential = false;
            BigInteger minimum = unitDifference.negate();
            if (minimum.bitLength() > 63) return null;
            constraints.add(new BoundedIntegerLinearSolver.Constraint(
                    coefficients, minimum.longValueExact()));
        }
        if (unitPotential) {
            Map<K, Long> result = Maps.newLinkedHashMapWithExpectedSize(stateCount);
            for (int i = 0; i < stateCount; i++) result.put(states.get(i), 1L);
            return Map.copyOf(result);
        }

        // Do not partition the planning deadline per SCC. This proof may use all time remaining in
        // the one enclosing planning attempt; later work observes the same shared wall-clock budget.
        long availableNanos = PlanningCancellation.remainingNanos(Long.MAX_VALUE);
        if (availableNanos <= 0L) return null;
        BoundedIntegerLinearSolver.Result solved = BoundedIntegerLinearSolver.solve(
                stateCount,
                constraints,
                MAX_POTENTIAL_WEIGHT - 1L,
                MAX_POTENTIAL_INTEGER_NODES,
                BoundedIntegerLinearSolver.WorkBudget.wallClockBounded(
                        MAX_POTENTIAL_TABLEAU_CELLS,
                        MAX_POTENTIAL_CELL_WORK,
                        availableNanos));
        if (!solved.solved()) return null;
        long[] offsets = solved.values();
        long[] weights = new long[stateCount];
        Map<K, Long> result = Maps.newLinkedHashMapWithExpectedSize(stateCount);
        for (int state = 0; state < stateCount; state++) {
            long w = Math.addExact(offsets[state], 1L);
            weights[state] = w;
            result.put(states.get(state), w);
        }
        return weightedNonGrowing(weights, compiled) ? Map.copyOf(result) : null;
    }

    private static boolean weightedNonGrowing(
            long[] weights, CompiledFallbackPattern[] compiled) {
        for (int p = 0; p < compiled.length; p++) {
            CompiledFallbackPattern cp = compiled[p];
            cp.ensureBig();
            BigInteger consumed = BigInteger.ZERO;
            BigInteger produced = BigInteger.ZERO;
            for (int j = 0; j < cp.consumedIds.length; j++) {
                consumed = consumed.add(cp.consumedAmts[j]
                        .multiply(BigInteger.valueOf(weights[cp.consumedIds[j]])));
            }
            for (int j = 0; j < cp.outIds.length; j++) {
                produced = produced.add(cp.outAmts[j]
                        .multiply(BigInteger.valueOf(weights[cp.outIds[j]])));
            }
            if (produced.compareTo(consumed) > 0) return false;
        }
        return true;
    }

    /**
     * Minimal positive transition ratio for one weighted round. Every state except the stable cut is
     * exactly balanced; the cut may lose tokens but must never gain them. This is the weighted form
     * of the old "fire every transition once" model.
     */
    private static <K> List<RoundVector<K>> primitiveFiringVectors(
            List<Transition<K>> stableCycle) {
        // A balanced cycle has one primitive firing vector, independent of the cut.
        // Prove that once instead of rebuilding identical BigInteger arrays for every rotation.
        BigInteger gainNumerator = BigInteger.ONE;
        BigInteger gainDenominator = BigInteger.ONE;
        for (var transition : stableCycle) {
            PlanningCancellation.check();
            gainNumerator = gainNumerator.multiply(BigInteger.valueOf(transition.outputAmount()));
            gainDenominator = gainDenominator.multiply(BigInteger.valueOf(transition.inputAmount()));
            var gcd = gainNumerator.gcd(gainDenominator);
            gainNumerator = gainNumerator.divide(gcd);
            gainDenominator = gainDenominator.divide(gcd);
        }
        if (gainNumerator.equals(gainDenominator)) {
            var vector = primitiveFiringVector(stableCycle);
            return vector == null ? List.of() : List.of(new RoundVector<>(vector));
        }
        List<RoundVector<K>> result = new ArrayList<>(stableCycle.size());
        Set<Map<CraftPattern<K>, Long>> seen = new HashSet<>();
        for (int start = 0; start < stableCycle.size(); start++) {
            PlanningCancellation.check();
            List<Transition<K>> rotated = new ArrayList<>(stableCycle.size());
            for (int offset = 0; offset < stableCycle.size(); offset++) {
                if ((offset & 63) == 0) PlanningCancellation.check();
                rotated.add(stableCycle.get((start + offset) % stableCycle.size()));
            }
            Map<CraftPattern<K>, Long> vector = primitiveFiringVector(rotated);
            if (vector != null && seen.add(vector)) result.add(new RoundVector<>(vector));
        }
        return List.copyOf(result);
    }

    private static <K> Map<CraftPattern<K>, Long> primitiveFiringVector(
            List<Transition<K>> cycle) {
        int size = cycle.size();
        BigInteger[] numerators = new BigInteger[size];
        BigInteger[] denominators = new BigInteger[size];
        numerators[0] = BigInteger.ONE;
        denominators[0] = BigInteger.ONE;
        for (int i = 1; i < size; i++) {
            PlanningCancellation.check();
            Transition<K> previous = cycle.get(i - 1);
            Transition<K> current = cycle.get(i);
            BigInteger numerator = numerators[i - 1]
                    .multiply(BigInteger.valueOf(previous.outputAmount()));
            BigInteger denominator = denominators[i - 1]
                    .multiply(BigInteger.valueOf(current.inputAmount()));
            BigInteger gcd = numerator.gcd(denominator);
            numerators[i] = numerator.divide(gcd);
            denominators[i] = denominator.divide(gcd);
        }

        BigInteger commonDenominator = BigInteger.ONE;
        for (BigInteger denominator : denominators) {
            PlanningCancellation.check();
            commonDenominator = lcm(commonDenominator, denominator);
            if (commonDenominator.compareTo(BigInteger.valueOf(Sat.SAT)) > 0) return null;
        }
        BigInteger[] firings = new BigInteger[size];
        BigInteger commonGcd = BigInteger.ZERO;
        for (int i = 0; i < size; i++) {
            PlanningCancellation.check();
            firings[i] = numerators[i].multiply(commonDenominator.divide(denominators[i]));
            commonGcd = commonGcd.signum() == 0 ? firings[i] : commonGcd.gcd(firings[i]);
        }
        if (commonGcd.signum() <= 0) return null;
        for (int i = 0; i < size; i++) {
            PlanningCancellation.check();
            firings[i] = firings[i].divide(commonGcd);
        }

        Transition<K> first = cycle.get(0);
        Transition<K> last = cycle.get(size - 1);
        BigInteger consumedAtCut = firings[0]
                .multiply(BigInteger.valueOf(first.inputAmount()));
        BigInteger producedAtCut = firings[size - 1]
                .multiply(BigInteger.valueOf(last.outputAmount()));
        if (producedAtCut.compareTo(consumedAtCut) > 0) return null;

        Map<CraftPattern<K>, Long> result = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            if (firings[i].signum() <= 0
                    || firings[i].compareTo(BigInteger.valueOf(Sat.SAT)) > 0) {
                return null;
            }
            result.put(cycle.get(i).pattern(), firings[i].longValueExact());
        }
        return result;
    }

    /**
     * Canonical executable prefix markings for the actual firing multiset. Requested amounts are
     * decomposed into a primitive weighted round repeated in closed form plus one bounded residual.
     * When a primitive vector is too wide for exact per-firing replay, grouped rotations remain a
     * sound (possibly non-minimal) fallback.
     */
    public static <K> List<ScheduleOption<K>> scheduleOptions(
            Component<K> component, Map<CraftPattern<K>, Long> fired) {
        List<Transition<K>> cycle = component.cycle();
        int size = cycle.size();
        long[] actual = new long[size];
        for (int i = 0; i < size; i++) {
            CraftPattern<K> pattern = cycle.get(i).pattern();
            actual[i] = fired.getOrDefault(pattern, 0L);
            if (actual[i] <= 0L) return List.of();
        }

        List<ScheduleOption<K>> result = new ArrayList<>();
        Set<Map<K, BigInteger>> seenRequirements = new HashSet<>();
        outer:
        for (RoundVector<K> roundVector : component.firingVectors()) {
            long[] vector = new long[size];
            long rounds = Long.MAX_VALUE;
            for (int i = 0; i < size; i++) {
                vector[i] = roundVector.firings().getOrDefault(cycle.get(i).pattern(), 0L);
                if (vector[i] <= 0L) continue outer;
                rounds = Math.min(rounds, actual[i] / vector[i]);
            }
            if (rounds == Long.MAX_VALUE) continue;

            long[] residual = new long[size];
            for (int i = 0; i < size; i++) {
                residual[i] = actual[i] - rounds * vector[i];
            }
            List<ScheduleOption<K>> roundOptions = rounds > 0L
                    ? schedulesForCounts(cycle, vector)
                    : List.of(zeroSchedule());
            List<ScheduleOption<K>> residualOptions = anyPositive(residual)
                    ? schedulesForCounts(cycle, residual)
                    : List.of(zeroSchedule());
            for (ScheduleOption<K> round : roundOptions) {
                ScheduleOption<K> repeated = repeat(round, rounds, component.states());
                if (repeated == null) continue;
                for (ScheduleOption<K> residualSchedule : residualOptions) {
                    ScheduleOption<K> roundsThenResidual = compose(
                            repeated, residualSchedule, component.states());
                    if (seenRequirements.add(roundsThenResidual.required())) {
                        result.add(roundsThenResidual);
                        if (result.size() >= MAX_SCHEDULE_OPTIONS) break outer;
                    }
                    ScheduleOption<K> residualThenRounds = compose(
                            residualSchedule, repeated, component.states());
                    if (seenRequirements.add(residualThenRounds.required())) {
                        result.add(residualThenRounds);
                        if (result.size() >= MAX_SCHEDULE_OPTIONS) break outer;
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    /**
     * Deterministic prefix schedules for an arbitrary proven non-growing ordinary SCC. Small and
     * normally behaving firing multisets are replayed by enabled transition batches. If replay does
     * not converge within a fixed amount-independent work cap, the remaining firings are grouped in
     * stable order and topped up conservatively. Every returned marking is therefore executable;
     * only its minimality may degrade on a complicated Petri net.
     */
    public static <K> List<ScheduleOption<K>> scheduleOptions(
            FallbackComponent<K> component, Map<CraftPattern<K>, Long> fired) {
        return fixedCountSchedules(component.states(), component.patterns(), fired);
    }

    /**
     * Prefix evidence for already selected, finite firing counts. This does not admit a new route:
     * non-growth is needed when choosing counts, not when checking a concrete sequence's inputs.
     */
    static <K> List<ScheduleOption<K>> fixedCountSchedules(
            Set<K> states, List<CraftPattern<K>> patterns, Map<CraftPattern<K>, Long> fired) {
        List<CraftPattern<K>> active = new ArrayList<>();
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            if (fired.getOrDefault(pattern, 0L) > 0L) active.add(pattern);
        }
        if (active.isEmpty()) return List.of();

        int stateCount = states.size();
        @SuppressWarnings("unchecked")
        K[] stateKeys = (K[]) new Object[stateCount];
        Map<K, Integer> stateIndex = Maps.newHashMapWithExpectedSize(stateCount);
        int idx = 0;
        for (K state : states) {
            stateKeys[idx] = state;
            stateIndex.put(state, idx);
            idx++;
        }
        CompiledFallbackPattern[] compiled = compileFallbackPatterns(active, stateIndex, stateCount);
        boolean allLong = true;
        for (int i = 0; i < compiled.length; i++) {
            if (!compiled[i].fitsLong) {
                allLong = false;
                break;
            }
        }
        long[] initialFirings = new long[active.size()];
        for (int i = 0; i < active.size(); i++) {
            initialFirings[i] = fired.getOrDefault(active.get(i), 0L);
        }
        Map<K, BigInteger> delta = allLong
                ? fallbackDeltaLong(stateKeys, compiled, initialFirings)
                : null;
        if (delta == null) delta = fallbackDelta(stateKeys, compiled, initialFirings);

        int starts = Math.min(active.size(), MAX_FALLBACK_STARTS);
        int replaySteps = Math.max(1, Math.min(MAX_FALLBACK_REPLAY_STEPS,
                MAX_FALLBACK_PATTERN_PROBES / starts / active.size()));
        boolean skipCheckpoints = allLong;
        long totalFirings = 0L;
        if (allLong) {
            long halfSteps = replaySteps >>> 1;
            for (int i = 0; i < initialFirings.length; i++) {
                totalFirings += initialFirings[i];
                if (totalFirings < 0L || totalFirings > halfSteps) {
                    skipCheckpoints = false;
                    break;
                }
            }
        }
        LongReplayScratch scratch = allLong
                ? new LongReplayScratch(stateCount, active.size(), !skipCheckpoints, Math.min(replaySteps, 64))
                : null;
        List<ScheduleOption<K>> result = new ArrayList<>(starts);
        Set<Map<K, BigInteger>> seen = new HashSet<>();
        for (int start = 0; start < starts; start++) {
            PlanningCancellation.check();
            ScheduleOption<K> option = allLong
                    ? replayFallbackLong(stateKeys, compiled, initialFirings, totalFirings, skipCheckpoints,
                            delta, start, replaySteps, scratch)
                    : null;
            if (option == null) {
                option = replayFallback(stateKeys, compiled, initialFirings, delta, start, replaySteps);
            }
            if (seen.add(option.required())) result.add(option);
        }
        return List.copyOf(result);
    }

    private static <K> CompiledFallbackPattern[] compileFallbackPatterns(
            List<CraftPattern<K>> patterns, Map<K, Integer> stateIndex, int stateCount) {
        int count = patterns.size();
        CompiledFallbackPattern[] result = new CompiledFallbackPattern[count];
        long[] consumed = new long[stateCount];
        long[] read = new long[stateCount];
        long[] output = new long[stateCount];
        boolean[] hasConsumed = new boolean[stateCount];
        boolean[] hasOut = new boolean[stateCount];
        int[] consumedOrder = new int[stateCount];
        int[] reqOrder = new int[stateCount];
        int[] outOrder = new int[stateCount];
        boolean[] inReq = new boolean[stateCount];
        for (int p = 0; p < count; p++) {
            CraftPattern<K> pattern = patterns.get(p);
            int consumedLen = 0, reqLen = 0, outLen = 0;
            boolean overflow = false;
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                Integer sidObj = stateIndex.get(input.key());
                if (sidObj == null) continue;
                int sid = sidObj.intValue();
                if (isConsumedArc(input)) {
                    long amt = input.amount();
                    if (!hasConsumed[sid]) {
                        hasConsumed[sid] = true;
                        consumed[sid] = amt;
                        consumedOrder[consumedLen++] = sid;
                    } else {
                        long sum = consumed[sid] + amt;
                        if (sum < 0L) overflow = true;
                        consumed[sid] = sum;
                    }
                    if (!inReq[sid]) {
                        inReq[sid] = true;
                        reqOrder[reqLen++] = sid;
                    }
                } else if (isReadArc(input)) {
                    long sum = read[sid] + input.amount();
                    if (sum < 0L) overflow = true;
                    read[sid] = sum;
                }
            }
            // Append read-only keys after consumed keys to preserve fallbackOneFiringRequirements order.
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                if (!isReadArc(input)) continue;
                Integer sidObj = stateIndex.get(input.key());
                if (sidObj == null) continue;
                int sid = sidObj.intValue();
                if (!inReq[sid]) {
                    inReq[sid] = true;
                    reqOrder[reqLen++] = sid;
                }
            }
            Integer primarySid = stateIndex.get(pattern.output());
            if (primarySid != null) {
                int sid = primarySid.intValue();
                hasOut[sid] = true;
                output[sid] = pattern.outputAmount();
                outOrder[outLen++] = sid;
            }
            var byproducts = pattern.byproducts();
            for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                CraftOutput<K> bp = byproducts.get(b);
                Integer sidObj = stateIndex.get(bp.key());
                if (sidObj == null) continue;
                int sid = sidObj.intValue();
                long amt = bp.amount();
                if (!hasOut[sid]) {
                    hasOut[sid] = true;
                    output[sid] = amt;
                    outOrder[outLen++] = sid;
                } else {
                    long sum = output[sid] + amt;
                    if (sum < 0L) overflow = true;
                    output[sid] = sum;
                }
            }

            if (!overflow) {
                for (int i = 0; i < reqLen; i++) {
                    int sid = reqOrder[i];
                    if (consumed[sid] + read[sid] < 0L) {
                        overflow = true;
                        break;
                    }
                }
            }

            if (overflow) {
                result[p] = compileFallbackPatternBig(pattern, stateIndex, stateCount);
            } else {
                int[] cIds = Arrays.copyOf(consumedOrder, consumedLen);
                long[] cLongs = new long[consumedLen];
                for (int i = 0; i < consumedLen; i++) cLongs[i] = consumed[cIds[i]];

                int[] rIds = Arrays.copyOf(reqOrder, reqLen);
                long[] rLongs = new long[reqLen];
                long[] seqLoss = new long[reqLen];
                for (int i = 0; i < reqLen; i++) {
                    int sid = rIds[i];
                    long c = consumed[sid];
                    rLongs[i] = c + read[sid];
                    long loss = c - output[sid];
                    seqLoss[i] = loss > 0L ? loss : 0L;
                }

                int[] oIds = Arrays.copyOf(outOrder, outLen);
                long[] oLongs = new long[outLen];
                for (int i = 0; i < outLen; i++) oLongs[i] = output[oIds[i]];

                result[p] = new CompiledFallbackPattern(cIds, cLongs, rIds, rLongs, oIds, oLongs, seqLoss);
            }

            for (int i = 0; i < consumedLen; i++) {
                int sid = consumedOrder[i];
                consumed[sid] = 0L;
                hasConsumed[sid] = false;
            }
            for (int i = 0; i < reqLen; i++) {
                int sid = reqOrder[i];
                read[sid] = 0L;
                inReq[sid] = false;
            }
            for (int i = 0; i < outLen; i++) {
                int sid = outOrder[i];
                output[sid] = 0L;
                hasOut[sid] = false;
            }
        }
        return result;
    }

    private static <K> CompiledFallbackPattern compileFallbackPatternBig(
            CraftPattern<K> pattern, Map<K, Integer> stateIndex, int stateCount) {
        BigInteger[] consumed = new BigInteger[stateCount];
        BigInteger[] read = new BigInteger[stateCount];
        BigInteger[] output = new BigInteger[stateCount];
        int[] consumedOrder = new int[stateCount];
        int[] reqOrder = new int[stateCount];
        int[] outOrder = new int[stateCount];
        boolean[] inReq = new boolean[stateCount];
        int consumedLen = 0, reqLen = 0, outLen = 0;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            Integer sidObj = stateIndex.get(input.key());
            if (sidObj == null) continue;
            int sid = sidObj.intValue();
            if (isConsumedArc(input)) {
                BigInteger amt = BigInteger.valueOf(input.amount());
                if (consumed[sid] == null) {
                    consumed[sid] = amt;
                    consumedOrder[consumedLen++] = sid;
                } else {
                    consumed[sid] = consumed[sid].add(amt);
                }
                if (!inReq[sid]) {
                    inReq[sid] = true;
                    reqOrder[reqLen++] = sid;
                }
            } else if (isReadArc(input)) {
                BigInteger amt = BigInteger.valueOf(input.amount());
                read[sid] = read[sid] == null ? amt : read[sid].add(amt);
            }
        }
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (!isReadArc(input)) continue;
            Integer sidObj = stateIndex.get(input.key());
            if (sidObj == null) continue;
            int sid = sidObj.intValue();
            if (!inReq[sid]) {
                inReq[sid] = true;
                reqOrder[reqLen++] = sid;
            }
        }
        Integer primarySid = stateIndex.get(pattern.output());
        if (primarySid != null) {
            int sid = primarySid.intValue();
            output[sid] = BigInteger.valueOf(pattern.outputAmount());
            outOrder[outLen++] = sid;
        }
        var byproducts = pattern.byproducts();
        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
            CraftOutput<K> bp = byproducts.get(b);
            Integer sidObj = stateIndex.get(bp.key());
            if (sidObj == null) continue;
            int sid = sidObj.intValue();
            BigInteger amt = BigInteger.valueOf(bp.amount());
            if (output[sid] == null) {
                output[sid] = amt;
                outOrder[outLen++] = sid;
            } else {
                output[sid] = output[sid].add(amt);
            }
        }
        int[] cIds = Arrays.copyOf(consumedOrder, consumedLen);
        BigInteger[] cAmts = new BigInteger[consumedLen];
        for (int i = 0; i < consumedLen; i++) cAmts[i] = consumed[cIds[i]];

        int[] rIds = Arrays.copyOf(reqOrder, reqLen);
        BigInteger[] rAmts = new BigInteger[reqLen];
        BigInteger[] seqLoss = new BigInteger[reqLen];
        for (int i = 0; i < reqLen; i++) {
            int sid = rIds[i];
            BigInteger c = consumed[sid] == null ? BigInteger.ZERO : consumed[sid];
            BigInteger r = read[sid] == null ? BigInteger.ZERO : read[sid];
            BigInteger o = output[sid] == null ? BigInteger.ZERO : output[sid];
            rAmts[i] = c.add(r);
            BigInteger loss = c.subtract(o);
            seqLoss[i] = loss.signum() > 0 ? loss : BigInteger.ZERO;
        }

        int[] oIds = Arrays.copyOf(outOrder, outLen);
        BigInteger[] oAmts = new BigInteger[outLen];
        for (int i = 0; i < outLen; i++) oAmts[i] = output[oIds[i]];

        return new CompiledFallbackPattern(cIds, cAmts, rIds, rAmts, oIds, oAmts, seqLoss);
    }

    /** Exact primitive-long replay fast path; returns {@code null} on any long overflow so caller retries in BigInteger. */
    private static <K> ScheduleOption<K> replayFallbackLong(
            K[] stateKeys,
            CompiledFallbackPattern[] patterns,
            long[] initialFirings,
            long totalFirings,
            boolean skipCheckpoints,
            Map<K, BigInteger> delta,
            int start,
            int replaySteps,
            LongReplayScratch scratch) {
        int patternCount = patterns.length;
        int stateCount = stateKeys.length;
        scratch.reset(initialFirings);
        long[] remaining = scratch.remaining;
        long[] balance = scratch.balance;
        long[] required = scratch.baseRequired;
        int cursor = start;
        int steps = 0;
        boolean seeded = false;
        boolean requiredShared = false;
        try {
            if (skipCheckpoints) {
                long remSum = totalFirings;
                while (remSum > 0L && steps++ < replaySteps) {
                    if ((steps & 63) == 0) PlanningCancellation.check();
                    int selected = -1;
                    for (int offset = 0; offset < patternCount; offset++) {
                        int index = cursor + offset;
                        if (index >= patternCount) index -= patternCount;
                        if (remaining[index] <= 0L) continue;
                        if (fallbackEnabledLong(patterns[index], balance)) {
                            selected = index;
                            break;
                        }
                    }
                    if (selected < 0) {
                        selected = seeded
                                ? bestFallbackCutLong(patterns, remaining, balance, required, cursor)
                                : nextRemaining(remaining, start);
                        topUpFallbackLong(patterns[selected], 1L, balance, required, false);
                        seeded = true;
                        cursor = selected;
                        continue;
                    }
                    fireFallbackLong(patterns[selected], 1L, balance);
                    remaining[selected]--;
                    remSum--;
                    cursor = selected + 1 == patternCount ? 0 : selected + 1;
                }
            } else {
                while (anyPositive(remaining) && steps++ < replaySteps) {
                    if ((steps & 63) == 0) PlanningCancellation.check();
                    int selected = -1;
                    for (int offset = 0; offset < patternCount; offset++) {
                        int index = cursor + offset;
                        if (index >= patternCount) index -= patternCount;
                        if (remaining[index] <= 0L) continue;
                        if (fallbackEnabledLong(patterns[index], balance)) {
                            selected = index;
                            break;
                        }
                    }
                    if (selected < 0) {
                        selected = seeded
                                ? bestFallbackCutLong(patterns, remaining, balance, required, cursor)
                                : nextRemaining(remaining, start);
                        if (requiredShared) {
                            required = required.clone();
                            requiredShared = false;
                        }
                        topUpFallbackLong(patterns[selected], 1L, balance, required, false);
                        seeded = true;
                        cursor = selected;
                        continue;
                    }

                    int prevEntry = scratch.findOrPut(cursor, balance, remaining, required);
                    if (prevEntry >= 0) {
                        long[] updated = fastForwardRepeatedPrefixLong(
                                scratch.remainingPool, prevEntry * patternCount, scratch.reqRefs[prevEntry],
                                remaining, required);
                        if (updated != null) {
                            required = updated;
                            scratch.updateEntry(prevEntry, remaining, required);
                            requiredShared = true;
                            continue;
                        }
                        scratch.updateEntry(prevEntry, remaining, required);
                        requiredShared = true;
                    } else {
                        requiredShared = true;
                    }

                    fireFallbackLong(patterns[selected], 1L, balance);
                    remaining[selected]--;
                    cursor = selected + 1 == patternCount ? 0 : selected + 1;
                    if (steps == patternCount + (seeded ? 1 : 0) && cursor == start && scratch.entryCount == patternCount) {
                        steps += advanceGrowingRotations(scratch, required, start, replaySteps - steps);
                    }
                }

                if (anyPositive(remaining)) {
                    for (int offset = 0; offset < patternCount; offset++) {
                        int index = start + offset;
                        if (index >= patternCount) index -= patternCount;
                        long times = remaining[index];
                        if (times <= 0L) continue;
                        topUpFallbackLong(patterns[index], times, balance, required, true);
                        fireFallbackLong(patterns[index], times, balance);
                        remaining[index] = 0L;
                    }
                }
            }
        } catch (ArithmeticException overflow) {
            return null;
        }
        Map<K, BigInteger> requiredMap = new LinkedHashMap<>();
        for (int s = 0; s < stateCount; s++) {
            if (required[s] > 0L) requiredMap.put(stateKeys[s], BigInteger.valueOf(required[s]));
        }
        return new ScheduleOption<>(requiredMap, delta);
    }

    /**
     * A complete first rotation in cursor order can repeat without a new
     * top-up when no balance fell. Strict growth in at least one state
     * means that the checkpoint at each cursor can never repeat. Charge
     * the skipped steps and keep the last rotation explicit, including
     * its intermediate overflow checks. Never cross a change of active set.
     */
    private static int advanceGrowingRotations(LongReplayScratch scratch, long[] required, int start, int stepsLeft) {
        int width = scratch.patternCount;
        int rounds = stepsLeft / width - 1;
        if (rounds <= 0 || scratch.reqRefs[0] != required) return 0;
        int needed = com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(stepsLeft, width);
        for (int i = 0; i < width; i++) {
            if (scratch.cursors[i] != (start + i) % width || scratch.remaining[i] < needed) return 0;
        }
        boolean growing = false;
        for (int s = 0; s < scratch.stateCount; s++) {
            if (scratch.balance[s] < scratch.balancePool[s]) return 0;
            growing |= scratch.balance[s] > scratch.balancePool[s];
        }
        if (!growing) return 0;
        for (int s = 0; s < scratch.stateCount; s++) {
            long gain = scratch.balance[s] - scratch.balancePool[s];
            scratch.balance[s] = Math.addExact(scratch.balance[s], Math.multiplyExact(gain, rounds));
        }
        for (int i = 0; i < width; i++) scratch.remaining[i] -= rounds;
        return rounds * width;
    }

    private static long[] fastForwardRepeatedPrefixLong(
            long[] remainingPool,
            int prevRemOff,
            long[] prevReq,
            long[] remaining,
            long[] required) {
        long repetitions = Long.MAX_VALUE;
        boolean progressed = false;
        for (int i = 0; i < remaining.length; i++) {
            long blockFirings = remainingPool[prevRemOff + i] - remaining[i];
            if (blockFirings < 0L) return null;
            if (blockFirings == 0L) continue;
            progressed = true;
            repetitions = Math.min(repetitions, remaining[i] / blockFirings);
        }
        if (!progressed || repetitions <= 0L || repetitions == Long.MAX_VALUE) return null;

        int stateCount = required.length;
        boolean hasTopUp = false;
        for (int s = 0; s < stateCount; s++) {
            long diff = required[s] - prevReq[s];
            if (diff < 0L) return null;
            if (diff > 0L) hasTopUp = true;
        }
        if (hasTopUp && --repetitions <= 0L) return null;

        long[] result = required;
        if (hasTopUp) {
            long[] updated = required.clone();
            for (int s = 0; s < stateCount; s++) {
                long diff = required[s] - prevReq[s];
                if (diff > 0L) {
                    updated[s] = Math.addExact(updated[s], Math.multiplyExact(diff, repetitions));
                }
            }
            result = updated;
        }
        for (int i = 0; i < remaining.length; i++) {
            long blockFirings = remainingPool[prevRemOff + i] - remaining[i];
            if (blockFirings != 0L) remaining[i] -= blockFirings * repetitions;
        }
        return result;
    }

    private static int bestFallbackCutLong(
            CompiledFallbackPattern[] patterns,
            long[] remaining,
            long[] balance,
            long[] required,
            int start) {
        int best = -1;
        int bestNewKinds = Integer.MAX_VALUE;
        int bestKinds = Integer.MAX_VALUE;
        long bestTotal = Long.MAX_VALUE;
        int patternCount = patterns.length;
        for (int offset = 0; offset < patternCount; offset++) {
            int index = (start + offset) % patternCount;
            if (remaining[index] <= 0L) continue;
            int newKinds = 0;
            int kinds = 0;
            long total = 0L;
            CompiledFallbackPattern cp = patterns[index];
            int[] reqIds = cp.reqIds;
            long[] reqLongs = cp.reqLongs;
            for (int j = 0; j < reqIds.length; j++) {
                int sid = reqIds[j];
                long shortage = reqLongs[j] - balance[sid];
                if (shortage > 0L) {
                    kinds++;
                    if (required[sid] == 0L) newKinds++;
                    total = Math.addExact(total, shortage);
                }
            }
            if (best < 0 || newKinds < bestNewKinds
                    || (newKinds == bestNewKinds && kinds < bestKinds)
                    || (newKinds == bestNewKinds && kinds == bestKinds && total < bestTotal)) {
                best = index;
                bestNewKinds = newKinds;
                bestKinds = kinds;
                bestTotal = total;
            }
        }
        if (best < 0) throw new IllegalStateException("firing count underflow");
        return best;
    }

    private static boolean fallbackEnabledLong(CompiledFallbackPattern pattern, long[] balance) {
        int[] reqIds = pattern.reqIds;
        long[] reqLongs = pattern.reqLongs;
        for (int j = 0; j < reqIds.length; j++) {
            if (balance[reqIds[j]] < reqLongs[j]) return false;
        }
        return true;
    }

    private static void topUpFallbackLong(
            CompiledFallbackPattern pattern,
            long times,
            long[] balance,
            long[] required,
            boolean sequentialBlock) {
        int[] reqIds = pattern.reqIds;
        long[] reqLongs = pattern.reqLongs;
        long[] seqLoss = pattern.seqLossLongs;
        long timesMinusOne = sequentialBlock ? times - 1L : 0L;
        for (int j = 0; j < reqIds.length; j++) {
            int sid = reqIds[j];
            long demand = sequentialBlock
                    ? Math.addExact(reqLongs[j], Math.multiplyExact(seqLoss[j], timesMinusOne))
                    : (times == 1L ? reqLongs[j] : Math.multiplyExact(reqLongs[j], times));
            long shortage = Math.subtractExact(demand, balance[sid]);
            if (shortage <= 0L) continue;
            balance[sid] = demand;
            required[sid] = Math.addExact(required[sid], shortage);
        }
    }

    private static void fireFallbackLong(
            CompiledFallbackPattern pattern,
            long times,
            long[] balance) {
        int[] cIds = pattern.consumedIds;
        long[] cLongs = pattern.consumedLongs;
        int[] oIds = pattern.outIds;
        long[] oLongs = pattern.outLongs;
        if (times == 1L) {
            for (int j = 0; j < cIds.length; j++) {
                int sid = cIds[j];
                balance[sid] = Math.subtractExact(balance[sid], cLongs[j]);
            }
            for (int j = 0; j < oIds.length; j++) {
                int sid = oIds[j];
                balance[sid] = Math.addExact(balance[sid], oLongs[j]);
            }
            return;
        }
        for (int j = 0; j < cIds.length; j++) {
            int sid = cIds[j];
            balance[sid] = Math.subtractExact(balance[sid], Math.multiplyExact(cLongs[j], times));
        }
        for (int j = 0; j < oIds.length; j++) {
            int sid = oIds[j];
            balance[sid] = Math.addExact(balance[sid], Math.multiplyExact(oLongs[j], times));
        }
    }

    private static <K> Map<K, BigInteger> fallbackDeltaLong(
            K[] stateKeys,
            CompiledFallbackPattern[] patterns,
            long[] initialFirings) {
        int stateCount = stateKeys.length;
        long[] net = new long[stateCount];
        try {
            for (int p = 0; p < patterns.length; p++) {
                long times = initialFirings[p];
                CompiledFallbackPattern cp = patterns[p];
                for (int j = 0; j < cp.consumedIds.length; j++) {
                    int sid = cp.consumedIds[j];
                    net[sid] = Math.subtractExact(net[sid], Math.multiplyExact(cp.consumedLongs[j], times));
                }
                for (int j = 0; j < cp.outIds.length; j++) {
                    int sid = cp.outIds[j];
                    net[sid] = Math.addExact(net[sid], Math.multiplyExact(cp.outLongs[j], times));
                }
            }
        } catch (ArithmeticException overflow) {
            return null;
        }
        Map<K, BigInteger> result = new LinkedHashMap<>();
        for (int s = 0; s < stateCount; s++) {
            if (net[s] != 0L) result.put(stateKeys[s], BigInteger.valueOf(net[s]));
        }
        return Map.copyOf(result);
    }

    private static <K> ScheduleOption<K> replayFallback(
            K[] stateKeys,
            CompiledFallbackPattern[] patterns,
            long[] initialFirings,
            Map<K, BigInteger> delta,
            int start,
            int replaySteps) {
        for (int i = 0; i < patterns.length; i++) patterns[i].ensureBig();
        int patternCount = patterns.length;
        int stateCount = stateKeys.length;
        long[] remaining = initialFirings.clone();
        BigInteger[] balance = new BigInteger[stateCount];
        BigInteger[] required = new BigInteger[stateCount];
        Arrays.fill(balance, BigInteger.ZERO);
        Arrays.fill(required, BigInteger.ZERO);
        Map<FallbackCheckpoint, FallbackCheckpoint> checkpoints = new HashMap<>();
        int cursor = start;
        int steps = 0;
        boolean seeded = false;
        while (anyPositive(remaining) && steps++ < replaySteps) {
            PlanningCancellation.check();
            int selected = -1;
            for (int offset = 0; offset < patternCount; offset++) {
                int index = (cursor + offset) % patternCount;
                if (remaining[index] <= 0L) continue;
                if (fallbackEnabled(patterns[index], balance)) {
                    selected = index;
                    break;
                }
            }
            if (selected < 0) {
                selected = seeded
                        ? bestFallbackCut(patterns, remaining, balance, required, cursor)
                        : nextRemaining(remaining, start);
                // Checkpoints share the charge array until a refill or a skipped period changes it.
                if (!checkpoints.isEmpty()) required = required.clone();
                topUpFallback(patterns[selected], BigInteger.ONE, balance, required, false);
                seeded = true;
                cursor = selected;
                // Keep earlier checkpoints: returning to the same physical marking proves that the
                // intervening prefix can repeat. Any additional top-up is tracked in the checkpoint
                // and charged linearly while fast-forwarding.
                continue;
            }

            var current = new FallbackCheckpoint(cursor, balance, remaining, required);
            var previous = checkpoints.put(current, current);
            if (previous != null) {
                var updated = required.clone();
                if (fastForwardRepeatedPrefix(previous, remaining, updated)) {
                    required = updated;
                    checkpoints.put(current, new FallbackCheckpoint(cursor, balance, remaining, required));
                    continue;
                }
            }

            // Fire one transition until a complete marking/cursor period is observed. Once found,
            // fastForwardRepeatedPrefix skips an arbitrary request-size number of repetitions in
            // closed form. This avoids greedy batching one branch of a join and then demanding the
            // other branch's entire billion-scale input up front.
            fireFallback(patterns[selected], BigInteger.ONE, balance);
            remaining[selected]--;
            cursor = (selected + 1) % patternCount;
        }

        // A bounded, sound degradation for very large or highly interleaved nets. Charging a whole
        // stable block may overstate the initial marking, but it cannot claim an unexecutable plan.
        if (anyPositive(remaining)) {
            for (int offset = 0; offset < patternCount; offset++) {
                int index = (start + offset) % patternCount;
                if (remaining[index] <= 0L) continue;
                BigInteger times = BigInteger.valueOf(remaining[index]);
                topUpFallback(patterns[index], times, balance, required, true);
                fireFallback(patterns[index], times, balance);
                remaining[index] = 0L;
            }
        }
        Map<K, BigInteger> requiredMap = new LinkedHashMap<>();
        for (int s = 0; s < stateCount; s++) {
            if (required[s].signum() > 0) requiredMap.put(stateKeys[s], required[s]);
        }
        return new ScheduleOption<>(requiredMap, delta);
    }

    /**
     * Repeats a previously observed execution prefix in closed form. Equal replay states prove that
     * the same firing block and any top-ups inside it return to the same physical marking. The firing
     * vector therefore scales independently of the request, while the observed top-up delta is charged
     * linearly as additional initial stock.
     *
     * <p>When a prefix contains a top-up, one final block is left for ordinary replay. The observed
     * period restores its starting marking by topping up for the <em>next</em> block; charging that
     * restoration after the last firing would overstate the required initial marking by one loss.</p>
     */
    private static boolean fastForwardRepeatedPrefix(
            FallbackCheckpoint previous,
            long[] remaining,
            BigInteger[] required) {
        long repetitions = Long.MAX_VALUE;
        boolean progressed = false;
        for (int i = 0; i < remaining.length; i++) {
            long blockFirings = previous.remaining[i] - remaining[i];
            if (blockFirings < 0L) return false;
            if (blockFirings == 0L) continue;
            progressed = true;
            repetitions = Math.min(repetitions, remaining[i] / blockFirings);
        }
        if (!progressed || repetitions <= 0L || repetitions == Long.MAX_VALUE) return false;

        int stateCount = required.length;
        boolean hasTopUp = false;
        BigInteger[] topUpDeltas = null;
        for (int s = 0; s < stateCount; s++) {
            BigInteger delta = required[s].subtract(previous.required[s]);
            int sign = delta.signum();
            if (sign < 0) return false;
            if (sign > 0) {
                if (topUpDeltas == null) topUpDeltas = new BigInteger[stateCount];
                topUpDeltas[s] = delta;
                hasTopUp = true;
            }
        }
        if (hasTopUp && --repetitions <= 0L) return false;

        for (int i = 0; i < remaining.length; i++) {
            long blockFirings = previous.remaining[i] - remaining[i];
            remaining[i] -= blockFirings * repetitions;
        }
        if (hasTopUp) {
            BigInteger skipped = BigInteger.valueOf(repetitions);
            for (int s = 0; s < stateCount; s++) {
                BigInteger d = topUpDeltas[s];
                if (d != null) required[s] = required[s].add(d.multiply(skipped));
            }
        }
        return true;
    }

    /** Prefer one refill material, then the smallest one-firing top-up, with stable rotation ties. */
    private static int bestFallbackCut(
            CompiledFallbackPattern[] patterns,
            long[] remaining,
            BigInteger[] balance,
            BigInteger[] required,
            int start) {
        int best = -1;
        int bestNewKinds = Integer.MAX_VALUE;
        int bestKinds = Integer.MAX_VALUE;
        BigInteger bestTotal = null;
        int patternCount = patterns.length;
        for (int offset = 0; offset < patternCount; offset++) {
            int index = (start + offset) % patternCount;
            if (remaining[index] <= 0L) continue;
            int newKinds = 0;
            int kinds = 0;
            BigInteger total = BigInteger.ZERO;
            CompiledFallbackPattern cp = patterns[index];
            int[] reqIds = cp.reqIds;
            BigInteger[] reqAmts = cp.reqAmts;
            for (int j = 0; j < reqIds.length; j++) {
                int sid = reqIds[j];
                BigInteger shortage = reqAmts[j].subtract(balance[sid]);
                if (shortage.signum() > 0) {
                    kinds++;
                    if (required[sid].signum() == 0) newKinds++;
                    total = total.add(shortage);
                }
            }
            if (best < 0 || newKinds < bestNewKinds
                    || (newKinds == bestNewKinds && kinds < bestKinds)
                    || (newKinds == bestNewKinds && kinds == bestKinds
                            && total.compareTo(bestTotal) < 0)) {
                best = index;
                bestNewKinds = newKinds;
                bestKinds = kinds;
                bestTotal = total;
            }
        }
        if (best < 0) throw new IllegalStateException("firing count underflow");
        return best;
    }

    private static int nextRemaining(long[] remaining, int start) {
        for (int offset = 0; offset < remaining.length; offset++) {
            int index = (start + offset) % remaining.length;
            if (remaining[index] > 0L) return index;
        }
        throw new IllegalStateException("firing count underflow");
    }

    private static boolean fallbackEnabled(CompiledFallbackPattern pattern, BigInteger[] balance) {
        int[] reqIds = pattern.reqIds;
        BigInteger[] reqAmts = pattern.reqAmts;
        for (int j = 0; j < reqIds.length; j++) {
            if (balance[reqIds[j]].compareTo(reqAmts[j]) < 0) return false;
        }
        return true;
    }

    private static void topUpFallback(
            CompiledFallbackPattern pattern,
            BigInteger times,
            BigInteger[] balance,
            BigInteger[] required,
            boolean sequentialBlock) {
        int[] reqIds = pattern.reqIds;
        BigInteger[] reqAmts = pattern.reqAmts;
        BigInteger[] seqLoss = pattern.seqLoss;
        BigInteger timesMinusOne = sequentialBlock ? times.subtract(BigInteger.ONE) : null;
        for (int j = 0; j < reqIds.length; j++) {
            int sid = reqIds[j];
            BigInteger demand = sequentialBlock
                    ? reqAmts[j].add(seqLoss[j].multiply(timesMinusOne))
                    : reqAmts[j].multiply(times);
            BigInteger shortage = demand.subtract(balance[sid]);
            if (shortage.signum() <= 0) continue;
            balance[sid] = balance[sid].add(shortage);
            required[sid] = required[sid].add(shortage);
        }
    }

    private static void fireFallback(
            CompiledFallbackPattern pattern,
            BigInteger times,
            BigInteger[] balance) {
        boolean single = times.equals(BigInteger.ONE);
        int[] cIds = pattern.consumedIds;
        BigInteger[] cAmts = pattern.consumedAmts;
        for (int j = 0; j < cIds.length; j++) {
            int sid = cIds[j];
            balance[sid] = balance[sid].subtract(single ? cAmts[j] : cAmts[j].multiply(times));
        }
        int[] oIds = pattern.outIds;
        BigInteger[] oAmts = pattern.outAmts;
        for (int j = 0; j < oIds.length; j++) {
            int sid = oIds[j];
            balance[sid] = balance[sid].add(single ? oAmts[j] : oAmts[j].multiply(times));
        }
    }

    private static <K> Map<K, BigInteger> fallbackDelta(
            K[] stateKeys,
            CompiledFallbackPattern[] patterns,
            long[] initialFirings) {
        int stateCount = stateKeys.length;
        BigInteger[] net = new BigInteger[stateCount];
        Arrays.fill(net, BigInteger.ZERO);
        for (int p = 0; p < patterns.length; p++) {
            BigInteger times = BigInteger.valueOf(initialFirings[p]);
            CompiledFallbackPattern cp = patterns[p];
            cp.ensureBig();
            for (int j = 0; j < cp.consumedIds.length; j++) {
                int sid = cp.consumedIds[j];
                net[sid] = net[sid].subtract(cp.consumedAmts[j].multiply(times));
            }
            for (int j = 0; j < cp.outIds.length; j++) {
                int sid = cp.outIds[j];
                net[sid] = net[sid].add(cp.outAmts[j].multiply(times));
            }
        }
        Map<K, BigInteger> result = new LinkedHashMap<>();
        for (int s = 0; s < stateCount; s++) {
            if (net[s].signum() != 0) result.put(stateKeys[s], net[s]);
        }
        return Map.copyOf(result);
    }

    private static <K> List<ScheduleOption<K>> schedulesForCounts(
            List<Transition<K>> cycle, long[] counts) {
        BigInteger total = BigInteger.ZERO;
        for (long count : counts) total = total.add(BigInteger.valueOf(count));
        boolean exact = total.compareTo(BigInteger.valueOf(MAX_PRIMITIVE_ROUND_FIRINGS)) <= 0;
        List<ScheduleOption<K>> result = new ArrayList<>(cycle.size() * 2);
        Set<Map<K, BigInteger>> seen = new HashSet<>();
        for (int start = 0; start < cycle.size(); start++) {
            PlanningCancellation.check();
            if (exact) {
                ScheduleOption<K> canonical = replayUnitFirings(
                        cycle, counts, start, total.intValueExact(), false);
                if (seen.add(canonical.required())) result.add(canonical);
                ScheduleOption<K> interleaved = replayUnitFirings(
                        cycle, counts, start, total.intValueExact(), true);
                if (seen.add(interleaved.required())) result.add(interleaved);
            } else {
                ScheduleOption<K> option = replayGroupedFirings(cycle, counts, start);
                if (seen.add(option.required())) result.add(option);
            }
        }
        return result;
    }

    private static <K> ScheduleOption<K> replayUnitFirings(
            List<Transition<K>> cycle,
            long[] counts,
            int start,
            int total,
            boolean minimizeLaterTopUps) {
        long[] remaining = counts.clone();
        Map<K, BigInteger> balance = new HashMap<>();
        Map<K, BigInteger> required = new LinkedHashMap<>();
        int cursor = start;
        boolean seeded = false;
        for (int step = 0; step < total; step++) {
            PlanningCancellation.check();
            int selected = -1;
            for (int offset = 0; offset < cycle.size(); offset++) {
                int index = (cursor + offset) % cycle.size();
                if (remaining[index] <= 0L) continue;
                Transition<K> transition = cycle.get(index);
                if (amount(balance, transition.input())
                        .compareTo(BigInteger.valueOf(transition.inputAmount())) >= 0) {
                    selected = index;
                    break;
                }
            }
            if (selected < 0) {
                // Keep the original one-state canonical rotations: they are important for lossy
                // feedback whose retained state should stay on one material. Also emit a second
                // family that, after the first seed, tops up the smallest concrete shortage. The
                // latter proves weighted residual interleavings such as A->B, B->A, A->B without
                // replacing the established canonical choices used by V2.
                if (remaining[start] > 0L && (!minimizeLaterTopUps || !seeded)) {
                    selected = start;
                } else if (minimizeLaterTopUps) {
                    BigInteger smallestShortage = null;
                    for (int offset = 0; offset < cycle.size(); offset++) {
                        int index = (cursor + offset) % cycle.size();
                        if (remaining[index] <= 0L) continue;
                        Transition<K> transition = cycle.get(index);
                        BigInteger shortage = BigInteger.valueOf(transition.inputAmount())
                                .subtract(amount(balance, transition.input()))
                                .max(BigInteger.ZERO);
                        if (smallestShortage == null
                                || shortage.compareTo(smallestShortage) < 0) {
                            selected = index;
                            smallestShortage = shortage;
                        }
                    }
                } else {
                    for (int offset = 0; offset < cycle.size(); offset++) {
                        int index = (cursor + offset) % cycle.size();
                        if (remaining[index] > 0L) {
                            selected = index;
                            break;
                        }
                    }
                }
                if (selected < 0) throw new IllegalStateException("firing count underflow");
                topUpFor(cycle.get(selected), BigInteger.ONE, balance, required);
                seeded = true;
            }
            fire(cycle.get(selected), BigInteger.ONE, balance);
            remaining[selected]--;
            cursor = (selected + 1) % cycle.size();
        }
        return new ScheduleOption<>(required, deltaForCounts(cycle, counts));
    }

    private static <K> ScheduleOption<K> replayGroupedFirings(
            List<Transition<K>> cycle, long[] counts, int start) {
        Map<K, BigInteger> balance = new HashMap<>();
        Map<K, BigInteger> required = new LinkedHashMap<>();
        for (int offset = 0; offset < cycle.size(); offset++) {
            PlanningCancellation.check();
            int index = (start + offset) % cycle.size();
            if (counts[index] <= 0L) continue;
            BigInteger times = BigInteger.valueOf(counts[index]);
            topUpFor(cycle.get(index), times, balance, required);
            fire(cycle.get(index), times, balance);
        }
        return new ScheduleOption<>(required, deltaForCounts(cycle, counts));
    }

    private static <K> void topUpFor(
            Transition<K> transition,
            BigInteger times,
            Map<K, BigInteger> balance,
            Map<K, BigInteger> required) {
        BigInteger demand = BigInteger.valueOf(transition.inputAmount()).multiply(times);
        BigInteger available = amount(balance, transition.input());
        if (available.compareTo(demand) >= 0) return;
        BigInteger shortage = demand.subtract(available);
        balance.put(transition.input(), demand);
        required.merge(transition.input(), shortage, BigInteger::add);
    }

    private static <K> void fire(
            Transition<K> transition, BigInteger times, Map<K, BigInteger> balance) {
        BigInteger consumed = BigInteger.valueOf(transition.inputAmount()).multiply(times);
        BigInteger produced = BigInteger.valueOf(transition.outputAmount()).multiply(times);
        balance.merge(transition.input(), consumed.negate(), BigInteger::add);
        balance.merge(transition.output(), produced, BigInteger::add);
    }

    private static <K> Map<K, BigInteger> deltaForCounts(
            List<Transition<K>> cycle, long[] counts) {
        Map<K, BigInteger> result = new LinkedHashMap<>();
        for (int i = 0; i < cycle.size(); i++) {
            if (counts[i] <= 0L) continue;
            Transition<K> transition = cycle.get(i);
            BigInteger times = BigInteger.valueOf(counts[i]);
            result.merge(transition.input(),
                    BigInteger.valueOf(transition.inputAmount()).multiply(times).negate(),
                    BigInteger::add);
            result.merge(transition.output(),
                    BigInteger.valueOf(transition.outputAmount()).multiply(times),
                    BigInteger::add);
        }
        result.values().removeIf(value -> value.signum() == 0);
        return result;
    }

    private static <K> ScheduleOption<K> repeat(
            ScheduleOption<K> block, long repetitions, Set<K> states) {
        if (repetitions <= 0L) return zeroSchedule();
        Map<K, BigInteger> required = new LinkedHashMap<>();
        Map<K, BigInteger> delta = new LinkedHashMap<>();
        BigInteger repeats = BigInteger.valueOf(repetitions);
        BigInteger previous = BigInteger.valueOf(repetitions - 1L);
        for (K state : states) {
            BigInteger change = amount(block.delta(), state);
            if (change.signum() > 0) return null;
            BigInteger need = amount(block.required(), state)
                    .add(change.negate().multiply(previous));
            if (need.signum() > 0) required.put(state, need);
            BigInteger totalChange = change.multiply(repeats);
            if (totalChange.signum() != 0) delta.put(state, totalChange);
        }
        return new ScheduleOption<>(required, delta);
    }

    private static <K> ScheduleOption<K> compose(
            ScheduleOption<K> first, ScheduleOption<K> second, Set<K> states) {
        Map<K, BigInteger> required = new LinkedHashMap<>();
        Map<K, BigInteger> delta = new LinkedHashMap<>();
        for (K state : states) {
            BigInteger firstRequired = amount(first.required(), state);
            BigInteger secondRequiredAtStart = amount(second.required(), state)
                    .subtract(amount(first.delta(), state));
            BigInteger need = firstRequired.max(secondRequiredAtStart).max(BigInteger.ZERO);
            if (need.signum() > 0) required.put(state, need);
            BigInteger change = amount(first.delta(), state).add(amount(second.delta(), state));
            if (change.signum() != 0) delta.put(state, change);
        }
        return new ScheduleOption<>(required, delta);
    }

    private static <K> ScheduleOption<K> zeroSchedule() {
        return new ScheduleOption<>(Map.of(), Map.of());
    }

    private static boolean anyPositive(long[] counts) {
        for (long count : counts) if (count > 0L) return true;
        return false;
    }

    private static <K> BigInteger amount(Map<K, BigInteger> values, K key) {
        return values.getOrDefault(key, BigInteger.ZERO);
    }

    private static BigInteger lcm(BigInteger left, BigInteger right) {
        if (left.signum() == 0 || right.signum() == 0) return BigInteger.ZERO;
        return left.divide(left.gcd(right)).multiply(right);
    }

    private static <K> boolean mergeExact(Map<K, Long> values, K key, long amount) {
        try {
            values.put(key, Math.addExact(values.getOrDefault(key, 0L), amount));
            return true;
        } catch (ArithmeticException ignored) {
            return false;
        }
    }
}
