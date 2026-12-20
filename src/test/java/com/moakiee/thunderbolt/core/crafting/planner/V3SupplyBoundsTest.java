package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3SupplyBoundsTest {
    @Test
    void onlyReachableAlternativesAffectSignedBatchProofs() {
        var recipes = CraftGraph.<String>builder()
                .pattern("bundle", 1, List.of(of("part", 4)))
                .pattern("part", 4, List.of(of("bundle", 1)))
                .pattern(CraftPattern.tagConversion("other", "tag", null))
                .pattern("unrelated", 1, List.of(of("tag", 1)), List.of(CraftOutput.of("scrap", 1)))
                .stock("part", 7).stock("bundle", 2).stock("other", 1);
        var graph = recipes.build();
        var shortOrder = CraftPlannerV3.solve(graph, "bundle", 4);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortOrder.status());
        assertEquals(Map.of("part", 1L), shortOrder.planning().plan().missing());
        var ready = CraftPlannerV3.solve(graph, "bundle", 3);
        assertEquals(CraftPlannerV3.Path.MATERIAL_BALANCE, ready.path());
        assertNotNull(CraftPlannerV3.replay(graph, ready.planning().plan().firings(), "bundle", 3));

        var alternative = recipes.pattern("part", 1, List.of(of("tag", 1))).build();
        assertNull(V3SupplyBounds.compile(alternative, PrimaryInputIndex.build(alternative, "bundle"), 4, true));
        assertEquals(CraftPlannerV3.Status.FEASIBLE, CraftPlannerV3.solve(alternative, "bundle", 4).status());
    }

    @Test
    void oppositeBatchesCarrySignedDemandAndStillNeedARealSeed() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(of("a", 2), of("b", 3)))
                .pattern("b", 3, List.of(of("a", 2)))
                .pattern("a", 2, List.of(of("b", 3))).build();
        var bounds = V3SupplyBounds.compile(graph, PrimaryInputIndex.build(graph, "target"), 1, true);
        assertNotNull(bounds);
        assertTrue(bounds.impossible(Map.of()));
        assertTrue(bounds.impossible(Map.of("a", 1L, "b", 5L)));
        for (var stock : List.of(Map.of("a", 4L), Map.of("b", 6L), Map.of("a", 2L, "b", 3L))) {
            assertFalse(bounds.impossible(stock));
            var plan = bounds.replayMinimum(graph.withAdditionalOrdinaryStock(stock), "target", 1);
            assertNotNull(plan);
            assertTrue(plan.feasible());
            assertEquals(stock, plan.usedStock());
        }
    }

    @Test
    void coProductsWithTwoPossibleAnchorsCannotHideAnUnavoidableWithdrawal() {
        var g = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("ore", 2)))
                .pattern("B", 1, List.of(of("ore", 1), of("blank", 1)), List.of(CraftOutput.of("A", 1)))
                .pattern("A", 1, List.of(of("blank", 1), of("ore", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("blank", 1, List.of(of("ore", 1), of("ore", 1))).build();
        var bounds = V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, "X"), 1);
        assertNotNull(bounds);
        assertTrue(bounds.impossible(Map.of("ore", 2L)));
        assertFalse(bounds.impossible(Map.of("ore", 3L)));
        assertFalse(bounds.impossible(Map.of("ore", 2L, "B", 1L)));
        assertTrue(bounds.impossible(Map.of("ore", 2L)));
        assertFalse(bounds.impossible(Map.of("ore", Sat.SAT)));
        assertEquals(0, g.stock("ore"));
    }

    @Test
    void proportionalBatchesAndSharedTagMembersBothDrawFromTheRealStock() {
        var g = CraftGraph.<String>builder().stock("R", 2)
                .pattern("X", 1, List.of(of("part", 3), of("tag", 1)))
                .pattern("part", 1, List.of(of("R", 1)))
                .pattern("part", 8, List.of(of("R", 8)))
                .pattern(CraftPattern.tagConversion("R", 2, "tag", "red"))
                .pattern(CraftPattern.tagConversion("B", 2, "tag", "blue")).build();
        var bounds = V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, "X"), 1);
        assertNotNull(bounds);
        assertTrue(bounds.impossible(Map.of("R", 2L, "B", 1L)));
        assertFalse(bounds.impossible(Map.of("R", 3L)));
        assertFalse(bounds.impossible(Map.of("R", 1L, "B", 2L)));
        assertTrue(bounds.impossible(Map.of("B", 3L)));
    }

    @Test
    void doesNotAssumeThatAnOptionalRouteIsMandatoryOrThatAWitnessExists() {
        var g = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("a", 1))).pattern("X", 1, List.of(of("b", 1)))
                .pattern("a", 1, List.of(of("a", 1)), List.of(CraftOutput.of("a", 1))).build();
        var bounds = V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, "X"), 1);
        assertNotNull(bounds);
        assertFalse(bounds.impossible(Map.of("b", 1L)));
        // An optimistic balance may permit an unseeded feedback loop. Execution never may.
        assertFalse(CraftPlannerV3.plan(g, "X", 1).feasible());
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> bounds.impossible(Map.of()));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void oversizedAmountsAndReturnedInputsAreOutsideTheOrdinaryBound() {
        for (var input : List.of(of("R", Sat.SAT), CraftInput.returned("R", 1))) {
            var g = CraftGraph.<String>builder().pattern("X", 1, List.of(input)).build();
            assertNull(V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, "X"), 2));
        }
        var g = CraftGraph.<String>builder().pattern("X", 1, List.of(of("R", Sat.SAT - 1))).build();
        var bounds = V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, "X"), 2);
        assertNotNull(bounds);
        assertFalse(bounds.impossible(Map.of("R", Long.MAX_VALUE)));
    }

    @Test
    void neverRejectsAnIntegerBalanceEvenWithDuplicateSlotsAndFeedback() {
        var random = new Random(20261216);
        for (int i = 0; i < 512; i++) {
            var builder = CraftGraph.<Integer>builder();
            int keys = 3 + random.nextInt(6);
            long[] need = new long[keys];
            long target = need[0] = 1 + random.nextInt(16);
            var all = new ArrayList<CraftInput<Integer>>();
            for (int k = 1; k < keys; k++) all.add(of(k, 1));
            builder.pattern(0, 1, all); // Include every column in the uncut primary closure.
            for (int p = 0; p < 2 * keys; p++) {
                int output = random.nextInt(keys), side = random.nextInt(keys);
                int a = random.nextInt(keys), b = random.nextInt(keys);
                int scale = 1 + random.nextInt(4), times = random.nextInt(8);
                var route = new CraftPattern<>(output, scale, List.of(of(a, 2L * scale), of(b, scale)),
                        p % 2 == 0 ? List.of(CraftOutput.of(side, 1)) : List.of(), null);
                builder.pattern(route);
                if (p % 3 == 0) builder.pattern(route);
                need[a] += 2L * scale * times;
                need[b] += (long) scale * times;
                need[output] -= (long) scale * times;
                if (p % 2 == 0) need[side] -= times;
            }
            var supplement = new HashMap<Integer, Long>();
            for (int k = 0; k < keys; k++) {
                if (need[k] <= 0) continue;
                long starting = need[k] / 2;
                builder.stock(k, starting);
                supplement.put(k, need[k] - starting);
            }
            var g = builder.build();
            var bounds = V3SupplyBounds.compile(g, PrimaryInputIndex.build(g, 0), target);
            assertNotNull(bounds);
            bounds.impossible(Map.of()); // A rejected attempt must not contaminate the next one.
            assertFalse(bounds.impossible(supplement), "integer witness " + i);
        }
    }
}
