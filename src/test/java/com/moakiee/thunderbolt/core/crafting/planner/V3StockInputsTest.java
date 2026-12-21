package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.Test;

class V3StockInputsTest {
    @Test
    void gameAdmissionKeepsItsOwnerWhenPromotedToFullSearch() throws Exception {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("ore", 1))).stock("ore", 1).build();
        var overlay = graph.withAdditionalStock(Map.of("ore", 1L));
        var session = new CraftPlannerV3.Session<String>();
        var first = session.gamePlan(graph, "X", 1);
        assertTrue(first.feasible());
        for (int pass = 0; pass < 2; pass++) {
            assertSame(first, session.gamePlan(graph, new String("X"), 1));
            assertThrows(IllegalArgumentException.class, () -> session.gamePlan(overlay, "X", 1));
            assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(graph, "ore", 1, session));
            var foreign = new FutureTask<>(() -> assertThrows(IllegalStateException.class,
                    () -> session.gamePlan(graph, "X", 1)));
            var foreignThread = new Thread(foreign, "v3-stock-inputs-foreign");
            foreignThread.setDaemon(true);
            foreignThread.start();
            foreign.get();
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> session.gamePlan(graph, "X", 1));
            } finally {
                Thread.interrupted();
            }
            assertEquals(Map.of("ore", 1L), CraftPlannerV3.solve(graph, "X", 2, session).planning().plan().missing());
        }
    }

    @Test
    void dagQuantityProbesKeepEachLeafDeficitAndDirectGrossDemand() {
        for (boolean catalyst : List.of(false, true)) {
            var input = catalyst ? CraftInput.returned("tool", 2) : of("tool", 2);
            var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("ore", 3), input))
                    .stock("ore", 4).stock("tool", 1).build();
            var session = new CraftPlannerV3.Session<String>();
            assertEquals(Map.of("ore", 2L, "tool", catalyst ? 1L : 3L), session.gamePlan(graph, "X", 2).missing());
            assertEquals(Map.of("tool", 1L), session.gamePlan(graph, "X", 1).missing());
            assertEquals(Map.of("ore", 5L, "tool", catalyst ? 1L : 5L), session.gamePlan(graph, "X", 3).missing());
        }
        var direct = CraftGraph.<String>builder().pattern("X", 2, List.of(of("ore", 3))).stock("ore", 6).build();
        var plan = new CraftPlannerV3.Session<String>().gamePlan(direct, "X", 3);
        assertEquals(Map.of("ore", 6L, "X", 3L), plan.grossDemand());
        assertEquals(Map.of("ore", 6L), plan.usedStock());
    }

    @Test
    void gamePlanChargesRepeatedTagSlotsByTheirPhysicalUnits() {
        var tag = CraftPattern.tagConversion("iron", 3, "metal", "bind");
        var route = CraftPattern.weighted("X", 2, List.of(of("metal", 2), of("metal", 1)),
                List.of(), "recipe", 5);
        var graph = CraftGraph.<String>builder().pattern(route).pattern(tag).pattern(tag).stock("iron", 18).build();
        var plan = new CraftPlannerV3.Session<String>().gamePlan(graph, "X", 3);
        assertTrue(plan.feasible());
        assertEquals(Map.of("iron", 18L), plan.usedStock());
        assertEquals(Map.of(tag, 6L, route, 2L), plan.firings());
        assertEquals(BigInteger.TEN, plan.executionCount());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        assertNull(V3StockInputs.tryPlan(graph.withStockLimits(Map.of("iron", 17L)), "X", 3));
    }

    @Test
    void aFailedDirectDrawLeavesTheOriginalInventoryForTheSearch() {
        var route = new CraftPattern<>("X", 1, List.of(of("iron", 1), of("metal", 1)), "recipe");
        var graph = CraftGraph.<String>builder().pattern(route)
                .pattern(CraftPattern.tagConversion("iron", "metal", "bind"))
                .pattern("iron", 1, List.of(of("ore", 1))).stock("ore", 1).stock("iron", 1).build();
        assertNull(V3StockInputs.tryPlan(graph, "X", 1));
        var plan = new CraftPlannerV3.Session<String>().gamePlan(graph, "X", 1);
        assertTrue(plan.feasible());
        assertEquals(Map.of("iron", 1L, "ore", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
    }

    @Test
    void aHostReservedNetworkSeedCannotPayAnOrdinarySlot() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("raw", 1)))
                .pattern("X", 1, List.of(of("other", 1))).selfSeedStock("raw", 1).build();
        var plan = new CraftPlannerV3.Session<String>().gamePlan(graph, "X", 1);
        assertFalse(plan.feasible());
        assertTrue(plan.usedStock().isEmpty());
    }

    @Test
    void singleRouteAndFixedAllocationsCannotDeliverASeedOrSpendItAsRawMaterial() {
        for (boolean extraRoute : List.of(false, true)) {
            for (String key : List.of("ore", "X")) {
                var builder = CraftGraph.<String>builder().stock("ore", 1).selfSeedStock(key, 1)
                        .pattern("X", 1, List.of(of("ore", 1)));
                if (extraRoute) builder.pattern("X", 1, List.of(of("other", 1)));
                var graph = builder.build();
                for (var plan : List.of(CraftPlannerV2.plan(graph, "X", 2),
                        CraftPlannerV3.plan(graph, "X", 2),
                        new CraftPlannerV3.Session<String>().gamePlan(graph, "X", 2))) {
                    assertFalse(plan.feasible());
                    assertEquals(Map.of("ore", 1L), plan.usedStock());
                    assertFalse(plan.missing().isEmpty());
                }
                var supplied = graph.withAdditionalStock(Map.of("ore", 1L));
                assertTrue(CraftPlannerV2.plan(supplied, "X", 2).feasible());
                assertTrue(CraftPlannerV3.plan(supplied, "X", 2).feasible());
            }
        }
    }

    @Test
    void onlyTheUnchangedPortionOfAMixedSlotCanBorrowTheReserve() {
        for (boolean ordered : List.of(false, true)) {
            var builder = CraftGraph.<String>builder().selfSeedStock("tool", 2).stock("tool", 2)
                    .stock("ore", 3).pattern("X", 1, List.of(
                            CraftInput.returned("tool", 1), of("tool", 1), of("ore", 1)));
            if (ordered) builder.pattern("X", 1, List.of(CraftInput.returned("X", 1), of("extra", 1)));
            var graph = builder.build();
            assertFalse(CraftPlannerV2.plan(graph, "X", 3).feasible());
            assertFalse(CraftPlannerV3.plan(graph, "X", 3).feasible());
            var supplied = graph.withAdditionalStock(Map.of("tool", 1L));
            for (var plan : List.of(CraftPlannerV2.plan(supplied, "X", 3),
                    CraftPlannerV3.plan(supplied, "X", 3))) {
                assertTrue(plan.feasible());
                assertEquals(Map.of("ore", 3L, "tool", 4L), plan.usedStock());
                assertEquals(4L, plan.grossDemand().get("tool"));
            }
        }
    }

    @Test
    void twoBorrowersCanReuseASeedButCannotPassItToAConsumer() {
        var builder = CraftGraph.<String>builder().selfSeedStock("tool", 1).stock("ore", 2)
                .pattern("P", 1, List.of(CraftInput.returned("tool", 1), of("ore", 1)))
                .pattern("Q", 1, List.of(CraftInput.returned("tool", 1), of("ore", 1)))
                .pattern("X", 1, List.of(of("P", 1), of("Q", 1)))
                .pattern("X", 1, List.of(CraftInput.returned("X", 1), of("extra", 1)));
        var graph = builder.build();
        for (var plan : List.of(CraftPlannerV2.plan(graph, "X", 1), CraftPlannerV3.plan(graph, "X", 1))) {
            assertTrue(plan.feasible());
            assertEquals(Map.of("ore", 2L, "tool", 1L), plan.usedStock());
        }
        var consumed = builder.pattern("Y", 1, List.of(of("X", 1), of("tool", 1))).build();
        assertFalse(CraftPlannerV2.plan(consumed, "Y", 1).feasible());
        assertFalse(CraftPlannerV3.plan(consumed, "Y", 1).feasible());
    }
}
