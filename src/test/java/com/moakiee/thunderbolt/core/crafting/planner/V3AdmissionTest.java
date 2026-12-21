package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class V3AdmissionTest {
    @Test
    void unitAndScaledTagPricesKeepTheProducerBatchAndTheOriginalBindings() {
        for (long units : List.of(1L, 3L)) {
            var binding = CraftPattern.tagConversion("part", units, "tag", null);
            var producer = new CraftPattern<>("part", 4, List.of(CraftInput.of("ore", 1)), null);
            var graph = CraftGraph.<String>builder().stock("ore", 100).pattern(producer).pattern(binding)
                    .pattern("X", 1, List.of(CraftInput.of("tag", 1))).build();
            var index = PrimaryInputIndex.build(graph, "X");
            for (long amount : List.of(3L, 101L)) {
                var result = V3PricedRoutes.tryPlan(graph, index, amount, new CraftPlannerV3.Budget(65_536));
                assertNotNull(result);
                long batches = Java17Compat.ceilDiv(units * amount, 4);
                assertEquals(Map.of("ore", batches), result.plan().usedStock());
                assertEquals(batches, result.plan().firings().get(producer));
                assertEquals(amount, result.plan().firings().get(binding));
                assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", amount));
            }
        }
    }

    @Test
    void aSharedRawDeficitAccountsForWholeBatchesAndStock() {
        var recipes = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("part", 3), CraftInput.of("ore", 1)))
                .pattern("part", 2, List.of(CraftInput.of("ore", 2)), List.of(CraftOutput.of("slag", 1)))
                .stock("ore", 4);
        var shortage = CraftPlannerV3.solve(recipes.build(), "target", 1);
        assertEquals(CraftPlannerV3.Path.DAG, shortage.path());
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortage.status());
        assertEquals(Map.of("ore", 1L), shortage.planning().plan().missing());

        var supplied = recipes.stock("part", 1).build();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, CraftPlannerV3.solve(supplied, "target", 1).status());
    }

    @Test
    void tagConversionsCanMoveButCannotMultiplyTheSeedStock() {
        var graph = CraftGraph.<String>builder()
                .pattern(CraftPattern.tagConversion("part", "group", null))
                .pattern("part", 1, List.of(CraftInput.of("group", 1), CraftInput.of("dye", 1)))
                .pattern("target", 1, List.of(CraftInput.of("group", 1)))
                .stock("part", 2).stock("dye", 10).build();
        var result = CraftPlannerV3.solve(graph, "target", 3);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
        assertFalse(result.planning().plan().missing().isEmpty());
        var ready = CraftPlannerV3.solve(graph, "target", 2);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, ready.status());
        assertNotNull(CraftPlannerV3.replay(graph, ready.planning().plan().firings(), "target", 2));
    }

    @Test
    void emptyStockProofChecksTheLastInputFreeAlternative() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("part", 1)), List.of(CraftOutput.of("scrap", 1)));
        var blocked = new CraftPattern<>("part", 1, List.of(CraftInput.of("raw", 1)), null);
        for (int i = 0; i <= V3MaterialSearch.MAX_GRAPH_WORK / 2; i++) graph.pattern(blocked);
        var shortage = CraftPlannerV3.solve(graph.build(), "target", 1);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortage.status());
        assertFalse(shortage.planning().plan().missing().isEmpty());

        var supplied = graph.pattern("part", 1, List.of()).build();
        var ready = CraftPlannerV3.solve(supplied, "target", 1);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, ready.status());
        assertNotNull(CraftPlannerV3.replay(supplied, ready.planning().plan().firings(), "target", 1));
    }

    @Test
    void aProvenShortageCanUseOneRawMaterialForBothBranches() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("part", 1), CraftInput.of("iron", 1)))
                .pattern(CraftPattern.weighted("part", 1, List.of(CraftInput.of("copper", 1)),
                        List.of(), "casting", 2))
                .pattern("part", 1, List.of(CraftInput.of("iron", 2))).build();
        var search = V3MaterialSearch.compile(graph, "target");
        var preview = search.priceBatches(3, new CraftPlannerV3.Budget(1_000));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, preview.status());
        assertEquals(Map.of("iron", 9L), preview.plan().missing());
        var filled = graph.withAdditionalOrdinaryStock(preview.plan().missing());
        assertNotNull(CraftPlannerV3.replay(filled, preview.plan().firings(), "target", 3));
        assertTrue(CraftPlannerV3.plan(filled, "target", 3).feasible());
    }

    @Test
    void stockedCycleUsesTheOriginalPatternsAndOneSearchBudget() {
        var target = new CraftPattern<>("target", 1, List.of(CraftInput.of("B", 1)), "target");
        var convert = new CraftPattern<>("B", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("C", 1)), "b");
        var graph = CraftGraph.<String>builder().pattern(target).pattern(convert)
                .pattern("A", 1, List.of(CraftInput.of("B", 1))).stock("A", 1).build();

        var session = new CraftPlannerV3.Session<String>(8_192);
        var result = CraftPlannerV3.solve(graph, "target", 1, session);
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(Map.of(target, 1L, convert, 1L), plan.firings());
        assertEquals(Map.of("A", 1L), plan.usedStock());
        assertTrue(plan.missing().isEmpty());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "target", 1));
        var larger = CraftPlannerV3.solve(graph, "target", 2, session);
        assertFalse(larger.planning().plan().feasible());
        assertTrue(result.searchWork() + larger.searchWork() <= 8_192);
    }

    @Test
    void aRefusedScanDoesNotIndexTheRemainingInputsForStock() {
        class Tail {
            int visits;
            @Override public int hashCode() {
                visits++;
                return 71;
            }
        }
        var tail = new Tail();
        var builder = CraftGraph.<Object>builder().stock("target", 1);
        var input = List.of(CraftInput.<Object>of("raw", 1));
        for (int i = 0; i <= CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK / 2; i++)
            builder.pattern("target", 1, input);
        var graph = builder.pattern("target", 1, List.of(CraftInput.of(tail, 1))).build();
        tail.visits = 0;
        var result = CraftPlannerV3.solve(graph, "target", 1);
        assertEquals(CraftPlannerV3.Path.STOCK, result.path());
        assertEquals(0, tail.visits);
    }
}
