package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

class V3BlockedSupplyTest {
    private static boolean blocked(CraftGraph<String> graph) {
        return V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(256));
    }

    @Test
    void anUnstartedCycleIsBlockedOnlyUntilSomeProducerCanFire() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 2)))
                .pattern("B", 1, List.of(of("A", 1)))
                .stock("B", 1).build();
        assertTrue(blocked(graph));
        assertFalse(blocked(graph.withAdditionalStock(Map.of("B", 1L))));
        assertFalse(V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(2)));
        assertFalse(blocked(graph.withSinglePatternOverride("B", List.of(), true, false, false)));
        assertFalse(blocked(CraftGraph.<String>builder().selfSeedStock("A", 1)
                .pattern("X", 1, List.of(of("A", 1))).build()));
        assertFalse(blocked(CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.returned("A", 1))).build()));
        assertFalse(blocked(CraftGraph.<String>builder()
                .pattern(new CraftPattern<>("X", BigInteger.ONE, List.of(of("raw", 1)),
                        List.of(), null, List.of(List.of(of("other", 1))))).build()));
    }

    @Test
    void theFirstLotCanBeUnreachableEvenWhenEachIngredientHasAProducer() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("seed", 1)))
                .pattern("seed", 2, List.of(of("seed", 1)))
                .pattern("seed", 1, List.of(of("liquid", 8)))
                .pattern("liquid", 1, List.of(of("gas", 1)))
                .pattern("gas", 1, List.of(of("liquid", 1)))
                .stock("liquid", 4).stock("gas", 3);
        var graph = builder.build();
        assertFalse(blocked(graph));
        assertFalse(V3SupplyPotential.provesShortage(graph, "X", 1, new CraftPlannerV3.Budget(256)));
        assertTrue(V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(256), true));
        assertFalse(V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(6), true));
        var side = builder.pattern("other", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("gas", 1)))
                .stock("ore", 1).build();
        var smaller = builder.pattern("seed", 1, List.of(of("liquid", 7))).build();
        for (var funded : List.of(graph.withAdditionalStock(Map.of("gas", 1L)), side, smaller)) {
            assertFalse(V3BlockedSupply.prove(funded, "X", 1, new CraftPlannerV3.Budget(256), true));
        }
    }

    @Test
    void aLargeBatchProofCannotExcludeASmallerOutletOfTheSameMaterial() {
        for (int liquid = 0; liquid <= 6; liquid++) for (int gas = 0; gas <= 6; gas++) {
            var graph = CraftGraph.<String>builder().stock("liquid", liquid).stock("gas", gas)
                    .pattern("liquid", 1, List.of(of("gas", 1)))
                    .pattern("gas", 1, List.of(of("liquid", 1)))
                    .pattern("X", 1, List.of(of("liquid", 8)))
                    .pattern("Y", 1, List.of(of("liquid", 4)), List.of(CraftOutput.of("X", 1))).build();
            var budget = new CraftPlannerV3.Budget(256);
            assertEquals(liquid + gas < 4, V3BlockedSupply.prove(graph, "X", 1, budget, true));
            assertFalse(budget.refused);
        }
    }

    @Test
    void oneLongInputCannotHideAnUnstartedSibling() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("a0", 1), of("loop", 1)))
                .pattern("loop", 1, List.of(of("fuel", 1)))
                .pattern("fuel", 1, List.of(of("loop", 1)));
        for (int i = 0; i < 40; i++)
            builder.pattern("a" + i, 1, List.of(of("a" + (i + 1), 1)));
        var graph = builder.stock("a40", 1).build();
        var budget = new CraftPlannerV3.Budget(64);
        assertTrue(V3BlockedSupply.prove(graph, "X", 1, budget));
        assertTrue(budget.used < 64);
        assertFalse(budget.refused);
        var seeded = graph.withAdditionalStock(Map.of("fuel", 1L));
        assertFalse(V3BlockedSupply.prove(seeded, "X", 1, new CraftPlannerV3.Budget(64)));
        assertTrue(CraftPlannerV3.plan(seeded, "X", 1).feasible());
    }

    @Test
    void repeatedInputDoesNotReserveWorkForAnIdenticalBranch() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("a0", 1), of("a0", 3)));
        for (int i = 0; i < 14; i++)
            builder.pattern("a" + i, 1, List.of(of("a" + (i + 1), 1)));
        var graph = builder.build();
        assertTrue(V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(48)));
        assertFalse(V3BlockedSupply.prove(graph.withAdditionalStock(Map.of("a14", 4L)),
                "X", 1, new CraftPlannerV3.Budget(48)));
    }

    @Test
    void sideProducersCountAgainstTheSameStartupProof() {
        var builder = CraftGraph.<String>builder().pattern("X", 1, List.of(of("raw", 1)));
        for (int i = 0; i < 600; i++)
            builder.pattern("Y" + i, 1, List.of(of("fuel" + i, 1)), List.of(CraftOutput.of("X", 1)));
        var graph = builder.build();
        int limit = V3BlockedSupply.workLimit(graph, "X", 16_384);
        assertTrue(limit > 1_024 && limit <= 4_096);
        assertTrue(V3BlockedSupply.workLimit(graph, "X", 4_096) <= 1_024);
        var small = new CraftPlannerV3.Budget(1_024);
        assertFalse(V3BlockedSupply.prove(graph, "X", 1, small));
        assertTrue(small.used < 10);
        assertTrue(V3BlockedSupply.prove(graph, "X", 1, new CraftPlannerV3.Budget(limit)));
        assertFalse(V3BlockedSupply.prove(graph.withAdditionalStock(Map.of("fuel599", 1L)),
                "X", 1, new CraftPlannerV3.Budget(limit)));
    }

    @Test
    void failedAssumptionsAreRolledBackAndAllSideProducersRemainVisible() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("A", 1, List.of(of("raw", 1)))
                .pattern("B", 1, List.of(of("A", 1)))
                .pattern("B", 1, List.of(of("dust", 1))).stock("raw", 2);
        // A first relies on B which relies on A. Its raw alternative breaks
        // that tentative cycle. B must not retain the failed assumption.
        assertFalse(blocked(builder.build()));

        var x = new CraftPattern<>("X", 1, List.of(of("R", 1)), null);
        var side = new CraftPattern<>("Y", 1, List.of(of("sand", 1)), List.of(CraftOutput.of("R", 1)), null);
        var sideBuilder = CraftGraph.<String>builder().pattern(x)
                .pattern("Z", 1, List.of(of("dust", 1)), List.of(CraftOutput.of("R", 1))).stock("sand", 1);
        var before = sideBuilder.build();
        var after = sideBuilder.pattern(side).build();
        assertTrue(blocked(before));
        assertFalse(blocked(after));
        assertTrue(blocked(before));
        assertFalse(blocked(after.withPatterns(Map.of("X", List.of(x), "Y", List.of(side)))));
        assertFalse(blocked(CraftGraph.<String>builder().pattern(x)
                .pattern("Y", 1, List.of(), List.of(CraftOutput.of("X", 1))).build()));
    }

    @Test
    void localCertificatesNeverExcludeTheIndependentOptimisticClosure() {
        var random = new Random(0x5eed_11L);
        int proofs = 0, enabled = 0;
        for (int trial = 0; trial < 4_096; trial++) {
            int n = 3 + random.nextInt(9);
            var routes = new ArrayList<CraftPattern<Integer>>();
            var builder = CraftGraph.<Integer>builder();
            int[] stock = new int[n];
            for (int k = 0; k < n; k++) {
                stock[k] = random.nextInt(3);
                builder.stock(k, stock[k]);
            }
            int count = 1 + random.nextInt(n * 3);
            for (int i = 0; i < count; i++) {
                var slots = new ArrayList<CraftInput<Integer>>();
                int arity = random.nextInt(5);
                for (int s = 0; s < arity; s++) slots.add(of(random.nextInt(n), random.nextInt(1, 5)));
                var sides = new ArrayList<CraftOutput<Integer>>();
                if (random.nextBoolean()) sides.add(CraftOutput.of(random.nextInt(n), 2));
                var route = new CraftPattern<>(random.nextInt(n), 1, slots, sides, null);
                routes.add(route);
                builder.pattern(route);
            }
            // Once a material can be made, allow an unlimited supply. Check each slot
            // separately, even for duplicates. This only makes the oracle more generous.
            boolean[] obtainable = new boolean[n];
            boolean changed;
            do {
                changed = false;
                next: for (var route : routes) {
                    for (var slot : route.inputs())
                        if (stock[slot.key()] < slot.amount() && !obtainable[slot.key()]) continue next;
                    changed |= !obtainable[route.output()];
                    obtainable[route.output()] = true;
                    for (var side : route.byproducts()) {
                        changed |= !obtainable[side.key()];
                        obtainable[side.key()] = true;
                    }
                }
            } while (changed);
            var graph = builder.build();
            if (obtainable[0]) enabled++;
            for (int work : new int[]{1, random.nextInt(2, 32), 1024}) {
                var budget = new CraftPlannerV3.Budget(work);
                if (V3BlockedSupply.prove(graph, 0, stock[0] + 1, budget)) {
                    proofs++;
                    assertFalse(obtainable[0], "trial " + trial);
                    assertFalse(budget.refused);
                }
                assertTrue(budget.used <= work);
            }
        }
        assertTrue(proofs > 1000 && enabled > 1000);
    }
}
