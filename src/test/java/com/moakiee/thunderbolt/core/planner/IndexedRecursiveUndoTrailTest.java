package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Exercises paged primitive recursive state and zero-boxing UndoTrail rollback across page boundaries. */
class IndexedRecursiveUndoTrailTest {

    @Test
    void multiPageBacktrackingAndAggregateSweepRestoreStockAndProduceExactPlan() {
        // Build > 150 items (> 2 item pages of 64) and > 300 patterns (> 1 pattern page of 256)
        // with a greedy trap at the top so recursive backtracking rolls back deep aggregate sweeps.
        var builder = CraftGraph.<String>builder();
        int width = 140;
        List<CraftInput<String>> trapInputs = new ArrayList<>();
        List<CraftInput<String>> validInputs = new ArrayList<>();
        for (int i = 0; i < width; i++) {
            String midTrap = "midT" + i;
            String midGood = "midG" + i;
            String rawTrap = "rawT" + i;
            String rawGood = "rawG" + i;
            builder.pattern(midTrap, 1, List.of(CraftInput.of(rawTrap, 2)));
            builder.pattern(midTrap, 1, List.of(CraftInput.of("alt" + i, 5)));
            builder.pattern(midGood, 1, List.of(CraftInput.of(rawGood, 1)));
            builder.stock(rawTrap, i == width - 1 ? 0L : 10L);
            builder.stock("alt" + i, 0L);
            builder.stock(rawGood, 4L);
            trapInputs.add(CraftInput.of(midTrap, 1));
            validInputs.add(CraftInput.of(midGood, 1));
        }
        // First route has high nominal stock on all but the last leaf, forcing deep speculative work + rollback.
        builder.pattern("target", 1, trapInputs);
        builder.pattern("target", 1, validInputs);
        CraftGraph<String> graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.state.optimizeFeasible = false;
        CraftPlan<String> plan = CraftPlannerV2.planDetailed(graph, "target", 3, session).plan();

        assertTrue(plan.feasible());
        assertTrue(plan.missing().isEmpty());
        for (int i = 0; i < width; i++) {
            assertEquals(3L, plan.usedStock().getOrDefault("rawG" + i, 0L), "rawG" + i);
            assertFalse(plan.usedStock().containsKey("rawT" + i), "rolled-back rawT" + i + " leaked");
        }
        // Reusing the same PreparedGraph / RecursiveIndex must give the exact same result.
        CraftPlan<String> second = CraftPlannerV2.planDetailed(graph, "target", 2, session).plan();
        assertTrue(second.feasible());
        for (int i = 0; i < width; i++) {
            assertEquals(2L, second.usedStock().getOrDefault("rawG" + i, 0L));
            assertFalse(second.usedStock().containsKey("rawT" + i));
        }
    }

    @Test
    void selfReturnedSeedReservationWorksWithPagedRecursiveStateAndRollback() {
        var builder = CraftGraph.<String>builder();
        // Route 1 needs a self-returned seed S plus an unavailable leaf X; must roll back the seed reserve cleanly.
        builder.pattern("T", 1, List.of(CraftInput.of("S", 2), CraftInput.of("X", 1)));
        builder.pattern("T", 1, List.of(CraftInput.of("S", 1), CraftInput.of("Y", 1)));
        // Self-returned catalyst pattern for S (1 S + 1 fuel -> 2 S)
        builder.pattern("S", 2, List.of(CraftInput.returned("S", 1), CraftInput.of("fuel", 1)));
        builder.stock("S", 1L);
        builder.stock("fuel", 10L);
        builder.stock("Y", 5L);
        CraftGraph<String> graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.state.optimizeFeasible = false;
        CraftPlan<String> plan = CraftPlannerV2.planDetailed(graph, "T", 3, session).plan();
        assertTrue(plan.feasible());
        assertEquals(3L, plan.usedStock().getOrDefault("Y", 0L));
        assertEquals(1L, plan.usedStock().getOrDefault("S", 0L));
    }

    @Test
    void allocationRepairArrayWorkspaceMatchesMultiRouteSplit() {
        // Contended target with two routes sharing scarce raw materials requiring split allocation.
        var builder = CraftGraph.<String>builder();
        builder.pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.of("B", 1)));
        builder.pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 2)));
        builder.stock("A", 9L);
        builder.stock("B", 9L);
        CraftGraph<String> graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.state.optimizeFeasible = false;
        CraftPlan<String> plan = CraftPlannerV2.planDetailed(graph, "T", 6, session).plan();
        assertTrue(plan.feasible());
        assertEquals(Map.of("A", 9L, "B", 9L), plan.usedStock());
    }
}
