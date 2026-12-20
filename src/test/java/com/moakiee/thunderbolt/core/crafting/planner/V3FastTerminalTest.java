package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

class V3FastTerminalTest {
    private static CraftPattern<String> route(int output, int cost) {
        return CraftPattern.weighted("X", output, List.of(of("raw", output)), List.of(), null, cost);
    }

    @Test
    void tightStockUsesAMixedBatchWithoutPricingOrCompilingAnOrientation() {
        var builder = CraftGraph.<String>builder().stock("raw", 15)
                .pattern(route(6, 3)).pattern(route(9, 4)).pattern(route(1, 9));
        for (int i = 16; i <= 128; i++) builder.pattern(route(i, 1));
        var graph = builder.build();
        var result = CraftPlannerV3.solve(graph, "X", 15);
        var plan = result.planning().plan();
        assertEquals(Set.of(CraftPlannerV3.Path.BATCH), result.attempts());
        assertEquals(BigInteger.valueOf(7), plan.executionCount());
        assertEquals(Map.of("raw", 15L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 15));
        assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
        assertTrue(result.searchWork() > 0);
    }

    @Test
    void rejectedAlternativesAndBudgetExhaustionCannotCertifyTheFirstWitness() {
        var graph = CraftGraph.<String>builder().stock("raw", 8)
                .pattern(route(1, 8)).pattern(route(4, 2)).build();
        var budget = new CraftPlannerV3.Budget(2);
        assertNull(V3FastTerminal.solve(graph, "X", 8, budget));
        assertTrue(budget.refused);
        var other = CraftGraph.<String>builder().stock("raw", 8)
                .pattern(route(1, 8)).pattern("X", 8, List.of(of("raw", 1))).build();
        assertNull(V3FastTerminal.solve(other, "X", 8, new CraftPlannerV3.Budget(500)));
        assertEquals(BigInteger.ONE, CraftPlannerV3.plan(other, "X", 8).executionCount());
        assertNull(V3FastTerminal.solve(graph, "X", 9, new CraftPlannerV3.Budget(500)));
        assertNull(V3FastTerminal.solve(graph.withAdditionalStock(Map.of("X", 1L)),
                "X", 8, new CraftPlannerV3.Budget(500)));
    }

    @Test
    void weightedPortfoliosAgreeWithIndependentBoundedDynamicProgramming() {
        var random = new Random(20261216L);
        for (int sample = 0; sample < 100; sample++) {
            int demand = random.nextInt(20, 120), stock = demand + random.nextInt(8);
            boolean requireMix = sample % 2 == 0;
            var builder = CraftGraph.<String>builder().stock("raw", stock);
            if (!requireMix) builder.pattern(route(1, 10));
            for (int i = 0; i < 30; i++) {
                int size = random.nextInt(2, 40);
                if (requireMix && ((demand + size - 1) / size) * size <= stock) continue;
                builder.pattern(route(size, random.nextInt(1, 30)));
            }
            var graph = builder.build();
            int[] cost = new int[stock + 1];
            Arrays.fill(cost, Integer.MAX_VALUE / 2);
            cost[0] = 0;
            for (int out = 1; out <= stock; out++) {
                for (var pattern : graph.patternsFor("X")) {
                    int prior = out - (int) pattern.outputAmount();
                    if (prior >= 0) cost[out] = Math.min(cost[out], cost[prior] + pattern.executionCost());
                }
            }
            int best = demand;
            for (int n = demand + 1; n <= stock; n++) if (cost[n] < cost[best]) best = n;
            var result = V3FastTerminal.solve(graph, "X", demand, new CraftPlannerV3.Budget(50_000));
            if (cost[best] == Integer.MAX_VALUE / 2) {
                assertNull(result);
                continue;
            }
            assertNotNull(result, "sample " + sample);
            assertEquals(BatchOptimizationResult.Status.COMPLETE, result.status());
            assertEquals(BigInteger.valueOf(cost[best]), result.plan().executionCount(), "sample " + sample);
            assertEquals(Map.of("raw", (long) best), result.plan().usedStock(), "sample " + sample);
        }
    }

    @Test
    void tightStockCanRequireARouteAboveTheRoundedCostThreshold() {
        var builder = CraftGraph.<String>builder().stock("raw", 10)
                .pattern(route(1, 100)).pattern(route(6, 5)).pattern(route(4, 6));
        for (int size = 2; size <= 10; size++) builder.pattern(route(size, 50));
        var graph = builder.build();
        var result = V3FastTerminal.solve(graph, "X", 10, new CraftPlannerV3.Budget(1_000));
        assertNotNull(result);
        assertEquals(BatchOptimizationResult.Status.COMPLETE, result.status());
        assertEquals(BigInteger.valueOf(11), result.plan().executionCount());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 10));
    }

    @Test
    void equalCostAtTheThresholdStillPrefersLowerStockUsage() {
        var builder = CraftGraph.<String>builder().stock("raw", 12)
                .pattern(route(6, 5)).pattern(route(4, 5));
        for (int size = 1; size <= 10; size++) builder.pattern(route(size, Integer.MAX_VALUE));
        var graph = builder.build();
        var result = V3FastTerminal.solve(graph, "X", 10, new CraftPlannerV3.Budget(1_000));
        assertNotNull(result);
        assertEquals(BatchOptimizationResult.Status.COMPLETE, result.status());
        assertEquals(BigInteger.TEN, result.plan().executionCount());
        assertEquals(Map.of("raw", 10L), result.plan().usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 10));
    }

    @Test
    void noSingleRouteFitsAndTheCheapestMixRequiresThreeSizes() {
        var builder = CraftGraph.<String>builder().stock("raw", 23)
                .pattern(CraftPattern.weighted("X", 4, List.of(of("raw", 1), of("raw", 3)), List.of(), null, 2))
                .pattern(route(8, 2)).pattern(route(11, 1)).pattern(route(19, 9));
        for (int i = 24; i <= 128; i++) builder.pattern(route(i, 1));
        var graph = builder.build();
        var result = CraftPlannerV3.solve(graph, "X", 23);
        var plan = result.planning().plan();
        assertEquals(Set.of(CraftPlannerV3.Path.BATCH), result.attempts());
        assertEquals(BigInteger.valueOf(5), plan.executionCount());
        assertEquals(3, plan.firings().size());
        assertEquals(Map.of("raw", 23L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 23));
    }

    @Test
    void aCutoffRetainsAReplayedBulkMixWithoutClaimingOptimality() {
        long demand = 1_000_003;
        var builder = CraftGraph.<String>builder().stock("raw", demand)
                .pattern(route(2, 4)).pattern(route(3, 2));
        for (int i = 0; i < 16; i++) builder.pattern(route(2, 10 + i));
        var graph = builder.build();
        var budget = new CraftPlannerV3.Budget(50);
        var partial = V3FastTerminal.solve(graph, "X", demand, budget);
        assertNotNull(partial);
        assertTrue(budget.refused);
        assertEquals(BatchOptimizationResult.Status.EXHAUSTED, partial.status());
        assertNotNull(CraftPlannerV3.replay(graph, partial.plan().firings(), "X", demand));
        var result = CraftPlannerV3.solve(graph, "X", demand, new CraftPlannerV3.Session<>(200));
        assertTrue(result.planning().plan().feasible());
        assertTrue(result.searchWork() <= 200);
        assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
    }

    @Test
    void mandatoryTagWithMultipleStockedMembersUsesRankedAllocationFirst() {
        var builder = CraftGraph.<String>builder().pattern("X", 1, List.of(of("tag", 1)))
                .stock("a", 4).stock("b", 4)
                .pattern(CraftPattern.tagConversion("a", "tag", null))
                .pattern(CraftPattern.tagConversion("b", "tag", null));
        for (int i = 0; i < 1500; i++) builder.pattern(CraftPattern.tagConversion("empty-" + i, "tag", null));
        var graph = builder.build();
        var result = CraftPlannerV3.solve(graph, "X", 8);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.RANKED));
        assertFalse(result.attempts().contains(CraftPlannerV3.Path.FIXED));
        assertEquals(Map.of("a", 4L, "b", 4L), result.planning().plan().usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, result.planning().plan().firings(), "X", 8));
    }
}
