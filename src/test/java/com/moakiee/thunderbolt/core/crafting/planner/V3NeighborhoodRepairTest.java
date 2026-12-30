package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3NeighborhoodRepairTest {
    private static PlannerSession<String> session(CraftGraph<String> graph) {
        var session = new PlannerSession<String>();
        session.refineMissing = session.optimizeFeasible = false;
        session.reachableWork(graph, "X");
        session.bind(graph, "X", 8_192, 8_192, 8_192);
        return session;
    }

    @Test
    void firstDeficitCutIsChargedOnceAndDoesNotReplaceTheDefaultPreparation() {
        var reverse = new CraftPattern<>("A", 1, List.of(of("B", 3)), null);
        var forward = new CraftPattern<>("B", 1, List.of(of("A", 3)), null);
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("B", 1), of("A", 1)))
                .pattern(forward).pattern(reverse).stock("B", 10).build();
        var cache = session(graph);
        FixedOrderAllocator.allocateFixed(cache, 1, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        var prepared = cache.defaultPreparation();
        // A tiny graph can already be repaired by its replenishment policies.
        // Feed the new module the actual deficit on the compiled default cut.
        var failed = new LinearPass<>(prepared, new HashMap<>(), new CapacityRouteOrder<>())
                .plan(prepared.byproductSchedule.order(), "X", 1);
        assertFalse(failed.feasible());
        assertFalse(prepared.cutOutputs.isEmpty());
        int before = cache.searchWorkBudget.remaining;
        assertNull(FixedOrderAllocator.allocateFirstCut(cache, 1, failed, 0));
        assertEquals(before, cache.searchWorkBudget.remaining);
        var next = FixedOrderAllocator.allocateFirstCut(cache, 1, failed, 4096);
        assertNotNull(next);
        assertTrue(next.feasible());
        assertEquals(1L, next.firings().get(reverse));
        assertEquals(Map.of("B", 4L), next.usedStock());
        assertFalse(next.firings().containsKey(forward));
        assertNotNull(CraftPlannerV3.replay(graph, next.firings(), "X", 1));
        assertSame(prepared, cache.defaultPreparation());
        assertTrue(before - cache.searchWorkBudget.remaining >= 2 * cache.reachableWork(graph, "X"));
        var tiny = session(graph);
        FixedOrderAllocator.allocateFixed(tiny, 1, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        tiny.searchWorkBudget = new PlannerWork.SharedCounterBudget(2 * tiny.reachableWork(graph, "X"));
        assertNull(FixedOrderAllocator.allocateFirstCut(tiny, 1, failed, 4096));
        assertEquals(tiny.searchWorkBudget.initial, tiny.searchWorkBudget.remaining);
    }

    @Test
    void bindingUnitsRemainIndivisibleWhenTwoPartialStacksCompeteWithAnExactSlot() {
        var exact = new CraftPattern<>("X", 1, List.of(of("metal", 3), of("iron", 1)), null);
        var iron = CraftPattern.tagConversion("iron", 3, "metal", "binding");
        var copper = CraftPattern.tagConversion("copper", 2, "metal", "binding");
        var graph = CraftGraph.<String>builder().pattern(exact).pattern(iron).pattern(copper)
                .stock("iron", 4).stock("copper", 4).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(exact, 1L, iron, 3L), "X", 1, true);
        assertNotNull(preview);
        var cache = session(graph);
        FixedOrderAllocator.allocateFixed(cache, 1, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        var prepared = cache.defaultPreparation();
        var plan = V3NeighborhoodRepair.reroute(graph, "X", 1, preview, prepared, new CraftPlannerV3.Budget(4096));
        assertNotNull(plan);
        assertEquals(Map.of(exact, 1L, iron, 1L, copper, 2L), plan.firings());
        assertEquals(Map.of("iron", 4L, "copper", 4L), plan.usedStock());
        assertEquals(1L, plan.executionCount().longValueExact());
        assertEquals(Map.of("iron", 6L), preview.missing());
        var projection = V3BatchProjection.solve(graph, "X", 1, preview, prepared,
                new CraftPlannerV3.Budget(4096), V3BatchProjection.Mode.EXPANDED);
        assertNotNull(projection);
        assertEquals(plan.firings(), projection.firings());
        assertNull(V3BatchProjection.solve(graph, "X", 1, preview, prepared,
                new CraftPlannerV3.Budget(1), V3BatchProjection.Mode.EXPANDED));
        var shortGraph = graph.withStockLimits(Map.of("iron", 4L, "copper", 3L));
        var different = session(shortGraph);
        FixedOrderAllocator.allocateFixed(different, 1, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        assertNull(V3BatchProjection.solve(shortGraph, "X", 1, preview, different.defaultPreparation(),
                new CraftPlannerV3.Budget(4096), V3BatchProjection.Mode.EXPANDED));
    }

    @Test
    void keepsBinaryAlternativeWhenTheHigherCapacityRouteCostsMore() {
        var costly = CraftPattern.weighted("X", 1, List.of(of("A", 1), of("B", 1)), List.of(), "slow", 9);
        var cheap = new CraftPattern<>("X", 1, List.of(of("C", 1), of("B", 1)), "cheap");
        var graph = CraftGraph.<String>builder().pattern(costly).pattern(cheap)
                .stock("A", 12).stock("B", 12).stock("C", 4).build();
        var cache = session(graph);
        FixedOrderAllocator.allocateFixed(cache, 4, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        var preview = CraftPlannerV3.replay(graph.withStockLimits(Map.of("A", 1L, "B", 4L)),
                Map.of(costly, 4L), "X", 4, true);
        assertNotNull(preview);
        var candidate = V3BatchProjection.solve(graph, "X", 4, preview, cache.defaultPreparation(),
                new CraftPlannerV3.Budget(4096), V3BatchProjection.Mode.PAIRED);
        assertNotNull(candidate);
        assertEquals(Map.of(cheap, 4L), candidate.firings());
        assertEquals(4L, candidate.executionCount().longValueExact());
        assertEquals(Map.of("A", 3L), preview.missing());
    }

    @Test
    void canUseAnUnselectedPaidRouteEvenWhenNeitherSweepFundsTheFullOrder() {
        var first = new CraftPattern<>("X", 1, List.of(of("A", 1)), null);
        var second = new CraftPattern<>("X", 1, List.of(of("B", 1)), null);
        var third = new CraftPattern<>("X", 1, List.of(of("C", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(first).pattern(second).pattern(third)
                .stock("A", 2).stock("B", 2).stock("C", 2).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(first, 6L), "X", 6, true);
        assertNotNull(preview);
        var cache = session(graph);
        FixedOrderAllocator.allocateFixed(cache, 6, 4096, FixedOrderAllocator.AllocationOrder.DEFAULT);
        var plan = V3NeighborhoodRepair.reroute(graph, "X", 6, preview, cache.defaultPreparation(),
                new CraftPlannerV3.Budget(4096));
        assertNotNull(plan);
        assertEquals(Map.of(first, 2L, second, 2L, third, 2L), plan.firings());
        assertEquals(Map.of("A", 2L, "B", 2L, "C", 2L), plan.usedStock());
        assertEquals(Map.of("A", 4L), preview.missing());
    }

    @Test
    void temporarilyWithholdsBottlenecksButReusesRealInventoryForTheMixedPlan() {
        var first = new CraftPattern<>("X", 1, List.of(of("A", 1), of("B", 1)), null);
        var second = new CraftPattern<>("X", 1, List.of(of("C", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(first).pattern(second)
                .stock("A", 2).stock("B", 2).stock("C", 1).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(first, 3L), "X", 3, true);
        assertNotNull(preview);
        var cache = session(graph);
        var order = FixedOrderAllocator.AllocationOrder.DEFAULT;
        var before = FixedOrderAllocator.allocateFixed(cache, 3, 4096, order).plan();
        var prepared = cache.defaultPreparation();
        var budget = new CraftPlannerV3.Budget(4096);
        var mixed = V3NeighborhoodRepair.reroute(graph, "X", 3, preview, prepared, budget);
        assertNotNull(mixed);
        assertEquals(Map.of("A", 2L, "B", 2L, "C", 1L), mixed.usedStock());
        assertEquals(Map.of(first, 2L, second, 1L), mixed.firings());
        assertEquals(Map.of("A", 1L, "B", 1L), preview.missing());
        assertTrue(budget.used > 0 && budget.remaining() > 0);
        assertSame(prepared, cache.defaultPreparation());
        var after = FixedOrderAllocator.allocateFixed(cache, 3, 4096, order).plan();
        assertEquals(before.firings(), after.firings());
        assertEquals(before.usedStock(), after.usedStock());
        var tiny = new CraftPlannerV3.Budget(1);
        assertNull(V3NeighborhoodRepair.reroute(graph, "X", 3, preview, prepared, tiny));
        assertTrue(tiny.refused);
        assertNull(V3NeighborhoodRepair.reroute(graph, "X", 4, preview, prepared, budget));
        var different = graph.withStockLimits(Map.of("A", 2L, "B", 2L));
        assertNull(V3NeighborhoodRepair.reroute(different, "X", 3, preview, prepared, budget));
    }

    @Test
    void unusedSeedLoopAllowsOnlyAnIndependentlyVerifiedLinearVector() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1)))
                .pattern("part", 1, List.of(of("seed", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("seed", 1, List.of(of("spent", 1)))
                .pattern("seed", 1, List.of(of("crystal", 1)));
        for (boolean stocked : List.of(false, true)) {
            var graph = (stocked ? builder.stock("ore", 4) : builder).build();
            var checked = new java.util.ArrayList<CraftPlan<String>>();
            var result = FixedOrderAllocator.allocateFixed(session(graph), 3, 4096,
                    FixedOrderAllocator.AllocationOrder.DEFAULT, false, null, linear -> {
                        checked.add(linear);
                        return CraftPlannerV3.replay(graph, linear.firings(), "X", 3);
                    });
            assertTrue(result.diagnostics().seedOrdered());
            assertEquals(stocked, result.plan().feasible());
            if (stocked) {
                assertEquals(1, checked.size());
                assertEquals(Map.of("ore", 3L), result.plan().usedStock());
                assertEquals(checked.getFirst().firings(), result.plan().firings());
            } else {
                for (var candidate : checked)
                    assertNull(CraftPlannerV3.replay(graph, candidate.firings(), "X", 3));
            }
        }
    }

    @Test
    void splitsBatchesAndReservesDirectDrawsBeforeBindingTags() {
        var a = new CraftPattern<>("part", 1, List.of(of("A", 1)), "a");
        var b = new CraftPattern<>("part", 3, List.of(of("tag", 1)), "b");
        var bind = CraftPattern.tagConversion("B", 2, "tag", "bind");
        var finish = new CraftPattern<>("X", 1, List.of(of("part", 1_000_000), of("B", 7)), "finish");
        var graph = CraftGraph.<String>builder().pattern(finish).pattern(a).pattern(b).pattern(bind)
                .stock("A", 700_000).stock("B", 200_007).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(finish, 1L, a, 1_000_000L), "X", 1, true);
        assertNotNull(preview);
        var budget = new CraftPlannerV3.Budget(2048);
        var plan = V3NeighborhoodRepair.tryPlan(graph, "X", 1, preview, null, budget);
        assertNotNull(plan);
        assertEquals(Map.of(finish, 1L, a, 700_000L, b, 100_000L, bind, 100_000L), plan.firings());
        assertEquals(Map.of("A", 700_000L, "B", 200_007L), plan.usedStock());
        assertEquals(Map.of("A", 300_000L), preview.missing());
        assertTrue(budget.used > 0 && budget.remaining() > 0);
        var shortGraph = graph.withStockLimits(Map.of("A", 700_000L, "B", 200_006L));
        assertNull(V3NeighborhoodRepair.tryPlan(shortGraph, "X", 1, preview, null, new CraftPlannerV3.Budget(2048)));
        var tiny = new CraftPlannerV3.Budget(1);
        assertNull(V3NeighborhoodRepair.tryPlan(graph, "X", 1, preview, null, tiny));
        assertTrue(tiny.refused);
        assertEquals(1, tiny.used);
    }

    @Test
    void combinesRejectedRoutesWithoutReusingTheirShortagesOrExecutionCounts() {
        var finish = new CraftPattern<>("X", 1, List.of(of("A", 4), of("B", 4)), null);
        var a = new CraftPattern<>("A", 1, List.of(of("iron", 1)), null);
        var b = new CraftPattern<>("B", 1, List.of(of("gold", 1)), null);
        var both = new CraftPattern<>("A", 1, List.of(of("m0", 1)), List.of(CraftOutput.of("B", 1)), null);
        var builder = CraftGraph.<String>builder().pattern(finish).pattern(a).pattern(b).pattern(both)
                .stock("iron", 3).stock("gold", 3).stock("m6", 1);
        var attempted = new HashMap<>(Map.of(finish, 1L, both, 4L));
        for (int i = 0; i < 6; i++) {
            var step = new CraftPattern<>("m" + i, 1, List.of(of("m" + (i + 1), 1)), null);
            builder.pattern(step);
            attempted.put(step, 4L);
        }
        // Keep a real decision at each step. With only one producer the
        // chain is mandatory and can now be discovered without a second preview.
        for (int i = 0; i < 6; i++)
            builder.pattern("m" + i, 1, List.of(of("empty" + i, 1)));
        var graph = builder.build();
        var preview = CraftPlannerV3.replay(graph, Map.of(finish, 1L, a, 4L, b, 4L), "X", 1, true);
        var rejected = CraftPlannerV3.replay(graph, attempted, "X", 1, true);
        assertNotNull(preview);
        assertNotNull(rejected);
        assertNull(V3NeighborhoodRepair.tryPlan(graph, "X", 1, preview, null, new CraftPlannerV3.Budget(4096)));
        var plan = V3NeighborhoodRepair.tryPlan(graph, "X", 1, preview, rejected, new CraftPlannerV3.Budget(4096));
        assertNotNull(plan);
        assertEquals(1, plan.firings().get(both));
        assertEquals(Map.of("iron", 3L, "gold", 3L, "m6", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
        assertEquals(4, rejected.firings().get(both));
    }

    @Test
    void expandsAStockedSiblingWhenOneBatchFitsButTheOrderDoesNot() {
        var first = new CraftPattern<>("X", 1, List.of(of("A", 1)), null);
        var second = new CraftPattern<>("X", 2, List.of(of("B", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(first).pattern(second)
                .pattern("B", 1, List.of(of("C", 1))).pattern("C", 1, List.of(of("D", 1)))
                .pattern("D", 1, List.of(of("raw", 1))).stock("A", 1).stock("B", 1).stock("raw", 1).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(first, 5L), "X", 5, true);
        assertNotNull(preview);
        var plan = V3NeighborhoodRepair.tryPlan(graph, "X", 5, preview, null, new CraftPlannerV3.Budget(4096));
        assertNotNull(plan);
        assertEquals(Map.of("A", 1L, "B", 1L, "raw", 1L), plan.usedStock());
        assertEquals(2, plan.firings().get(second));
    }

    @Test
    void aBalancedCycleCannotReplaceRealSupply() {
        var ordinary = new CraftPattern<>("X", 1, List.of(of("raw", 1)), null);
        var loop = new CraftPattern<>("X", 1, List.of(of("token", 1)), List.of(CraftOutput.of("token", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(ordinary).pattern(loop).stock("raw", 1).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(ordinary, 2L), "X", 2, true);
        assertNotNull(preview);
        assertNull(V3NeighborhoodRepair.tryPlan(graph, "X", 2, preview, null, new CraftPlannerV3.Budget(4096)));
    }

    @Test
    void aDifferentAllocationCanExhaustAnAlreadyDrawnInputFarFromTheShortage() {
        var direct = new CraftPattern<>("X", 1, List.of(of("gold", 1)), null);
        var viaSilver = new CraftPattern<>("X", 1, List.of(of("m0", 1)), null);
        var refine = new CraftPattern<>("m6", 1, List.of(of("ore", 2)), null);
        var builder = CraftGraph.<String>builder().pattern(direct).pattern(viaSilver).pattern(refine)
                .stock("gold", 1).stock("m6", 1).stock("ore", 1);
        var counts = new HashMap<>(Map.of(direct, 2L, viaSilver, 1L));
        for (int i = 0; i < 6; i++) {
            var step = new CraftPattern<>("m" + i, 1, List.of(of("m" + (i + 1), 1)), null);
            builder.pattern(step);
            counts.put(step, 1L);
        }
        var shortGraph = builder.build();
        var preview = CraftPlannerV3.replay(shortGraph, counts, "X", 3, true);
        assertNotNull(preview);
        assertEquals(Map.of("gold", 1L), preview.missing());
        assertNull(V3NeighborhoodRepair.tryPlan(shortGraph, "X", 3, preview, null, new CraftPlannerV3.Budget(4096)));
        var graph = builder.stock("ore", 1).build();
        var funded = CraftPlannerV3.replay(graph, counts, "X", 3, true);
        assertNotNull(funded);
        var plan = V3NeighborhoodRepair.tryPlan(graph, "X", 3, funded, null, new CraftPlannerV3.Budget(4096));
        assertNotNull(plan);
        assertEquals(1L, plan.firings().get(refine));
        assertEquals(2L, plan.firings().get(viaSilver));
        assertEquals(Map.of("gold", 1L, "m6", 1L, "ore", 2L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
    }

    @Test
    void forcedConversionsNeedNoPreviousAllocationRegardlessOfChainLength() {
        var primary = new CraftPattern<>("X", 1, List.of(of("raw", 1)), null);
        var other = new CraftPattern<>("X", 2, List.of(of("m0", 1)), null);
        for (int depth : List.of(6, 17, 35)) {
            var builder = CraftGraph.<String>builder().pattern(primary).pattern(other).stock("raw", 1);
            for (int i = 0; i < depth; i++)
                builder.pattern("m" + i, 1, List.of(of("m" + (i + 1), 1)));
            var graph = builder.stock("m" + depth, 1).build();
            var preview = CraftPlannerV3.replay(graph, Map.of(primary, 3L), "X", 3, true);
            assertNotNull(preview);
            var small = new CraftPlannerV3.Budget(depth);
            assertNull(V3NeighborhoodRepair.tryPlan(graph, "X", 3, preview, null, small));
            var plan = V3NeighborhoodRepair.tryPlan(graph, "X", 3, preview, null, new CraftPlannerV3.Budget(16_384));
            assertNotNull(plan);
            assertEquals(Map.of("raw", 1L, "m" + depth, 1L), plan.usedStock());
            assertEquals(1L, plan.firings().get(other));
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        }
    }
}
