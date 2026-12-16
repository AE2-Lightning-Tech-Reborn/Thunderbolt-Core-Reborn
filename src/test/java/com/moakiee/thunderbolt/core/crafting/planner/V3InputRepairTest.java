package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver.WorkBudget;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3InputRepairTest {
    @Test
    void directOrderCanBindTheSameWideTagBatchAsCraftLess() {
        checkWideOrder(false);
        checkWideOrder(true);
    }

    private static void checkWideOrder(boolean unrelatedByproduct) {
        // Each output costs 21 items. The 189 available items must all be bound exactly
        // once, including the nine R3 reserved for the non-substitutable input.
        var builder = CraftGraph.<String>builder();
        for (int i = 2; i <= 12; i++) builder.stock("R" + i, i == 7 ? 9 : 18);
        // Inclusive member range, units per craft, physical items per indivisible unit.
        int[][] groups = {{4, 5, 2, 2}, {2, 10, 2, 2}, {2, 7, 1, 2},
                {6, 8, 2, 2}, {3, 12, 2, 2}, {3, 12, 2, 1}};
        var inputs = new java.util.ArrayList<CraftInput<String>>();
        for (int g = 0; g < groups.length; g++) {
            var group = groups[g];
            String tag = "T" + g;
            inputs.add(of(tag, group[2]));
            for (int i = group[0]; i <= group[1]; i++)
                builder.pattern(CraftPattern.tagConversion("R" + i, group[3], tag, null));
        }
        inputs.add(of("R3", 1));
        if (unrelatedByproduct) {
            builder.pattern("unused", 1, List.of(of("unused-raw", 1)), List.of(CraftOutput.of("unused-side", 1)));
        }
        var graph = builder.pattern("X", 1, inputs).build();
        var partial = new CraftPlannerV3.Session<String>();
        partial.preparePartial(10);
        assertFalse(CraftPlannerV3.solve(graph, "X", 10, partial).planning().plan().feasible());
        assertEquals(9, partial.certifiedAmountBelow(10));

        var direct = CraftPlannerV3.plan(graph, "X", 9);
        assertTrue(direct.feasible());
        assertTrue(direct.missing().isEmpty());
        assertEquals(9L, direct.firings().get(graph.patternsFor("X").getFirst()));
        for (int i = 2; i <= 12; i++) assertEquals(graph.stock("R" + i), direct.usedStock().get("R" + i));
        assertNotNull(CraftPlannerV3.replay(graph, direct.firings(), "X", 9));
        var tooMany = CraftPlannerV3.plan(graph, "X", 10);
        assertFalse(tooMany.feasible());
        assertFalse(tooMany.missing().isEmpty());
    }

    @Test
    void aSingleRawShortageUsesTheEfficientBatchAndDoesNotLeakAcrossProbes() {
        var graph = CraftGraph.<String>builder().stock("R", 1)
                .pattern("X", 1, List.of(of("R", 1)))
                .pattern("X", 2, List.of(of("R", 1))).build();
        var session = new CraftPlannerV3.Session<String>();
        for (int n : new int[]{3, 2, 5, 1, 3}) {
            var result = CraftPlannerV3.solve(graph, "X", n, session);
            var plan = result.planning().plan();
            assertEquals(n <= 2, plan.feasible());
            assertEquals(n <= 2 ? Map.of() : Map.of("R", (n - 1L) / 2), plan.missing());
            assertEquals(Map.of("R", 1L), plan.usedStock());
            assertTrue(CraftPlannerV3.plan(graph.withAdditionalStock(plan.missing()), "X", n).feasible());
        }
    }

    @Test
    void reserveStockForAMissingTagWithoutLeakingItToAnotherRequest() {
        var assembly = new CraftPattern<>("X", 1, List.of(of("A", 1), of("tag", 1)), "assembly");
        var produce = new CraftPattern<>("A", 1, List.of(of("ore", 1)), "produce");
        var conversion = CraftPattern.tagConversion("A", "tag", "bind");
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(conversion).pattern(produce)
                .stock("A", 2).stock("ore", 2).build();
        // The fixed orientation cut the conversion. Its direct A demand consumes all the A.
        var order = List.of("X", "tag", "A", "ore");
        var policy = ConservativeReplenishment.compileFixed(graph, order,
                Map.of("X", List.of(assembly), "A", List.of(produce)));
        assertNotNull(policy);
        var preview = policy.plan("X", 2, Map.of());
        assertEquals(Map.of("tag", 2L), preview.missing());
        assertEquals(Map.of("A", 2L), preview.usedStock());
        var flow = WorkBudget.unlimited();
        assertNull(V3TagRepair.tryPlan(graph, "X", 2, preview, new CraftPlannerV3.Budget(100), flow));
        var shortBudget = new CraftPlannerV3.Budget(2);
        assertNull(V3TagRepair.reserveMembers(graph, "X", 2, preview, policy, 10, shortBudget, flow));
        assertTrue(shortBudget.refused);
        var repaired = V3TagRepair.reserveMembers(graph, "X", 2, preview, policy, 10,
                new CraftPlannerV3.Budget(100), flow);
        assertNotNull(repaired);
        assertEquals(Map.of("A", 2L, "ore", 2L), repaired.usedStock());
        assertEquals(Map.of(assembly, 2L, conversion, 2L, produce, 2L), repaired.firings());
        assertEquals(preview, policy.plan("X", 2, Map.of()));
        assertEquals(Map.of("A", 2L), policy.plan("X", 2, Map.of()).usedStock());
        var session = new CraftPlannerV3.Session<String>();
        for (int n : new int[]{2, 3, 1, 2}) {
            var result = CraftPlannerV3.solve(graph, "X", n, session);
            assertEquals(n <= 2, result.planning().plan().feasible());
        }
    }

    @Test
    void replacingAConsumerTrimsItsUpstreamBatchesAndCountsEverySlot() {
        var assembly = new CraftPattern<>("X", 1, List.of(of("P", 1), of("A", 1), of("tag", 1)), "assembly");
        var old = new CraftPattern<>("P", 1, List.of(of("A", 2), of("E", 1)), "old");
        var alternate = new CraftPattern<>("P", 1, List.of(of("B", 1), of("B", 1)), "other");
        var upstream = new CraftPattern<>("E", 1, List.of(of("F", 1)), "upstream");
        var conversion = CraftPattern.tagConversion("A", "tag", "bind");
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(old).pattern(alternate)
                .pattern(upstream).pattern(conversion).stock("A", 2).stock("B", 2).stock("F", 1).build();
        var initial = Map.of(assembly, 1L, old, 1L, upstream, 1L);
        var preview = new CraftPlan<>(true, false, initial, Map.of("A", 2L, "F", 1L), Map.of(),
                Map.of("A", 1L, "tag", 1L), Map.of("P", 1L, "X", 1L, "A", 3L, "tag", 1L), 5, false);
        var flow = WorkBudget.unlimited();
        var shortGraph = graph.withStockLimits(Map.of("A", 2L, "B", 1L, "F", 1L));
        assertNull(V3TagRepair.substitute(shortGraph, "X", 1, preview, new CraftPlannerV3.Budget(250), flow));
        assertNull(V3TagRepair.substitute(graph, "X", 1, preview, new CraftPlannerV3.Budget(2), flow));
        var fixed = V3TagRepair.substitute(graph, "X", 1, preview, new CraftPlannerV3.Budget(250), flow);
        assertNotNull(fixed);
        assertEquals(Map.of("A", 2L, "B", 2L), fixed.usedStock());
        assertEquals(Map.of(assembly, 1L, alternate, 1L, conversion, 1L), fixed.firings());
        assertEquals(initial, preview.firings());
        assertFalse(fixed.grossDemand().containsKey("E"));
    }

    @Test
    void replacingAConsumerKeepsAnExistingAcyclicBinding() {
        var assembly = new CraftPattern<>("X", 1, List.of(of("P", 1), of("A", 1)), "assembly");
        var old = new CraftPattern<>("P", 1, List.of(of("R", 1)), "old");
        var alternate = new CraftPattern<>("P", 1, List.of(of("S", 1)), "other");
        var producer = new CraftPattern<>("A", 2, List.of(of("tag", 1)), "producer");
        var cyclic = CraftPattern.tagConversion("A", "tag", "loop");
        var external = CraftPattern.tagConversion("B", "tag", "bind");
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(old).pattern(alternate)
                .pattern(producer).pattern(cyclic).pattern(external).stock("B", 1).stock("S", 1).build();
        var preview = new CraftPlan<>(true, false, Map.of(assembly, 1L, producer, 1L, external, 1L, old, 1L),
                Map.of("B", 1L), Map.of(), Map.of("R", 1L), Map.of("P", 1L, "X", 1L), 5, false);
        var fixed = V3TagRepair.substitute(graph, "X", 1, preview,
                new CraftPlannerV3.Budget(150), WorkBudget.unlimited());
        assertNotNull(fixed);
        assertEquals(Map.of("B", 1L, "S", 1L), fixed.usedStock());
        assertEquals(Map.of(assembly, 1L, producer, 1L, external, 1L, alternate, 1L), fixed.firings());
        assertNull(CraftPlannerV3.replay(graph, Map.of(assembly, 1L, producer, 1L, cyclic, 1L, alternate, 1L),
                "X", 1));
    }
}
