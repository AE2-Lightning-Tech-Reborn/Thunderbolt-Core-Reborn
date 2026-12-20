package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class Wave5InfeasibilityAndRefinementTest {

    @Test
    void wideDirectProofIntersectsDeficientKeysAndRemovesEverySideSource() {
        var slots = new ArrayList<>(Collections.nCopies(32, CraftInput.of("R", 1)));
        slots.add(CraftInput.of("S", 1));
        slots.add(CraftInput.of("frame", 1));
        var graph = CraftGraph.<String>builder().stock("ore", 2)
                .pattern("X", 1, slots)
                .pattern("X", 2, List.of(CraftInput.of("R", 64), CraftInput.of("S", 2)))
                .pattern("frame", 1, List.of(CraftInput.of("ore", 1)), List.of(CraftOutput.of("R", 32)))
                .build();
        var index = PrimaryInputIndex.build(graph, "X");
        assertTrue(InfeasibilityCertificate.isDirectTargetPureRawInfeasible(graph, "X", 2, index, null));
        var filled = graph.withAdditionalStock(Map.of("S", 2L));
        assertFalse(InfeasibilityCertificate.isDirectTargetPureRawInfeasible(filled, "X", 2, index, null));
        assertTrue(CraftPlannerV2.plan(filled, "X", 2).feasible());

        // A returned slot or an unrepresentable total disqualifies the whole key.
        for (var last : List.of(CraftInput.returned("R", 1), CraftInput.of("R", Sat.SAT - 1))) {
            slots.set(0, last);
            var special = CraftGraph.<String>builder().pattern("X", 1, slots)
                    .stock("S", 1).stock("frame", 1).build();
            assertFalse(InfeasibilityCertificate.isDirectTargetPureRawInfeasible(special, "X", 1,
                    PrimaryInputIndex.build(special, "X"), null));
        }
    }

    @Test
    void widePotentialRefreshesAllRepeatedSlotsAfterACheaperRouteAppears() {
        var slots = new ArrayList<>(Collections.nCopies(64, CraftInput.of("M", 1)));
        slots.add(CraftInput.of("P", 1));
        // R first prices M at four. A lowers it to one, either before or after
        // P's price becomes available. Each M slot must be updated exactly once.
        for (String source : List.of("R", "B")) {
            var graph = CraftGraph.<String>builder().stock("R", 64)
                    .pattern("X", 1, slots)
                    .pattern("M", 1, List.of(CraftInput.of("R", 4)))
                    .pattern("M", 1, List.of(CraftInput.of("A", 1)))
                    .pattern("A", 1, List.of(CraftInput.of("R", 1)))
                    .pattern("P", 1, List.of(CraftInput.of(source, 1)))
                    .pattern("B", 1, List.of(CraftInput.of("R", 1))).build();
            var index = PrimaryInputIndex.build(graph, "X");
            assertTrue(InfeasibilityCertificate.proveIndexedShortage(graph, "X", 1, null, index));
            var filled = graph.withAdditionalStock(Map.of("R", 1L));
            assertFalse(InfeasibilityCertificate.proveIndexedShortage(filled, "X", 1, null, index));
            assertTrue(CraftPlannerV2.plan(filled, "X", 1).feasible());
        }
    }

    @Test
    void wideSingleRecipePollsCancellationInsideItsSlots() {
        var graph = CraftGraph.<String>builder().stock("R", 8192)
                .pattern("X", 1, Collections.nCopies(8192, CraftInput.of("R", 1))).build();
        var index = PrimaryInputIndex.build(graph, "X");
        for (boolean direct : List.of(true, false)) {
            var stop = new PlanningAttemptContext() {
                int checks;
                public long deadlineNanos() { return Long.MAX_VALUE; }
                public void report(PlanningDiagnosticSnapshot snapshot) {}
                public void checkpoint() {
                    if (++checks == 16) throw new CancellationException();
                }
            };
            try (var ignored = PlanningCancellation.bind(stop)) {
                assertThrows(CancellationException.class, () -> {
                    if (direct) InfeasibilityCertificate.isDirectTargetPureRawInfeasible(graph, "X", 1, index, null);
                    else InfeasibilityCertificate.proveIndexedShortage(graph, "X", 2, null, index);
                });
            }
        }
    }

    @Test
    void directTargetPureRawBottleneckCertifiesShortageAndNeverRejectsExactBoundary() {
        // Multi-route target where all routes consume energy-cell at 1:1 ratio, embedded with a compression cycle.
        CraftGraph<String> shortGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("energy", 1), CraftInput.of("block", 1)))
                .pattern("T", 3, List.of(CraftInput.of("energy", 3), CraftInput.of("block", 3)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .stock("energy", 9)
                .stock("block", 100)
                .build();
        PlanningResult<String> shortRes = CraftPlannerV2.planDetailed(shortGraph, "T", 10);
        assertFalse(shortRes.plan().feasible());
        assertEquals(1L, shortRes.plan().missing().get("energy"));
        assertTrue(shortRes.diagnostics().compiledOrientations() <= 4,
                "small-graph shortage must certify after orientation 1 without enumerating explicit cuts");

        // Large closure (>= 64 scanned patterns) triggers Checkpoint A before orientation 1.
        var largeBuilder = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("energy", 1), CraftInput.of("block", 1), CraftInput.of("part_0", 1)))
                .pattern("T", 3, List.of(CraftInput.of("energy", 3), CraftInput.of("block", 3), CraftInput.of("part_0", 3)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .stock("energy", 9)
                .stock("block", 100);
        for (int i = 0; i < 64; i++) {
            largeBuilder.pattern("part_" + i, 1, List.of(CraftInput.of("part_" + (i + 1), 1)));
        }
        largeBuilder.stock("part_64", 100);
        PlanningResult<String> largeShortRes = CraftPlannerV2.planDetailed(largeBuilder.build(), "T", 10);
        assertFalse(largeShortRes.plan().feasible());
        assertEquals(1L, largeShortRes.plan().missing().get("energy"));
        assertEquals(1, largeShortRes.diagnostics().compiledOrientations(),
                "checkpoint A must certify direct pure-raw bottleneck in a single orientation");

        // Exact boundary: energy == 10 must solve cleanly.
        CraftGraph<String> okGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("energy", 1), CraftInput.of("block", 1)))
                .pattern("T", 3, List.of(CraftInput.of("energy", 3), CraftInput.of("block", 3)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .stock("energy", 10)
                .stock("block", 100)
                .build();
        assertTrue(CraftPlannerV2.plan(okGraph, "T", 10).feasible());
    }

    @Test
    void byproductProducedRawInputOrTargetIsNeverFalselyCertifiedInfeasible() {
        // 'energy' has no primary producer, but is produced as a byproduct of 'frame' which is in target's closure.
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("energy", 1), CraftInput.of("frame", 1)))
                .pattern(new CraftPattern<>(
                        "frame", 1,
                        List.of(CraftInput.of("ore", 2)),
                        List.of(CraftOutput.of("energy", 1)),
                        null))
                .stock("ore", 10)
                .build();
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", 2);
        assertTrue(plan.feasible(), "byproduct-supplied input must never be falsely pruned");
        assertEquals(4L, plan.usedStock().get("ore"));
    }

    @Test
    void hornSatFixpointProvesZeroSeedCycleInfeasibleInOneOrientationWhileSeededCycleSolves() {
        CraftGraph<String> unseeded = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("ingot", 4)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 1, List.of(CraftInput.of("nugget", 9)))
                .pattern("nugget", 9, List.of(CraftInput.of("ingot", 1)))
                .build();
        PlanningResult<String> unseededRes = CraftPlannerV2.planDetailed(unseeded, "T", 1);
        assertFalse(unseededRes.plan().feasible());
        assertFalse(unseededRes.plan().missing().isEmpty());
        assertEquals(1, unseededRes.diagnostics().compiledOrientations(),
                "zero-seed compression cycle must stop after default orientation");

        CraftGraph<String> seeded = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("ingot", 4)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 1, List.of(CraftInput.of("nugget", 9)))
                .pattern("nugget", 9, List.of(CraftInput.of("ingot", 1)))
                .stock("nugget", 36)
                .build();
        assertTrue(CraftPlannerV2.plan(seeded, "T", 1).feasible());
    }

    @Test
    void singleLeafFarkasPotentialProvesDeepBottleneckEvenWithAbundantUnrelatedLeaves() {
        // Abundant 'common' (1,000,000) masks total-raw potential, while scarce 'rare' (3) makes amount=4 impossible
        // even across two alternative routes and a 9:1 compression cycle.
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("midA", 1), CraftInput.of("common", 1)))
                .pattern("T", 1, List.of(CraftInput.of("midB", 1), CraftInput.of("common", 2)))
                .pattern("midA", 1, List.of(CraftInput.of("rare_ingot", 1)))
                .pattern("midB", 1, List.of(CraftInput.of("rare_block", 1)))
                .pattern("rare_ingot", 9, List.of(CraftInput.of("rare_block", 1)))
                .pattern("rare_block", 1, List.of(CraftInput.of("rare_ingot", 9)))
                .pattern("rare_ingot", 1, List.of(CraftInput.of("rare_ore", 1)))
                .stock("common", 1_000_000)
                .stock("rare_ore", 3)
                .build();
        PlanningResult<String> shortRes = CraftPlannerV2.planDetailed(graph, "T", 4);
        assertFalse(shortRes.plan().feasible());
        assertEquals(2, shortRes.diagnostics().compiledOrientations(),
                "deep single-leaf bottleneck must certify after orientation 1 without enumerating explicit cuts");

        // Same session probing a smaller feasible amount (CRAFT_LESS bisect) must reset certification and succeed.
        var session = new CraftPlannerV2.PlanningSession<String>();
        assertFalse(CraftPlannerV2.planDetailed(graph, "T", 4, session).plan().feasible());
        assertTrue(CraftPlannerV2.planDetailed(graph, "T", 3, session).plan().feasible(),
                "CRAFT_LESS session must not leak larger-amount infeasibility certificate to smaller feasible probes");
    }

    @Test
    void missingRefinementWithReboundTopologyMatchesExactMissingReport() {
        // Multi-alternative graph with byproducts where MissingRefinement runs multiple probeReplenishment calls.
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.of("B", 2)))
                .pattern(new CraftPattern<>(
                        "A", 1,
                        List.of(CraftInput.of("raw1", 3)),
                        List.of(CraftOutput.of("B", 1)),
                        null))
                .pattern("A", 1, List.of(CraftInput.of("raw2", 5)))
                .pattern("B", 1, List.of(CraftInput.of("raw3", 4)))
                .stock("raw1", 3)
                .stock("raw2", 0)
                .stock("raw3", 0)
                .build();
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", 1);
        assertFalse(plan.feasible());
        assertFalse(plan.missing().isEmpty());
        // Supplying the reported missing must make the exact same request feasible.
        CraftPlan<String> replenished = CraftPlannerV2.plan(graph.withAdditionalStock(plan.missing()), "T", 1);
        assertTrue(replenished.feasible(), "refined missing report must remain a valid replenishment witness");
    }

    @Test
    void minimumSupplyBoundSkipsProvablyMandatoryPureRawProbesAcrossCyclesAndByproducts() {
        // Every route requires 4 mandatory_raw (even with a 9:1 compression cycle, byproducts, and >=16 reachable items).
        var b = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("mandatory_raw", 4), CraftInput.of("part_0", 1)));
        for (int i = 0; i < 14; i++) {
            b.pattern(new CraftPattern<>(
                    "part_" + i, 1,
                    List.of(CraftInput.of("part_" + (i + 1), 1)),
                    List.of(CraftOutput.of("waste_" + i, 1)),
                    null));
        }
        CraftGraph<String> graph = b
                .pattern("part_14", 1, List.of(CraftInput.of("block", 1)))
                .pattern("block", 1, List.of(CraftInput.of("ingot", 9)))
                .pattern("ingot", 9, List.of(CraftInput.of("block", 1)))
                .pattern("ingot", 1, List.of(CraftInput.of("ore", 1)))
                .stock("mandatory_raw", 1)
                .build();
        PlanningResult<String> res = CraftPlannerV2.planDetailed(graph, "T", 1);
        assertFalse(res.plan().feasible());
        assertEquals(3L, res.plan().missing().get("mandatory_raw"));
        assertEquals(0, res.diagnostics().missingRefinementProbes(),
                "provably mandatory pure-raw leaves must skip wasted MissingRefinement probes");
        assertTrue(CraftPlannerV2.plan(graph.withAdditionalStock(res.plan().missing()), "T", 1).feasible());
    }
}
