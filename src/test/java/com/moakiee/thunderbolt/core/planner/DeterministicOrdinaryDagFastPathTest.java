package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class DeterministicOrdinaryDagFastPathTest {

    @Test
    void eightLayerChainSkipsPreparedGraphAndMatchesFullPreparation() throws Exception {
        CraftGraph.Builder<String> builder = CraftGraph.builder();
        for (int layer = 0; layer < 8; layer++) {
            builder.pattern(new CraftPattern<>(
                    "L" + layer, 1, List.of(CraftInput.of("L" + (layer + 1), 2)), "p" + layer));
        }
        builder.stock("L8", 256);
        CraftGraph<String> graph = builder.build();

        var fastSession = new CraftPlannerV2.PlanningSession<String>();
        var fast = CraftPlannerV2.planDetailed(graph, "L0", 1, fastSession);
        var full = planForcingFull(graph, "L0", 1);

        assertTrue(fast.plan().feasible());
        assertPlansEqual(full.plan(), fast.plan());
        assertTrue(preparedMap(fastSession).isEmpty(), "fast path must skip PreparedGraph compilation");
        assertEquals(1, fast.diagnostics().planRuns());
        assertEquals(1, fast.diagnostics().compiledOrientations());
        assertEquals(0, fast.diagnostics().reusedCompilations());
        assertEquals(9, fast.diagnostics().reachableItems());
        assertEquals(8, fast.diagnostics().reachablePatterns());
        assertEquals(8, fast.diagnostics().inputEdges());
        assertEquals(0, fast.diagnostics().contendedOutputs());
        assertEquals(9, fast.plan().itemsProcessed());
    }

    @Test
    void sharedBatchedIntermediateAggregatesDemandBeforeCeiling() throws Exception {
        // Target -> A (2), B (3); A -> M (3), B -> M (2); M (batch 4) -> raw (5)
        // Total demand on M = 2*3 + 3*2 = 12 (3 batches of 4, NOT ceil(6/4)+ceil(6/4)=4)
        CraftPattern<String> pT = new CraftPattern<>("T", 1,
                List.of(CraftInput.of("A", 2), CraftInput.of("B", 3)), "T");
        CraftPattern<String> pA = new CraftPattern<>("A", 1, List.of(CraftInput.of("M", 3)), "A");
        CraftPattern<String> pB = new CraftPattern<>("B", 1, List.of(CraftInput.of("M", 2)), "B");
        CraftPattern<String> pM = new CraftPattern<>("M", 4, List.of(CraftInput.of("raw", 5)), "M");
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(pT).pattern(pA).pattern(pB).pattern(pM)
                .stock("raw", 15).build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var fast = CraftPlannerV2.planDetailed(graph, "T", 1, session);
        var full = planForcingFull(graph, "T", 1);

        assertTrue(fast.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertPlansEqual(full.plan(), fast.plan());
        assertEquals(3L, fast.plan().firings().get(pM));
        assertEquals(12L, fast.plan().grossDemand().get("M"));
        assertEquals(15L, fast.plan().usedStock().get("raw"));
    }

    @Test
    void duplicateSameKeySlotsAndPartialIntermediateStockMatchFullPath() throws Exception {
        CraftPattern<String> pT = new CraftPattern<>("T", 1,
                List.of(CraftInput.of("M", 2), CraftInput.of("M", 3)), "T");
        CraftPattern<String> pM = new CraftPattern<>("M", 2,
                List.of(CraftInput.of("raw", 3), CraftInput.of("raw", 4)), "M");
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(pT).pattern(pM)
                .stock("M", 1)
                .stock("raw", 14).build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var fast = CraftPlannerV2.planDetailed(graph, "T", 1, session);
        var full = planForcingFull(graph, "T", 1);

        assertTrue(fast.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertPlansEqual(full.plan(), fast.plan());
        assertEquals(5L, fast.plan().grossDemand().get("M"));
        assertEquals(1L, fast.plan().usedStock().get("M"));
        assertEquals(2L, fast.plan().firings().get(pM));
        assertEquals(14L, fast.plan().usedStock().get("raw"));
    }

    @Test
    void stockedTargetAndCoveredIntermediateSkipDownstreamDemand() throws Exception {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("M", 2)))
                .pattern("M", 1, List.of(CraftInput.of("raw", 10)))
                .stock("M", 2).build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var fast = CraftPlannerV2.planDetailed(graph, "T", 1, session);
        var full = planForcingFull(graph, "T", 1);

        assertTrue(fast.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertPlansEqual(full.plan(), fast.plan());
        assertFalse(fast.plan().grossDemand().containsKey("raw"));
        assertEquals(2, fast.plan().itemsProcessed());

        CraftGraph<String> stockedTarget = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 10)))
                .stock("T", 5).build();
        var s2 = new CraftPlannerV2.PlanningSession<String>();
        var fast2 = CraftPlannerV2.planDetailed(stockedTarget, "T", 3, s2);
        var full2 = planForcingFull(stockedTarget, "T", 3);
        assertTrue(fast2.plan().feasible());
        assertTrue(preparedMap(s2).isEmpty());
        assertPlansEqual(full2.plan(), fast2.plan());
        assertEquals(1, fast2.plan().itemsProcessed());
    }

    @Test
    void coveredSingleDirectInputMatchesFullAcrossDeepChainsAndPreservesWeightAndOverproduction() throws Exception {
        for (int depth : new int[] {8, 64, 256}) {
            var builder = CraftGraph.<String>builder();
            CraftPattern<String> root = null;
            for (int i = 0; i < depth; i++) {
                var pattern = i == 0
                        ? CraftPattern.weighted("L0", 4, List.of(CraftInput.of("L1", 3)), List.of(), "root", 7)
                        : new CraftPattern<>("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 1)), "p" + i);
                if (i == 0) root = pattern;
                builder.pattern(pattern);
            }
            var graph = builder.stock("L1", 6).build();

            var session = new CraftPlannerV2.PlanningSession<String>();
            var fast = CraftPlannerV2.planDetailed(graph, "L0", 5, session);
            var full = planForcingFull(graph, "L0", 5);

            assertTrue(fast.plan().feasible());
            assertTrue(preparedMap(session).isEmpty());
            assertPlansEqual(full.plan(), fast.plan());
            assertEquals(Map.of(root, 2L), fast.plan().firings());
            assertSame(root, fast.plan().firings().keySet().iterator().next());
            assertEquals(BigInteger.valueOf(14), fast.plan().executionCount());
            assertEquals(Map.of("L1", 6L), fast.plan().usedStock());
            assertEquals(Map.of("L0", 5L, "L1", 6L), fast.plan().grossDemand());
            assertEquals(2, fast.plan().itemsProcessed());
            assertEquals(1, fast.diagnostics().compiledOrientations());
            assertEquals(0, fast.diagnostics().reusedCompilations());
            assertReplays(graph, "L0", 5, fast.plan());
        }
    }

    @Test
    void coveredIntermediateSessionTransitionsAcrossDownstreamExpansionAndBack() throws Exception {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 8; i++) {
            builder.pattern(new CraftPattern<>("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 2)), "p" + i));
        }
        // L1 covers amount=1 (needs 2) and amount=2 (needs 4); amount=3 needs 6 -> crafts 1 L1 from downstream.
        var graph = builder.stock("L1", 4).stock("L8", 256).build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var covered1 = CraftPlannerV2.planDetailed(graph, "L0", 1, session);
        var expanded = CraftPlannerV2.planDetailed(graph, "L0", 3, session);
        var covered2 = CraftPlannerV2.planDetailed(graph, "L0", 2, session);

        assertTrue(preparedMap(session).isEmpty());
        assertNull(session.state.searchWorkBudget);

        assertTrue(covered1.plan().feasible());
        assertEquals(2, covered1.plan().itemsProcessed());
        assertEquals(1, covered1.diagnostics().compiledOrientations());
        assertEquals(0, covered1.diagnostics().reusedCompilations());
        assertPlansEqual(planForcingFull(graph, "L0", 1).plan(), covered1.plan());
        assertReplays(graph, "L0", 1, covered1.plan());

        assertTrue(expanded.plan().feasible());
        assertEquals(9, expanded.plan().itemsProcessed());
        assertEquals(0, expanded.diagnostics().compiledOrientations());
        assertEquals(1, expanded.diagnostics().reusedCompilations());
        assertPlansEqual(planForcingFull(graph, "L0", 3).plan(), expanded.plan());
        assertReplays(graph, "L0", 3, expanded.plan());

        assertTrue(covered2.plan().feasible());
        assertEquals(2, covered2.plan().itemsProcessed());
        assertEquals(0, covered2.diagnostics().compiledOrientations());
        assertEquals(1, covered2.diagnostics().reusedCompilations());
        assertPlansEqual(planForcingFull(graph, "L0", 2).plan(), covered2.plan());
        assertReplays(graph, "L0", 2, covered2.plan());

        // Earlier returned plans remain intact after subsequent probes on the same session.
        assertEquals(Map.of("L1", 2L), covered1.plan().usedStock());
        assertEquals(Map.of("L0", 1L, "L1", 2L), covered1.plan().grossDemand());
        assertEquals(Map.of("L1", 4L, "L8", 256L), expanded.plan().usedStock());
    }

    @Test
    void coveredIntermediateBoundariesFallThroughToExistingSweepCleanly() throws Exception {
        // 1. Short by one on intermediate -> must produce downstream.
        var shortByOne = CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(CraftInput.of("L1", 2)))
                .pattern("L1", 1, List.of(CraftInput.of("L2", 3)))
                .stock("L1", 1).stock("L2", 3).build();
        var s1 = new CraftPlannerV2.PlanningSession<String>();
        var r1 = CraftPlannerV2.planDetailed(shortByOne, "L0", 1, s1);
        assertTrue(r1.plan().feasible());
        assertTrue(preparedMap(s1).isEmpty());
        assertEquals(3, r1.plan().itemsProcessed());
        assertPlansEqual(planForcingFull(shortByOne, "L0", 1).plan(), r1.plan());
        assertReplays(shortByOne, "L0", 1, r1.plan());

        // 2. Partial target stock + covered intermediate.
        var partialTarget = CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(CraftInput.of("L1", 2)))
                .pattern("L1", 1, List.of(CraftInput.of("L2", 5)))
                .stock("L0", 1).stock("L1", 4).build();
        var s2 = new CraftPlannerV2.PlanningSession<String>();
        var r2 = CraftPlannerV2.planDetailed(partialTarget, "L0", 3, s2);
        assertTrue(r2.plan().feasible());
        assertTrue(preparedMap(s2).isEmpty());
        assertPlansEqual(planForcingFull(partialTarget, "L0", 3).plan(), r2.plan());
        assertReplays(partialTarget, "L0", 3, r2.plan());

        // 3. Multi-slot shared intermediate stock.
        var multiSlot = CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(CraftInput.of("L1", 2), CraftInput.of("L1", 3)))
                .pattern("L1", 1, List.of(CraftInput.of("L2", 5)))
                .stock("L1", 5).build();
        var s3 = new CraftPlannerV2.PlanningSession<String>();
        var r3 = CraftPlannerV2.planDetailed(multiSlot, "L0", 1, s3);
        assertTrue(r3.plan().feasible());
        assertTrue(preparedMap(s3).isEmpty());
        assertPlansEqual(planForcingFull(multiSlot, "L0", 1).plan(), r3.plan());
        assertReplays(multiSlot, "L0", 1, r3.plan());

        // 4. Inexact input quantity matches full path.
        var inexact = new CraftInput<>("L1", 1, false, CraftInput.INFINITE_USES,
                null, null, BigInteger.valueOf(2));
        var inexactGraph = CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(inexact))
                .stock("L1", 1).build();
        var s4 = new CraftPlannerV2.PlanningSession<String>();
        var r4 = CraftPlannerV2.planDetailed(inexactGraph, "L0", 1, s4);
        assertPlansEqual(planForcingFull(inexactGraph, "L0", 1).plan(), r4.plan());

        // 5. Saturation boundary on output / input / product falls back cleanly.
        var satInput = CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(CraftInput.of("L1", Sat.SAT)))
                .stock("L1", Sat.SAT).build();
        var s5 = new CraftPlannerV2.PlanningSession<String>();
        var r5 = CraftPlannerV2.planDetailed(satInput, "L0", 1, s5);
        assertFalse(preparedMap(s5).isEmpty());
        assertPlansEqual(planForcingFull(satInput, "L0", 1).plan(), r5.plan());

        // 6. Non-layered (topoOrder != null) DAG beneath a single-input root: both hit and fallthrough.
        var nonLayeredUnderSingleRoot = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("M", 2)))
                .pattern("M", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 3)))
                .pattern("A", 1, List.of(CraftInput.of("B", 2)))
                .pattern("B", 4, List.of(CraftInput.of("raw", 5)))
                .stock("M", 2).stock("raw", 20).build();
        assertNotNull(PrimaryInputIndex.scanReachable(nonLayeredUnderSingleRoot, "T", 10_000)
                .deterministicOrdinaryDag().topoOrder);
        var s6 = new CraftPlannerV2.PlanningSession<String>();
        var hit = CraftPlannerV2.planDetailed(nonLayeredUnderSingleRoot, "T", 1, s6);
        assertTrue(hit.plan().feasible());
        assertEquals(2, hit.plan().itemsProcessed());
        assertPlansEqual(planForcingFull(nonLayeredUnderSingleRoot, "T", 1).plan(), hit.plan());
        assertReplays(nonLayeredUnderSingleRoot, "T", 1, hit.plan());

        var fallthrough = CraftPlannerV2.planDetailed(nonLayeredUnderSingleRoot, "T", 2, s6);
        assertTrue(fallthrough.plan().feasible());
        assertTrue(preparedMap(s6).isEmpty());
        assertPlansEqual(planForcingFull(nonLayeredUnderSingleRoot, "T", 2).plan(), fallthrough.plan());
        assertReplays(nonLayeredUnderSingleRoot, "T", 2, fallthrough.plan());
    }

    @Test
    void exactDiagnosticReusesFastPathAndMatchesFullPreparation() throws Exception {
        CraftGraph.Builder<String> builder = CraftGraph.builder();
        for (int layer = 0; layer < 5; layer++) {
            builder.pattern(new CraftPattern<>(
                    "L" + layer, 1, List.of(CraftInput.of("L" + (layer + 1), 2)), "p" + layer));
        }
        builder.stock("L5", 32);
        CraftGraph<String> graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var fast = CraftPlannerV2.planDetailed(graph, "L0", 1, session);
        assertTrue(fast.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());

        BigInteger huge = BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE);
        var exactFromFastSession = CraftPlannerV2.planExactDiagnostic(graph, "L0", huge, session, Set.of());
        var forcedFullSession = new CraftPlannerV2.PlanningSession<String>();
        forcedFullSession.state.requireFullPreparation = true;
        var exactFromFullSession = CraftPlannerV2.planExactDiagnostic(
                graph, "L0", huge, forcedFullSession, Set.of());

        assertTrue(preparedMap(session).isEmpty(), "ordinary DAG exact diagnostic reuses deterministic fast path");
        assertFalse(preparedMap(forcedFullSession).isEmpty());
        assertEquals(exactFromFullSession.firings(), exactFromFastSession.firings());
        assertEquals(exactFromFullSession.usedStock(), exactFromFastSession.usedStock());
        assertEquals(exactFromFullSession.missing(), exactFromFastSession.missing());
        assertEquals(exactFromFullSession.grossDemand(), exactFromFastSession.grossDemand());
        assertEquals(5, exactFromFastSession.firings().size());
        assertTrue(exactFromFastSession.missing().containsKey("L5"));
    }

    @Test
    void sessionProbesMixSuccessShortageAndReuseIdenticallyToFreshFullPlans() throws Exception {
        CraftGraph.Builder<String> builder = CraftGraph.builder();
        for (int layer = 0; layer < 6; layer++) {
            builder.pattern(new CraftPattern<>(
                    "L" + layer, 1, List.of(CraftInput.of("L" + (layer + 1), 2)), "p" + layer));
        }
        builder.stock("L6", 200);
        CraftGraph<String> graph = builder.build();

        // Every admitted probe completes without constructing a PreparedGraph.
        var session = new CraftPlannerV2.PlanningSession<String>();
        var r1 = CraftPlannerV2.planDetailed(graph, "L0", 1, session);
        assertTrue(r1.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertEquals(1, r1.diagnostics().compiledOrientations());
        assertEquals(0, r1.diagnostics().reusedCompilations());

        var r2 = CraftPlannerV2.planDetailed(graph, "L0", 3, session);
        assertTrue(r2.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertEquals(0, r2.diagnostics().compiledOrientations());
        assertEquals(1, r2.diagnostics().reusedCompilations());
        assertPlansEqual(planForcingFull(graph, "L0", 3).plan(), r2.plan());

        var r3 = CraftPlannerV2.planDetailed(graph, "L0", 4, session);
        assertFalse(r3.plan().feasible());
        assertTrue(preparedMap(session).isEmpty());
        assertPlansEqual(planForcingFull(graph, "L0", 4).plan(), r3.plan());
        assertEquals(Map.of("L6", 56L), r3.plan().missing());
        assertEquals(7, r3.plan().itemsProcessed());
        assertEquals(0, r3.diagnostics().consumedSearchBudget());
        assertFalse(r3.plan().budgetExhausted());

        var r4 = CraftPlannerV2.planDetailed(graph, "L0", 2, session);
        assertTrue(r4.plan().feasible());
        assertPlansEqual(planForcingFull(graph, "L0", 2).plan(), r4.plan());
    }

    @Test
    void missingLeafBeyondProducerArrayCapacityCompletesAndReplays() throws Exception {
        for (int depth : new int[] {16, 32, 64}) {
            var builder = CraftGraph.<String>builder();
            for (int i = 0; i < depth; i++)
                builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 1)));
            var graph = builder.build();
            var session = new CraftPlannerV2.PlanningSession<String>();
            var result = CraftPlannerV2.planDetailed(graph, "L0", 1, session);
            assertPlansEqual(planForcingFull(graph, "L0", 1).plan(), result.plan());
            assertEquals(Map.of("L" + depth, 1L), result.plan().missing());
            assertTrue(preparedMap(session).isEmpty());
            assertReplays(graph, "L0", 1, result.plan());
        }
    }

    @Test
    void cancellationDuringSweepDoesNotPublishPartialWorkToNextProbe() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 512; i++)
            builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 1)));
        var graph = builder.stock("L512", 1).build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        var original = CraftPlannerV2.planDetailed(graph, "L0", 1, session).plan();
        var context = new PlanningAttemptContext() {
            private int sweepChecks;
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) {}
            @Override public void checkpoint() {
                boolean sweeping = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                        frame.getClassName().equals(OrdinaryDagPlanner.class.getName())
                                && frame.getMethodName().equals("tryPlan")));
                if (sweeping && ++sweepChecks == 2) throw new CancellationException("sweep cancelled");
            }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertThrows(CancellationException.class, () -> CraftPlannerV2.planDetailed(graph, "L0", 2, session));
        }
        var next = CraftPlannerV2.planDetailed(graph, "L0", 2, session).plan();
        assertEquals(Map.of("L512", 1L), next.missing());
        assertPlansEqual(planForcingFull(graph, "L0", 2).plan(), next);
        assertTrue(original.feasible());
        assertTrue(original.missing().isEmpty());
        assertEquals(Map.of("L512", 1L), original.usedStock());
    }

    @Test
    void andesiteSharedRawShortageMatchesFullAndReplaysAfterSupply() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("andesite", 2, List.of(CraftInput.of("cobblestone", 1), CraftInput.of("diorite", 1)))
                .pattern("diorite", 2, List.of(CraftInput.of("cobblestone", 2), CraftInput.of("quartz", 2)))
                .pattern("quartz", 1, List.of(CraftInput.of("quartz-ore", 1)))
                .stock("cobblestone", 2).stock("quartz-ore", 2).build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        var result = CraftPlannerV2.planDetailed(graph, "andesite", 1, session);
        assertFalse(result.plan().feasible());
        assertEquals(Map.of("cobblestone", 1L), result.plan().missing());
        assertEquals(Map.of("andesite", 1L, "diorite", 1L, "cobblestone", 3L,
                "quartz", 2L, "quartz-ore", 2L), result.plan().grossDemand());
        assertEquals(BigInteger.valueOf(4), result.plan().executionCount());
        assertEquals(5, result.plan().itemsProcessed());
        assertPlansEqual(planForcingFull(graph, "andesite", 1).plan(), result.plan());
        assertTrue(preparedMap(session).isEmpty());
        assertNull(session.state.searchWorkBudget);
        assertReplays(graph, "andesite", 1, result.plan());

        var exact = CraftPlannerV2.planExactDiagnostic(graph, "andesite",
                BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE), session, Set.of());
        var fullExactSession = new CraftPlannerV2.PlanningSession<String>();
        fullExactSession.state.requireFullPreparation = true;
        var fullExact = CraftPlannerV2.planExactDiagnostic(graph, "andesite",
                BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE), fullExactSession, Set.of());
        assertTrue(preparedMap(session).isEmpty());
        assertFalse(preparedMap(fullExactSession).isEmpty());
        assertEquals(fullExact.missing(), exact.missing());
        assertEquals(fullExact.usedStock(), exact.usedStock());
        assertEquals(fullExact.firings(), exact.firings());
        assertFalse(exact.missing().isEmpty());
    }

    @Test
    void rawTargetShortageCompletesWithoutPreparation() throws Exception {
        var graph = CraftGraph.<String>builder().stock("raw", 2).build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        var result = CraftPlannerV2.planDetailed(graph, "raw", 5, session);
        assertPlansEqual(planForcingFull(graph, "raw", 5).plan(), result.plan());
        assertEquals(Map.of("raw", 3L), result.plan().missing());
        assertEquals(Map.of("raw", 2L), result.plan().usedStock());
        assertEquals(1, result.plan().itemsProcessed());
        assertTrue(preparedMap(session).isEmpty());
        assertReplays(graph, "raw", 5, result.plan());
    }

    @Test
    void singleRouteRandomDagsMatchFullAndRetainSupplementedWitness() throws Exception {
        var random = new Random(20261204);
        for (int trial = 0; trial < 150; trial++) {
            var builder = CraftGraph.<String>builder();
            for (int i = 0; i < 8; i++) {
                builder.stock("K" + i, random.nextInt(9));
                if (i < 6) {
                    var inputs = new ArrayList<CraftInput<String>>();
                    for (int s = 0; s < 3; s++)
                        inputs.add(CraftInput.of("K" + (i + 1 + random.nextInt(7 - i)), 1 + random.nextInt(4)));
                    builder.pattern("K" + i, 1 + random.nextInt(4), inputs);
                }
            }
            var graph = builder.build();
            var session = new CraftPlannerV2.PlanningSession<String>();
            var plan = CraftPlannerV2.planDetailed(graph, "K0", 7, session).plan();
            assertPlansEqual(planForcingFull(graph, "K0", 7).plan(), plan);
            assertTrue(preparedMap(session).isEmpty());
            assertReplays(graph, "K0", 7, plan);
        }
    }

    @Test
    void shortageThenSaturationThenSuccessPreservesSpentBudgetAndEarlierPlans() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 2))).stock("raw", 3).build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        var missing = CraftPlannerV2.planDetailed(graph, "T", 2, session);
        assertTrue(preparedMap(session).isEmpty());
        CraftPlannerV2.planDetailed(graph, "T", Sat.SAT, session);
        assertFalse(preparedMap(session).isEmpty());
        var budget = session.state.searchWorkBudget;
        assertTrue(budget.tryConsume(3));
        int remaining = budget.remaining;
        var success = CraftPlannerV2.planDetailed(graph, "T", 1, session);
        assertTrue(success.plan().feasible());
        assertSame(budget, session.state.searchWorkBudget);
        assertEquals(remaining, budget.remaining);
        assertEquals(0, success.diagnostics().consumedSearchBudget());
        assertFalse(success.plan().budgetExhausted());
        assertEquals(Map.of("raw", 1L), missing.plan().missing());
        assertEquals(Map.of("raw", 3L), missing.plan().usedStock());
        assertEquals(Map.of("T", 2L, "raw", 4L), missing.plan().grossDemand());
    }

    @Test
    void inexactInputsAndSaturationAfterFirstMissingStillFallBack() throws Exception {
        var inexact = new CraftInput<>("raw", 1, false, CraftInput.INFINITE_USES,
                null, null, BigInteger.valueOf(2));
        for (var graph : List.of(
                CraftGraph.<String>builder().pattern("T", 1, List.of(inexact)).build(),
                CraftGraph.<String>builder()
                        .pattern("T", 1, List.of(CraftInput.of("raw", 1), CraftInput.of("M", 1)))
                        .pattern("M", 1, List.of(CraftInput.of("huge", Sat.SAT))).build())) {
            var session = new CraftPlannerV2.PlanningSession<String>();
            var result = CraftPlannerV2.planDetailed(graph, "T", 1, session);
            assertFalse(preparedMap(session).isEmpty());
            assertPlansEqual(planForcingFull(graph, "T", 1).plan(), result.plan());
        }
    }

    @Test
    void saturationAndDisallowedShapesDeclineFastPathCleanly() throws Exception {
        // 1. Saturation in intermediate demand
        CraftGraph<String> satGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("M", 1_000_000_000L)))
                .pattern("M", 1, List.of(CraftInput.of("raw", 1_000_000_000L)))
                .stock("raw", Sat.SAT).build();
        var satSession = new CraftPlannerV2.PlanningSession<String>();
        var satRes = CraftPlannerV2.planDetailed(satGraph, "T", 10L, satSession);
        assertFalse(preparedMap(satSession).isEmpty(), "saturated intermediate must fall back");
        assertPlansEqual(planForcingFull(satGraph, "T", 10L).plan(), satRes.plan());

        // 2. Non-layered acyclic DAG (T -> A, M; A -> M): M is at dist 1, A at dist 1.
        //    Kahn topological order admits it cleanly and aggregates M across both layers before batch rounding.
        CraftGraph<String> nonLayered = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("M", 3)))
                .pattern("A", 1, List.of(CraftInput.of("M", 2)))
                .pattern("M", 4, List.of(CraftInput.of("raw", 5)))
                .stock("raw", 10).build();
        var nlScan = PrimaryInputIndex.scanReachable(nonLayered, "T", 10_000);
        assertNotNull(nlScan.deterministicOrdinaryDag(), "acyclic cross-layer single-route DAG must be admitted");
        assertNotNull(nlScan.deterministicOrdinaryDag().topoOrder);
        var nlSession = new CraftPlannerV2.PlanningSession<String>();
        var nlFast = CraftPlannerV2.planDetailed(nonLayered, "T", 1, nlSession);
        var nlFull = planForcingFull(nonLayered, "T", 1);
        assertTrue(nlFast.plan().feasible());
        assertTrue(preparedMap(nlSession).isEmpty());
        assertPlansEqual(nlFull.plan(), nlFast.plan());
        assertEquals(5L, nlFast.plan().grossDemand().get("M"));
        assertEquals(10L, nlFast.plan().usedStock().get("raw"));

        // 2b. Self-loop and multi-node cycles must still be rejected cleanly.
        CraftGraph<String> selfLoop = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("T", 1)))
                .stock("T", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(selfLoop, "T", 10_000).deterministicOrdinaryDag());
        CraftGraph<String> twoCycle = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("A", 1, List.of(CraftInput.of("B", 1)))
                .pattern("B", 1, List.of(CraftInput.of("A", 1)))
                .stock("A", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(twoCycle, "T", 10_000).deterministicOrdinaryDag());

        // 3. Isolated byproduct is admitted; consumed, target-matching, or primary-output-matching byproducts are rejected
        CraftGraph<String> withIsoBp = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("bp", 1)))
                .stock("raw", 10).build();
        assertNotNull(PrimaryInputIndex.scanReachable(withIsoBp, "T", 10_000).deterministicOrdinaryDag());
        assertPlansEqual(planForcingFull(withIsoBp, "T", 3).plan(),
                CraftPlannerV2.planDetailed(withIsoBp, "T", 3).plan());

        CraftGraph<String> withConsumedBp = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("B", 1)))
                .stock("raw", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(withConsumedBp, "T", 10_000).deterministicOrdinaryDag());

        CraftGraph<String> withTargetBp = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("T", 1)))
                .stock("raw", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(withTargetBp, "T", 10_000).deterministicOrdinaryDag());

        CraftGraph<String> withOutputBp = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw1", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("B", 1, List.of(CraftInput.of("raw2", 1)))
                .stock("raw1", 10).stock("raw2", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(withOutputBp, "T", 10_000).deterministicOrdinaryDag());

        // 4. Virtual tag conversion
        CraftGraph<String> withTag = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("tag", 1)))
                .pattern(CraftPattern.tagConversion("raw", "tag", "tag-edge"))
                .stock("raw", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(withTag, "T", 10_000).deterministicOrdinaryDag());

        // 5. Execution slots
        CraftPattern<String> withSlots = new CraftPattern<>(
                "T", BigInteger.ONE, List.of(CraftInput.of("raw", 1)), List.of(), "slot-src",
                List.of(List.of(CraftInput.of("raw", 1), CraftInput.of("alt", 1))));
        CraftGraph<String> slotGraph = CraftGraph.<String>builder().pattern(withSlots).stock("raw", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(slotGraph, "T", 10_000).deterministicOrdinaryDag());

        // 6. Simple infinite-use catalyst is admitted when pure; finiteUse, private host, remainder,
        //    self-returned, or mixed normal+catalyst roles are rejected
        CraftGraph<String> pureCatalyst = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.returned("mold", 1)))
                .stock("mold", 1).build();
        assertNotNull(PrimaryInputIndex.scanReachable(pureCatalyst, "T", 10_000).deterministicOrdinaryDag());
        assertPlansEqual(planForcingFull(pureCatalyst, "T", 5).plan(),
                CraftPlannerV2.planDetailed(pureCatalyst, "T", 5).plan());

        var host = new ReusableStockSource("h", "p");
        for (CraftInput<String> input : List.of(
                CraftInput.finiteUse("raw", 1, 4),
                CraftInput.returnedFrom("raw", 1, host),
                CraftInput.consumedReturning("bucket", 1, "empty_bucket"),
                CraftInput.returned("T", 1))) {
            CraftGraph<String> g = CraftGraph.<String>builder()
                    .pattern("T", 1, List.of(input)).stock("raw", 10).stock("bucket", 10).stock("T", 0).build();
            assertNull(PrimaryInputIndex.scanReachable(g, "T", 10_000).deterministicOrdinaryDag());
        }
        CraftGraph<String> mixedCatalystRole = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("mold", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1), CraftInput.returned("mold", 1)))
                .stock("raw", 10).stock("mold", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(mixedCatalystRole, "T", 10_000).deterministicOrdinaryDag());
    }

    @Test
    void expandedFastPathMatchesFullAcrossByproductsCatalystsAndMultiDirectStock() throws Exception {
        // 1. Multi-layer isolated byproduct chain (feasible, partial stock, shortage, and exact BigInteger)
        CraftGraph<String> bpChain = CraftGraph.<String>builder()
                .pattern("B0", 1, List.of(CraftInput.of("B1", 2)), List.of(CraftOutput.of("waste0", 1)))
                .pattern("B1", 2, List.of(CraftInput.of("B2", 3)), List.of(CraftOutput.of("waste1", 2)))
                .pattern("B2", 1, List.of(CraftInput.of("raw", 2)), List.of(CraftOutput.of("waste2", 1)))
                .stock("B1", 3)
                .stock("raw", 20)
                .build();
        var bpSession = new CraftPlannerV2.PlanningSession<String>();
        var bpFast = CraftPlannerV2.planDetailed(bpChain, "B0", 5, bpSession);
        assertTrue(preparedMap(bpSession).isEmpty(), "isolated byproduct DAG must stay on fast path");
        assertPlansEqual(planForcingFull(bpChain, "B0", 5).plan(), bpFast.plan());

        var bpShort = CraftPlannerV2.planDetailed(bpChain, "B0", 50, new CraftPlannerV2.PlanningSession<>());
        assertPlansEqual(planForcingFull(bpChain, "B0", 50).plan(), bpShort.plan());

        // 2. Shared pure catalyst across multiple recipes (max reserve semantics + craftable catalyst + shortage)
        CraftGraph<String> sharedCatalyst = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.returned("mold", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 3), CraftInput.returned("mold", 3)))
                .pattern("mold", 1, List.of(CraftInput.of("steel", 4)))
                .stock("raw", 60)
                .stock("mold", 1)
                .stock("steel", 12)
                .build();
        var catSession = new CraftPlannerV2.PlanningSession<String>();
        var catFast = CraftPlannerV2.planDetailed(sharedCatalyst, "T", 7, catSession);
        assertTrue(preparedMap(catSession).isEmpty(), "shared pure catalyst DAG must stay on fast path");
        assertTrue(catFast.plan().feasible());
        assertEquals(3L, catFast.plan().grossDemand().get("mold"));
        assertEquals(1L, catFast.plan().usedStock().get("mold"));
        assertEquals(8L, catFast.plan().usedStock().get("steel"));
        assertPlansEqual(planForcingFull(sharedCatalyst, "T", 7).plan(), catFast.plan());

        CraftGraph<String> shortCatalyst = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.returned("mold", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 3), CraftInput.returned("mold", 3)))
                .stock("raw", 60)
                .stock("mold", 1)
                .build();
        var catShortFast = CraftPlannerV2.planDetailed(shortCatalyst, "T", 7);
        assertPlansEqual(planForcingFull(shortCatalyst, "T", 7).plan(), catShortFast.plan());
        assertEquals(2L, catShortFast.plan().missing().get("mold"));

        // 3. Super-long exact diagnostic with shared pure catalyst matches forced full diagnostic
        BigInteger huge = BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(11));
        CraftGraph<String> bigCat = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.returned("mold", 2)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 3), CraftInput.returned("mold", 5)))
                .stockExact("raw", huge.multiply(BigInteger.TEN))
                .stockExact("mold", BigInteger.valueOf(5))
                .build();
        var bigFastSession = new CraftPlannerV2.PlanningSession<String>();
        var bigFast = CraftPlannerV2.planExactDiagnostic(bigCat, "T", huge, bigFastSession, Set.of());
        assertTrue(preparedMap(bigFastSession).isEmpty());
        var bigFullSession = new CraftPlannerV2.PlanningSession<String>();
        bigFullSession.state.requireFullPreparation = true;
        var bigFull = CraftPlannerV2.planExactDiagnostic(bigCat, "T", huge, bigFullSession, Set.of());
        assertEquals(bigFull.firings(), bigFast.firings());
        assertEquals(bigFull.usedStock(), bigFast.usedStock());
        assertEquals(bigFull.missing(), bigFast.missing());
        assertEquals(bigFull.grossDemand(), bigFast.grossDemand());

        // 4. Multi-input direct stock early exit (including partial target stock, catalyst, duplicate slot fallback, miss fallback)
        CraftGraph<String> multiDirect = CraftGraph.<String>builder()
                .pattern("M", 2, List.of(
                        CraftInput.of("C1", 3),
                        CraftInput.of("C2", 2),
                        CraftInput.of("C3", 1),
                        CraftInput.returned("die", 1)),
                        List.of(CraftOutput.of("scrap", 1)))
                .pattern("C1", 1, List.of(CraftInput.of("raw1", 4)))
                .pattern("C2", 1, List.of(CraftInput.of("raw2", 4)))
                .pattern("C3", 1, List.of(CraftInput.of("raw3", 4)))
                .stock("M", 3)
                .stock("C1", 100)
                .stock("C2", 100)
                .stock("C3", 100)
                .stock("die", 1)
                .stock("raw1", 500)
                .stock("raw2", 500)
                .stock("raw3", 500)
                .build();
        var mdSession = new CraftPlannerV2.PlanningSession<String>();
        var mdFast = CraftPlannerV2.planDetailed(multiDirect, "M", 10, mdSession);
        assertTrue(preparedMap(mdSession).isEmpty());
        assertPlansEqual(planForcingFull(multiDirect, "M", 10).plan(), mdFast.plan());

        // Partial direct miss falls back cleanly to full fast-path sweep
        var mdMiss = CraftPlannerV2.planDetailed(multiDirect, "M", 100, new CraftPlannerV2.PlanningSession<>());
        assertPlansEqual(planForcingFull(multiDirect, "M", 100).plan(), mdMiss.plan());

        // Duplicate input slot in root pattern falls back cleanly without undercounting
        CraftGraph<String> dupSlots = CraftGraph.<String>builder()
                .pattern("D", 1, List.of(CraftInput.of("ingot", 2), CraftInput.of("ingot", 3)))
                .stock("ingot", 10).build();
        assertPlansEqual(planForcingFull(dupSlots, "D", 2).plan(),
                CraftPlannerV2.planDetailed(dupSlots, "D", 2).plan());
        assertPlansEqual(planForcingFull(dupSlots, "D", 3).plan(),
                CraftPlannerV2.planDetailed(dupSlots, "D", 3).plan());
    }

    @Test
    void cancellationIsHonoredOnFastPath() {
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)))
                .stock("raw", 10).build();
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> CraftPlannerV2.planDetailed(graph, "T", 1));
        } finally {
            Thread.interrupted();
        }
        var exit = new PlanningExitException("cancelled");
        var context = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void checkpoint() { throw exit; }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) { }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertSame(exit, assertThrows(PlanningExitException.class,
                    () -> CraftPlannerV2.planDetailed(graph, "T", 1)));
        }
    }

    private static <K> PlanningResult<K> planForcingFull(CraftGraph<K> graph, K target, long amount) {
        var session = new CraftPlannerV2.PlanningSession<K>();
        session.state.requireFullPreparation = true;
        return CraftPlannerV2.planDetailed(graph, target, amount, session);
    }

    private static <K> void assertPlansEqual(CraftPlan<K> expected, CraftPlan<K> actual) {
        assertEquals(expected.supported(), actual.supported());
        assertEquals(expected.feasible(), actual.feasible());
        assertEquals(expected.usedStock(), actual.usedStock());
        assertEquals(expected.usedReusableStock(), actual.usedReusableStock());
        assertEquals(expected.missing(), actual.missing());
        assertEquals(expected.grossDemand(), actual.grossDemand());
        if (expected.feasible()) assertEquals(expected.itemsProcessed(), actual.itemsProcessed());
        assertEquals(expected.executionCount(), actual.executionCount());
        assertEquals(expected.budgetExhausted(), actual.budgetExhausted());
        assertEquals(expected.firings().size(), actual.firings().size());
        for (var entry : expected.firings().entrySet()) {
            assertEquals(entry.getValue(), actual.firings().get(entry.getKey()));
        }
    }

    private static void assertReplays(CraftGraph<String> graph, String target, long amount, CraftPlan<String> plan) {
        var inventory = new HashMap<String, BigInteger>();
        plan.usedStock().forEach((key, count) -> inventory.put(key, BigInteger.valueOf(count)));
        plan.missing().forEach((key, count) -> inventory.merge(key, BigInteger.valueOf(count), BigInteger::add));
        var pending = new HashMap<>(plan.firings());
        while (!pending.isEmpty()) {
            boolean progress = false;
            for (var entry : new ArrayList<>(pending.entrySet())) {
                var consumed = new HashMap<String, BigInteger>();
                for (var input : entry.getKey().inputs()) consumed.merge(input.key(),
                        input.exactAmount().multiply(BigInteger.valueOf(entry.getValue())), BigInteger::add);
                if (consumed.entrySet().stream().anyMatch(e ->
                        inventory.getOrDefault(e.getKey(), BigInteger.ZERO).compareTo(e.getValue()) < 0)) continue;
                consumed.forEach((key, count) -> inventory.merge(key, count.negate(), BigInteger::add));
                inventory.merge(entry.getKey().output(), entry.getKey().exactOutputAmount()
                        .multiply(BigInteger.valueOf(entry.getValue())), BigInteger::add);
                pending.remove(entry.getKey());
                progress = true;
            }
            assertTrue(progress, "supplemented firings must execute from the original stock draws");
        }
        assertTrue(inventory.getOrDefault(target, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0);
        assertTrue(CraftPlannerV2.plan(graph.withAdditionalStock(plan.missing()), target, amount).feasible());
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> preparedMap(CraftPlannerV2.PlanningSession<?> session) throws Exception {
        Field f = PlannerSession.class.getDeclaredField("preparedByOrientation");
        f.setAccessible(true);
        return (Map<?, ?>) f.get(session.state);
    }
}
