package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class CraftPlannerV3Test {
    private static CraftPlan<String> recover(CraftGraph<String> graph, long amount) {
        return V3RoutePolicy.tryPlan(graph, "X", amount, new CraftPlannerV3.Budget(10_000));
    }

    @Test
    void incumbentAndPrivateToolUsageArePreservedByIdentity() {
        var source = new ReusableStockSource("machine", "tool");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ore", 1), CraftInput.returnedFrom("tool", 1, source)))
                .stock("ore", 4).reusableStock("machine", "tool", 1).build();
        var result = CraftPlannerV3.solve(graph, "X", 4);
        assertEquals(CraftPlannerV3.Path.V2, result.path());
        assertSame(result.initialPlan(), result.planning().plan());
        assertTrue(result.initialPlan().feasible());
        assertFalse(result.initialPlan().usedReusableStock().isEmpty());
        assertNull(V3MaterialSearch.compile(graph, "X"));
        assertNull(recover(graph, 4));
    }

    @Test
    void sessionValidatesGraphAndTargetAndPropagatesCancellation() {
        var session = new CraftPlannerV3.Session<String>();
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("X", 1, List.of(of("B", 1))).stock("A", 1).build();
        var above = CraftPlannerV3.solve(graph, "X", 2, session);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, above.status());
        assertSame(above.initialPlan(), above.planning().plan());
        assertTrue(CraftPlannerV3.solve(graph, "X", 1, session).planning().plan().feasible());
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(graph, "A", 1, session));
        var more = graph.withAdditionalStock(Map.of("B", 1L));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(more, "X", 2, session));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> CraftPlannerV3.solve(graph, "X", 1, session));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void jointOutputsCoverEitherSlotOrderEvenWithCompetingStandaloneRecipe() {
        var joint = new CraftPattern<>("A", 1, List.of(of("R", 1)), List.of(CraftOutput.of("B", 1)), "joint");
        for (boolean standalone : List.of(false, true)) {
            for (boolean reverse : List.of(false, true)) {
                var builder = CraftGraph.<String>builder().stock("R", 1).pattern(joint)
                        .pattern("X", 1, reverse ? List.of(of("B", 1), of("A", 1))
                                : List.of(of("A", 1), of("B", 1)));
                if (standalone) builder.pattern("B", 1, List.of(of("R", 1)));
                var graph = builder.build();
                assertNull(V3MaterialSearch.compile(graph, "X"));
                var plan = recover(graph, 1);
                assertNotNull(plan);
                assertEquals(Map.of(joint, 1L, graph.patternsFor("X").getFirst(), 1L), plan.firings());
                assertEquals(Map.of("R", 1L), plan.usedStock());
                assertNull(recover(graph, 2));
                assertNull(V3RoutePolicy.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(1)));
            }
        }
    }

    @Test
    void rawRepairTradesWholeBatchesAndCannotDoubleSpendDuplicateSlots() {
        var base = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("A", 1)), List.of(CraftOutput.of("dust", 1)))
                .pattern("X", 3, List.of(of("B", 1), of("B", 1))).stock("A", 1).stock("B", 4).build();
        var plan = recover(base, 8);
        assertNotNull(plan);
        assertEquals(Map.of("A", 1L, "B", 4L), plan.usedStock());
        assertEquals(Map.of(base.patternsFor("X").getFirst(), 1L, base.patternsFor("X").getLast(), 2L),
                plan.firings());
        assertNull(recover(base, 9));
        assertNotNull(V3MaterialSearch.compile(base, "X"));
    }

    @Test
    void reserveScarceOreForTheOnlyConsumerThatCannotSwitch() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part", 2), of("core", 1)))
                .pattern("part", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("dust", 1)))
                .pattern("part", 2, List.of(of("scrap", 6)))
                .pattern("core", 1, List.of(of("ore", 2)))
                .stock("ore", 2).stock("scrap", 60).build();
        var plan = recover(graph, 1);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 2L, "scrap", 6L), plan.usedStock());
        assertEquals(1L, plan.firings().get(graph.patternsFor("part").getLast()));
    }

    @Test
    void splitRepeatedInputSlotsAcrossTwoReplacements() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("dust", 1)))
                .pattern("X", 1, List.of(of("B", 1), of("B", 1)))
                .pattern("X", 1, List.of(of("C", 1)))
                .stock("A", 3).stock("B", 2).stock("C", 1).build();
        assertEquals(Map.of("A", 3L, "B", 2L, "C", 1L), recover(graph, 5).usedStock());
        assertNull(recover(graph, 6));
    }

    private static CraftGraph.Builder<String> loop() {
        return CraftGraph.<String>builder().stock("feed", 8)
                .pattern("P", 1, List.of(of("seed", 1), of("feed", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("warm", 1, List.of(of("spent", 1)))
                .pattern("seed", 1, List.of(of("warm", 1)))
                .pattern("Y", 1, List.of(of("P", 1)));
    }

    @Test
    void repeatedDemandsAtDifferentDepthsShareOneRealSeed() {
        for (boolean forged : List.of(false, true)) {
            var builder = loop().pattern("X", 1, List.of(of("P", 1), of("Y", 1)));
            if (forged) builder.pattern("seed", 1, List.of(of("crystal", 1))).stock("crystal", 1);
            else builder.stock("seed", 1);
            var graph = builder.build();
            var plan = recover(graph, 3);
            assertNotNull(plan);
            assertEquals(Map.of(forged ? "crystal" : "seed", 1L, "feed", 6L), plan.usedStock());
            assertEquals(6L, plan.firings().get(graph.patternsFor("P").getFirst()));
            assertEquals(5L, plan.firings().get(graph.patternsFor("warm").getFirst()));
            assertEquals(5L, plan.firings().get(graph.patternsFor("seed").getFirst()));
            assertEquals(6L, plan.grossDemand().get("seed"));
            assertEquals(5L, plan.grossDemand().get("spent"));
            assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 3));
        }
    }

    @Test
    void statesCannotBeInventedOrDivertedToOtherConsumers() {
        var absent = loop().pattern("X", 1, List.of(of("P", 1))).build();
        assertNull(recover(absent, 3));
        assertFalse(CraftPlannerV3.plan(absent, "X", 3).feasible());
        for (String state : List.of("seed", "spent", "warm")) {
            var competing = loop().stock("seed", 1).stock(state, 1)
                    .pattern("X", 1, List.of(of("P", 3), of(state, 1))).build();
            assertNull(recover(competing, 1));
        }
        var hidden = loop().selfSeedStock("seed", 1).pattern("X", 1, List.of(of("P", 1))).build();
        assertNull(recover(hidden, 3));
        var repeated = CraftGraph.<String>builder().stock("seed", 2)
                .pattern("X", 1, List.of(of("seed", 1), of("seed", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("seed", 1, List.of(of("spent", 1))).build();
        assertNull(recover(repeated, 3));
    }

    @Test
    void extraReturnedStatesFromAnotherProducerCannotBlockTheRing() {
        var graph = CraftGraph.<String>builder().stock("seed", 1).stock("raw", 4)
                .pattern("X", 1, List.of(of("seed", 1), of("F", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("F", 1, List.of(of("raw", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("seed", 1, List.of(of("spent", 1))).build();
        var plan = recover(graph, 4);
        assertNotNull(plan);
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 4));
    }

    @Test
    void exactAndSaturatedTotalsNeverBecomeOrdinaryRecoveryPlans() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("R", 1))).build();
        var search = V3MaterialSearch.compile(graph, "X");
        assertNotNull(search);
        for (long amount : new long[]{0, Sat.SAT, Long.MAX_VALUE}) {
            var result = search.solve(amount, new CraftPlannerV3.Budget(100));
            assertEquals(CraftPlannerV3.Status.UNRESOLVED, result.status());
            assertNull(result.plan());
        }
        var big = CraftGraph.<String>builder().pattern("X", 1, List.of(),
                List.of(CraftOutput.exact("dust", BigInteger.ONE.shiftLeft(80)))).build();
        assertNull(V3MaterialSearch.compile(big, "X"));
        assertNull(recover(big, 1));
        var joint = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(), List.of(CraftOutput.of("dust", Sat.SAT - 1)))
                .pattern("B", 1, List.of(), List.of(CraftOutput.of("dust", 1))).build();
        assertNull(recover(joint, 1));
    }
}
