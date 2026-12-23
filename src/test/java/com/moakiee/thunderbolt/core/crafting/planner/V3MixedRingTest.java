package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Lists;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

class V3MixedRingTest {
    private static CraftPlan<String> mixed(CraftGraph<String> graph, long n, IntPredicate work) {
        var assembly = ConservativeRingSearch.candidateAssembly(graph, null, "X", n, true);
        if (assembly == null) return null;
        var result = ConservativeRingSearch.tryPlanWithCertificate(graph, null, assembly, n, work, true);
        if (result == null) return null;
        assertFalse(result.optimal(), "A token-only lower bound cannot certify a direct alternative");
        return result.plan();
    }

    @Test
    void rawRoutesAndTokenCyclesCompeteForStockInEitherInputOrder() {
        for (boolean directFirst : List.of(true, false)) {
            var inputs = List.of(of("plate", 1), of("coil", 1));
            var builder = CraftGraph.<String>builder()
                    .pattern("X", 1, directFirst ? inputs : Lists.reverse(inputs))
                    .pattern("coil", 1, List.of(of("seed", 1), of("ore", 1)), List.of(CraftOutput.of("spent", 1)))
                    .pattern("seed", 1, List.of(of("spent", 1)))
                    .pattern("plate", 1, List.of(of("ore", 1)))
                    .pattern("plate", 1, List.of(of("bar", 1)))
                    .stock("seed", 1).stock("ore", 4).stock("bar", 1);
            assertNull(mixed(builder.build(), 3, w -> true));
            var graph = builder.stock("bar", 1).build();
            assertNull(mixed(graph, 3, w -> false));
            var plan = mixed(graph, 3, w -> true);
            assertNotNull(plan);
            assertEquals(Map.of("seed", 1L, "ore", 4L, "bar", 2L), plan.usedStock());
            assertEquals(2L, plan.firings().get(graph.patternsFor("seed").get(0)));
            assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 3));
            assertFalse(CraftPlannerV3.solve(graph, "X", 3).planning().plan().budgetExhausted());
        }
    }

    @Test
    void aDirectAndATokenRouteCanSplitOneComponentWithoutDependingOnRegistrationOrder() {
        for (boolean reverse : List.of(true, false)) {
            var make = new CraftPattern<>("coil", 1, List.of(of("seed", 1), of("ore", 1)),
                    List.of(CraftOutput.of("spent", 1)), new Object());
            var direct = new CraftPattern<>("coil", 1, List.of(of("bar", 1)), new Object());
            var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("coil", 1)))
                    .pattern(reverse ? direct : make).pattern(reverse ? make : direct)
                    .pattern("seed", 1, List.of(of("spent", 1)))
                    .stock("bar", 2).stock("ore", 3).stock("seed", 1).build();
            var plan = mixed(graph, 5, w -> true);
            assertNotNull(plan);
            assertEquals(3L, plan.firings().get(make));
            assertEquals(2L, plan.firings().get(direct));
            assertEquals(2L, plan.firings().get(graph.patternsFor("seed").get(0)));
            assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", 5));
        }
    }

    @Test
    void reservesAssemblyInputsAndProjectsTheSharedOreConstraintBeforeBranching() {
        var rich = CraftPattern.weighted("plate", 1, List.of(of("ore", 2)), List.of(), new Object(), 1);
        var lean = CraftPattern.weighted("plate", 1, List.of(of("ore", 1), of("flux", 1)), List.of(), new Object(), 2);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1), of("ore", 1), of("coil", 1)))
                .pattern(rich).pattern(lean)
                .pattern("coil", 1, List.of(of("seed", 1), of("ore", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("seed", 1, List.of(of("spent", 1)))
                .stock("ore", 3_125_000).stock("flux", 875_000).stock("seed", 1).build();
        var work = new AtomicInteger();
        var plan = mixed(graph, 1_000_000, w -> work.addAndGet(w) <= 100);
        assertNotNull(plan);
        assertEquals(125_000L, plan.firings().get(rich));
        assertEquals(875_000L, plan.firings().get(lean));
        assertEquals(Map.of("ore", 3_125_000L, "seed", 1L, "flux", 875_000L), plan.usedStock());
    }

    @Test
    void twoRoutesSharingRawMaterialMatchEnumerationAndEveryDispatchOrder() {
        var random = new Random(274631);
        for (int round = 0; round < 256; round++) {
            int n = random.nextInt(1, 9), stock = random.nextInt(1, 25), bars = random.nextInt(1, 9);
            int u = random.nextInt(1, 5), v = random.nextInt(1, 5);
            // Keep the ring's existing raw-input admission rule.
            int a = random.nextInt(u, 6), b = random.nextInt(1, 5);
            var loop = new CraftPattern<>("coil", u, List.of(of("seed", 1), of("ore", a)),
                    List.of(CraftOutput.of("spent", 1)), new Object());
            var direct = new CraftPattern<>("coil", v, List.of(of("ore", b), of("bar", 1)), new Object());
            var graph = CraftGraph.<String>builder().stock("ore", stock).stock("bar", bars).stock("seed", 1)
                    .pattern("X", 1, List.of(of("ore", 1), of("coil", 1)))
                    .pattern(round % 2 == 0 ? loop : direct).pattern(round % 2 == 0 ? direct : loop)
                    .pattern("seed", 1, List.of(of("spent", 1))).build();
            boolean possible = false;
            for (int x = 0; x <= n; x++)
                for (int y = 0; y <= bars; y++)
                    possible |= u * x + v * y >= n && n + a * x + b * y <= stock;
            var plan = mixed(graph, n, cost -> true);
            assertEquals(possible, plan != null, "round " + round);
            if (plan != null) {
                assertTrue(plan.usedStock().get("ore") <= stock);
                assertTrue(plan.usedStock().getOrDefault("bar", 0L) <= bars);
                assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "X", n), "round " + round);
            }
        }
    }

    private static CraftGraph<String> wide(boolean direct, boolean reverse) {
        var builder = CraftGraph.<String>builder().stock("ore", 216);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 24; ++i) {
            String part = "part" + i, state = "seed" + i + "/";
            inputs.add(of(part, 1));
            if (i != 23) builder.stock(state + 0, 1);
            builder.pattern(part, 1, List.of(of(state + 0, 1), of("ore", 1)),
                    List.of(CraftOutput.of(state + 1, 1)));
            for (int j = 1; j < 38; j++) {
                String from = state + j, to = state + ((j + 1) % 38);
                builder.pattern(to, 1, List.of(of(from, 1)));
                builder.pattern(from, 1, List.of(of(to, 1)));
            }
            if (direct && i == 23) builder.pattern(part, 1, List.of(of("ore", 1)));
        }
        return builder.pattern("X", 1, reverse ? Lists.reverse(inputs) : inputs).build();
    }

    @Test
    void missingTokenRequiresAnIndependentRouteEvenOnWideReversibleGraphs() {
        for (boolean reverse : List.of(false, true)) {
            var result = CraftPlannerV3.solve(wide(true, reverse), "X", 9);
            assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
            assertEquals(CraftPlannerV3.Path.RING, result.path());
            assertEquals(216L, result.planning().plan().usedStock().get("ore"));
            assertTrue(result.searchWork() < 65_536, () -> "work " + result.searchWork());
            assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, CraftPlannerV3.solve(wide(false, reverse), "X", 9).status());
        }
    }
}
