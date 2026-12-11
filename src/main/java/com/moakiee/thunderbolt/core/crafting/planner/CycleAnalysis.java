package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Linear-time reachable-SCC analysis used to distinguish simple material conversions from arbitrary
 * recipe cycles. It deliberately classifies narrowly: {@link Kind#COMPLEX} cannot use the conversion
 * proof. The planner may still try stock-backed DAG cuts without admitting cyclic execution.
 */
final class CycleAnalysis<K> {

    enum Kind {
        ACYCLIC,
        PURE_CONVERSION,
        CATALYZED_CONVERSION,
        /**
         * Structurally a conversion ring (each internal pattern consumes exactly one ordinary
         * internal input, no internal byproducts), but the round-trip exchange rate is not 1 —
         * lossy or gainful. Any single orientation is still an ordinary mass-balanced DAG, so
         * reorienting it is safe: only one direction ever exists within a plan, which makes
         * round-trip amplification impossible to schedule.
         */
        LOSSY_CONVERSION,
        CATALYST_STATE,
        COMPLEX;

        boolean mayReorient() {
            return this == PURE_CONVERSION
                    || this == CATALYZED_CONVERSION
                    || this == LOSSY_CONVERSION;
        }
    }

    private static final int MAX_WEIGHT_BITS = 128;

    private final Map<K, Kind> kindByMember;
    private final boolean ordinary;
    private final PrimaryInputIndex<K> index;
    private final int[] componentIds;
    private final boolean singleCyclicComponent;
    private final Set<K> directlyReorientable;
    private final Map<K, Set<K>> membersByMember;

    private CycleAnalysis(
            Map<K, Kind> kindByMember,
            Set<K> directlyReorientable,
            Map<K, Set<K>> membersByMember,
            boolean singleCyclicComponent,
            boolean ordinary,
            PrimaryInputIndex<K> index,
            int[] componentIds) {
        this.kindByMember = Map.copyOf(kindByMember);
        this.directlyReorientable = Set.copyOf(directlyReorientable);
        this.membersByMember = Map.copyOf(membersByMember);
        this.singleCyclicComponent = singleCyclicComponent;
        this.ordinary = ordinary;
        this.index = index;
        this.componentIds = componentIds;
    }

    static <K> CycleAnalysis<K> analyze(CraftGraph<K> graph, K target) {
        return analyze(graph, ProducibleRouteOrder.buildStructuralIndex(graph, target, null));
    }

    static <K> CycleAnalysis<K> analyze(
            CraftGraph<K> graph, ProducibleRouteOrder.StructuralIndex<K> structural) {
        PrimaryInputIndex<K> index = structural.index();
        int[] componentIds = structural.cycleComponentIds();
        boolean ordinary = !index.hasStatefulInputs;
        if (!structural.hasCycles()) {
            return new CycleAnalysis<>(Map.of(), Set.of(), Map.of(), true, ordinary, index, componentIds);
        }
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

        Map<K, Kind> kinds = Maps.newHashMapWithExpectedSize(cyclicKeys);
        int nonEmptyComponents = 0;
        for (int c = 0; c < compCount; c++) {
            int start = heads[c], end = heads[c + 1];
            if (start == end) continue;
            nonEmptyComponents++;
            Kind kind = classifyComponent(graph, index, componentIds, c, members, start, end);
            for (int i = start; i < end; i++) {
                kinds.put(index.keys.get(members[i]), kind);
            }
        }
        Set<K> reorientable = directlyReorientable(graph, index, componentIds, members);
        return new CycleAnalysis<>(
                kinds, reorientable, structural.cycleMembers(), nonEmptyComponents <= 1,
                ordinary, index, componentIds);
    }

    /**
     * In one ordinary SCC, cut-root order cannot change its remaining DAG. With multiple SCCs,
     * external producers can enter an uncut upstream component from different directions; retain
     * those traversal orders, just as for stateful roots.
     */
    List<K> canonicalCuts(List<K> roots) {
        if (!ordinary || !singleCyclicComponent) return List.copyOf(roots);
        return orderedCuts(roots);
    }

    private List<K> orderedCuts(List<K> roots) {
        List<K> ordered = new ArrayList<>(roots);
        ordered.sort(java.util.Comparator.comparingInt(key -> {
            int id = index.keyId(key);
            return id >= 0 ? id : Integer.MAX_VALUE;
        }));
        return List.copyOf(ordered);
    }

    List<K> ordinaryCycleMembers(int limit) {
        if (!ordinary) return List.of();
        var members = new ArrayList<K>();
        for (int k = 0, n = componentIds.length; k < n; k++) {
            if (componentIds[k] >= 0) {
                members.add(index.keys.get(k));
                if (members.size() > limit) return List.of();
            }
        }
        return List.copyOf(members);
    }

    Kind kindOf(K key) {
        return kindByMember.getOrDefault(key, Kind.ACYCLIC);
    }

    /** The key's cycle members (itself included), or an empty set for acyclic nodes. */
    Set<K> membersOf(K key) {
        return membersByMember.getOrDefault(key, Set.of());
    }

    /** Conversion-specific retry eligibility; stock-backed DAG cuts do not require this proof. */
    boolean mayReorient(K key) {
        return kindOf(key).mayReorient() || directlyReorientable.contains(key);
    }

    /**
     * Whether every reachable cyclic SCC is a ratio-conservative conversion SCC whose external
     * inputs can be represented by ordinary balances or catalyst-presence constraints.
     *
     * <p>This deliberately excludes lossy/gainful and stateful cycles. Callers still perform a
     * narrower pattern-level check before admitting unchanged catalysts; acyclic nodes surrounding
     * the admitted SCCs are harmless.</p>
     */
    boolean hasOnlyRankableConversionCycles() {
        boolean foundCycle = false;
        for (Kind kind : kindByMember.values()) {
            if (kind == Kind.ACYCLIC) continue;
            foundCycle = true;
            if (kind != Kind.PURE_CONVERSION && kind != Kind.CATALYZED_CONVERSION) return false;
        }
        return foundCycle;
    }

    private record Ratio(long numerator, long denominator) {
        Ratio reciprocal() {
            return new Ratio(denominator, numerator);
        }
    }

    /**
     * Finds conservative two-way material edges even when a tool's own producer pulls both endpoints
     * into a larger {@link Kind#COMPLEX} SCC. A reciprocal edge pair always connects two nodes in
     * the same cyclic SCC, so scanning only intra-SCC edges matches the full reachable graph while
     * staying O(E_cyclic).
     */
    private static <K> Set<K> directlyReorientable(
            CraftGraph<K> graph, PrimaryInputIndex<K> index, int[] componentIds, int[] cyclicMembers) {
        Map<Integer, Map<Integer, Set<Ratio>>> ratios = new HashMap<>();
        var keys = index.keys;
        int[] patternStarts = index.patternStarts;
        int[] inputStarts = index.inputStarts;
        int[] inputKeys = index.inputKeys;
        for (int idx = 0; idx < cyclicMembers.length; idx++) {
            int outId = cyclicMembers[idx];
            int cid = componentIds[outId];
            K output = keys.get(outId);
            var routes = graph.patternsFor(output);
            int patBase = patternStarts[outId];
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                CraftPattern<K> pattern = routes.get(r);
                int inStart = inputStarts[patBase + r];
                var inputs = pattern.inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    int inId = inputKeys[inStart + s];
                    if (componentIds[inId] != cid) continue;
                    CraftInput<K> input = inputs.get(s);
                    if (input.returned() || input.remainder() != null
                            || hasMaterialByproduct(pattern, output, input.key())) {
                        continue;
                    }
                    long gcd = gcd(pattern.outputAmount(), input.amount());
                    Ratio ratio = new Ratio(
                            pattern.outputAmount() / gcd,
                            input.amount() / gcd);
                    ratios.computeIfAbsent(outId, ignored -> new HashMap<>())
                            .computeIfAbsent(inId, ignored -> new HashSet<>())
                            .add(ratio);
                }
            }
        }

        if (ratios.isEmpty()) return Set.of();
        Set<K> result = new HashSet<>();
        for (Map.Entry<Integer, Map<Integer, Set<Ratio>>> fromEntry : ratios.entrySet()) {
            int from = fromEntry.getKey();
            for (Map.Entry<Integer, Set<Ratio>> toEntry : fromEntry.getValue().entrySet()) {
                int to = toEntry.getKey();
                Set<Ratio> reverse = ratios.getOrDefault(to, Map.of()).get(from);
                if (reverse == null) continue;
                for (Ratio ratio : toEntry.getValue()) {
                    if (reverse.contains(ratio.reciprocal())) {
                        result.add(keys.get(from));
                        result.add(keys.get(to));
                        break;
                    }
                }
            }
        }
        return result;
    }

    private static <K> boolean hasMaterialByproduct(
            CraftPattern<K> pattern, K output, K input) {
        for (CraftOutput<K> byproduct : pattern.byproducts()) {
            if (output.equals(byproduct.key()) || input.equals(byproduct.key())) return true;
        }
        return false;
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    private enum InternalMode {
        CONVERSION,
        CATALYST
    }

    private record WeightEdge(int to, long numerator, long denominator) {
    }

    private static <K> Kind classifyComponent(
            CraftGraph<K> graph, PrimaryInputIndex<K> index, int[] componentIds, int cid,
            int[] compMembers, int start, int end) {
        InternalMode mode = null;
        boolean hasExternalInputs = false;
        int internalPatternCount = 0;
        Map<Integer, List<WeightEdge>> weights = new HashMap<>();
        var keys = index.keys;
        int[] patternStarts = index.patternStarts;
        int[] inputStarts = index.inputStarts;
        int[] inputKeys = index.inputKeys;

        for (int i = start; i < end; i++) {
            int outId = compMembers[i];
            K output = keys.get(outId);
            var routes = graph.patternsFor(output);
            int patBase = patternStarts[outId];
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                CraftPattern<K> pattern = routes.get(r);
                int inStart = inputStarts[patBase + r];
                var inputs = pattern.inputs();
                int internalCount = 0;
                CraftInput<K> internalInput = null;
                int internalInId = -1;
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    int inId = inputKeys[inStart + s];
                    if (componentIds[inId] == cid) {
                        internalCount++;
                        internalInput = inputs.get(s);
                        internalInId = inId;
                    } else {
                        hasExternalInputs = true;
                    }
                }
                if (internalCount == 0) continue; // external producer, not an edge of this SCC
                internalPatternCount++;
                if (internalCount != 1) return Kind.COMPLEX;
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    int bk = index.keyId(byproducts.get(b).key());
                    if (bk >= 0 && componentIds[bk] == cid) return Kind.COMPLEX;
                }

                InternalMode thisMode;
                if (internalInput.returned() && internalInput.uses() == CraftInput.INFINITE_USES
                        && internalInput.remainder() == null) {
                    thisMode = InternalMode.CATALYST;
                } else if (!internalInput.returned() && internalInput.remainder() == null) {
                    thisMode = InternalMode.CONVERSION;
                    weights.computeIfAbsent(outId, ignored -> new ArrayList<>())
                            .add(new WeightEdge(internalInId, pattern.outputAmount(), internalInput.amount()));
                    weights.computeIfAbsent(internalInId, ignored -> new ArrayList<>())
                            .add(new WeightEdge(outId, internalInput.amount(), pattern.outputAmount()));
                } else {
                    return Kind.COMPLEX;
                }
                if (mode != null && mode != thisMode) return Kind.COMPLEX;
                mode = thisMode;
            }
        }

        if (internalPatternCount == 0 || mode == null) return Kind.COMPLEX;
        if (mode == InternalMode.CATALYST) return Kind.CATALYST_STATE;
        if (!weightsAreConsistent(compMembers, start, end, weights)) return Kind.LOSSY_CONVERSION;
        return hasExternalInputs ? Kind.CATALYZED_CONVERSION : Kind.PURE_CONVERSION;
    }

    private record Fraction(BigInteger numerator, BigInteger denominator) {
        static Fraction one() {
            return new Fraction(BigInteger.ONE, BigInteger.ONE);
        }

        Fraction multiply(long numerator, long denominator) {
            BigInteger n = this.numerator.multiply(BigInteger.valueOf(numerator));
            BigInteger d = this.denominator.multiply(BigInteger.valueOf(denominator));
            BigInteger gcd = n.gcd(d);
            n = n.divide(gcd);
            d = d.divide(gcd);
            if (n.bitLength() > MAX_WEIGHT_BITS || d.bitLength() > MAX_WEIGHT_BITS) return null;
            return new Fraction(n, d);
        }
    }

    private static boolean weightsAreConsistent(
            int[] compMembers,
            int start,
            int end,
            Map<Integer, List<WeightEdge>> edges) {
        int size = end - start;
        Map<Integer, Fraction> weights = Maps.newHashMapWithExpectedSize(size);
        Deque<Integer> queue = new ArrayDeque<>();
        int root = compMembers[start];
        weights.put(root, Fraction.one());
        queue.add(root);
        while (!queue.isEmpty()) {
            int from = queue.remove();
            Fraction base = weights.get(from);
            for (WeightEdge edge : edges.getOrDefault(from, List.of())) {
                Fraction proposed = base.multiply(edge.numerator(), edge.denominator());
                if (proposed == null) return false;
                Fraction existing = weights.putIfAbsent(edge.to(), proposed);
                if (existing == null) queue.add(edge.to());
                else if (!existing.equals(proposed)) return false;
            }
        }
        return weights.size() == size;
    }
}
