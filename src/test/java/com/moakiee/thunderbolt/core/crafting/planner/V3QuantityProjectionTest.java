package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3QuantityProjectionTest {
    @Test
    void rejectedCyclicProjectionLeavesTheReplayBudgetForOtherStrategies() {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(of("A", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("A", 1, List.of(of("T", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .stock("ore", 4).build();
        var index = PrimaryInputIndex.build(graph, "T");
        int width = index.keys.size() + index.patternCount + index.inputCount;
        var budget = new CraftPlannerV3.Budget(4 * width + 4096);
        assertNull(V3QuantityProjection.largest(graph, "T", 4, index, budget));
        assertFalse(budget.refused);
        assertTrue(budget.used > 0);
        assertTrue(budget.remaining() >= 2 * width + 4096);
        assertFalse(index.hasKnownCycle());
        index.cyclicComponentIds();
        assertTrue(index.hasKnownCycle());
        assertEquals(0, V3QuantityProjection.orderingWork(index, 4 * width + 4095));
        assertEquals(2 * width, V3QuantityProjection.orderingWork(index, 4 * width + 4096));
        var reuse = new CraftPlannerV3.Budget(4 * width + 4096);
        assertNull(V3QuantityProjection.largest(graph, "T", 4, index, reuse));
        assertEquals(0, reuse.used);
        assertFalse(reuse.refused);
        assertTrue(CraftPlannerV3.plan(graph, "T", 4).feasible());
    }

    @Test
    void aCompletedAcyclicAnalysisStillAllowsQuantityProjection() {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(of("A", 1)), List.of(CraftOutput.of("side", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .stock("ore", 3).build();
        var index = PrimaryInputIndex.build(graph, "T");
        index.cyclicComponentIds();
        assertFalse(index.hasKnownCycle());
        var budget = new CraftPlannerV3.Budget(65_536);
        V3QuantityProjection.largest(graph, "T", 4, index, budget);
        assertTrue(budget.used > 0);
    }

    @Test
    void wideAssemblyIntersectsBatchRangesAndReservesDuplicateRootInputs() {
        for (int parts : new int[]{12, 240}) {
            var builder = CraftGraph.<String>builder().stock("R", 2 * parts + 12).stock("S", 1);
            var slots = new ArrayList<>(List.of(of("R", 1), of("R", 1)));
            for (int i = 0; i < parts; i++) {
                String a = "A" + i, b = "B" + i;
                var joint = new CraftPattern<>(a, 4, List.of(of("R", 1)), List.of(CraftOutput.of(b, 3)), "joint");
                builder.pattern(joint).pattern(joint)
                        .pattern(a, 2, List.of(of("S", 1)), List.of(CraftOutput.of(b, 1)));
                slots.add(of(a, 1));
                slots.add(of(b, 1));
            }
            var graph = builder.pattern("T", 1, slots).build();
            var index = PrimaryInputIndex.build(graph, "T");
            assertNull(V3JointComponents.largest(graph, "T", 8, index, new CraftPlannerV3.Budget(32)));
            var result = V3JointComponents.largest(graph, "T", 8, index, new CraftPlannerV3.Budget(131_072));
            assertNotNull(result);
            assertEquals(6, result.amount());
            assertTrue(result.maximum());
            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", 6));
            assertEquals(2 * parts + 12, graph.stock("R"));
        }
    }

    @Test
    void sixtyFourthAssemblyCountSurvivesTheSignBit() {
        var builder = CraftGraph.<String>builder().stock("R", 16);
        var slots = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 16; i++) {
            String a = "A" + i, b = "B" + i;
            builder.pattern(a, 64, List.of(of("R", 1)), List.of(CraftOutput.of(b, 64)));
            slots.add(of(a, 1));
            slots.add(of(b, 1));
        }
        var graph = builder.pattern("T", 1, slots).build();
        var result = V3JointComponents.largest(graph, "T", 64, PrimaryInputIndex.build(graph, "T"),
                new CraftPlannerV3.Budget(131_072));
        assertNotNull(result);
        assertEquals(64, result.amount());
        assertEquals(16L, result.plan().usedStock().get("R"));
    }

    @Test
    void sparseBatchRangesFindTheMaximumBeyondSixtyFourRootFirings() {
        int parts = 16;
        var builder = CraftGraph.<String>builder().stock("R", parts * 64);
        var slots = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < parts; i++) {
            String primary = "A" + i, side = "B" + i;
            builder.pattern(primary, 2, List.of(of("R", 1)), List.of(CraftOutput.of(side, 2)));
            slots.add(of(primary, 1));
            slots.add(of(side, 1));
        }
        var graph = builder.pattern("T", 1, slots).build();
        var result = V3JointComponents.largest(graph, "T", 256, PrimaryInputIndex.build(graph, "T"),
                new CraftPlannerV3.Budget(131_072));
        assertNotNull(result);
        assertEquals(128, result.amount());
        assertTrue(result.maximum());
        assertEquals(1_024L, result.plan().usedStock().get("R"));
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", 128));
    }

    private static V3QuantitySearch.Batch<String> largest(CraftGraph<String> graph, long amount) {
        return V3QuantityProjection.largest(graph, "T", amount, PrimaryInputIndex.build(graph, "T"),
                new CraftPlannerV3.Budget(131_072));
    }

    @Test
    void longAndWideOrdersRecoverTheLargestBatchAboveAMissingQuantityBit() {
        for (int depth : new int[]{20, 21, 48, 128, 1_500}) {
            for (boolean wide : List.of(false, true)) {
                var builder = CraftGraph.<String>builder().stock("R", 2)
                        .pattern("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3)));
                var slots = new ArrayList<CraftInput<String>>();
                slots.add(of("C", 1));
                String head = "A";
                for (int i = 0; i < depth; i++) {
                    String key = "K" + i;
                    if (wide) {
                        builder.stock(key, 8);
                        slots.add(of(key, 1));
                    } else {
                        builder.pattern(key, 1, List.of(of(head, 1)));
                        head = key;
                    }
                }
                slots.add(of(head, 1));
                var graph = builder.pattern("T", 1, slots).build();
                var session = new CraftPlannerV3.Session<String>();
                session.preparePartial(8);
                var full = CraftPlannerV3.solve(graph, "T", 8, session);
                assertFalse(full.planning().plan().feasible());
                assertFalse(full.planning().plan().missing().isEmpty());
                assertEquals(6, session.certifiedAmountBelow(8));
                int work = full.searchWork();
                for (int n : new int[]{4, 2, 3}) {
                    var step = CraftPlannerV3.solve(graph, "T", n, session);
                    assertEquals(n != 4, step.planning().plan().feasible());
                    work += step.searchWork();
                }
                var restored = CraftPlannerV3.solve(graph, "T", 6, session);
                assertEquals(CraftPlannerV3.Path.REUSED, restored.path());
                assertTrue(work <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
                var plan = restored.planning().plan();
                assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "T", 6));
                assertEquals(2, plan.usedStock().get("R"));
                assertEquals(wide ? depth + 1 : 1, plan.usedStock().size());
                assertEquals(wide ? 2 : depth + 2, plan.firings().size());
                assertTrue(CraftPlannerV3.plan(graph, "T", 6).feasible());
            }
        }
    }

    @Test
    void aggregateDuplicateSlotsAndExpandTheirExactOriginalMultiplicities() {
        var joint = CraftPattern.weighted("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3)), null, 7);
        var intermediate = CraftPattern.weighted("P", 2, List.of(of("A", 1)), List.of(), null, 3);
        var graph = CraftGraph.<String>builder().stock("R", 2).stock("D", 15).stock("E", 7)
                .pattern(joint).pattern(intermediate)
                .pattern("T", 1, List.of(of("P", 1), of("P", 1), of("C", 1), of("D", 2), of("E", 1))).build();
        var result = largest(graph, 8);
        assertNotNull(result);
        assertEquals(6, result.amount());
        var plan = result.plan();
        assertEquals(Map.of("R", 2L, "D", 12L, "E", 6L), plan.usedStock());
        assertEquals(Map.of(joint, 2L, intermediate, 6L, graph.patternsFor("T").getFirst(), 6L), plan.firings());
        assertEquals(38L, plan.executionCount().longValueExact());
    }

    @Test
    void projectedJointSearchCarriesItsMaximumProofAfterOriginalReplay() {
        int parts = 14;
        var builder = CraftGraph.<String>builder().stock("R", 2 * parts + 12).stock("S", 1);
        var slots = new ArrayList<>(List.of(of("R", 1), of("R", 1)));
        for (int i = 0; i < parts; i++) {
            String a = "A" + i, b = "B" + i;
            builder.pattern(a, 4, List.of(of("R", 1)), List.of(CraftOutput.of(b, 3)))
                    .pattern(a, 2, List.of(of("S", 1)), List.of(CraftOutput.of(b, 1)));
            slots.add(of(a, 1));
            slots.add(of(b, 1));
        }
        var graph = builder.pattern("T", 1, slots).build();
        var result = largest(graph, 8);
        assertNotNull(result);
        assertEquals(6, result.amount());
        assertTrue(result.maximum());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", 6));
    }

    @Test
    void exactWideJointSearchUsesTheQuantityProjectionForItsFullRequest() {
        int parts = 14;
        var builder = CraftGraph.<String>builder().stock("R", 2 * parts + 12).stock("S", 1);
        var slots = new ArrayList<>(List.of(of("R", 1), of("R", 1)));
        for (int i = 0; i < parts; i++) {
            String a = "A" + i, b = "B" + i;
            builder.pattern(a, 4, List.of(of("R", 1)), List.of(CraftOutput.of(b, 3)))
                    .pattern(a, 2, List.of(of("S", 1)), List.of(CraftOutput.of(b, 1)));
            slots.add(of(a, 1));
            slots.add(of(b, 1));
        }
        var graph = builder.pattern("T", 1, slots).build();
        var index = PrimaryInputIndex.build(graph, "T");
        assertFalse(V3BulkMix.admitsJoint(index));

        var plan = new V3QuantitySearch<>(graph, "T", index, null,
                new CraftPlannerV2.SharedCounterBudget(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET)).exact(6);

        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "T", 6));
    }

    @Test
    void preserveStockBatchRoundingAndRawInputsSharedWithACoProducer() {
        for (int stocked = 0; stocked <= 2; stocked++) {
            for (int raw = 2; raw <= 10; raw++) {
                var graph = CraftGraph.<String>builder().stock("R", raw).stock("P", stocked)
                        .pattern("T", 1, List.of(of("P", 1), of("C", 1), of("R", 1)))
                        .pattern("P", 2, List.of(of("A", 2)))
                        .pattern("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3))).build();
                // Even a stocked P can be made again to justify a C-generating A batch.
                int best = 0;
                for (int n = 1; n <= 8; n++) for (int p = 1; p <= (n + 1) / 2; p++) {
                    int batches = (p + 1) / 2;
                    if (2 * p + stocked >= n && 3 * batches >= n && n + batches <= raw) best = n;
                }
                var result = largest(graph, 8);
                assertNotNull(result);
                assertEquals(best, result.amount(), "stock=" + stocked + " raw=" + raw);
                assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", best));
            }
        }
    }

    @Test
    void duplicateRegistrationsRetainOneFinalBatchAndOneExpansion() {
        var producer = new CraftPattern<>("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3)), "joint");
        var tag = CraftPattern.tagConversion("A", "tag", "binding");
        var builder = CraftGraph.<String>builder().stock("R", 2)
                .pattern(producer).pattern(producer).pattern(tag).pattern(tag);
        String head = "tag";
        for (int i = 0; i < 32; i++) {
            var route = new CraftPattern<>("K" + i, 1, List.of(of(head, 1)), "shared");
            builder.pattern(route).pattern(route);
            head = route.output();
        }
        var graph = builder.pattern("T", 1, List.of(of(head, 1), of("C", 1))).build();
        for (int amount : new int[]{4, 8}) {
            int expected = amount == 4 ? 3 : 6;
            var session = new CraftPlannerV3.Session<String>();
            session.preparePartial(amount);
            assertFalse(CraftPlannerV3.solve(graph, "T", amount, session).planning().plan().feasible());
            assertEquals(expected, session.certifiedAmountBelow(amount));
            var selected = CraftPlannerV3.solve(graph, "T", expected, session);
            assertEquals(CraftPlannerV3.Path.REUSED, selected.path());
            var plan = selected.planning().plan();
            assertEquals(expected, plan.firings().get(tag).longValue());
            assertEquals(expected / 3, plan.firings().get(producer).longValue());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "T", expected));
        }
    }

    @Test
    void rejectOverflowCyclesAndInsufficientWorkWithoutChangingStock() {
        var overflow = CraftGraph.<String>builder().stock("R", 1)
                .pattern("T", 1, List.of(of("P", Sat.SAT - 1), of("C", 1)))
                .pattern("P", 1, List.of(of("A", 2)))
                .pattern("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3))).build();
        assertNull(largest(overflow, 8));
        var cyclic = CraftGraph.<String>builder().stock("R", 2)
                .pattern("T", 1, List.of(of("A", 1), of("C", 1)))
                .pattern("A", 4, List.of(of("T", 1), of("R", 1)), List.of(CraftOutput.of("C", 3))).build();
        assertNull(largest(cyclic, 8));
        var budget = new CraftPlannerV3.Budget(4_096);
        assertNull(V3QuantityProjection.largest(overflow, "T", 8, PrimaryInputIndex.build(overflow, "T"), budget));
        assertEquals(0, budget.used);
        assertEquals(1, overflow.stock("R"));
    }
}
