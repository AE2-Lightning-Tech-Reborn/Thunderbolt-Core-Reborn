package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class CraftPlannerV3Test {
    private static CraftPlan<String> recover(CraftGraph<String> graph, long amount) {
        return V3RoutePolicy.tryPlan(graph, "X", amount, new CraftPlannerV3.Budget(10_000));
    }

    @Test
    void privateToolsUseOnlyTheOrderedAllocator() {
        var source = new ReusableStockSource("machine", "tool");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ore", 1), CraftInput.returnedFrom("tool", 1, source)))
                .stock("ore", 4).reusableStock("machine", "tool", 1).build();
        var result = CraftPlannerV3.solve(graph, "X", 4);
        assertEquals(CraftPlannerV3.Path.FIXED, result.path());
        assertEquals(Set.of(CraftPlannerV3.Path.FIXED), result.attempts());
        assertTrue(result.planning().plan().feasible());
        assertFalse(result.planning().plan().usedReusableStock().isEmpty());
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
        assertFalse(above.planning().plan().feasible());
        assertFalse(above.planning().plan().missing().isEmpty());
        var supplied = graph.withAdditionalStock(above.planning().plan().missing());
        assertTrue(CraftPlannerV3.plan(supplied, "X", 2).feasible());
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
    void oneCalculationSharesTheWorkCeilingAcrossQuantities() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("A", 1))).pattern("X", 3, List.of(of("B", 1)))
                .stock("A", 2).stock("B", 2).build();
        var session = new CraftPlannerV3.Session<String>(8);
        int total = 0;
        for (int goal : new int[]{8, 9, 10, 11}) {
            var result = CraftPlannerV3.solve(graph, "X", goal, session);
            total += result.searchWork();
            assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
            assertTrue(total <= 8);
            if (goal <= 10) assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
        }
        assertTrue(total > 0);
    }

    @Test
    void mixesTwoWholeBatchesWithoutAllocatingAnOrientation() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("A", 1))).pattern("X", 3, List.of(of("B", 1)))
                .stock("A", 1).stock("B", 1).build();
        var result = CraftPlannerV3.solve(graph, "X", 5);
        assertEquals(Map.of("A", 1L, "B", 1L), result.planning().plan().usedStock());
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.INTEGER_SEARCH));
        assertFalse(result.attempts().contains(CraftPlannerV3.Path.FIXED));
    }

    @Test
    void directCostSearchRetainsACompleteWitnessOnCutoffAndReducesWholeBatches() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("X", 4, List.of(of("ore", 2)))
                .stock("ore", 4).build();
        var search = V3MaterialSearch.compile(graph, "X");
        assertNotNull(search);
        var initial = CraftPlannerV3.replay(graph, Map.of(graph.patternsFor("X").getFirst(), 4L), "X", 4);
        assertNotNull(initial);
        var cutoff = search.reduceCost(4, initial, new CraftPlannerV3.Budget(0));
        assertSame(initial, cutoff.plan());
        assertFalse(cutoff.completed());
        var result = search.reduceCost(4, initial, new CraftPlannerV3.Budget(100));
        assertTrue(result.completed());
        var improved = result.plan();
        assertEquals(BigInteger.ONE, improved.executionCount());
        assertEquals(Map.of("ore", 2L), improved.usedStock());
        assertEquals(Map.of("ore", 4L), initial.usedStock());
    }

    @Test
    void bulkAssemblyAvoidsMultiplyingDemandAtEachLayer() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part", 3), of("wire", 2)), List.of(CraftOutput.of("slag", 1)))
                .pattern("X", 4, List.of(of("part", 1), of("part", 1), of("wire", 2)))
                .pattern("part", 1, List.of(of("ore", 1)))
                .pattern("wire", 1, List.of(of("ore", 1)))
                .stock("ore", 1_000_000).build();
        var plan = recover(graph, 1_000_000);
        assertNotNull(plan);
        assertEquals(250_000L, plan.firings().get(graph.patternsFor("X").getLast()));
        assertEquals(Map.of("ore", 1_000_000L), plan.usedStock());
        assertNull(recover(graph, 1_000_001));
    }

    @Test
    void wideAssemblyKeepsCheaperIndependentRoutesWhenJointBatchesAreExpensive() {
        var builder = CraftGraph.<String>builder();
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 16; i++) {
            String part = "P" + i;
            inputs.add(of(part, 1));
            builder.stock(part, 1).pattern(part, 1, List.of(of("ore", 1)));
            // A large reachable catalogue, with only two productive choices per pair.
            for (int route = 0; route < 64; route++) {
                String raw = "absent-" + i + "-" + route;
                builder.pattern(part, 1, List.of(of(raw, 1), of("ore", 1)));
            }
            if (i % 2 == 0) {
                builder.pattern(CraftPattern.weighted(part, 1, List.of(of("ore", 2)),
                        List.of(CraftOutput.of("P" + (i + 1), 1)), "pair" + i, 3));
            }
        }
        var base = builder.pattern("X", 1, inputs).build();
        var graph = base.withAdditionalStock(Map.of("ore", 16L));
        var result = CraftPlannerV3.solve(graph, "X", 2);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.JOINT_OUTPUT));
        assertEquals(CraftPlannerV3.Path.PRICED, result.path());
        var plan = result.planning().plan();
        assertTrue(plan.feasible());
        assertEquals(BigInteger.valueOf(18), plan.executionCount());
        assertEquals(16L, plan.usedStock().get("ore"));
        assertFalse(CraftPlannerV3.plan(base.withAdditionalStock(Map.of("ore", 15L)), "X", 2).feasible());
    }

    @Test
    void repairingAPreviewReservesDirectDrawsAndReassignsCompetingTags() {
        var broadA = CraftPattern.tagConversion("A", "broad", "a");
        var broadB = CraftPattern.tagConversion("B", "broad", "b");
        var narrow = CraftPattern.tagConversion("A", "narrow", "n");
        var assembly = new CraftPattern<>("X", 1,
                List.of(of("A", 1), of("broad", 1), of("narrow", 1)), "x");
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(broadA)
                .pattern(broadB).pattern(narrow).stock("A", 2).stock("B", 1).build();
        var preview = new CraftPlan<>(true, false, Map.of(assembly, 1L, broadA, 1L), Map.of("A", 2L),
                Map.of(), Map.of("narrow", 1L), Map.of("X", 1L), 3, false);
        var flow = BoundedIntegerLinearSolver.WorkBudget.unlimited();
        assertNull(V3TagRepair.tryPlan(graph, "X", 1, preview, new CraftPlannerV3.Budget(0), flow));
        var fixed = V3TagRepair.tryPlan(graph, "X", 1, preview, new CraftPlannerV3.Budget(100), flow);
        assertNotNull(fixed);
        assertEquals(Map.of(assembly, 1L, broadB, 1L, narrow, 1L), fixed.firings());
        assertEquals(Map.of("A", 2L, "B", 1L), fixed.usedStock());
        assertEquals(BigInteger.ONE, fixed.executionCount());
        assertEquals(Map.of(assembly, 1L, broadA, 1L), preview.firings());
        var shortGraph = graph.withStockLimits(Map.of("A", 1L, "B", 1L));
        assertNull(V3TagRepair.tryPlan(shortGraph, "X", 1, preview, new CraftPlannerV3.Budget(100), flow));
    }

    @Test
    void tagRepairRejectsAnUnseededByproductCycleEvenWhenFlowBalances() {
        var conversion = CraftPattern.tagConversion("A", "tag", "conversion");
        var cycle = new CraftPattern<>("X", 1, List.of(of("tag", 1)), List.of(CraftOutput.of("A", 1)), "x");
        var graph = CraftGraph.<String>builder().pattern(cycle).pattern(conversion).build();
        var preview = new CraftPlan<>(true, false, Map.of(cycle, 1L), Map.of(), Map.of(),
                Map.of("tag", 1L), Map.of("X", 1L), 2, false);
        assertNull(V3TagRepair.tryPlan(graph, "X", 1, preview, new CraftPlannerV3.Budget(100),
                BoundedIntegerLinearSolver.WorkBudget.unlimited()));
    }

    @Test
    void exactBatchesReassignTagMembersAfterReservingTheDirectDraw() {
        var a = CraftPattern.tagConversion("A", "metal", "A");
        var b = CraftPattern.tagConversion("B", "metal", "B");
        var bulk = new CraftPattern<>("part", 4, List.of(of("metal", 4)), "bulk");
        var graph = CraftGraph.<String>builder().pattern(a).pattern(b).pattern(bulk)
                .pattern("part", 1, List.of(of("metal", 1)))
                .pattern("X", 1, List.of(of("part", 1), of("A", 1)))
                .stock("A", 8).stock("B", 8).build();
        var result = CraftPlannerV3.solve(graph, "X", 8);
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Path.UNIT_FLOW, result.path());
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.REDUCED));
        assertEquals(BigInteger.TEN, plan.executionCount());
        assertEquals(Map.of("A", 8L, "B", 8L), plan.usedStock());
        assertEquals(2L, plan.firings().get(bulk));
        assertEquals(8L, plan.firings().get(b));
        assertFalse(plan.firings().containsKey(a));
        assertFalse(CraftPlannerV3.plan(graph, "X", 9).feasible());
    }

    @Test
    void costOrderKeepsOriginalIdsAndAReplayedMixOnCutoff() {
        var unit = new CraftPattern<>("X", 1, List.of(of("A", 1)), "unit");
        var heavy = CraftPattern.weighted("X", 8, List.of(of("C", 1)), List.of(), "heavy", 9);
        var cheap = new CraftPattern<>("X", 4, List.of(of("B", 1), of("B", 1)), "cheap");
        var graph = CraftGraph.<String>builder().pattern(unit).pattern(heavy).pattern(cheap)
                .stock("A", 8).stock("B", 4).stock("C", 1).build();
        var search = V3MaterialSearch.compile(graph, "X");
        var initial = CraftPlannerV3.replay(graph, Map.of(unit, 8L), "X", 8);
        var partial = search.reduceCost(8, initial, new CraftPlannerV3.Budget(2));
        assertFalse(partial.completed());
        assertEquals(Map.of(cheap, 2L), partial.plan().firings());
        assertEquals(Map.of("B", 4L), partial.plan().usedStock());
        assertEquals(Map.of(unit, 8L), initial.firings());
        var full = search.reduceCost(8, initial, new CraftPlannerV3.Budget(100));
        assertTrue(full.completed());
        assertEquals(partial.plan(), full.plan());
    }

    @Test
    void singleRouteAndCompressionUseDifferentComponents() {
        var chain = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 2))).stock("A", 2).build();
        var simple = CraftPlannerV3.solve(chain, "X", 1);
        assertEquals(Set.of(CraftPlannerV3.Path.DAG), simple.attempts());
        var conversion = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 10)))
                .pattern("A", 9, List.of(of("block", 1)))
                .pattern("block", 1, List.of(of("A", 9)))
                .stock("A", 1).stock("block", 1).build();
        var result = CraftPlannerV3.solve(conversion, "X", 1);
        assertEquals(Set.of(CraftPlannerV3.Path.MATERIAL_BALANCE), result.attempts());
        assertEquals(Map.of("A", 1L, "block", 1L), result.planning().plan().usedStock());
        assertEquals(BigInteger.TWO, result.planning().plan().executionCount());
    }

    @Test
    void admissionRejectionIsNotAProofOrASearch() {
        int limit = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
        org.junit.jupiter.api.Assumptions.assumeTrue(limit <= 1_000_000);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, Collections.nCopies(limit, of("A", 1)))
                .stock("A", limit).build();
        var result = CraftPlannerV3.solve(graph, "X", 1);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, result.status());
        assertEquals(CraftPlannerV3.Path.CUTOFF, result.path());
        assertTrue(result.attempts().isEmpty());
        assertEquals(0, result.planning().diagnostics().planRuns());
        assertEquals(0, result.searchWork());
        assertTrue(result.planning().plan().budgetExhausted());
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
                var composed = CraftPlannerV3.solve(graph, "X", 1);
                assertTrue(composed.planning().plan().feasible());
                assertFalse(composed.attempts().contains(CraftPlannerV3.Path.FIXED));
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
