package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Lists;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class V3ExecutionBoundTest {
    private static boolean tight(CraftGraph<String> graph, long amount, Map<CraftPattern<String>, Long> counts) {
        var plan = CraftPlannerV3.replay(graph, counts, "X", amount);
        assertNotNull(plan);
        assertTrue(plan.feasible());
        return V3ExecutionBound.tight(graph, "X", amount, plan, new CraftPlannerV3.Budget(4_096));
    }

    @Test
    void aJointOutputCannotPayBothInputPricesTwice() {
        var both = new CraftPattern<>("A", 1, List.of(of("raw", 1)), List.of(CraftOutput.of("B", 1)), "both");
        var a = new CraftPattern<>("A", 1, List.of(of("raw", 1)), "only A");
        var b = new CraftPattern<>("B", 1, List.of(of("raw", 1)), "only B");
        for (boolean reverse : List.of(false, true)) {
            var inputs = List.of(of("A", 1), of("B", 1));
            var x = new CraftPattern<>("X", 1, reverse ? Lists.reverse(inputs) : inputs, "assembly");
            var graph = CraftGraph.<String>builder().stock("raw", 2)
                    .pattern(x).pattern(a).pattern(b).pattern(both).build();
            assertFalse(tight(graph, 1, Map.of(x, 1L, a, 1L, b, 1L)));
            assertTrue(tight(graph, 1, Map.of(x, 1L, both, 1L)));
        }
    }

    @Test
    void stockedMembersAndFreeTransfersCanDefeatAPaidRoute() {
        var bind = CraftPattern.tagConversion("raw", 2, "tag", "free");
        var x = new CraftPattern<>("X", 1, List.of(of("tag", 1)), "assembly");
        var paid = CraftPattern.weighted("X", 1, List.of(of("raw", 1)), List.of(), "direct", 2);
        var graph = CraftGraph.<String>builder().stock("raw", 2).pattern(bind).pattern(x).pattern(paid).build();
        assertFalse(tight(graph, 1, Map.of(paid, 1L)));
        assertTrue(tight(graph, 1, Map.of(x, 1L, bind, 1L)));
        var plan = CraftPlannerV3.replay(graph, Map.of(bind, 1L), "tag", 1);
        assertNotNull(plan);
        assertEquals(BigInteger.ZERO, plan.executionCount());
        assertTrue(V3ExecutionBound.tight(graph, "tag", 1, plan, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void incompleteOrUnrepresentableBoundsDoNotPruneOtherRoutes() {
        var x = new CraftPattern<>("X", 1, List.of(of("raw", 1)), "direct");
        var builder = CraftGraph.<String>builder().stock("raw", 10).pattern(x);
        var graph = builder.build();
        var plan = CraftPlannerV3.replay(graph, Map.of(x, 2L), "X", 2);
        var budget = new CraftPlannerV3.Budget(1);
        assertFalse(V3ExecutionBound.tight(graph, "X", 2, plan, budget));
        assertTrue(budget.refused);
        assertEquals(1, budget.used);
        assertTrue(tight(graph, 2, Map.of(x, 2L)));
        var cycle = builder.pattern("X", 3, List.of(of("X", 1))).build();
        assertFalse(tight(cycle, 2, Map.of(x, 2L)));
        var huge = new CraftPattern<>("X", BigInteger.ONE.shiftLeft(80), List.of(of("raw", 1)), List.of(), "huge");
        assertFalse(tight(CraftGraph.<String>builder().stock("raw", 2).pattern(x).pattern(huge).build(),
                2, Map.of(x, 2L)));
        assertFalse(tight(CraftGraph.<String>builder().stock("raw", 2).reusableStock("scope", "tool", 1)
                .pattern(x).build(), 2, Map.of(x, 2L)));
    }

    @Test
    void everyCertifiedBatchMatchesExhaustiveMixedLotCost() {
        int certified = 0;
        for (int yield = 1; yield <= 5; yield++) for (int cost = 1; cost <= 5; cost++) {
            var first = CraftPattern.weighted("X", yield, List.of(of("ore", 1)), List.of(), "first", cost);
            var other = CraftPattern.weighted("X", 3, List.of(of("ore", 1)), List.of(), "other", 2);
            var graph = CraftGraph.<String>builder().stock("ore", 20).pattern(first).pattern(other).build();
            for (int need = 1; need <= 20; need++) {
                long count = Sat.ceilDiv(need, yield);
                long best = cost * count;
                for (long i = 0; i < count; i++)
                    best = Math.min(best, i * cost + 2 * Sat.ceilDiv(need - i * yield, 3));
                if (tight(graph, need, Map.of(first, count))) {
                    certified++;
                    assertEquals(best, cost * count);
                }
            }
        }
        assertTrue(certified > 0);
    }
}
