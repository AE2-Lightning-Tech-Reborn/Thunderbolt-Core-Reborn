package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Verifies that the integer-indexed byproduct schedule matches the reference object implementation element-for-element. */
class ByproductScheduleEquivalenceTest {

    @Test
    void integerIndexedScheduleMatchesReferenceAcrossRandomByproductGraphs() throws Exception {
        Random random = new Random(20261128L);
        for (int trial = 0; trial < 512; trial++) {
            int n = 4 + random.nextInt(18);
            List<String> order = new ArrayList<>(n);
            for (int i = 0; i < n; i++) order.add("I" + i);

            CraftGraph.Builder<String> builder = CraftGraph.builder();
            Map<String, List<CraftPattern<String>>> patternsByOutput = new HashMap<>();
            Map<CraftPattern<String>, Set<String>> suppressed = new IdentityHashMap<>();
            for (int i = 0; i < n; i++) {
                String output = order.get(i);
                int pCount = random.nextInt(3);
                List<CraftPattern<String>> list = new ArrayList<>();
                for (int p = 0; p < pCount; p++) {
                    int inCount = random.nextInt(4);
                    List<CraftInput<String>> inputs = new ArrayList<>();
                    for (int s = 0; s < inCount; s++) {
                        // Ordinary DAG edges go forward in order (or occasionally self-loop or external).
                        int targetIdx;
                        int roll = random.nextInt(10);
                        if (roll == 0) {
                            targetIdx = i; // self-loop input
                        } else if (i + 1 < n) {
                            targetIdx = i + 1 + random.nextInt(n - i - 1);
                        } else {
                            continue;
                        }
                        inputs.add(CraftInput.of(order.get(targetIdx), 1 + random.nextInt(3)));
                    }
                    int bpCount = random.nextInt(4);
                    List<CraftOutput<String>> byproducts = new ArrayList<>();
                    for (int b = 0; b < bpCount; b++) {
                        String bpKey = random.nextInt(8) == 0 ? "EXT" : order.get(random.nextInt(n));
                        byproducts.add(CraftOutput.of(bpKey, 1 + random.nextInt(2)));
                    }
                    CraftPattern<String> pattern = new CraftPattern<>(
                            output, 1, inputs, byproducts, "src-" + i + "-" + p);
                    builder.pattern(pattern);
                    list.add(pattern);
                    if (!byproducts.isEmpty() && random.nextInt(5) == 0) {
                        Set<String> sup = new HashSet<>();
                        sup.add(byproducts.get(random.nextInt(byproducts.size())).key());
                        suppressed.put(pattern, sup);
                    }
                }
                patternsByOutput.put(output, List.copyOf(list));
            }
            CraftGraph<String> graph = builder.build();

            ScheduleSnapshot expected = referenceSchedule(graph, order, patternsByOutput, suppressed);
            ScheduleSnapshot actual = invokeActualSchedule(graph, order, patternsByOutput, suppressed);

            assertEquals(expected.order(), actual.order(), "order mismatch at trial " + trial);
            assertIdentitySetMapEquals(expected.reusable(), actual.reusable(), "reusable mismatch at trial " + trial);
            assertIdentitySetMapEquals(expected.speculative(), actual.speculative(), "speculative mismatch at trial " + trial);
            assertEquals(expected.unsafeItems(), actual.unsafeItems(), "unsafe mismatch at trial " + trial);
        }
    }

    @Test
    void inPlaceCompactionPreservesFirstSeenOrderAcrossEmptyAndDuplicateRows() {
        // Row 0: [2, 1, 2, 0, 1] -> [2, 1, 0]
        // Row 1: [] -> []
        // Row 2: [2, 2, 2] -> [2]
        // Row 3: [1, 3, 1, 0, 0, 3] -> [1, 3, 0]
        int[] head = {0, 5, 5, 8, 14};
        int[] to = {2, 1, 2, 0, 1, 2, 2, 2, 1, 3, 1, 0, 0, 3};
        int unique = CraftPlannerV2.compactOutgoingEdgesInPlace(4, head, to);
        assertEquals(7, unique);
        assertArrayEquals(new int[] {0, 3, 3, 4, 7}, head);
        assertArrayEquals(new int[] {2, 1, 0, 2, 1, 3, 0}, java.util.Arrays.copyOf(to, unique));

        int[] emptyHead = {0};
        assertEquals(0, CraftPlannerV2.compactOutgoingEdgesInPlace(0, emptyHead, new int[0]));
        assertArrayEquals(new int[] {0}, emptyHead);
    }

    private static void assertIdentitySetMapEquals(
            Map<CraftPattern<String>, Set<String>> expected,
            Map<CraftPattern<String>, Set<String>> actual,
            String message) {
        assertEquals(expected.size(), actual.size(), message + " (size)");
        for (var entry : expected.entrySet()) {
            assertEquals(entry.getValue(), actual.get(entry.getKey()), message + " (key=" + entry.getKey() + ")");
        }
    }

    @SuppressWarnings("unchecked")
    private static ScheduleSnapshot invokeActualSchedule(
            CraftGraph<String> graph,
            List<String> order,
            Map<String, List<CraftPattern<String>>> patternsByOutput,
            Map<CraftPattern<String>, Set<String>> suppressed) throws Exception {
        Class<?> diagnosticsType = Class.forName(CraftPlannerV2.class.getName() + "$DiagnosticsCollector");
        Class<?> searchBudgetType = Class.forName(CraftPlannerV2.class.getName() + "$SearchBudget");
        var diagnosticsCtor = diagnosticsType.getDeclaredConstructor(
                int.class, int.class, CraftPlannerV2.PlanningSession.class);
        diagnosticsCtor.setAccessible(true);
        var diagnostics = diagnosticsCtor.newInstance(1, 1, new CraftPlannerV2.PlanningSession<String>());
        var ctor = CraftPlannerV2.class.getDeclaredConstructor(CraftGraph.class, int.class,
                searchBudgetType, BoundedIntegerLinearSolver.WorkBudget.class, diagnosticsType);
        ctor.setAccessible(true);
        var planner = ctor.newInstance(graph, 1, null, null, diagnostics);

        Field patternsField = CraftPlannerV2.class.getDeclaredField("patternsByOutput");
        patternsField.setAccessible(true);
        ((Map<String, List<CraftPattern<String>>>) patternsField.get(planner)).putAll(patternsByOutput);

        Field suppressedField = CraftPlannerV2.class.getDeclaredField("suppressedPositiveFeedbackOutputs");
        suppressedField.setAccessible(true);
        ((Map<CraftPattern<String>, Set<String>>) suppressedField.get(planner)).putAll(suppressed);

        Method method = CraftPlannerV2.class.getDeclaredMethod("lowWidthByproductSchedule", List.class);
        method.setAccessible(true);
        Object result = method.invoke(planner, order);
        return new ScheduleSnapshot(
                (List<String>) accessor(result, "order"),
                (Map<CraftPattern<String>, Set<String>>) accessor(result, "reusableByproducts"),
                (Map<CraftPattern<String>, Set<String>>) accessor(result, "speculativeByproducts"),
                (Set<String>) accessor(result, "unsafeItems"));
    }

    private static Object accessor(Object record, String name) throws Exception {
        Method m = record.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(record);
    }

    private interface RefNode {}
    private record RefItem(String key) implements RefNode {}
    private record RefBarrier(String key) implements RefNode {}
    private record RefLink(CraftPattern<String> pattern, String output, String key) {}
    private record ScheduleSnapshot(
            List<String> order,
            Map<CraftPattern<String>, Set<String>> reusable,
            Map<CraftPattern<String>, Set<String>> speculative,
            Set<String> unsafeItems) {}

    private static ScheduleSnapshot referenceSchedule(
            CraftGraph<String> graph,
            List<String> order,
            Map<String, List<CraftPattern<String>>> patternsByOutput,
            Map<CraftPattern<String>, Set<String>> suppressed) {
        if (!graph.hasByproducts()) {
            return new ScheduleSnapshot(List.copyOf(order), Map.of(), Map.of(), Set.of());
        }
        Set<String> nodes = new HashSet<>(order);
        Map<String, LinkedHashSet<String>> consumersByInput = new HashMap<>();
        List<RefLink> candidates = new ArrayList<>();
        for (String output : order) {
            for (CraftPattern<String> pattern : patternsByOutput.getOrDefault(output, List.of())) {
                for (CraftInput<String> input : pattern.inputs()) {
                    if (nodes.contains(input.key())) {
                        consumersByInput.computeIfAbsent(input.key(), k -> new LinkedHashSet<>()).add(output);
                    }
                }
                for (CraftOutput<String> bp : pattern.byproducts()) {
                    if (!nodes.contains(bp.key()) || output.equals(bp.key())
                            || suppressed.getOrDefault(pattern, Set.of()).contains(bp.key())) {
                        continue;
                    }
                    candidates.add(new RefLink(pattern, output, bp.key()));
                }
            }
        }
        if (candidates.isEmpty()) {
            return new ScheduleSnapshot(List.copyOf(order), Map.of(), Map.of(), Set.of());
        }
        Map<String, RefItem> itemNode = new HashMap<>();
        for (String item : order) itemNode.put(item, new RefItem(item));
        Map<String, RefBarrier> barrierNode = new HashMap<>();
        for (RefLink c : candidates) barrierNode.computeIfAbsent(c.key(), RefBarrier::new);
        List<RefNode> scheduleNodes = new ArrayList<>();
        for (String item : order) {
            RefBarrier b = barrierNode.get(item);
            if (b != null) scheduleNodes.add(b);
            scheduleNodes.add(itemNode.get(item));
        }
        Map<RefNode, LinkedHashSet<RefNode>> allEdges = new HashMap<>();
        for (RefNode n : scheduleNodes) allEdges.put(n, new LinkedHashSet<>());
        for (String output : order) {
            RefItem from = itemNode.get(output);
            for (CraftPattern<String> pattern : patternsByOutput.getOrDefault(output, List.of())) {
                for (CraftInput<String> input : pattern.inputs()) {
                    RefItem to = itemNode.get(input.key());
                    if (to != null && !output.equals(input.key())) allEdges.get(from).add(to);
                }
            }
        }
        for (var e : barrierNode.entrySet()) {
            allEdges.get(e.getValue()).add(itemNode.get(e.getKey()));
            for (String consumer : consumersByInput.getOrDefault(e.getKey(), new LinkedHashSet<>())) {
                allEdges.get(e.getValue()).add(itemNode.get(consumer));
            }
        }
        for (RefLink c : candidates) {
            allEdges.get(itemNode.get(c.output())).add(barrierNode.get(c.key()));
        }
        Map<RefNode, Integer> components = refScc(scheduleNodes, allEdges);
        Map<Integer, Set<String>> itemsByScc = new HashMap<>();
        for (String item : order) {
            itemsByScc.computeIfAbsent(components.get(itemNode.get(item)), k -> new HashSet<>()).add(item);
        }
        IdentityHashMap<CraftPattern<String>, Set<String>> reusable = new IdentityHashMap<>();
        IdentityHashMap<CraftPattern<String>, Set<String>> speculative = new IdentityHashMap<>();
        Set<String> acceptedKeys = new HashSet<>();
        Set<String> unsafeItems = new HashSet<>();
        Set<Integer> unsafeComponents = new HashSet<>();
        for (RefLink c : candidates) {
            int pScc = components.get(itemNode.get(c.output()));
            if (pScc == components.get(barrierNode.get(c.key()))) {
                if (unsafeComponents.add(pScc)) unsafeItems.addAll(itemsByScc.getOrDefault(pScc, Set.of()));
                speculative.computeIfAbsent(c.pattern(), k -> new HashSet<>()).add(c.key());
                allEdges.get(itemNode.get(c.output())).remove(barrierNode.get(c.key()));
                continue;
            }
            reusable.computeIfAbsent(c.pattern(), k -> new HashSet<>()).add(c.key());
            acceptedKeys.add(c.key());
        }
        if (reusable.isEmpty()) {
            return new ScheduleSnapshot(List.copyOf(order), Map.of(), freeze(speculative), Set.copyOf(unsafeItems));
        }
        for (var e : barrierNode.entrySet()) {
            if (!acceptedKeys.contains(e.getKey())) allEdges.get(e.getValue()).clear();
        }
        List<RefNode> scheduled = refTopo(scheduleNodes, allEdges);
        List<String> replayOrder = new ArrayList<>();
        for (RefNode node : scheduled) {
            if (node instanceof RefItem item) replayOrder.add(item.key());
        }
        return new ScheduleSnapshot(List.copyOf(replayOrder), freeze(reusable), freeze(speculative), Set.copyOf(unsafeItems));
    }

    private static Map<CraftPattern<String>, Set<String>> freeze(IdentityHashMap<CraftPattern<String>, Set<String>> map) {
        IdentityHashMap<CraftPattern<String>, Set<String>> frozen = new IdentityHashMap<>(map.size());
        map.forEach((k, v) -> frozen.put(k, Set.copyOf(v)));
        return java.util.Collections.unmodifiableMap(frozen);
    }

    private static Map<RefNode, Integer> refScc(List<RefNode> nodes, Map<RefNode, LinkedHashSet<RefNode>> edges) {
        Set<RefNode> seen = new HashSet<>();
        List<RefNode> finished = new ArrayList<>();
        for (RefNode start : nodes) {
            if (!seen.add(start)) continue;
            Deque<RefNode> stack = new ArrayDeque<>();
            Deque<java.util.Iterator<RefNode>> itStack = new ArrayDeque<>();
            stack.push(start);
            itStack.push(edges.get(start).iterator());
            while (!stack.isEmpty()) {
                var it = itStack.peek();
                if (it.hasNext()) {
                    RefNode next = it.next();
                    if (seen.add(next)) {
                        stack.push(next);
                        itStack.push(edges.get(next).iterator());
                    }
                } else {
                    finished.add(stack.pop());
                    itStack.pop();
                }
            }
        }
        Map<RefNode, List<RefNode>> rev = new HashMap<>();
        for (RefNode n : nodes) rev.put(n, new ArrayList<>());
        edges.forEach((u, vs) -> { for (RefNode v : vs) rev.get(v).add(u); });
        Map<RefNode, Integer> comp = new HashMap<>();
        int cid = 0;
        for (int i = finished.size() - 1; i >= 0; i--) {
            RefNode start = finished.get(i);
            if (comp.containsKey(start)) continue;
            Deque<RefNode> stack = new ArrayDeque<>();
            stack.push(start);
            comp.put(start, cid);
            while (!stack.isEmpty()) {
                RefNode u = stack.pop();
                for (RefNode prev : rev.get(u)) {
                    if (!comp.containsKey(prev)) {
                        comp.put(prev, cid);
                        stack.push(prev);
                    }
                }
            }
            cid++;
        }
        return comp;
    }

    private static List<RefNode> refTopo(List<RefNode> stableOrder, Map<RefNode, LinkedHashSet<RefNode>> edges) {
        Map<RefNode, Integer> idx = new HashMap<>();
        Map<RefNode, Integer> indeg = new HashMap<>();
        for (int i = 0; i < stableOrder.size(); i++) {
            idx.put(stableOrder.get(i), i);
            indeg.put(stableOrder.get(i), 0);
        }
        edges.forEach((u, vs) -> { for (RefNode v : vs) indeg.merge(v, 1, Integer::sum); });
        PriorityQueue<RefNode> ready = new PriorityQueue<>(java.util.Comparator.comparingInt(idx::get));
        for (RefNode n : stableOrder) if (indeg.get(n) == 0) ready.add(n);
        List<RefNode> res = new ArrayList<>();
        while (!ready.isEmpty()) {
            RefNode u = ready.poll();
            res.add(u);
            for (RefNode v : edges.get(u)) {
                if (indeg.merge(v, -1, Integer::sum) == 0) ready.add(v);
            }
        }
        return res;
    }
}
