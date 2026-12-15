package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class Wave4CoreOptimizationTest {

    @Test
    void capacityRouteOrderPositionsAndFirstTotalScoreMatchFreeze() {
        Object sharedSource = new Object();
        CraftPattern<String> low = new CraftPattern<>("T", 1, List.of(CraftInput.of("a", 1)), "src-low");
        CraftPattern<String> mid = new CraftPattern<>("T", 1, List.of(CraftInput.of("b", 1)), sharedSource);
        CraftPattern<String> high = new CraftPattern<>("T", 1, List.of(CraftInput.of("c", 1)), "src-high");
        CraftPattern<String> midAlt = new CraftPattern<>("T", 1, List.of(CraftInput.of("d", 1)), sharedSource);
        List<CraftPattern<String>> routes = List.of(low, mid, high, midAlt);
        Map<CraftPattern<String>, Long> scores = Map.of(low, 5L, mid, 20L, high, 50L, midAlt, 15L);
        Map<CraftPattern<String>, Long> direct = Map.of(low, 5L, mid, 1L, high, 50L, midAlt, 10L);

        CapacityRouteOrder<String> order = new CapacityRouteOrder<>();
        List<CraftPattern<String>> frozen = order.freeze(routes, scores::get, direct::get);
        assertEquals(50L, order.firstTotalScore());

        boolean alreadyOrdered = order.orderPositions(routes, scores::get, direct::get);
        assertFalse(alreadyOrdered);
        assertEquals(50L, order.firstTotalScore());
        assertEquals(frozen, order.freezeCurrent());
        for (int i = 0; i < frozen.size(); i++) {
            assertSame(frozen.get(i), routes.get(order.positionAt(i)));
        }
    }

    @Test
    void twoRouteLinearAllocationRecomputesSecondRouteAfterFirstConsumesSharedRaw() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("shared", 1), CraftInput.of("extra1", 1)))
                .pattern("T", 1, List.of(CraftInput.of("shared", 1), CraftInput.of("extra2", 1)))
                .stock("shared", 5)
                .stock("extra1", 3)
                .stock("extra2", 10)
                .build();
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", 5);
        assertTrue(plan.feasible());
        assertEquals(5L, plan.usedStock().get("shared"));
        assertEquals(5L, plan.executionCount().longValueExact());

        CraftPlan<String> shortPlan = CraftPlannerV2.plan(graph, "T", 6);
        assertFalse(shortPlan.feasible());
        assertEquals(1L, shortPlan.missing().get("shared"));
    }

    @Test
    void sharedCounterBudgetHonorsCancellationImmediatelyAndAcrossSamplingWindow() {
        var budget = new CraftPlannerV2.SharedCounterBudget(200);
        var exit = new PlanningExitException("cancelled");
        int[] calls = {0};
        PlanningAttemptContext ctx = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void checkpoint() {
                if (++calls[0] >= 2) throw exit;
            }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) { }
        };
        try (var ignored = PlanningCancellation.bind(ctx)) {
            assertTrue(budget.tryConsume(1)); // tick 0 checks immediately -> calls == 1
            for (int i = 0; i < 63; i++) {
                assertTrue(budget.tryConsume(1));
            }
            // tick 64 triggers checkpoint -> calls == 2 -> throws exit
            assertSame(exit, assertThrows(PlanningExitException.class, () -> budget.tryConsume(1)));
        }

        // Thread interruption on first call is always detected immediately
        var fresh = new CraftPlannerV2.SharedCounterBudget(10);
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> fresh.tryConsume(1));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void pagedRecursiveDynamicCapacityHandlesMoreThan256PatternsAndStatefulInputs() {
        var builder = CraftGraph.<String>builder();
        List<CraftInput<String>> rootInputs = new ArrayList<>();
        // Build >300 patterns spanning multiple 256-entry pages, with shared scarce stock to trigger recursive search
        for (int i = 0; i < 160; i++) {
            String mid = "M" + i;
            if (i < 4) rootInputs.add(CraftInput.of(mid, 1));
            builder.pattern(mid, 1, List.of(CraftInput.of("R" + i, 1), CraftInput.of("scarce", 2)));
            builder.pattern(mid, 1, List.of(CraftInput.of("R" + i, 1), CraftInput.returned("mold", 1)));
            builder.stock("R" + i, 10);
        }
        builder.pattern("TARGET", 1, rootInputs);
        builder.stock("scarce", 4);
        builder.stock("mold", 1);
        CraftGraph<String> graph = builder.build();

        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "TARGET", 1);
        assertTrue(plan.feasible());
        assertEquals(1L, plan.usedStock().get("mold"));
    }

    @Test
    void singlePatternOverrideSurvivesStockProjections() {
        CraftPattern<String> original = new CraftPattern<>("T", 1, List.of(CraftInput.of("a", 1)), "orig");
        CraftPattern<String> replacement = new CraftPattern<>("T", 1, List.of(CraftInput.of("b", 1)), "alt");
        CraftGraph<String> overridden = CraftGraph.<String>builder()
                .pattern(original)
                .stock("a", 5)
                .stock("b", 5)
                .build()
                .withSinglePatternOverride("T", List.of(replacement), false, false, false);

        assertEquals(List.of(replacement), overridden.withAdditionalStock(Map.of("b", 2L)).patternsFor("T"));
        assertEquals(List.of(replacement), overridden.withAdditionalOrdinaryStock(Map.of("b", 2L)).patternsFor("T"));
        assertEquals(List.of(replacement), overridden.withStockLimits(Map.of("b", 3L)).patternsFor("T"));
        assertEquals(List.of(replacement), overridden.withoutStock(Map.of("b", 1L)).patternsFor("T"));
    }
}
