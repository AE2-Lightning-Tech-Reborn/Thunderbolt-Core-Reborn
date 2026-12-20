package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3TagAllocationTest {
    private static V3MaterialSearch.Outcome<String> solve(CraftGraph<String> graph, long amount, int limit) {
        var index = PrimaryInputIndex.build(graph, "X");
        return V3TagAllocation.tryPlan(graph, "X", amount, index, new CraftPlannerV3.Budget(limit));
    }

    @Test
    void aSingleDemandCanMoveAPairOffItsOnlyMember() {
        var graph = CraftGraph.<String>builder().stock("A", 3).stock("B", 2)
                .pattern("X", 1, List.of(of("pair", 1), of("single", 1), of("A", 1)))
                .pattern(CraftPattern.tagConversion("A", 2, "pair", null))
                .pattern(CraftPattern.tagConversion("B", 2, "pair", null))
                .pattern(CraftPattern.tagConversion("A", "single", null))
                .build();
        var answer = solve(graph, 1, 256);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, answer.status());
        assertEquals(Map.of("A", 2L, "B", 2L), answer.plan().usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, answer.plan().firings(), "X", 1));
        assertNull(solve(graph, 1, 1));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, solve(graph, 2, 256).status());
    }

    @Test
    void aFractionalPairIsNeverChargedOrMistakenForANegativeCut() {
        var graph = CraftGraph.<String>builder().stock("A", 1).stock("B", 1)
                .pattern("X", 1, List.of(of("pair", 1)))
                .pattern(CraftPattern.tagConversion("A", 2, "pair", null))
                .pattern(CraftPattern.tagConversion("B", 2, "pair", null)).build();
        assertNull(solve(graph, 1, 256));
        assertFalse(CraftPlannerV3.plan(graph, "X", 1).feasible());
    }

    @Test
    void reallocatesAcrossSeveralOccupiedMembersAndScalesWithoutExpandingUnits() {
        long n = 1_000_000_001L;
        var graph = CraftGraph.<String>builder().stock("A", n).stock("B", n).stock("C", n)
                .pattern("X", 2, List.of(of("u", 1), of("v", 1), of("w", 1)))
                .pattern(CraftPattern.tagConversion("A", "u", null))
                .pattern(CraftPattern.tagConversion("B", "u", null))
                .pattern(CraftPattern.tagConversion("B", "v", null))
                .pattern(CraftPattern.tagConversion("C", "v", null))
                .pattern(CraftPattern.tagConversion("A", "w", null))
                .pattern(CraftPattern.tagConversion("D", "w", null)).build();
        var answer = solve(graph, 2 * n - 1, 256);
        assertEquals(Map.of("A", n, "B", n, "C", n), answer.plan().usedStock());
        assertEquals(CraftPlannerV3.Path.TAG_REPAIR, CraftPlannerV3.solve(graph, "X", 2 * n).path());
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, solve(graph, 2 * n + 1, 256).status());
    }

    @Test
    void anUnexaminedProducerOrAnOverflowCannotProveAShortage() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("tag", 1), of("A", 1)))
                .pattern(CraftPattern.tagConversion("A", "tag", null))
                .pattern("A", 2, List.of()).build();
        assertNull(solve(graph, 1, 256));
        assertTrue(CraftPlannerV3.plan(graph, "X", 1).feasible());
        var huge = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("tag", Sat.SAT - 1)))
                .pattern(CraftPattern.tagConversion("A", "tag", null)).build();
        assertNull(solve(huge, 2, 256));
    }
}
