package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static com.moakiee.thunderbolt.core.crafting.planner.V3SupplyProjection.Scope.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3SupplyProjectionTest {
    private static final int MEMBERS = V3LargePrices.MAX_CHOICES + 1;

    private static CraftPlan<String> project(CraftGraph<String> graph, long amount) {
        return V3SupplyProjection.solve(graph, "X", amount, new CraftPlannerV3.Budget(65_536), LOCAL);
    }

    private static CraftPlan<String> certified(CraftGraph<String> graph, long amount) {
        var plan = project(graph, amount);
        assertNotNull(plan);
        assertTrue(plan.feasible());
        var checked = CraftPlannerV3.replay(graph, plan.firings(), "X", amount);
        assertNotNull(checked);
        assertEquals(checked.usedStock(), plan.usedStock());
        assertEquals(checked.executionCount(), plan.executionCount());
        for (var route : plan.firings().keySet())
            assertTrue(graph.patternsFor(route.output()).stream().anyMatch(p -> p == route));
        return plan;
    }

    private static CraftGraph.Builder<String> members(String key, int unit) {
        var graph = CraftGraph.<String>builder();
        for (int i = 0; i < MEMBERS; i++)
            graph.pattern(CraftPattern.tagConversion("m" + i, unit, key, i)).stock("m" + i, unit);
        return graph;
    }

    @Test
    void twoShallowOffersCanNeedOneDeeperJointSupplier() {
        var source = new Object();
        var inputs = List.of(of("ore", 1), of("part", 1));
        var graph = CraftGraph.<String>builder().stock("ore", 100)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .pattern("B", 1, List.of(of("ore", 1)))
                .pattern(new CraftPattern<>("A", 1, inputs, List.of(CraftOutput.of("B", 1)), source))
                .pattern(new CraftPattern<>("B", 1, inputs, List.of(CraftOutput.of("A", 1)), source))
                .pattern("part", 1, List.of(of("blank", 1)))
                .pattern("blank", 1, List.of()).build();
        var budget = new CraftPlannerV3.Budget(32_768);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 100, index));
        var plan = V3SupplyProjection.requote(graph, "X", 100, index, budget);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 100L), plan.usedStock());
        assertEquals(100, plan.firings().get(graph.patternsFor("part").getFirst()));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 100));
        assertNull(V3SupplyProjection.requote(graph, "X", 100, index, budget));
    }

    @Test
    void bothFrontierEntryPointsRejectForeignStockAndIndexedSubtargets() {
        var graph = CraftGraph.<String>builder().stock("ore", 4)
                .pattern("X", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1))).build();
        var other = graph.withStockLimits(Map.of("ore", 1L));
        var budget = new CraftPlannerV3.Budget(65_536);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        var slice = budget.slice(1_024);
        for (int pass = 0; pass < 2; pass++) {
            int before = budget.used;
            assertThrows(IllegalArgumentException.class, () -> V3SupplyProjection.frontier(other, "X", 2, index));
            assertThrows(IllegalArgumentException.class, () -> V3SupplyProjection.partial(other, "X", 2, index, slice));
            assertThrows(IllegalArgumentException.class, () -> V3SupplyProjection.frontier(graph, "part", 2, index));
            assertThrows(IllegalArgumentException.class, () -> V3SupplyProjection.partial(graph, "part", 2, index, slice));
            assertEquals(before, budget.used);
            assertEquals(0, slice.used);
            assertNotNull(V3SupplyProjection.frontier(graph, new String("X"), 2, index));
            assertTrue(index.canReuse());
        }
    }

    @Test
    void partialRepricesSharedStockWithoutChangingTheIndexedFixedQuantityProbe() {
        var graph = CraftGraph.<String>builder().stock("ore", 17).stock("X", 2)
                .pattern("X", 1, List.of(of("a", 1), of("b", 1)))
                .pattern("a", 1, List.of(of("ore", 2)))
                .pattern("b", 1, List.of(of("ore", 1))).build();
        var budget = new CraftPlannerV3.Budget(65_536);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.partial(graph, "X", 100, index, budget));
        assertNull(V3SupplyProjection.frontier(graph, "X", 100, index));
        assertTrue(index.canReuse());
        var tiny = budget.slice(1);
        assertNull(V3SupplyProjection.partial(graph, "X", 100, index, tiny));
        assertTrue(tiny.refused);
        assertFalse(budget.refused);
        var batch = V3SupplyProjection.partial(graph, "X", 100, index, budget);
        assertNotNull(batch);
        assertEquals(7, batch.amount());
        assertFalse(batch.maximum());
        assertEquals(Map.of("ore", 15L, "X", 2L), batch.plan().usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, batch.plan().firings(), "X", 7));
        assertNull(V3SupplyProjection.frontier(graph, "X", 8, index));
        assertNotNull(V3SupplyProjection.frontier(graph, "X", 7, index));
    }

    @Test
    void partialReservationsRespectOverlappingTagMembersAndPhysicalStock() {
        var graph = members("metal", 3)
                .pattern("X", 1, List.of(of("metal", 1), of("m0", 1))).build();
        var budget = new CraftPlannerV3.Budget(65_536);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 100, index));
        var batch = V3SupplyProjection.partial(graph, "X", 100, index, budget);
        assertNotNull(batch);
        assertEquals(3, batch.amount());
        assertEquals(3L, batch.plan().usedStock().get("m0"));
        assertEquals(4, batch.plan().usedStock().size());
        assertNotNull(CraftPlannerV3.replay(graph, batch.plan().firings(), "X", batch.amount()));
    }

    @Test
    void cachedFrontierRecomputesMemberReservationsAndDoesNotRememberFailedQuantities() {
        var graph = members("metal", 3)
                .pattern("X", 1, List.of(of("metal", 1), of("m0", 1))).build();
        var budget = new CraftPlannerV3.Budget(65_536);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 4, index));
        for (int n : new int[]{2, 3, 1, 3}) {
            var plan = V3SupplyProjection.frontier(graph, "X", n, index);
            assertNotNull(plan);
            assertEquals(n, plan.usedStock().get("m0"));
            assertEquals(3L * n, plan.usedStock().entrySet().stream()
                    .filter(e -> !e.getKey().equals("m0")).mapToLong(Map.Entry::getValue).sum());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", n));
        }
        assertNull(V3SupplyProjection.frontier(graph, "X", 4, index));
        assertFalse(budget.refused);
    }

    @Test
    void cachedUnreachableFrontierStopsAfterOneRankingPass() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1))).build();
        var budget = new CraftPlannerV3.Budget(4_096);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 16, index));
        int first = budget.used;
        assertTrue(first > 0);
        assertNull(V3SupplyProjection.frontier(graph, "X", 1, index));
        assertEquals(first, budget.used);
    }

    @Test
    void differentBatchSizesCannotSpendTheSameMemberTwice() {
        var graph = CraftGraph.<String>builder();
        for (int i = 0; i < MEMBERS; i++) {
            graph.pattern("X", 1, List.of(of("raw" + i, 1)))
                    .pattern("X", 3, List.of(of("raw" + i, 2))).stock("raw" + i, 2);
        }
        var snapshot = graph.build();
        var plan = certified(snapshot, 3L * MEMBERS);
        assertEquals(BigInteger.valueOf(MEMBERS), plan.executionCount());
        assertEquals(MEMBERS, plan.usedStock().size());
        assertTrue(plan.usedStock().values().stream().allMatch(n -> n == 2));
        assertNull(project(snapshot, 3L * MEMBERS + 1));
    }

    @Test
    void tagUnitsAreIndivisibleAndTheFixedSlotHasItsOwnReservation() {
        var graph = members("metal", 3)
                .pattern("X", 1, List.of(of("metal", MEMBERS - 1), of("m0", 1))).build();
        var plan = certified(graph, 1);
        assertEquals(1L, plan.usedStock().get("m0"));
        assertEquals(3L, plan.usedStock().get("m1"));
        assertEquals(BigInteger.ONE, plan.executionCount());
        var shortGraph = members("metal", 3)
                .pattern("X", 1, List.of(of("metal", MEMBERS), of("m0", 1))).build();
        assertNull(project(shortGraph, 1));
    }

    @Test
    void twoPoolsWithOverlappingMembersCannotInventASecondStock() {
        var graph = members("metal", 2);
        for (int i = 0; i < MEMBERS; i++)
            graph.pattern(CraftPattern.tagConversion("m" + i, 2, "iron", "iron" + i));
        graph.pattern("X", 1, List.of(of("metal", MEMBERS), of("iron", 1)));
        assertNull(project(graph.build(), 1));
        graph.pattern(CraftPattern.tagConversion("ironBar", 2, "iron", "bar")).stock("ironBar", 2);
        var plan = certified(graph.build(), 1);
        assertEquals(MEMBERS + 1, plan.usedStock().size());
        assertEquals(2L, plan.usedStock().get("ironBar"));
    }

    @Test
    void sharedPoolsCanSplitStockEvenWhenNeitherHasExclusiveMembers() {
        var graph = members("metal", 2);
        for (int i = 0; i < MEMBERS; i++)
            graph.pattern(CraftPattern.tagConversion("m" + i, 2, "iron", "iron" + i));
        graph.pattern("X", 1, List.of(of("metal", MEMBERS / 2), of("iron", MEMBERS - MEMBERS / 2)));
        var plan = certified(graph.build(), 1);
        assertEquals(MEMBERS, plan.usedStock().size());
        assertEquals(BigInteger.ONE, plan.executionCount());
    }

    @Test
    void differentUnitsCanShareTheRemainderOfAFixedDraw() {
        var graph = members("metal", 3).stock("m0", 3)
                .pattern("X", 1, List.of(of("metal", MEMBERS), of("m0", 2))).build();
        var plan = certified(graph, 1);
        assertEquals(5L, plan.usedStock().get("m0"));
        assertEquals(MEMBERS, plan.usedStock().size());
    }

    @Test
    void explicitByproductPaysDemandBeforeAStockedRouteIsExpanded() {
        var graph = CraftGraph.<String>builder().stock("ore", 1)
                .pattern("A", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("B", 2)))
                .pattern("X", 1, List.of(of("A", 1), of("B", 3)));
        for (int i = 0; i < MEMBERS; i++)
            graph.pattern("B", 1, List.of(of("raw" + i, 1))).stock("raw" + i, 1);
        var plan = certified(graph.build(), 1);
        assertEquals(2, plan.usedStock().size());
        assertEquals(1L, plan.usedStock().get("ore"));
        assertEquals(BigInteger.valueOf(3), plan.executionCount());
    }

    @Test
    void stockedPoolKeepsManufacturableMembersForTheRemainder() {
        var graph = members("metal", 2).stock("ore", 1)
                .pattern("new", 2, List.of(of("ore", 1)))
                .pattern(CraftPattern.tagConversion("new", 2, "metal", "new"))
                .pattern("X", 1, List.of(of("metal", MEMBERS + 1))).build();
        var plan = certified(graph, 1);
        assertEquals(1L, plan.usedStock().get("ore"));
        assertEquals(BigInteger.TWO, plan.executionCount());
    }

    @Test
    void aGreedyWithdrawalCannotTakeBothBatchesOfSharedStock() {
        var route = new CraftPattern<>("A", 2, List.of(of("shared", 1)), "fast");
        var other = new CraftPattern<>("A", 1, List.of(of("other", 1)), "other");
        var graph = CraftGraph.<String>builder().pattern(route).pattern(route).pattern(other)
                .pattern("B", 1, List.of(of("shared", 1)))
                .pattern("X", 1, List.of(of("A", 3), of("B", 1)))
                .stock("shared", 2).stock("other", 1).build();
        var plan = certified(graph, 1);
        assertEquals(1L, plan.firings().get(route));
        assertEquals(1L, plan.firings().get(other));
        assertEquals(Map.of("shared", 2L, "other", 1L), plan.usedStock());
    }

    @Test
    void noUnseededCycleOrSelfFeedIsAFreeSupply() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 2, List.of(of("B", 1))).pattern("B", 1, List.of(of("A", 1)))
                .pattern("A", 2, List.of(of("A", 1))).build();
        assertNull(project(graph, 1));
        assertNull(project(graph.withAdditionalStock(Map.of("A", 1L)), 2));
        assertEquals(Map.of("B", 1L), certified(graph.withAdditionalStock(Map.of("B", 1L)), 2).usedStock());
    }

    @Test
    void rejectsPrivateSeedsStatefulAndExecutionSlots() {
        assertNull(project(CraftGraph.<String>builder().selfSeedStock("ore", 1)
                .pattern("X", 1, List.of(of("ore", 1))).build(), 1));
        assertNull(project(CraftGraph.<String>builder().stock("tool", 1)
                .pattern("X", 1, List.of(CraftInput.returned("tool", 1))).build(), 1));
        var slot = of("ore", 1);
        var execution = new CraftPattern<>("X", BigInteger.ONE, List.of(slot), List.of(), "choice",
                List.of(List.of(slot)));
        assertNull(project(CraftGraph.<String>builder().stock("ore", 1).pattern(execution).build(), 1));
    }

    @Test
    void aRejectedSliceDoesNotPoisonOtherSearchesOrLoseCancellation() {
        var graph = members("X", 2).build();
        var parent = new CraftPlannerV3.Budget(10_000);
        var child = parent.slice(2);
        assertNull(V3SupplyProjection.recover(graph, "X", 1, child, LOCAL));
        assertTrue(child.refused);
        assertFalse(parent.refused);
        assertNotNull(V3SupplyProjection.recover(graph, "X", 1, parent, FRONTIER));
        assertNull(project(graph, Sat.SAT));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> project(graph, 1));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void anOversizedOrSaturatedColumnCannotCertifyAPlan() {
        var graph = CraftGraph.<String>builder().stock("ore", 100)
                .pattern("X", 1, Collections.nCopies(100, of("ore", 1)))
                .pattern(new CraftPattern<>("X", BigInteger.ONE.shiftLeft(80), List.of(), List.of(), "huge"))
                .build();
        assertNull(project(graph, 1));
    }

    @Test
    void unreachableFrontierIndexShortCircuitsSubsequentProbes() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1)))
                .build();
        var budget = new CraftPlannerV3.Budget(10_000);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 8, index));
        assertFalse(budget.refused);
        int remainingAfterFirst = budget.remaining();
        assertTrue(remainingAfterFirst < 10_000);
        assertNull(V3SupplyProjection.frontier(graph, "X", 4, index));
        assertNull(V3SupplyProjection.frontier(graph, "X", 1, index));
        assertEquals(remainingAfterFirst, budget.remaining());
    }

    @Test
    void earliestReadyLayerDoesNotHideDeeperSuppliersFromLargerProbes() {
        var graph = CraftGraph.<String>builder().stock("wire", 1).stock("ore", 3)
                .pattern("X", 1, List.of(of("wire", 1)))
                .pattern("X", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1))).build();
        var budget = new CraftPlannerV3.Budget(4_096);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        for (long amount : new long[]{1, 4, 5, 4}) {
            var plan = V3SupplyProjection.frontier(graph, "X", amount, index);
            if (amount == 5) {
                assertNull(plan);
                continue;
            }
            assertNotNull(plan);
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", amount));
            if (amount == 4) assertEquals(Map.of("wire", 1L, "ore", 3L), plan.usedStock());
        }
        assertFalse(budget.refused);
    }

    @Test
    void aFailedCyclicOfferMayRepriceItsActualLotOnceOnlyOnTheMatchingSnapshot() {
        var graph = members("tag", 1).stock("scrap", 1).stock("ore", 32)
                .pattern("X", 1, List.of(of("tag", 1), of("part", 1)))
                .pattern("part", 1, List.of(of("scrap", 1)))
                .pattern("part", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("X", 1)))
                .pattern("part", 1, List.of(of("wire", 1)))
                .pattern("wire", 1, List.of(of("ingot", 1)))
                .pattern("ingot", 1, List.of(of("ore", 1))).build();
        var budget = new CraftPlannerV3.Budget(32_768);
        var index = new V3SupplyProjection.Index<>(graph, "X", budget);
        assertNull(V3SupplyProjection.frontier(graph, "X", 32, index));
        int before = budget.used;
        assertNull(V3SupplyProjection.requote(graph, "X", 31, index, budget));
        assertThrows(IllegalArgumentException.class, () -> V3SupplyProjection.requote(
                graph.withStockLimits(Map.of()), "X", 32, index, budget));
        assertEquals(before, budget.used);
        var plan = V3SupplyProjection.requote(graph, "X", 32, index, budget);
        assertNotNull(plan);
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 32));
        assertFalse(plan.firings().containsKey(graph.patternsFor("part").get(1)));
        assertNull(V3SupplyProjection.requote(graph, "X", 32, index, budget));
        assertFalse(budget.refused);
    }
}
