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
    void exactDiagnosticForcesFullPreparationAfterFastPathSuccess() throws Exception {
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
        var exactFromFreshSession = CraftPlannerV2.planExactDiagnostic(
                graph, "L0", huge, new CraftPlannerV2.PlanningSession<>(), Set.of());

        assertFalse(preparedMap(session).isEmpty(), "planExactDiagnostic must compile full PreparedGraph");
        assertEquals(exactFromFreshSession.firings(), exactFromFastSession.firings());
        assertEquals(exactFromFreshSession.usedStock(), exactFromFastSession.usedStock());
        assertEquals(exactFromFreshSession.missing(), exactFromFastSession.missing());
        assertEquals(exactFromFreshSession.grossDemand(), exactFromFastSession.grossDemand());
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

        // Sequence 1: feasible -> feasible (reused fast path) -> shortage (falls back) -> feasible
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
        assertFalse(preparedMap(session).isEmpty(), "shortage must fall back to full path");
        assertPlansEqual(planForcingFull(graph, "L0", 4).plan(), r3.plan());
        assertEquals(Map.of("L6", 56L), r3.plan().missing());

        var r4 = CraftPlannerV2.planDetailed(graph, "L0", 2, session);
        assertTrue(r4.plan().feasible());
        assertPlansEqual(planForcingFull(graph, "L0", 2).plan(), r4.plan());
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

        // 3. Byproduct pattern
        CraftGraph<String> withBp = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("bp", 1)))
                .stock("raw", 10).build();
        assertNull(PrimaryInputIndex.scanReachable(withBp, "T", 10_000).deterministicOrdinaryDag());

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

        // 6. Stateful inputs (returned / finiteUse / private host)
        var host = new ReusableStockSource("h", "p");
        for (CraftInput<String> input : List.of(
                CraftInput.returned("raw", 1),
                CraftInput.finiteUse("raw", 1, 4),
                CraftInput.returnedFrom("raw", 1, host))) {
            CraftGraph<String> g = CraftGraph.<String>builder()
                    .pattern("T", 1, List.of(input)).stock("raw", 10).build();
            assertNull(PrimaryInputIndex.scanReachable(g, "T", 10_000).deterministicOrdinaryDag());
        }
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
        session.requireFullPreparation = true;
        return CraftPlannerV2.planDetailed(graph, target, amount, session);
    }

    private static <K> void assertPlansEqual(CraftPlan<K> expected, CraftPlan<K> actual) {
        assertEquals(expected.supported(), actual.supported());
        assertEquals(expected.feasible(), actual.feasible());
        assertEquals(expected.usedStock(), actual.usedStock());
        assertEquals(expected.usedReusableStock(), actual.usedReusableStock());
        assertEquals(expected.missing(), actual.missing());
        assertEquals(expected.grossDemand(), actual.grossDemand());
        assertEquals(expected.itemsProcessed(), actual.itemsProcessed());
        assertEquals(expected.budgetExhausted(), actual.budgetExhausted());
        assertEquals(expected.firings().size(), actual.firings().size());
        for (var entry : expected.firings().entrySet()) {
            assertEquals(entry.getValue(), actual.firings().get(entry.getKey()));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> preparedMap(CraftPlannerV2.PlanningSession<?> session) throws Exception {
        Field f = CraftPlannerV2.PlanningSession.class.getDeclaredField("preparedByOrientation");
        f.setAccessible(true);
        return (Map<?, ?>) f.get(session);
    }
}
