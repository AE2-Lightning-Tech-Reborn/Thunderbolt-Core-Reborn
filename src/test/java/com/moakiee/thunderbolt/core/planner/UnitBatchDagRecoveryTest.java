package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

class UnitBatchDagRecoveryTest {
    @Test
    void tagFlowReservesDirectLeavesAndCanReassignAnEarlierConversion() {
        var direct = pattern("direct", 1, CraftInput.of("raw-a", 1));
        var part = pattern("part", 1, CraftInput.of("tag-one", 1), CraftInput.of("tag-two", 1));
        var bulk = pattern("part", 3, CraftInput.of("tag-one", 3), CraftInput.of("raw-c", 3));
        var target = pattern("target", 1, CraftInput.of("part", 1), CraftInput.of("direct", 1));
        var blocked = CraftPattern.tagConversion("raw-a", "tag-one", "blocked");
        var shared = CraftPattern.tagConversion("raw-b", "tag-one", "shared");
        var replace = CraftPattern.tagConversion("raw-c", "tag-one", "replacement");
        var forced = CraftPattern.tagConversion("raw-b", "tag-two", "forced");
        var order = List.of("target", "part", "direct", "tag-one", "tag-two", "raw-a", "raw-b", "raw-c");
        var builder = CraftGraph.<String>builder().pattern(direct).pattern(part).pattern(bulk).pattern(target)
                .pattern(blocked).pattern(shared).pattern(replace).pattern(replace).pattern(forced)
                .stock("raw-a", 7).stock("raw-b", 7).stock("raw-c", 7);
        var graph = builder.build();
        assertTrue(UnitBatchDagRecovery.admits(graph, "target", 7, 32));
        var plan = solve(graph, order, 7, ignored -> true);
        assertNotNull(plan);
        assertEquals(Map.of(direct, 7L, part, 7L, target, 7L, replace, 7L, forced, 7L), plan.firings());
        assertEquals(Map.of("raw-a", 7L, "raw-b", 7L, "raw-c", 7L), plan.usedStock());
        assertNull(solve(graph.withStockLimits(Map.of("raw-a", 7L, "raw-b", 7L, "raw-c", 6L)),
                order, 7, ignored -> true));
    }

    @Test
    void sharedLayerAggregatesDemandBeforeRetainingOnlyTheNeededUnitBatches() {
        var leaf = pattern("joint", 2, CraftInput.of("raw", 3));
        var first = pattern("first", 1, CraftInput.of("joint", 1));
        var bulkFirst = pattern("first", 5, CraftInput.of("expensive", 5));
        var second = pattern("second", 1, CraftInput.of("joint", 1));
        var bulkSecond = pattern("second", 3, CraftInput.of("expensive", 3));
        var target = pattern("target", 1, CraftInput.of("first", 1), CraftInput.of("second", 1));
        var graph = CraftGraph.<String>builder().pattern(leaf).pattern(first).pattern(bulkFirst)
                .pattern(second).pattern(bulkSecond).pattern(target).stock("raw", 12).stock("joint", 3).build();
        var order = List.of("target", "first", "second", "joint", "expensive", "raw");
        var plan = solve(graph, order, 5, ignored -> true);
        assertNotNull(plan);
        assertEquals(Map.of(leaf, 4L, first, 5L, second, 5L, target, 5L), plan.firings());
        assertEquals(Map.of("joint", 2L, "raw", 12L), plan.usedStock());
        assertNull(solve(graph.withStockLimits(Map.of("joint", 3L, "raw", 11L)), order, 5, ignored -> true));
        assertNull(solve(graph, order, 5, ignored -> false));
    }

    @Test
    void aFailedUnitPortfolioDoesNotProveTheRequestShort() {
        var unit = pattern("first", 1, CraftInput.of("absent", 1));
        var bulk = pattern("first", 3, CraftInput.of("raw-a", 1));
        var other = pattern("second", 1, CraftInput.of("raw-b", 1));
        var target = pattern("target", 1, CraftInput.of("first", 1), CraftInput.of("second", 1));
        var graph = CraftGraph.<String>builder().pattern(unit).pattern(bulk).pattern(other).pattern(target)
                .stock("raw-a", 1).stock("raw-b", 2).build();
        var order = List.of("target", "first", "second", "absent", "raw-a", "raw-b");
        assertNull(solve(graph, order, 2, ignored -> true));
        var plan = CraftPlannerV2.planDetailed(graph, "target", 2).plan();
        assertTrue(plan.feasible());
        assertEquals(1L, plan.firings().get(bulk));
    }

    private static CraftPlan<String> solve(CraftGraph<String> graph, List<String> order, long amount,
            IntPredicate work) {
        return UnitBatchDagRecovery.tryPlan(graph, order, "target", amount, work,
                BoundedIntegerLinearSolver.WorkBudget.unlimited());
    }

    @SafeVarargs
    private static CraftPattern<String> pattern(String output, long amount, CraftInput<String>... inputs) {
        return new CraftPattern<>(output, amount, List.of(inputs), output);
    }
}
