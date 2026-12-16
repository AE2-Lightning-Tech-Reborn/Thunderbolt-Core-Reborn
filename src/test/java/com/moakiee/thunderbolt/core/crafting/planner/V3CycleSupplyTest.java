package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3CycleSupplyTest {
    @Test
    void recoloringCannotTurnOneWoolIntoTwoOrCombineDifferentColorsInOneBatch() {
        var graph = carpetRecipes("wool", "wool")
                .pattern(CraftPattern.tagConversion("black wool", "wool", null))
                .pattern(CraftPattern.tagConversion("yellow wool", "wool", null))
                .build();
        var bound = compile(graph, "black carpet");
        // Either make a black batch or make a yellow batch and recolor one carpet.
        for (long wool = 0; wool <= 3; wool++) {
            for (long black = 0; black <= 3; black++) {
                for (long yellow = 0; yellow <= 3; yellow++) {
                    var supplied = Map.of("wool", wool, "ink", black, "yellow", yellow);
                    boolean possible = wool >= 2 && (black >= 2 || yellow >= 2 && black >= 1);
                    assertEquals(!possible, bound.reject("black carpet", 1, supplied), supplied::toString);
                }
            }
        }
    }

    private static CraftGraph.Builder<String> carpetRecipes(String toBlack, String toYellow) {
        return CraftGraph.<String>builder()
                .pattern("black carpet", 3, List.of(of("black wool", 2)))
                .pattern("black carpet", 1, List.of(of("yellow carpet", 1), of("ink", 1)))
                .pattern("yellow carpet", 3, List.of(of("yellow wool", 2)))
                .pattern("yellow carpet", 1, List.of(of("black carpet", 1), of("yellow", 1)))
                .pattern("black wool", 1, List.of(of(toBlack, 1), of("ink", 1)))
                .pattern("yellow wool", 1, List.of(of(toYellow, 1), of("yellow", 1)));
    }

    @Test
    void batchesAndSharedDyeBoundLargeOrdersEvenWithTwoRecoloringCycles() {
        var graph = carpetRecipes("to black", "to yellow")
                .pattern(CraftPattern.tagConversion("black wool", "to yellow", null))
                .pattern(CraftPattern.tagConversion("yellow wool", "to black", null)).build();
        var bound = compile(graph, "black carpet");
        // The starting tag must become yellow wool first. Dye 66,666 pieces black and
        // recolor one carpet from the remaining yellow batch to reach 100,000.
        for (long n : new long[] {4, 100, 100_000}) {
            long wool = Math.ceilDiv(n, 3) * 2;
            var full = Map.of("to yellow", wool, "yellow", wool, "ink", wool - 1);
            assertFalse(bound.reject("black carpet", n, full));
            for (String key : full.keySet()) {
                var reduced = new HashMap<>(full);
                reduced.merge(key, -1L, Long::sum);
                assertTrue(bound.reject("black carpet", n, reduced), reduced::toString);
            }
        }
    }

    @Test
    void wholeBatchRoundingAccountsForExistingMembersAndNewlyEnabledUnitRoutes() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1)))
                .pattern("A", 3, List.of(of("ore", 2)))
                .pattern("B", 3, List.of(of("ore", 2)))
                .pattern("A", 1, List.of(of("spare", 1))).stock("ore", 3).build();
        var bound = compile(graph, "A");
        // Independent routes can each see three ore. Two whole batches cost four.
        assertTrue(bound.reject("A", 4, Map.of()));
        assertFalse(bound.reject("A", 4, Map.of("B", 1L)));
        assertFalse(bound.reject("A", 4, Map.of("spare", 1L)));
        assertFalse(bound.reject("A", 4, Map.of("ore", 1L)));
        assertTrue(bound.reject("A", 4, Map.of()));
    }

    @Test
    void aGrowingRouteContributesOnlyItsNetGainToTheBatchDivisor() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 3, List.of(of("A", 1), of("feed", 2)))
                .pattern("A", 3, List.of(of("seed", 2)))
                .stock("A", 1).stock("feed", 2).build();
        var bound = compile(graph, "A");
        assertFalse(bound.reject("A", 3, Map.of()));
        assertFalse(bound.reject("A", 6, Map.of("seed", 2L)));
        assertFalse(bound.reject("A", 5, Map.of("feed", 2L)));
    }

    @Test
    void aSupplementCanStartAnUnseededCycleAndNeverLeaksIntoTheNextProbe() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1))).build();
        var bound = compile(graph, "X");
        assertTrue(bound.reject("X", 1, Map.of()));
        assertFalse(bound.reject("X", 1, Map.of("B", 1L)));
        assertTrue(bound.reject("X", 2, Map.of("A", 1L)));
        assertFalse(bound.reject("X", 2, Map.of("X", 1L, "B", 1L)));
        assertTrue(bound.reject("X", 1, Map.of()));
    }

    @Test
    void competingRoutesMayEachCountTheEntireExternalStockInAnUpperBound() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .pattern("B", 1, List.of(of("ore", 1))).build();
        var bound = compile(graph, "X");
        assertTrue(bound.reject("X", 1, Map.of()));
        // The full search must settle the competition when only one ore is available.
        assertFalse(bound.reject("X", 1, Map.of("ore", 1L)));
        assertFalse(bound.reject("X", 1, Map.of("ore", 2L)));
    }

    @Test
    void positiveNetGrowthNeedsASeedAndIsLimitedByItsExternalFeed() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 2, List.of(of("A", 1), of("feed", 1))).stock("feed", 3).build();
        var bound = compile(graph, "A");
        assertTrue(bound.reject("A", 1, Map.of()));
        assertFalse(bound.reject("A", 4, Map.of("A", 1L)));
        assertTrue(bound.reject("A", 5, Map.of("A", 1L)));
        assertFalse(bound.reject("A", 5, Map.of("A", 1L, "feed", 1L)));

        var doubling = CraftGraph.<String>builder()
                .pattern("A", 2, List.of(of("A", 1))).stock("A", 1).build();
        assertFalse(compile(doubling, "A").reject("A", Sat.SAT - 1, Map.of()));
    }

    @Test
    void saturationOfAnIntermediateBoundRemainsUnboundedAfterDivision() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 4)))
                .pattern("A", 2, List.of(of("A", 1))).stock("A", 1).build();
        assertFalse(compile(graph, "X").reject("X", Sat.SAT - 1, Map.of()));
    }

    @Test
    void aPassLimitLeavesLongUnfinishedCyclesOpen() {
        var recipes = CraftGraph.<String>builder().pattern("X", 1, List.of(of("0", 1)));
        // The blocked alternatives place every ring key in the first BFS layer. Reverse
        // traversal advances the seed by one edge per pass before it can reach key 0.
        for (int i = 1; i < 32; i++) {
            recipes.pattern("X", 1, List.of(of(Integer.toString(i), 1), of("blocked", 1)));
        }
        for (int i = 0; i < 32; i++) {
            recipes.pattern(Integer.toString(i), 1, List.of(of(Integer.toString((i + 31) % 32), 1)));
        }
        var bound = compile(recipes.build(), "X");
        assertTrue(bound.reject("X", 1, Map.of()));
        assertFalse(bound.reject("X", 1, Map.of("1", 1L)));
        assertFalse(bound.reject("X", 2, Map.of("1", 1L)));
    }

    @Test
    void unsupportedSemanticsAndMismatchedClosuresAreDeclined() {
        var plain = CraftGraph.<String>builder().pattern("X", 1, List.of(of("X", 1))).build();
        var index = PrimaryInputIndex.build(plain, "X");
        var bound = compile(plain, "X");
        assertFalse(bound.reject("Y", 1, Map.of()));
        assertFalse(bound.reject("X", Sat.SAT, Map.of()));
        assertFalse(bound.reject("X", 1, Map.of("X", Sat.SAT)));
        assertFalse(bound.reject("X", 1, Map.of("X", -1L)));
        assertFalse(bound.reject("X", 1, Map.of("unrelated", 1L)));
        assertNull(V3CycleSupply.compile(CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("other", 1))).build(), index));
        for (var graph : List.of(
                CraftGraph.<String>builder().pattern("X", 1, List.of(of("Y", 1))).build(),
                CraftGraph.<String>builder().pattern("X", 1, List.of(of("X", 1)))
                        .selfSeedStock("X", 1).build(),
                CraftGraph.<String>builder().pattern("X", 1, List.of(CraftInput.returned("X", 1))).build(),
                CraftGraph.<String>builder().pattern("X", 1, List.of(of("X", 1)),
                        List.of(CraftOutput.of("Y", 2))).build(),
                CraftGraph.<String>builder().pattern(new CraftPattern<>("X", BigInteger.ONE,
                        List.of(of("X", 1)), List.of(), null, List.of(List.of(of("X", 1))))).build(),
                CraftGraph.<String>builder().pattern("X", Sat.SAT, List.of(of("X", 1))).build(),
                CraftGraph.<String>builder().pattern("X", 1, List.of(of("X", Sat.SAT))).build())) {
            assertNull(V3CycleSupply.compile(graph, PrimaryInputIndex.build(graph, "X")));
        }
    }

    @Test
    void oversizedClosuresAndCancellationCannotBecomeProofs() {
        var builder = CraftGraph.<String>builder();
        var loop = new CraftPattern<>("X", 1, List.of(of("X", 1)), null);
        builder.pattern(loop);
        var graph = builder.build();
        var index = PrimaryInputIndex.build(graph, "X");
        var bound = compile(graph, "X");
        for (int i = 0; i < V3MaterialSearch.MAX_GRAPH_WORK; i++) builder.pattern(loop);
        var wide = builder.build();
        assertNull(V3CycleSupply.compile(wide, PrimaryInputIndex.build(wide, "X")));
        try (var ignored = PlanningCancellation.limitOptionalWork(0)) {
            assertThrows(PlanningCancellation.OptionalWorkLimit.class, () -> bound.reject("X", 1, Map.of()));
        }
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> V3CycleSupply.compile(graph, index));
            assertThrows(CancellationException.class, () -> bound.reject("X", 1, Map.of()));
        } finally {
            Thread.interrupted();
        }
    }

    private static V3CycleSupply<String> compile(CraftGraph<String> graph, String target) {
        var bound = V3CycleSupply.compile(graph, PrimaryInputIndex.build(graph, target));
        assertNotNull(bound);
        return bound;
    }
}
