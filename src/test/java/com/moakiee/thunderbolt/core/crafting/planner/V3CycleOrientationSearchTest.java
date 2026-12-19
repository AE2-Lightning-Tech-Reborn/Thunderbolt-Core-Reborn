package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3CycleOrientationSearchTest {
    private static CraftInput<String> in(String key, long amount) {
        return CraftInput.of(key, amount);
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
