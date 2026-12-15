package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

class CycleAnalysisTest {

    @Test
    void classifiesConservativeMultiTierCompressionAsPureConversion() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("ingot", 1, List.of(CraftInput.of("nugget", 9)))
                .pattern("nugget", 9, List.of(CraftInput.of("ingot", 1)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .pattern("compressed_block", 1, List.of(CraftInput.of("block", 9)))
                .pattern("block", 9, List.of(CraftInput.of("compressed_block", 1)))
                .build();

        CycleAnalysis<String> analysis = CycleAnalysis.analyze(graph, "compressed_block");

        for (String member : List.of("nugget", "ingot", "block", "compressed_block")) {
            assertEquals(CycleAnalysis.Kind.PURE_CONVERSION, analysis.kindOf(member));
        }
    }

    @Test
    void classifiesConversionWithExternalToolAsCatalyzed() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("stone", 1, List.of(CraftInput.of("cobble", 1)))
                .pattern("cobble", 1, List.of(
                        CraftInput.of("stone", 1), CraftInput.of("tool", 1)))
                .build();

        CycleAnalysis<String> analysis = CycleAnalysis.analyze(graph, "stone");

        assertEquals(CycleAnalysis.Kind.CATALYZED_CONVERSION, analysis.kindOf("stone"));
        assertEquals(CycleAnalysis.Kind.CATALYZED_CONVERSION, analysis.kindOf("cobble"));
    }

    @Test
    void keepsReturnedCatalystStatesOutOfConversionReorientation() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(CraftInput.returned("B", 1)))
                .pattern("B", 1, List.of(CraftInput.returned("A", 1)))
                .build();

        CycleAnalysis<String> analysis = CycleAnalysis.analyze(graph, "A");

        assertEquals(CycleAnalysis.Kind.CATALYST_STATE, analysis.kindOf("A"));
        assertEquals(CycleAnalysis.Kind.CATALYST_STATE, analysis.kindOf("B"));
    }

    @Test
    void classifiesGainCycleAsLossyAndMultiInputCycleAsComplex() {
        CraftGraph<String> gain = CraftGraph.<String>builder()
                .pattern("A", 2, List.of(CraftInput.of("B", 1)))
                .pattern("B", 2, List.of(CraftInput.of("A", 1)))
                .build();
        CraftGraph<String> multiInput = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(CraftInput.of("B", 1), CraftInput.of("C", 1)))
                .pattern("B", 1, List.of(CraftInput.of("A", 1)))
                .pattern("C", 1, List.of(CraftInput.of("A", 1)))
                .build();

        // A gain/lossy ring is still one mass-balanced direction per orientation, so it is now
        // classified LOSSY_CONVERSION and may be reoriented; structurally weird cycles stay COMPLEX.
        assertEquals(CycleAnalysis.Kind.LOSSY_CONVERSION,
                CycleAnalysis.analyze(gain, "A").kindOf("A"));
        assertEquals(CycleAnalysis.Kind.COMPLEX,
                CycleAnalysis.analyze(multiInput, "A").kindOf("A"));
    }

    @Test
    void exposesConservativePairInsideToolExpandedComplexScc() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("stone", 1, List.of(CraftInput.of("cobble", 1)))
                .pattern("cobble", 1, List.of(
                        CraftInput.of("stone", 1), CraftInput.of("tool", 1)))
                .pattern("tool", 1, List.of(CraftInput.of("cobble", 1)))
                .build();

        CycleAnalysis<String> analysis = CycleAnalysis.analyze(graph, "stone");

        assertEquals(CycleAnalysis.Kind.COMPLEX, analysis.kindOf("cobble"));
        assertTrue(analysis.mayReorient("stone"));
        assertTrue(analysis.mayReorient("cobble"));
    }

    @Test
    void indexedCycleAnalysisMatchesIndependentKosarajuReferenceAcrossRandomGraphs() {
        var rng = new Random(2026120107L);
        for (int sample = 0; sample < 400; sample++) {
            int n = 2 + rng.nextInt(14);
            boolean allowStateful = rng.nextInt(3) == 0;
            var builder = CraftGraph.<Integer>builder();
            for (int k = 0; k < n; k++) {
                int routes = rng.nextInt(4);
                for (int r = 0; r < routes; r++) {
                    int slots = rng.nextInt(4);
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    for (int s = 0; s < slots; s++) {
                        int inKey = rng.nextInt(n);
                        long amt = 1 + rng.nextInt(4);
                        if (allowStateful && rng.nextInt(5) == 0) {
                            int mode = rng.nextInt(3);
                            if (mode == 0) inputs.add(CraftInput.returned(inKey, amt));
                            else if (mode == 1) inputs.add(CraftInput.finiteUse(inKey, amt, 3));
                            else inputs.add(CraftInput.consumedReturning(inKey, amt, rng.nextInt(n)));
                        } else {
                            inputs.add(CraftInput.of(inKey, amt));
                        }
                    }
                    var sides = new ArrayList<CraftOutput<Integer>>();
                    if (rng.nextInt(4) == 0) sides.add(CraftOutput.of(rng.nextInt(n), 1));
                    var pattern = new CraftPattern<>(k, 1 + rng.nextInt(4), inputs, sides, "p-" + k + "-" + r);
                    builder.pattern(pattern);
                    if (rng.nextInt(12) == 0) builder.pattern(pattern);
                }
            }
            var graph = builder.build();
            var actual = CycleAnalysis.analyze(graph, 0);
            var scan = PrimaryInputIndex.scanReachable(graph, 0, 100_000);
            var fromIndex = scan.index() != null
                    ? CycleAnalysis.analyze(graph, ProducibleRouteOrder.buildStructuralIndex(scan.index()))
                    : actual;
            var ref = ReferenceCycleAnalysis.analyze(graph, 0);

            String label = "sample=" + sample;
            assertEquals(ref.hasOnlyRankableConversionCycles(), actual.hasOnlyRankableConversionCycles(), label);
            assertEquals(ref.hasOnlyRankableConversionCycles(), fromIndex.hasOnlyRankableConversionCycles(), label);
            for (int limit : new int[] {0, 3, 5, 20}) {
                assertEquals(ref.ordinaryCycleMembers(limit), actual.ordinaryCycleMembers(limit), label + " lim=" + limit);
                assertEquals(ref.ordinaryCycleMembers(limit), fromIndex.ordinaryCycleMembers(limit), label + " lim=" + limit);
            }
            for (int k = 0; k < n + 2; k++) {
                assertEquals(ref.kindOf(k), actual.kindOf(k), label + " kind k=" + k);
                assertEquals(ref.kindOf(k), fromIndex.kindOf(k), label + " kind k=" + k);
                assertEquals(ref.membersOf(k), actual.membersOf(k), label + " members k=" + k);
                assertEquals(ref.membersOf(k), fromIndex.membersOf(k), label + " members k=" + k);
                assertEquals(ref.mayReorient(k), actual.mayReorient(k), label + " reorient k=" + k);
                assertEquals(ref.mayReorient(k), fromIndex.mayReorient(k), label + " reorient k=" + k);
            }
            var roots = new ArrayList<Integer>();
            for (int i = 0; i < 4; i++) roots.add(rng.nextInt(n + 2));
            assertEquals(ref.canonicalCuts(roots), actual.canonicalCuts(roots), label + " canonicalCuts");
            assertEquals(ref.canonicalCuts(roots), fromIndex.canonicalCuts(roots), label + " canonicalCuts");
        }
    }

    /** Independent Kosaraju + full-graph reference matching the original CycleAnalysis contract. */
    private static final class ReferenceCycleAnalysis<K> {
        private final Map<K, CycleAnalysis.Kind> kindByMember;
        private final Map<K, Integer> ordinaryCutOrder;
        private final boolean singleCyclicComponent;
        private final Set<K> directlyReorientable;
        private final Map<K, Set<K>> membersByMember;

        private ReferenceCycleAnalysis(Map<K, CycleAnalysis.Kind> kindByMember, Set<K> directlyReorientable,
                Map<K, Set<K>> membersByMember, Map<K, Integer> ordinaryCutOrder) {
            this.kindByMember = Map.copyOf(kindByMember);
            this.ordinaryCutOrder = Map.copyOf(ordinaryCutOrder);
            this.directlyReorientable = Set.copyOf(directlyReorientable);
            this.membersByMember = Map.copyOf(membersByMember);
            Set<K> first = null;
            boolean multiple = false;
            for (Set<K> comp : membersByMember.values()) {
                if (first == null) first = comp;
                else if (first != comp) { multiple = true; break; }
            }
            this.singleCyclicComponent = !multiple;
        }

        static <K> ReferenceCycleAnalysis<K> analyze(CraftGraph<K> graph, K target) {
            Map<K, List<K>> adj = new LinkedHashMap<>();
            Set<K> seen = new LinkedHashSet<>();
            Deque<K> queue = new ArrayDeque<>();
            seen.add(target);
            queue.add(target);
            while (!queue.isEmpty()) {
                K out = queue.remove();
                List<K> children = new ArrayList<>();
                for (CraftPattern<K> p : graph.patternsFor(out)) {
                    for (CraftInput<K> in : p.inputs()) {
                        children.add(in.key());
                        if (seen.add(in.key())) queue.add(in.key());
                    }
                }
                adj.put(out, List.copyOf(children));
            }
            Map<K, List<K>> rev = new LinkedHashMap<>();
            for (K node : adj.keySet()) rev.put(node, new ArrayList<>());
            for (var e : adj.entrySet()) for (K c : e.getValue()) rev.get(c).add(e.getKey());
            List<K> finish = new ArrayList<>();
            Set<K> visited = new HashSet<>();
            for (K root : adj.keySet()) {
                if (!visited.add(root)) continue;
                Deque<Object[]> stack = new ArrayDeque<>();
                stack.push(new Object[] {root, 0});
                while (!stack.isEmpty()) {
                    Object[] f = stack.peek();
                    @SuppressWarnings("unchecked") K node = (K) f[0];
                    int idx = (Integer) f[1];
                    List<K> ch = adj.get(node);
                    if (idx < ch.size()) {
                        f[1] = idx + 1;
                        K c = ch.get(idx);
                        if (visited.add(c)) stack.push(new Object[] {c, 0});
                    } else {
                        finish.add(node);
                        stack.pop();
                    }
                }
            }
            Map<K, CycleAnalysis.Kind> kinds = new HashMap<>();
            Map<K, Set<K>> membersMap = new HashMap<>();
            Set<K> assigned = new HashSet<>();
            for (int i = finish.size() - 1; i >= 0; i--) {
                K root = finish.get(i);
                if (!assigned.add(root)) continue;
                Set<K> members = new LinkedHashSet<>();
                Deque<K> stack = new ArrayDeque<>();
                stack.push(root);
                while (!stack.isEmpty()) {
                    K node = stack.pop();
                    members.add(node);
                    for (K prev : rev.get(node)) if (assigned.add(prev)) stack.push(prev);
                }
                boolean selfLoop = members.size() == 1 && adj.get(root).contains(root);
                CycleAnalysis.Kind kind = members.size() > 1 || selfLoop
                        ? classify(graph, members) : CycleAnalysis.Kind.ACYCLIC;
                if (members.size() > 1 || selfLoop) {
                    Set<K> frozen = Set.copyOf(members);
                    for (K m : members) membersMap.put(m, frozen);
                }
                for (K m : members) kinds.put(m, kind);
            }
            Map<K, Integer> cutOrder = new LinkedHashMap<>();
            boolean ordinary = true;
            for (K key : adj.keySet()) {
                cutOrder.put(key, cutOrder.size());
                for (CraftPattern<K> p : graph.patternsFor(key)) {
                    for (CraftInput<K> in : p.inputs()) {
                        if (in.returned() || in.remainder() != null || in.reusableStockSource() != null)
                            ordinary = false;
                    }
                }
            }
            return new ReferenceCycleAnalysis<>(kinds, directlyReorientable(graph, adj.keySet()),
                    membersMap, ordinary ? cutOrder : Map.of());
        }

        private static <K> CycleAnalysis.Kind classify(CraftGraph<K> graph, Set<K> members) {
            int mode = 0; // 1=CONVERSION, 2=CATALYST
            boolean hasExternal = false;
            int internalPatterns = 0;
            Map<K, List<Object[]>> weights = new HashMap<>();
            for (K output : members) {
                for (CraftPattern<K> pattern : graph.patternsFor(output)) {
                    List<CraftInput<K>> internal = new ArrayList<>();
                    for (CraftInput<K> in : pattern.inputs()) {
                        if (members.contains(in.key())) internal.add(in);
                        else hasExternal = true;
                    }
                    if (internal.isEmpty()) continue;
                    internalPatterns++;
                    if (internal.size() != 1) return CycleAnalysis.Kind.COMPLEX;
                    for (CraftOutput<K> bp : pattern.byproducts()) {
                        if (members.contains(bp.key())) return CycleAnalysis.Kind.COMPLEX;
                    }
                    CraftInput<K> in = internal.get(0);
                    int thisMode;
                    if (in.returned() && in.uses() == CraftInput.INFINITE_USES && in.remainder() == null) {
                        thisMode = 2;
                    } else if (!in.returned() && in.remainder() == null) {
                        thisMode = 1;
                        weights.computeIfAbsent(output, ig -> new ArrayList<>())
                                .add(new Object[] {in.key(), pattern.outputAmount(), in.amount()});
                        weights.computeIfAbsent(in.key(), ig -> new ArrayList<>())
                                .add(new Object[] {output, in.amount(), pattern.outputAmount()});
                    } else {
                        return CycleAnalysis.Kind.COMPLEX;
                    }
                    if (mode != 0 && mode != thisMode) return CycleAnalysis.Kind.COMPLEX;
                    mode = thisMode;
                }
            }
            if (internalPatterns == 0 || mode == 0) return CycleAnalysis.Kind.COMPLEX;
            if (mode == 2) return CycleAnalysis.Kind.CATALYST_STATE;
            if (!weightsConsistent(members, weights)) return CycleAnalysis.Kind.LOSSY_CONVERSION;
            return hasExternal ? CycleAnalysis.Kind.CATALYZED_CONVERSION : CycleAnalysis.Kind.PURE_CONVERSION;
        }

        private static <K> boolean weightsConsistent(Set<K> members, Map<K, List<Object[]>> edges) {
            Map<K, BigInteger[]> w = new HashMap<>();
            Deque<K> q = new ArrayDeque<>();
            K root = members.iterator().next();
            w.put(root, new BigInteger[] {BigInteger.ONE, BigInteger.ONE});
            q.add(root);
            while (!q.isEmpty()) {
                K from = q.remove();
                BigInteger[] base = w.get(from);
                for (Object[] e : edges.getOrDefault(from, List.of())) {
                    @SuppressWarnings("unchecked") K to = (K) e[0];
                    BigInteger n = base[0].multiply(BigInteger.valueOf((Long) e[1]));
                    BigInteger d = base[1].multiply(BigInteger.valueOf((Long) e[2]));
                    BigInteger g = n.gcd(d);
                    n = n.divide(g);
                    d = d.divide(g);
                    if (n.bitLength() > 128 || d.bitLength() > 128) return false;
                    BigInteger[] prop = new BigInteger[] {n, d};
                    BigInteger[] ex = w.putIfAbsent(to, prop);
                    if (ex == null) q.add(to);
                    else if (!ex[0].equals(prop[0]) || !ex[1].equals(prop[1])) return false;
                }
            }
            return w.size() == members.size();
        }

        private static <K> Set<K> directlyReorientable(CraftGraph<K> graph, Set<K> reachable) {
            Map<K, Map<K, Set<String>>> ratios = new HashMap<>();
            for (K out : reachable) {
                for (CraftPattern<K> p : graph.patternsFor(out)) {
                    for (CraftInput<K> in : p.inputs()) {
                        if (in.returned() || in.remainder() != null) continue;
                        boolean matBp = false;
                        for (CraftOutput<K> bp : p.byproducts()) {
                            if (out.equals(bp.key()) || in.key().equals(bp.key())) { matBp = true; break; }
                        }
                        if (matBp) continue;
                        long g = BigInteger.valueOf(p.outputAmount()).gcd(BigInteger.valueOf(in.amount())).longValue();
                        ratios.computeIfAbsent(out, ig -> new HashMap<>())
                                .computeIfAbsent(in.key(), ig -> new HashSet<>())
                                .add((p.outputAmount() / g) + "/" + (in.amount() / g));
                    }
                }
            }
            Set<K> res = new HashSet<>();
            for (var fe : ratios.entrySet()) {
                for (var te : fe.getValue().entrySet()) {
                    Set<String> rev = ratios.getOrDefault(te.getKey(), Map.of()).get(fe.getKey());
                    if (rev == null) continue;
                    for (String r : te.getValue()) {
                        String[] parts = r.split("/");
                        if (rev.contains(parts[1] + "/" + parts[0])) {
                            res.add(fe.getKey());
                            res.add(te.getKey());
                            break;
                        }
                    }
                }
            }
            return res;
        }

        CycleAnalysis.Kind kindOf(K key) { return kindByMember.getOrDefault(key, CycleAnalysis.Kind.ACYCLIC); }
        Set<K> membersOf(K key) { return membersByMember.getOrDefault(key, Set.of()); }
        boolean mayReorient(K key) { return kindOf(key).mayReorient() || directlyReorientable.contains(key); }
        boolean hasOnlyRankableConversionCycles() {
            boolean found = false;
            for (var k : kindByMember.values()) {
                if (k == CycleAnalysis.Kind.ACYCLIC) continue;
                found = true;
                if (k != CycleAnalysis.Kind.PURE_CONVERSION && k != CycleAnalysis.Kind.CATALYZED_CONVERSION)
                    return false;
            }
            return found;
        }
        List<K> canonicalCuts(List<K> roots) {
            if (ordinaryCutOrder.isEmpty() || !singleCyclicComponent) return List.copyOf(roots);
            var ordered = new ArrayList<>(roots);
            ordered.sort(java.util.Comparator.comparingInt(k -> ordinaryCutOrder.getOrDefault(k, Integer.MAX_VALUE)));
            return List.copyOf(ordered);
        }
        List<K> ordinaryCycleMembers(int limit) {
            if (ordinaryCutOrder.isEmpty()) return List.of();
            var m = new ArrayList<K>();
            for (K k : ordinaryCutOrder.keySet()) {
                if (!membersOf(k).isEmpty()) {
                    m.add(k);
                    if (m.size() > limit) return List.of();
                }
            }
            m.sort(java.util.Comparator.comparingInt(k -> ordinaryCutOrder.getOrDefault(k, Integer.MAX_VALUE)));
            return List.copyOf(m);
        }
    }
}
