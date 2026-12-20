package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

class V3CycleOrientationSearchTest {
    private static CraftInput<String> in(String key, long amount) {
        return CraftInput.of(key, amount);
    }

    @Test
    void indexedCutsKeepWholeRoutesInDfsOrderAndChargeEverySlot() {
        var random = new Random(0xDFC07);
        for (int sample = 0; sample < 512; sample++) {
            int n = 2 + random.nextInt(14);
            var builder = CraftGraph.<Integer>builder();
            for (int key = 0; key < n; key++) {
                int routes = random.nextInt(4);
                for (int r = 0; r < routes; r++) {
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    int count = 1 + random.nextInt(5);
                    for (int s = 0; s < count; s++) inputs.add(CraftInput.of(random.nextInt(n), 1));
                    var pattern = new CraftPattern<>(key, 1, inputs, null);
                    builder.pattern(pattern);
                    if (random.nextInt(5) == 0) builder.pattern(pattern);
                }
            }
            var graph = builder.build();
            var reachable = PrimaryInputIndex.build(graph, 0).keys;
            var roots = new ArrayList<Integer>();
            for (int k : reachable) if (random.nextBoolean()) roots.add(k);

            var expected = new LinkedHashMap<Integer, List<CraftPattern<Integer>>>();
            var active = new HashSet<Integer>();
            int work = 0;
            for (int key : roots) work += referenceCut(graph, key, active, expected);
            work += referenceCut(graph, 0, active, expected);

            var budget = new CraftPlannerV3.Budget(work);
            var actual = V3CycleOrientationSearch.orient(graph, 0, roots, budget);
            assertNotNull(actual);
            assertEquals(work, budget.used);
            assertFalse(budget.refused);
            for (int k = 0; k < n; k++) {
                var routes = expected.getOrDefault(k, List.of());
                assertEquals(routes.size(), actual.patternsFor(k).size());
                for (int j = 0; j < routes.size(); j++) assertSame(routes.get(j), actual.patternsFor(k).get(j));
            }
            if (work > 0) {
                var shortBudget = new CraftPlannerV3.Budget(work - 1);
                assertNull(V3CycleOrientationSearch.orient(graph, 0, roots, shortBudget));
                assertTrue(shortBudget.refused);
                assertEquals(work - 1, shortBudget.used);
            }
        }
    }

    // Tiny recursive oracle. Inspect every recipe before descending to its distinct children.
    private static int referenceCut(CraftGraph<Integer> graph, int key, Set<Integer> active,
            Map<Integer, List<CraftPattern<Integer>>> selected) {
        if (selected.containsKey(key)) return 0;
        active.add(key);
        var retained = new ArrayList<CraftPattern<Integer>>();
        var children = new LinkedHashSet<Integer>();
        int work = 0;
        for (var pattern : graph.patternsFor(key)) {
            work += 1 + pattern.inputs().size();
            if (pattern.inputs().stream().anyMatch(input -> active.contains(input.key()))) continue;
            retained.add(pattern);
            for (var input : pattern.inputs()) children.add(input.key());
        }
        selected.put(key, retained);
        for (int child : children) work += referenceCut(graph, child, active, selected);
        active.remove(key);
        return work;
    }

    @Test
    void priorityRootSelectsAnIndependentAcyclicView() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(in("B", 1)), List.of(CraftOutput.of("slag", 1)))
                .pattern("B", 1, List.of(in("A", 1)))
                .build();

        var defaultView = V3CycleOrientationSearch.orient(
                graph, "A", List.of(), new CraftPlannerV3.Budget(10_000));
        var priorityView = V3CycleOrientationSearch.orient(
                graph, "A", List.of("B"), new CraftPlannerV3.Budget(10_000));

        assertNotNull(defaultView);
        assertNotNull(priorityView);
        assertTrue(defaultView.patternsFor("A").contains(graph.patternsFor("A").getFirst()));
        assertTrue(defaultView.patternsFor("B").isEmpty());
        assertTrue(priorityView.patternsFor("A").isEmpty());
        assertTrue(priorityView.patternsFor("B").contains(graph.patternsFor("B").getFirst()));
        assertNotNull(V3MaterialSearch.compile(defaultView, "A"));
        assertNotNull(V3MaterialSearch.compile(priorityView, "A"));
    }

    @Test
    void cycleCandidateIsReplayedAgainstTheOriginalGraph() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(in("B", 1)), List.of(CraftOutput.of("slag", 1)))
                .pattern("B", 1, List.of(in("A", 1)))
                .stock("B", 1)
                .build();

        var result = V3CycleOrientationSearch.search(graph, "A", 1, null,
                new CraftPlannerV3.Budget(20_000), 8);

        assertNotNull(result.plan());
        assertTrue(result.plan().feasible());
        assertTrue(result.plan().usedStock().getOrDefault("B", 0L) <= graph.stock("B"));
        assertTrue(CraftPlannerV3.replay(graph, result.plan().firings(), "A", 1).feasible());
        assertTrue(result.orientations() > 0);
        assertTrue(!result.cutoff());
    }

    @Test
    void statefulAndSeedOnlyGraphsAreLeftForTheirDedicatedSolvers() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(CraftInput.returned("tool", 1)))
                .pattern("tool", 1, List.of(in("A", 1)))
                .selfSeedStock("tool", 1)
                .build();

        var result = V3CycleOrientationSearch.search(graph, "A", 1, null,
                new CraftPlannerV3.Budget(20_000), 8);

        assertNull(result.plan());
        assertTrue(result.orientations() == 0);
    }

    @Test
    void failedOrMoreExpensiveRouteAttemptKeepsTheEarlierReplayedCandidate() {
        var cheaper = CraftPattern.weighted("target", 1, List.of(), List.of(), "cheap", 1);
        var expensive = CraftPattern.weighted("target", 1, List.of(), List.of(), "expensive", 5);
        var graph = CraftGraph.<String>builder().pattern(cheaper).pattern(expensive).build();
        var earlier = CraftPlannerV3.replay(graph, Map.of(cheaper, 1L), "target", 1);
        var worse = CraftPlannerV3.replay(graph, Map.of(expensive, 1L), "target", 1);

        assertNotNull(earlier);
        assertNotNull(worse);
        assertSame(earlier, V3CycleOrientationSearch.retainBetter(earlier, null));
        assertSame(earlier, V3CycleOrientationSearch.retainBetter(earlier, worse));
        assertSame(worse, V3CycleOrientationSearch.retainBetter(null, worse));
    }
}
