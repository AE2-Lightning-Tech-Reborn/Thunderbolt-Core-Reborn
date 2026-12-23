package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3DeepFrontierTest {
    private static List<CraftInput<String>> oversizedInputs(String key) {
        int limit = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
        assumeTrue(limit <= 1_000_000);
        return Collections.nCopies(limit, of(key, 1));
    }

    @Test
    void emptyStockOversizedGraphProvesInfeasibleOnlyWithoutInputFreePatterns() {
        var base = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("mid", 1)))
                .pattern("mid", 1, oversizedInputs("dust"))
                .build();
        assertFalse(base.hasInputFreePattern());
        var proven = CraftPlannerV3.solve(base, "X", 10);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, proven.status());
        assertEquals(CraftPlannerV3.Path.CAPACITY, proven.path());
        assertFalse(proven.planning().plan().feasible());
        assertFalse(proven.planning().plan().missing().isEmpty());

        var withGenerator = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("mid", 1)))
                .pattern("mid", 1, oversizedInputs("dust"))
                .pattern("free", 1, List.of())
                .build();
        assertTrue(withGenerator.hasInputFreePattern());
        var unresolved = CraftPlannerV3.solve(withGenerator, "X", 10);
        assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, unresolved.status());

        var solvableGenerator = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("free", 1)))
                .pattern("X", 1, List.of(of("mid", 1)))
                .pattern("mid", 1, oversizedInputs("dust"))
                .pattern("free", 1, List.of())
                .build();
        var solved = CraftPlannerV3.solve(solvableGenerator, "X", 10);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, solved.status());
        assertNotNull(CraftPlannerV3.replay(solvableGenerator, solved.planning().plan().firings(), "X", 10));
    }

    @Test
    void deepFrontierSolvesDeepNarrowChainAndRecoversSharedLeafOverdraw() {
        var builder = CraftGraph.<String>builder();
        builder.pattern("X", 1, List.of(of("branchA", 1), of("branchB", 1)));
        // Deep 20-step chain for branchA with wide dead decoys on top layers
        builder.pattern("branchA", 1, List.of(of("a0", 1)));
        for (int i = 0; i < 20; i++) {
            String cur = "a" + i;
            String next = "a" + (i + 1);
            if (i < 4) {
                for (int d = 0; d < 12; d++) {
                    builder.pattern(cur, 1, List.of(of("dead_" + i + "_" + d, 1)));
                    builder.pattern("dead_" + i + "_" + d, 1, List.of(of("missing_leaf", 1)));
                }
            }
            builder.pattern(cur, 1, List.of(of(next, 1)));
        }
        // Both a20 and branchB can use scarce shared leaf "shared" (stock 1), while branchB also has "alt"
        builder.pattern("a20", 1, List.of(of("shared", 1)));
        builder.pattern("branchB", 1, List.of(of("shared", 1)));
        builder.pattern("branchB", 1, List.of(of("alt", 1)));
        var graph = builder.stock("shared", 1).stock("alt", 10).build();

        var plan = V3DeepFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(65_536));
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
        assertEquals(1L, plan.usedStock().get("shared"));
        assertEquals(1L, plan.usedStock().get("alt"));
    }

    @Test
    void stockedTagMemberOnTheStackCannotCloseACycle() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 2)))
                .pattern("A", 2, List.of(of("tag", 1)))
                .pattern(CraftPattern.tagConversion("A", "tag", null))
                .pattern("A", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1)))
                .stock("A", 1).stock("ore", 1).build();
        var plan = V3DeepFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(4_096));
        assertNotNull(plan);
        assertEquals(Map.of("A", 1L, "ore", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
    }

    @Test
    void tagDemandReachesAnAlreadyCraftedMemberBeforeBatchRounding() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 2), of("tag", 1)))
                .pattern(CraftPattern.tagConversion("A", "tag", null))
                .pattern("A", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1)))
                .stock("A", 1).stock("ore", 2).build();
        var plan = V3DeepFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(4_096));
        assertNotNull(plan);
        assertEquals(Map.of("A", 1L, "ore", 2L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
    }

    @Test
    void oneDifferentFirstChoiceCanKeepAStockThatTheFailedBillExcluded() {
        // All slots fit separately. Most routes take the same unit twice.
        // Banning all three overdrawn ores also bans the only paid route.
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 128; i++) {
            String a = "A" + i, b = "B" + i, c = "C" + i;
            builder.stock(a, 1).stock(b, 1).stock(c, 1)
                    .pattern("X", 1, List.of(of(a, 1), of(a, 1), of(b, 1), of(b, 1), of(c, 1), of(c, 1)));
            if (i == 0) {
                builder.stock("a", 1).stock("b", 1).stock("c", 1)
                        .pattern("X", 1, List.of(of(a, 1), of("a", 1), of(b, 1), of("b", 1), of(c, 1), of("c", 1)));
            }
        }
        var graph = builder.build();
        var shared = new CraftPlannerV3.Budget(1_024);
        var cut = V3DeepFrontier.shortlist(graph, "X", 1, shared);
        assertNull(cut.plan());
        assertTrue(cut.canResume());
        var tiny = shared.slice(1);
        assertNull(cut.widen(tiny));
        assertTrue(tiny.used <= 1);
        var plan = cut.widen(shared.slice(shared.remaining()));
        assertNotNull(plan);
        assertEquals(Map.of("A0", 1L, "B0", 1L, "C0", 1L, "a", 1L, "b", 1L, "c", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
        assertFalse(shared.refused);
    }

    @Test
    void unchangedLargeFiringCountsStopAtTheSameRoundAsSmallCounts() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ore", 1))).stock("ore", 1).build();
        var small = new CraftPlannerV3.Budget(4_096);
        var large = new CraftPlannerV3.Budget(4_096);
        assertNull(V3DeepFrontier.tryPlan(graph, "X", 2, small));
        assertNull(V3DeepFrontier.tryPlan(graph, "X", 1_000_000_000_000L, large));
        assertEquals(small.used, large.used);
    }

    @Test
    void deepSearchSkipsAnUnaffordableRouteBeforeItDisplacesThePayableOne() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 10_000, Collections.nCopies(10_000, of("ore", 1)))
                .pattern("X", 1, List.of(of("dust", 1)))
                .stock("ore", 10_000).stock("dust", 1).build();
        var budget = new CraftPlannerV3.Budget(256);
        var plan = V3DeepFrontier.tryPlan(graph, "X", 1, budget);
        assertNotNull(plan);
        assertEquals(Map.of("dust", 1L), plan.usedStock());
        assertFalse(budget.refused);
    }

    @Test
    void candidateRejectedAtTheLastSlotStillPaysForItsScan() {
        var inputs = new java.util.ArrayList<>(Collections.nCopies(4_096, of("ore", 1)));
        inputs.add(of("missing", 1));
        var graph = CraftGraph.<String>builder().stock("ore", 4_096)
                .pattern("X", 1, inputs)
                .pattern("X", 1, List.of(of("absent", 1))).build();
        var budget = new CraftPlannerV3.Budget(8_192);
        assertNull(V3DeepFrontier.tryPlan(graph, "X", 1, budget));
        assertTrue(budget.used >= 4_096 / 32);
        assertFalse(budget.refused);
    }

    @Test
    void repeatedInputScanObservesCancellationWithinOneBlock() {
        class InterruptingKey {
            int visits;
            boolean armed;

            @Override
            public int hashCode() {
                if (armed && ++visits == 1) Thread.currentThread().interrupt();
                return 7;
            }
        }
        var ore = new InterruptingKey();
        var graph = CraftGraph.<Object>builder().stock(ore, 10_000)
                .pattern("X", 1, Collections.nCopies(10_000, of(ore, 1)))
                .pattern("X", 1, List.of(of("missing", 1))).build();
        ore.armed = true;
        try {
            assertThrows(CancellationException.class, () ->
                    V3DeepFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(32_768)));
        } finally {
            Thread.interrupted();
        }
        // Two lookups per input, for producers and ordinary stock.
        assertTrue(ore.visits <= 2 * 256);
    }

    @Test
    void deepFrontierImprovePlanSwitchesToCheaperBulkAlternative() {
        var unit = new CraftPattern<>("part", 1, List.of(of("oreA", 1)), "unit");
        var bulk = new CraftPattern<>("part", 64, List.of(of("oreB", 1)), "bulk");
        var root = new CraftPattern<>("X", 1, List.of(of("part", 64)), "assemble");
        var graph = CraftGraph.<String>builder()
                .pattern(root).pattern(unit).pattern(bulk)
                .stock("oreA", 100_000).stock("oreB", 100)
                .build();

        var plan = V3DeepFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(32_768));
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
        assertEquals(BigInteger.valueOf(2), plan.executionCount());
        assertEquals(1L, plan.firings().get(bulk));
    }

    @Test
    void supplyPricesNonRootUnitPriceUsesFullOutputAmountAndRepricesOverdrawnLeaves() {
        var slowFluid = new CraftPattern<>("fluid", 1, List.of(of("rawA", 1)), "slow");
        var bulkFluid = new CraftPattern<>("fluid", 1000, List.of(of("rawB", 1)), "bulk");
        var root = new CraftPattern<>("X", 1, List.of(of("fluid", 1000)), "root");
        var graph = CraftGraph.<String>builder()
                .pattern(root).pattern(slowFluid).pattern(bulkFluid)
                .stock("rawA", 10_000).stock("rawB", 10)
                .build();
        var index = ConsumptionIndex.build(graph, "X");
        assertNotNull(index);
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 1,
                null, null, null, new CraftPlannerV3.Budget(8_192));
        assertNotNull(plan);
        assertEquals(BigInteger.valueOf(2), plan.executionCount());
        assertEquals(1L, plan.firings().get(bulkFluid));

        // Both branches can switch suppliers when the shared stock runs out.
        var b1Cheap = new CraftPattern<>("b1", 1, List.of(of("l1", 10)), "b1_l1");
        var b1Alt = new CraftPattern<>("b1", 1, List.of(of("l2", 10)), "b1_l2");
        var b2Cheap = new CraftPattern<>("b2", 1, List.of(of("l1", 10)), "b2_l1");
        var b2Alt = new CraftPattern<>("b2", 1, List.of(of("l3", 10)), "b2_l3");
        var combine = new CraftPattern<>("X", 1, List.of(of("b1", 1), of("b2", 1)), "combine");
        var contended = CraftGraph.<String>builder()
                .pattern(combine).pattern(b1Cheap).pattern(b1Alt).pattern(b2Cheap).pattern(b2Alt)
                .stock("l1", 10).stock("l2", 10).stock("l3", 10)
                .build();
        var idx2 = ConsumptionIndex.build(contended, "X");
        assertNotNull(idx2);
        var recovered = V3SupplyPrices.recover(contended, idx2, Map.of(), "X", 1,
                null, null, null, new CraftPlannerV3.Budget(8_192));
        assertNotNull(recovered);
        assertTrue(recovered.feasible());
        assertNotNull(CraftPlannerV3.replay(contended, recovered.firings(), "X", 1));
    }

    @Test
    void largePricesAppendsWideReadyShortcutWithoutEvictingLegacyRoutes() {
        var builder = CraftGraph.<String>builder();
        // 40 bulk unstocked routes that fill legacyHeap (MAX_CHOICES = 32)
        for (int i = 0; i < 40; i++) {
            builder.pattern("X", 64, List.of(of("u" + i, 1)));
            builder.pattern("u" + i, 1, List.of(of("dead" + i, 1)));
        }
        // Route #41 has smaller batch (output 1) so it falls outside top 32 legacyHeap,
        // but its input is directly stocked and should be appended post-BFS via readyExtras.
        var ready = new CraftPattern<>("X", 1, List.of(of("stocked_raw", 1)), "ready");
        builder.pattern(ready).stock("stocked_raw", 100);
        var graph = builder.build();

        var plan = new V3LargePrices<>(graph, 4, new CraftPlannerV3.Budget(32_768))
                .tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertEquals(Map.of(ready, 4L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 4));
    }

    @Test
    void consumptionIndexWideByproductStampDedupAndPrimaryOnlyMode() {
        var byproducts = new java.util.ArrayList<CraftOutput<String>>();
        for (int i = 0; i < 40; i++) {
            byproducts.add(CraftOutput.of("side_" + (i % 25), 1));
        }
        byproducts.add(CraftOutput.of("X", 2));
        var wide = new CraftPattern<>("X", 1, List.of(of("raw", 1)), byproducts, "wide");
        assertTrue(wide.isOrdinaryBounded());
        assertFalse(wide.hasUnboundedInputs());
        var projected = wide.projectMaterials(wide.inputs(), List.of());
        assertTrue(projected.byproducts().isEmpty());
        assertSame(projected, projected.projectMaterials(projected.inputs(), List.of()));

        var graph = CraftGraph.<String>builder().pattern(wide).stock("raw", 10).build();
        var full = ConsumptionIndex.build(graph, "X");
        assertNotNull(full);
        assertEquals(3.0, full.outAmount[0]);
        assertEquals(25, full.sideStart[1] - full.sideStart[0]);

        var primary = ConsumptionIndex.build(graph, "X", 0, 0, 0, 0, true);
        assertNotNull(primary);
        assertNull(primary.sideStart);
        assertEquals(0, primary.sideKey.length);
    }

    @Test
    void primaryInputIndexMultiChunkExpansionPreservesExactEdges() {
        var builder = CraftGraph.<String>builder();
        builder.pattern("X", 1, List.of(of("a", 1)));
        builder.pattern("X", 1, List.of(of("b", 1)));
        // > 4096 input edges to span multiple IntChunks slabs
        var inputs = new java.util.ArrayList<CraftInput<String>>(128);
        for (int i = 0; i < 128; i++) inputs.add(of("leaf_" + i, 1));
        for (int r = 0; r < 40; r++) builder.pattern("a", 1, inputs);
        builder.pattern("b", 1, List.of(of("leaf_0", 1)));
        var graph = builder.build();

        var scan = PrimaryInputIndex.scanReachable(graph, "X", 65_536);
        assertNotNull(scan.index());
        assertEquals(43, scan.patternCount());
        assertEquals(2 + 40 * 128 + 1, scan.inputCount());
        assertEquals(scan.inputCount(), scan.index().inputStarts[scan.patternCount()]);
        assertEquals(scan.inputCount(), scan.index().inputKeys.length);
    }

    @Test
    void compactGeneralRelaxationMatchesGenericPathOnSelfConsumingAndWeightedPatterns() {
        var expensive = new CraftPattern<>("A", 1, List.of(of("raw", 5)), "expensive");
        var weightedBulk = CraftPattern.weighted("A", 10, List.of(of("raw", 1)), List.of(), "bulk", 2);
        var selfBoost = new CraftPattern<>("A", 3, List.of(of("A", 1), of("raw", 1)), "self-boost");
        var makeTarget = new CraftPattern<>("TARGET", 1, List.of(of("A", 1)), "make-target");

        var smallBuilder = CraftGraph.<String>builder()
                .pattern(expensive).pattern(weightedBulk).pattern(selfBoost).pattern(makeTarget)
                .stock("A", 1).stock("raw", 100);
        var largeBuilder = CraftGraph.<String>builder()
                .pattern(expensive).pattern(weightedBulk).pattern(selfBoost).pattern(makeTarget)
                .stock("A", 1).stock("raw", 100);
        // Unfunded padding routes push fullTopology edge count past CONSUMER_META_MIN_EDGES (4096).
        var padInputs = new java.util.ArrayList<CraftInput<String>>(64);
        for (int i = 0; i < 64; i++) padInputs.add(of("pad_" + i, 1));
        for (int r = 0; r < 70; r++) largeBuilder.pattern("TARGET", 1, padInputs);

        var smallGraph = smallBuilder.build();
        var largeGraph = largeBuilder.build();
        assertNull(ConsumptionIndex.build(smallGraph, "TARGET").fullTopology().consumerMeta());
        assertNotNull(ConsumptionIndex.build(largeGraph, "TARGET").fullTopology().consumerMeta());

        for (var graph : List.of(smallGraph, largeGraph)) {
            var initial = CraftPlannerV3.replay(graph, Map.of(makeTarget, 20L, expensive, 19L), "TARGET", 20);
            assertNotNull(initial);
            var optimized = FeasibleConsumptionOptimizer.optimize(graph, "TARGET", 20, initial, 64,
                    candidate -> CraftPlannerV3.solve(candidate, "TARGET", 20).planning().plan());
            assertTrue(optimized.improvements() > 0);
            var plan = optimized.plan();
            assertEquals(Map.of(makeTarget, 20L, weightedBulk, 2L), plan.firings());
            assertEquals(BigInteger.valueOf(24), plan.executionCount());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "TARGET", 20));
            var solved = CraftPlannerV3.solve(graph, "TARGET", 20);
            assertEquals(CraftPlannerV3.Status.FEASIBLE, solved.status());
            assertEquals(plan.firings(), solved.planning().plan().firings());
        }
    }
}
