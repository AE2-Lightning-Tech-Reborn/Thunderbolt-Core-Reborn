package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3PresolveIntegrationTest {
    @Test
    void aWideClosureExposesAJointWholeBatchAllocation() {
        var graph = wideMixture();
        assertTrue(PrimaryInputIndex.scanReachable(graph, "X", 65_536).work()
                > V3MaterialSearch.MAX_GRAPH_WORK);
        assertNull(V3MaterialSearch.compile(graph, "X"));
        var result = CraftPlannerV3.solve(graph, "X", 86);
        assertTrue(result.planning().plan().feasible(), result::toString);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.PRESOLVED));
        assertNotNull(CraftPlannerV3.replay(graph, result.planning().plan().firings(), "X", 86));
        assertEquals(Map.of("M0", 72L, "M1", 74L, "M2", 98L, "M3", 60L, "M4", 50L),
                result.planning().plan().usedStock());
        result.planning().plan().firings().keySet().forEach(p ->
                assertTrue(graph.patternsFor(p.output()).stream().anyMatch(original -> original == p)));
    }

    @Test
    void oneSessionKeepsTheProjectionWithinItsStockSnapshotAndSharedBudget() {
        var graph = wideMixture();
        var session = new CraftPlannerV3.Session<String>();
        int work = 0;
        long[] amounts = {86, 83, 86};
        for (int probe = 0; probe < amounts.length; probe++) {
            long amount = amounts[probe];
            var result = CraftPlannerV3.solve(graph, "X", amount, session);
            work += result.searchWork();
            assertTrue(result.planning().plan().feasible(), result::toString);
            if (probe == 0)
                assertTrue(result.attempts().contains(CraftPlannerV3.Path.PRESOLVED));
            assertNotNull(CraftPlannerV3.replay(graph, result.planning().plan().firings(), "X", amount));
            assertTrue(work <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
        }
        var supplied = graph.withAdditionalStock(Map.of("M0", 3L, "M2", 3L, "M3", 3L, "M4", 5L));
        assertThrows(IllegalArgumentException.class,
                () -> CraftPlannerV3.solve(supplied, "X", 89, session));
        assertTrue(CraftPlannerV3.plan(supplied, "X", 89).feasible());
    }

    @Test
    void aShortSliceCannotTurnAFeasibleProjectionIntoAnInfeasibilityProof() {
        var graph = wideMixture();
        for (int limit : new int[]{1, 8, 64, 512, 4_096}) {
            var result = CraftPlannerV3.solve(graph, "X", 86,
                    new CraftPlannerV3.Session<>(limit));
            assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
            assertTrue(result.searchWork() >= 0 && result.searchWork() <= limit);
            if (result.planning().plan().feasible())
                assertNotNull(CraftPlannerV3.replay(graph, result.planning().plan().firings(), "X", 86));
        }
    }

    @Test
    void aMissingPreviewStillUsesTheOriginalRecipeGraph() {
        var builder = CraftGraph.<String>builder().pattern("X", 1, List.of(of("ore", 1)));
        addColdRoutes(builder);
        var graph = builder.build();
        var result = CraftPlannerV3.solve(graph, "X", 2);
        assertFalse(result.planning().plan().feasible());
        assertEquals(Map.of("ore", 2L), result.planning().plan().missing());
        var supplied = graph.withAdditionalStock(result.planning().plan().missing());
        assertTrue(CraftPlannerV3.plan(supplied, "X", 2).feasible());
    }

    private static CraftGraph<String> wideMixture() {
        // The live recipes need a joint whole-batch allocation. Stock ordering and
        // a single priced policy cannot recover this mix behind the cold routes.
        var builder = CraftGraph.<String>builder()
                .pattern("X", 3, List.of(of("M0", 3), of("M2", 3), of("M3", 3), of("M4", 5)))
                .pattern("X", 4, List.of(of("M0", 2), of("M1", 4), of("M2", 5), of("M3", 3)))
                .pattern("X", 4, List.of(of("M0", 5), of("M1", 5), of("M2", 4), of("M3", 3)))
                .pattern("X", 3, List.of(of("M0", 2), of("M1", 3), of("M2", 4), of("M4", 5)))
                .stock("M0", 72).stock("M1", 74).stock("M2", 98).stock("M3", 60).stock("M4", 50);
        addColdRoutes(builder);
        return builder.build();
    }

    private static void addColdRoutes(CraftGraph.Builder<String> builder) {
        for (int i = 0; i < 1_024; i++) {
            String cold = "cold" + i;
            builder.pattern("X", 1, List.of(of(cold, 1)))
                    .pattern(cold, 1, List.of(of(cold, 1)));
        }
    }
}
