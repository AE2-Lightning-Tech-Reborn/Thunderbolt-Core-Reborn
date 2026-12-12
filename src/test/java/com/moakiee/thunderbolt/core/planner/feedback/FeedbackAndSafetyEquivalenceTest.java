package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.moakiee.thunderbolt.core.crafting.planner.CraftGraph;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftOutput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlan;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Verifies integerized ConservativeFeedbackAnalysis SCC equivalence and UnorderedByproductSafety big-value protection. */
class FeedbackAndSafetyEquivalenceTest {

    @Test
    void integerizedCyclicComponentsMatchReferenceKosarajuOrderAndMembership() {
        Random random = new Random(2026112802L);
        for (int trial = 0; trial < 256; trial++) {
            int n = 3 + random.nextInt(14);
            int pCount = 2 + random.nextInt(18);
            List<CraftPattern<String>> patterns = new ArrayList<>(pCount);
            for (int p = 0; p < pCount; p++) {
                String out = "S" + random.nextInt(n);
                int inLen = 1 + random.nextInt(3);
                List<CraftInput<String>> inputs = new ArrayList<>(inLen);
                for (int s = 0; s < inLen; s++) {
                    String inKey = "S" + random.nextInt(n);
                    inputs.add(random.nextInt(6) == 0
                            ? CraftInput.returned(inKey, 1)
                            : CraftInput.of(inKey, 1 + random.nextInt(3)));
                }
                int bpLen = random.nextInt(3);
                List<CraftOutput<String>> bps = new ArrayList<>(bpLen);
                for (int b = 0; b < bpLen; b++) {
                    bps.add(CraftOutput.of("S" + random.nextInt(n), 1 + random.nextInt(2)));
                }
                patterns.add(new CraftPattern<>(out, 1, inputs, bps, "p" + p));
            }
            List<Set<String>> expected = referenceCyclicComponents(patterns);
            List<Set<String>> actual = ConservativeFeedbackAnalysis.cyclicComponents(patterns);
            assertEquals(expected.size(), actual.size(), "SCC count mismatch at trial " + trial);
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), actual.get(i),
                        "SCC membership mismatch at trial " + trial + " index " + i);
            }
        }
    }

    @Test
    void inPlaceFeedbackCompactionPreservesOrderReverseDegreesAndSelfLoops() {
        // Row 0: [0, 2, 0, 1, 2] -> [0, 2, 1], selfLoop[0] = true
        // Row 1: [] -> []
        // Row 2: [1, 1, 2, 2] -> [1, 2], selfLoop[2] = true
        int[] head = {0, 5, 5, 9};
        int[] to = {0, 2, 0, 1, 2, 1, 1, 2, 2};
        int[] revDeg = new int[3];
        boolean[] selfLoop = new boolean[3];
        int unique = ConservativeFeedbackAnalysis.compactOutgoingEdgesInPlace(3, head, to, revDeg, selfLoop);
        assertEquals(5, unique);
        assertArrayEquals(new int[] {0, 3, 3, 5}, head);
        assertArrayEquals(new int[] {0, 2, 1, 1, 2}, java.util.Arrays.copyOf(to, unique));
        assertArrayEquals(new int[] {1, 2, 2}, revDeg);
        assertArrayEquals(new boolean[] {true, false, true}, selfLoop);
    }

    @Test
    void unorderedByproductSafetyHandlesLongOverflowBalancesWithoutLoss() {
        long big = Long.MAX_VALUE / 2 + 100L;
        // Two-step cycle with competing consumers (2 consumers on A) so conflictFreeFeedbackReserve declines
        // and the DAG balance certificate must handle > Long.MAX_VALUE input totals via BigInteger.
        CraftPattern<String> p1 = new CraftPattern<>(
                "B", 1,
                List.of(CraftInput.of("A", big), CraftInput.of("A", big)),
                List.of(CraftOutput.of("T", 1)),
                "p1");
        CraftPattern<String> p2 = new CraftPattern<>(
                "A", 1,
                List.of(CraftInput.of("B", 1), CraftInput.of("A", 1)),
                List.of(CraftOutput.of("S", 1)),
                "p2");
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(p1)
                .pattern(p2)
                .stock("A", 10L)
                .build();
        Map<CraftPattern<String>, Long> firings = new IdentityHashMap<>();
        firings.put(p1, 4L);
        firings.put(p2, 4L);
        CraftPlan<String> plan = new CraftPlan<>(
                true, true, firings, Map.of("A", 1L), Map.of(), Map.of(), Map.of("T", 4L), 2, false);
        CraftPlan<String> protectedPlan = UnorderedByproductSafety.protect(graph, plan, "T", 4L);
        assertFalse(protectedPlan.feasible());
        assertEquals(Sat.SAT - 9L, protectedPlan.missing().getOrDefault("A", 0L));
    }

    private static List<Set<String>> referenceCyclicComponents(List<CraftPattern<String>> patterns) {
        Map<String, LinkedHashSet<String>> mutable = new LinkedHashMap<>();
        Set<String> nodes = new LinkedHashSet<>();
        for (CraftPattern<String> pattern : patterns) {
            Set<String> outputs = new LinkedHashSet<>();
            outputs.add(pattern.output());
            for (CraftOutput<String> bp : pattern.byproducts()) outputs.add(bp.key());
            nodes.addAll(outputs);
            for (CraftInput<String> input : pattern.inputs()) {
                nodes.add(input.key());
                if (input.returned() || input.reusableStockSource() != null) continue;
                mutable.computeIfAbsent(input.key(), k -> new LinkedHashSet<>()).addAll(outputs);
            }
        }
        for (String node : nodes) mutable.computeIfAbsent(node, k -> new LinkedHashSet<>());
        List<String> finished = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        for (String root : nodes) {
            if (!visited.add(root)) continue;
            Deque<String> stack = new ArrayDeque<>();
            Deque<java.util.Iterator<String>> itStack = new ArrayDeque<>();
            stack.push(root);
            itStack.push(mutable.get(root).iterator());
            while (!stack.isEmpty()) {
                var it = itStack.peek();
                if (it.hasNext()) {
                    String child = it.next();
                    if (visited.add(child)) {
                        stack.push(child);
                        itStack.push(mutable.get(child).iterator());
                    }
                } else {
                    finished.add(stack.pop());
                    itStack.pop();
                }
            }
        }
        Map<String, List<String>> rev = new LinkedHashMap<>();
        for (String node : nodes) rev.put(node, new ArrayList<>());
        mutable.forEach((u, vs) -> { for (String v : vs) rev.get(v).add(u); });
        List<Set<String>> result = new ArrayList<>();
        Set<String> assigned = new HashSet<>();
        for (int i = finished.size() - 1; i >= 0; i--) {
            String root = finished.get(i);
            if (!assigned.add(root)) continue;
            Set<String> comp = new LinkedHashSet<>();
            Deque<String> stack = new ArrayDeque<>();
            stack.push(root);
            while (!stack.isEmpty()) {
                String u = stack.pop();
                comp.add(u);
                for (String prev : rev.get(u)) {
                    if (assigned.add(prev)) stack.push(prev);
                }
            }
            boolean selfLoop = comp.size() == 1 && mutable.get(root).contains(root);
            if (comp.size() > 1 || selfLoop) result.add(comp);
        }
        return result;
    }
}
