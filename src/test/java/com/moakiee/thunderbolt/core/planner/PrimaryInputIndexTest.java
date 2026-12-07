package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PrimaryInputIndexTest {
    @Test void deepGraphsUseAnExplicitStackAndKeepOnlyTheCyclicTail() {
        int size = 100_000;
        var builder = CraftGraph.<Integer>builder();
        for (int k = 0; k < size - 1; k++) builder.pattern(k, 1, List.of(CraftInput.of(k + 1, 1)));
        builder.pattern(size - 1, 1, List.of(CraftInput.of(size - 2, 1)));
        var index = PrimaryInputIndex.build(builder.build(), 0);
        var tail = Set.of(size - 2, size - 1);
        assertEquals(size, index.keys.size());
        assertEquals(Map.of(size - 2, tail, size - 1, tail), index.cyclicMembership());
    }

    @Test void rawReturnedAndHostSlotsStayStructuralWhileRemaindersDoNotAddArcs() {
        var host = new ReusableStockSource("host", "pool");
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.returnedFrom("H", 1, host),
                        CraftInput.returned("R", 1), CraftInput.consumedReturning("A", 1, "B")))
                .pattern("H", 1, List.of(CraftInput.of("T", 1)))
                .pattern("R", 1, List.of(CraftInput.of("T", 1)))
                .pattern("B", 1, List.of(CraftInput.of("B", 1)))
                .build();
        var index = PrimaryInputIndex.build(graph, "T");
        var members = Set.of("T", "H", "R");
        assertEquals(List.of("T", "H", "R", "A"), index.keys);
        assertEquals(Map.of("T", members, "H", members, "R", members), index.cyclicMembership());
    }

    @Test void componentTraversalPropagatesRouterCancellation() {
        var index = PrimaryInputIndex.build(CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("T", 1))).build(), "T");
        var signal = new PlanningExitException("stop structural traversal");
        var context = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void checkpoint() { throw signal; }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) { }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertSame(signal, assertThrows(PlanningExitException.class, index::cyclicMembership));
        }
    }

    @Test void scanReachableKeepsLightweightPathForSmallAndAcyclicGraphsAndUpgradesCyclicGraphs() {
        // 1. Leaf target: zero-table fast path.
        var leaf = CraftGraph.<String>builder().build();
        var leafScan = PrimaryInputIndex.scanReachable(leaf, "T", 10_000);
        assertEquals(1, leafScan.work());
        assertEquals(Map.of("T", 0), leafScan.distances());
        assertNull(leafScan.index());

        // 2. Small cyclic graph (work <= INDEX_MIN_WORK): stays lightweight.
        var smallCycle = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(CraftInput.of("B", 1)))
                .pattern("B", 1, List.of(CraftInput.of("A", 1)))
                .build();
        var smallScan = PrimaryInputIndex.scanReachable(smallCycle, "A", 10_000);
        assertEquals(CraftPlannerV2.reachableWorkEstimate(smallCycle, "A"), smallScan.work());
        assertEquals(Map.of("A", 0, "B", 1), smallScan.distances());
        assertNull(smallScan.index(), "small cyclic graph must remain on lightweight admission path");

        // 3. Large strictly layered acyclic DAG (work > INDEX_MIN_WORK): stays lightweight!
        var dagBuilder = CraftGraph.<Integer>builder();
        for (int layer = 0; layer < 20; layer++) {
            for (int i = 0; i < 8; i++) {
                int id = layer * 8 + i;
                int next1 = (layer + 1) * 8 + i;
                int next2 = (layer + 1) * 8 + ((i + 1) % 8);
                dagBuilder.pattern(id, 1, List.of(CraftInput.of(next1, 1), CraftInput.of(next2, 1)));
            }
        }
        var largeDag = dagBuilder.build();
        var dagScan = PrimaryInputIndex.scanReachable(largeDag, 0, 100_000);
        assertTrue(dagScan.work() > PrimaryInputIndex.INDEX_MIN_WORK);
        assertEquals(CraftPlannerV2.reachableWorkEstimate(largeDag, 0), dagScan.work());
        assertNull(dagScan.index(), "strictly layered acyclic DAG must not allocate PrimaryInputIndex edge tables");

        // 4. Cyclic graph above INDEX_MIN_WORK with late back-edge + duplicate pattern registration:
        //    upgrades cleanly via backfillPrefix and matches PrimaryInputIndex.build exactly.
        var cycBuilder = CraftGraph.<Integer>builder();
        var rng = new Random(2026120199L);
        for (int k = 0; k < 120; k++) {
            var p = new CraftPattern<>(k, 1,
                    List.of(CraftInput.of(k + 1, 1), CraftInput.of((k + 2) % 121, 1)),
                    List.of(CraftOutput.of(900 + (k % 5), 1)), "p-" + k);
            cycBuilder.pattern(p);
            if (k % 17 == 0) cycBuilder.pattern(p); // duplicate registration preserved
        }
        // Back-edge deep enough that work > INDEX_MIN_WORK before hitting it
        cycBuilder.pattern(110, 1, List.of(CraftInput.of(10, 1)));
        var cycGraph = cycBuilder.build();
        var cycScan = PrimaryInputIndex.scanReachable(cycGraph, 0, 100_000);
        assertEquals(CraftPlannerV2.reachableWorkEstimate(cycGraph, 0), cycScan.work());
        assertNotNull(cycScan.index(), "large cyclic graph must publish shared PrimaryInputIndex");

        var fresh = PrimaryInputIndex.build(cycGraph, 0);
        var shared = cycScan.index();
        assertEquals(fresh.keys, shared.keys);
        assertEquals(fresh.keyIds, shared.keyIds);
        assertEquals(fresh.patternCount, shared.patternCount);
        assertEquals(fresh.inputCount, shared.inputCount);
        assertArrayEquals(Arrays.copyOf(fresh.distances, fresh.keys.size()),
                Arrays.copyOf(shared.distances, shared.keys.size()));
        assertArrayEquals(Arrays.copyOf(fresh.patternStarts, fresh.keys.size() + 1),
                Arrays.copyOf(shared.patternStarts, shared.keys.size() + 1));
        assertArrayEquals(Arrays.copyOf(fresh.inputStarts, fresh.patternCount + 1),
                Arrays.copyOf(shared.inputStarts, shared.patternCount + 1));
        assertArrayEquals(Arrays.copyOf(fresh.inputKeys, fresh.inputCount),
                Arrays.copyOf(shared.inputKeys, shared.inputCount));
        assertArrayEquals(fresh.output(), shared.output());
        assertArrayEquals(fresh.cyclicComponentIds(), shared.cyclicComponentIds());
        assertEquals(fresh.distancesMap(), cycScan.distances());

        // 5. Work limit exceeded: publishes nothing.
        var overLimit = PrimaryInputIndex.scanReachable(cycGraph, 0, cycScan.work() - 1);
        assertEquals(cycScan.work(), overLimit.work());
        assertNull(overLimit.index());
        assertNull(overLimit.distances());
    }
}
