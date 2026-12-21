package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3ExecutionSafetyTest {
    @Test
    void replayCountsEveryRepeatedSlotAndRetainsBothDirectionsOfASelfReturn() {
        var graph = CraftGraph.<String>builder().stock("R", 4).stock("S", 1)
                .pattern("X", 1, List.of(of("A", 1), of("B", 2), of("A", 1)))
                .pattern("A", 2, List.of(of("R", 1), of("S", 1), of("R", 3)),
                        List.of(CraftOutput.of("B", 1), CraftOutput.of("C", 1), CraftOutput.of("B", 1)))
                .pattern("A", 2, List.of(of("R", 1), of("S", 1), of("R", 3)),
                        List.of(CraftOutput.of("B", 1), CraftOutput.of("R", 1), CraftOutput.of("B", 1)))
                .build();
        var product = graph.patternsFor("X").getFirst();
        var routes = graph.patternsFor("A");
        var plan = MaterialDagReplay.tryPlan(graph, Map.of(product, 1L, routes.getFirst(), 1L), "X", 1);
        assertNotNull(plan);
        assertEquals(Map.of("R", 4L, "S", 1L), plan.usedStock());
        assertEquals(2L, plan.grossDemand().get("A"));
        assertNull(MaterialDagReplay.tryPlan(graph, Map.of(product, 1L, routes.getLast(), 1L), "X", 1));
    }

    @Test
    void assemblyCanWaitForItsIngredientsWithoutIncreasingTheCycleSearchLimit() {
        var graph = CraftGraph.<String>builder().stock("A", 1).stock("B", 1)
                .stock("R", 4).stock("S", 3).stock("U", 1).stock("V", 1).stock("W", 1)
                .pattern("X", 1, List.of(of("A", 2), of("B", 2)))
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 2, List.of(of("S", 1), of("U", 1)), List.of(CraftOutput.of("U", 1)))
                .pattern("B", 1, List.of(of("R", 1), of("U", 1)), List.of(CraftOutput.of("V", 1)))
                .pattern("A", 2, List.of(of("R", 1), of("U", 1)), List.of(CraftOutput.of("W", 1)))
                .pattern("B", 1, List.of(of("R", 1), of("W", 1)), List.of(CraftOutput.of("V", 1)))
                .pattern("U", 1, List.of(of("V", 1))).pattern("V", 1, List.of(of("W", 1)))
                .pattern("U", 1, List.of(of("S", 1))).build();
        var budget = new CraftPlannerV3.Budget(4_096);
        var plan = SmallConservativeSearch.tryJointPlan(graph, "X", 4, 4_096, budget::spend);
        assertNotNull(plan);
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 4));
        assertTrue(CraftPlannerV3.plan(graph, "X", 4).feasible());
    }

    @Test
    void intermediateTargetFiringsCanReturnAnInputForLaterAssembly() {
        var graph = CraftGraph.<String>builder().stock("A", 1).stock("R", 1)
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("A", 1, List.of(of("R", 1), of("B", 1))).build();
        var plan = SmallConservativeSearch.tryJointPlan(graph, "X", 2, 4_096, () -> true);
        assertNotNull(plan);
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 2));
    }

    @Test
    void registrationOrderRemainsVisibleButOneIdentityGetsOneLastBatch() {
        Object source = new Object();
        var recipe = new CraftPattern<>("A", 2, List.of(of("R", 1)), List.of(CraftOutput.of("C", 1)), source);
        var second = new CraftPattern<>("A", 2, recipe.inputs(), recipe.byproducts(), source);
        var builder = CraftGraph.<String>builder().stock("R", 2)
                .pattern("X", 1, List.of(of("A", 1), of("C", 1))).pattern(recipe).pattern(recipe);
        var repeated = builder.build();
        assertEquals(List.of(recipe, recipe), repeated.patternsFor("A"));
        for (var plan : List.of(CraftPlannerV2.plan(repeated, "X", 2), CraftPlannerV3.plan(repeated, "X", 2))) {
            assertFalse(plan.feasible());
            assertEquals(Map.of("C", 1L), plan.missing());
            assertEquals(1L, plan.firings().get(recipe));
        }
        var expanded = builder.pattern(second).pattern(recipe).build();
        assertEquals(List.of(recipe, recipe, second, recipe), expanded.patternsFor("A"));
        for (var plan : List.of(CraftPlannerV2.plan(expanded, "X", 2), CraftPlannerV3.plan(expanded, "X", 2))) {
            assertTrue(plan.feasible());
            assertEquals(1L, plan.firings().get(recipe));
            assertEquals(1L, plan.firings().get(second));
            assertNotNull(MaterialDagReplay.tryPlan(expanded, plan.firings(), "X", 2));
        }
        var many = new java.util.ArrayList<>(Collections.nCopies(64, recipe));
        many.add(13, second);
        assertEquals(List.of(recipe, second), FixedPatternAllocation.distinctRoutes(many));
        var quotas = Map.of(recipe, 2L, second, 1L);
        assertEquals(4L, FixedPatternAllocation.minimumDemand(many, quotas));
        assertTrue(FixedPatternAllocation.allocate(3, many, quotas).isEmpty());
        assertEquals(2, FixedPatternAllocation.allocate(4, many, quotas).size());
    }

    private static CraftGraph.Builder<String> direct(long amount) {
        return CraftGraph.<String>builder().stock("R", amount)
                .pattern("X", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("R", 1), of("U", 1)), List.of(CraftOutput.of("U", 1)))
                .pattern("U", 1, List.of(of("V", 1)));
    }

    @Test
    void returnedSeedIsMadeOnceEvenForAMillionBatches() {
        for (long amount : new long[]{1, 2, 1_000_000}) {
            var graph = direct(amount).stock("V", 1).build();
            var budget = new CraftPlannerV3.Budget(100);
            var plan = V3RoutePolicy.tryPlan(graph, "X", amount, budget);
            assertNotNull(plan);
            assertEquals(Map.of("V", 1L, "R", amount), plan.usedStock());
            assertEquals(Map.of(graph.patternsFor("U").getFirst(), 1L,
                    graph.patternsFor("B").getFirst(), amount, graph.patternsFor("X").getFirst(), amount),
                    plan.firings());
            assertEquals(Map.of("X", amount, "B", amount, "U", amount, "R", amount, "V", 1L), plan.grossDemand());
            assertFalse(budget.refused);
            if (amount <= 2) assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", amount));
            assertTrue(CraftPlannerV3.plan(graph, "X", amount).feasible());
        }
    }

    @Test
    void contractionCannotInventASeedOrShareItWithASecondConsumer() {
        var absent = direct(4).build();
        assertNull(V3RoutePolicy.tryPlan(absent, "X", 4, new CraftPlannerV3.Budget(250)));
        assertFalse(CraftPlannerV3.plan(absent, "X", 4).feasible());
        var competing = direct(4).stock("U", 1)
                .pattern("Y", 1, List.of(of("B", 4), of("U", 1))).build();
        assertNull(V3RoutePolicy.tryPlan(competing, "Y", 1, new CraftPlannerV3.Budget(250)));
        var repeated = CraftGraph.<String>builder().stock("U", 2)
                .pattern("X", 1, List.of(of("U", 1), of("U", 1)), List.of(CraftOutput.of("U", 1))).build();
        assertNull(V3RoutePolicy.tryPlan(repeated, "X", 3, new CraftPlannerV3.Budget(250)));
        assertFalse(CraftPlannerV3.plan(repeated, "X", 3).feasible());
    }

    @Test
    void optimizationDoesNotChargeAnExtraStartupItemToGrossDemand() {
        var graph = CraftGraph.<String>builder().stock("A", 1).stock("B", 1)
                .stock("R", 4).stock("S", 3).stock("V", 1)
                .pattern("X", 2, List.of(of("A", 2)))
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("S", 1), of("U", 1)), List.of(CraftOutput.of("U", 1)))
                .pattern("B", 1, List.of(of("S", 1), of("U", 1)), List.of(CraftOutput.of("W", 1)))
                .pattern("A", 1, List.of(of("R", 1), of("U", 1)), List.of(CraftOutput.of("U", 1)))
                .pattern("U", 1, List.of(of("V", 1))).pattern("V", 1, List.of(of("W", 1))).build();
        var plan = CraftPlannerV3.plan(graph, "X", 2);
        assertTrue(plan.feasible());
        var gross = new java.util.HashMap<>(Map.of("X", 2L));
        plan.firings().forEach((pattern, n) -> pattern.inputs().forEach(
                slot -> gross.merge(slot.key(), n * slot.amount(), Long::sum)));
        assertEquals(gross, plan.grossDemand());
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 2));
    }

    @Test
    void anUnusedAlternativeCannotConnectASideOutputOnlyCycle() {
        for (String side : List.of("X", "B")) {
            var builder = CraftGraph.<String>builder().stock("A", 1).stock("R", 2)
                    .pattern("X", 1, List.of(of("A", 1), of("missing", 1)))
                    .pattern("A", 1, List.of(of("C", 1), of("R", 1)), List.of(CraftOutput.of(side, 1)))
                    .pattern("C", 1, List.of(of("A", 1)));
            if (side.equals("B")) builder.pattern("X", 1, List.of(of("B", 1)));
            var graph = builder.build();
            assertFalse(CraftPlannerV2.plan(graph, "X", 1).feasible());
            assertFalse(CraftPlannerV3.plan(graph, "X", 1).feasible());
            assertNull(SmallConservativeSearch.tryJointPlan(graph, "X", 1, 4096, () -> true));
            var session = new CraftPlannerV3.Session<String>();
            session.preparePartial(3);
            assertFalse(CraftPlannerV3.solve(graph, "X", 3, session).planning().plan().feasible());
            assertEquals(0, session.certifiedAmountBelow(3));
            assertFalse(CraftPlannerV3.solve(graph, "X", 2, session).planning().plan().feasible());
        }
    }

    @Test
    void selectedPrimaryInputCanUseASeededCycleAndItsSideOutput() {
        var graph = CraftGraph.<String>builder().stock("A", 1).stock("R", 1)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("A", 1), of("R", 1)), List.of(CraftOutput.of("B", 1))).build();
        for (var plan : List.of(CraftPlannerV2.plan(graph, "X", 1), CraftPlannerV3.plan(graph, "X", 1))) {
            assertTrue(plan.feasible());
            assertEquals(Map.of("A", 1L, "R", 1L), plan.usedStock());
            assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 1));
        }
        var stocked = graph.withAdditionalStock(Map.of("X", 1L));
        var plan = MaterialDagReplay.trySmallPlan(stocked, Map.of(), "X", 1);
        assertNotNull(plan);
        assertTrue(plan.firings().isEmpty());
        assertEquals(Map.of("X", 1L), plan.usedStock());
    }

    @Test
    void jointProductionCannotValidateAnAmplifyingFeedbackComponentOrOneLuckyOrder() {
        var growth = CraftGraph.<String>builder().stock("U", 1).stock("R", 4)
                .pattern("X", 1, List.of(of("U", 1), of("R", 1)), List.of(CraftOutput.of("U", 2))).build();
        var counts = Map.of(growth.patternsFor("X").getFirst(), 2L);
        assertNotNull(MaterialDagReplay.trySmallPlan(growth, counts, "X", 2));
        assertNull(CraftPlannerV3.replaySmall(growth, counts, "X", 2));
        assertNull(SmallConservativeSearch.tryJointPlan(growth, "X", 2, 100, () -> true));
        var competing = CraftGraph.<String>builder().stock("U", 1)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("U", 1)), List.of(CraftOutput.of("U", 1)))
                .pattern("B", 1, List.of(of("U", 1))).build();
        var lucky = Map.of(competing.patternsFor("X").getFirst(), 1L,
                competing.patternsFor("A").getFirst(), 1L, competing.patternsFor("B").getFirst(), 1L);
        assertNull(CraftPlannerV3.replaySmall(competing, lucky, "X", 1));
        assertNull(SmallConservativeSearch.tryJointPlan(competing, "X", 1, 100, () -> true));
    }
}
