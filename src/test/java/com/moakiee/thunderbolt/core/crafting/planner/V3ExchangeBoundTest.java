package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3ExchangeBoundTest {
    private static boolean shortOf(CraftGraph<String> graph, long amount) {
        return V3SparsePotential.proveNonGrowing(graph, "X", amount, new CraftPlannerV3.Budget(32_768), true, true);
    }

    @Test
    void twoAdmissibleDirectionsCannotBeCombinedForAGain() {
        var graph = CraftGraph.<String>builder().stock("ore", 10).stock("block", 3).stock("X", 2)
                .pattern("X", 2, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("block", 1)), List.of(CraftOutput.of("dust", 4)))
                .pattern("block", 1, List.of(of("ore", 1)))
                .pattern("block", 1, List.of(of("ore", 2), of("dust", 4))).build();
        // Ordinary material balance allows pumping the pair. Only the
        // non-growing planner can conclude shortage on this graph.
        assertFalse(V3SparsePotential.prove(graph, "X", 35, new CraftPlannerV3.Budget(32_768), true));
        assertTrue(shortOf(graph, 35));
        assertFalse(shortOf(graph, 34));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("ore", 1L)), 35));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, CraftPlannerV3.solve(graph, "X", 35).status());
    }

    @Test
    void aChargedSideProductOrAnIndependentOutletCanPreventTheDiscount() {
        var base = CraftGraph.<String>builder().stock("ore", 5)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)));
        assertTrue(shortOf(base.build(), 6));
        // Use only the forward converter and spend its output elsewhere.
        var graph = base.pattern("X", 3, List.of(of("plate", 1))).build();
        assertTrue(CraftPlannerV3.plan(graph, "X", 15).feasible());
        assertFalse(shortOf(graph, 15));
        var coupled = CraftGraph.<String>builder().stock("ore", 5)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("X", 3))).build();
        assertFalse(shortOf(coupled, 15));
    }

    @Test
    void creditedReturnsThroughDifferentIntermediatesShareOneBudget() {
        var builder = CraftGraph.<String>builder()
                .stock("ore", 7).stock("part", 2).stock("chip", 1)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("chip", 1)))
                .pattern("part", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("chip", 1)));
        // Keeping either return is legal. Crediting both would double each
        // unit of ore, even though each individual path looks conservative.
        var graph = builder.build();
        assertTrue(shortOf(graph, 11));
        assertFalse(shortOf(graph, 10));
        assertFalse(V3SparsePotential.prove(graph, "X", 11, new CraftPlannerV3.Budget(32_768), true));
        // An independent outlet can spend both products without any return.
        var canSpendBoth = builder.pattern("X", 3, List.of(of("part", 1), of("chip", 1))).build();
        assertFalse(shortOf(canSpendBoth, 21));
    }

    @Test
    void aReturnedInputIsNotAnOrdinaryOneWayEdge() {
        var graph = CraftGraph.<String>builder().stock("ore", 3)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 1, List.of(of("stock", 1)))
                .pattern("stock", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("ore", 1)))
                .pattern("X", 1, List.of(of("stock", 1))).build();
        assertFalse(shortOf(graph, 4));
    }

    @Test
    void anotherInputCanPayForTheApparentGrowth() {
        var graph = CraftGraph.<String>builder().stock("ore", 1).stock("flux", 9)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1), of("flux", 1)))
                .pattern("flux", 1, List.of(of("ore", 1))).build();
        assertFalse(shortOf(graph, 10));
    }

    @Test
    void everySingleDirectionCombinationRemainsAvailableWithSharedInventory() {
        var random = new Random(123097);
        for (int round = 0; round < 256; round++) {
            int ore = random.nextInt(1, 20);
            var builder = CraftGraph.<String>builder().stock("ore", ore).pattern("X", 1, List.of(of("ore", 1)));
            int amount = ore;
            for (int k = 0; k < 4; k++) {
                int units = random.nextInt(1, 9), lot = random.nextInt(1, 9), stock = random.nextInt(1, 50);
                String key = "plate" + k;
                builder.stock(key, stock).pattern("ore", units, List.of(of(key, lot)))
                        .pattern(key, random.nextInt(1, 10), List.of(of("ore", random.nextInt(1, 10))));
                amount += stock / lot * units;
            }
            assertFalse(shortOf(builder.build(), amount), "round " + round);
        }
    }

    @Test
    void aSingleSeedCanBeSpentBeforeTheFirstRefill() {
        var builder = CraftGraph.<String>builder().stock("seed", 1).stock("fuel", 100)
                .pattern("seed", 2, List.of(of("seed", 1), of("fuel", 1)))
                .pattern("fuel", 1, List.of(of("seed", 1)))
                .pattern("X", 1, List.of(of("seed", 1)));
        var graph = builder.build();
        assertFalse(shortOf(graph, 1));
        assertTrue(shortOf(graph, 2));
        assertFalse(V3SparsePotential.prove(graph, "X", 2, new CraftPlannerV3.Budget(32_768), true));
        // A separate inlet can restart the seed even after the first withdrawal.
        var restart = builder.stock("bar", 3).pattern("seed", 1, List.of(of("bar", 1))).build();
        assertFalse(shortOf(restart, 4));
    }

    @Test
    void aLargerWithdrawalCannotBeForcedBeforeTheRefill() {
        var graph = CraftGraph.<String>builder().stock("seed", 1).stock("fuel", 1)
                .pattern("seed", 2, List.of(of("seed", 1), of("fuel", 1)))
                .pattern("X", 1, List.of(of("seed", 2)), List.of(CraftOutput.of("fuel", 1))).build();
        // The only initial firing makes the second seed. The only remaining
        // firing pays both seeds and returns the fuel, without net growth.
        assertFalse(shortOf(graph, 1));
    }

    @Test
    void theTargetItselfNeedsASoleSeedAndNoDelayedOutlet() {
        var builder = CraftGraph.<String>builder().stock("X", 1).stock("fuel", 2)
                .pattern("X", 2, List.of(of("X", 1), of("fuel", 1)))
                .pattern("fuel", 1, List.of(of("X", 1)));
        assertTrue(shortOf(builder.build(), 2));
        // Two starting tokens allow one withdrawal followed by two refills.
        assertFalse(shortOf(builder.build().withAdditionalStock(Map.of("X", 1L)), 3));
        var delayed = builder.pattern("fuel", 1, List.of(of("X", 2))).build();
        assertFalse(shortOf(delayed, 2));
    }

    @Test
    void onlyOutletsReturningToAnInputCanFundSelfGrowth() {
        var builder = CraftGraph.<String>builder().stock("X", 3).stock("ore", 12).stock("wire", 2)
                .pattern("X", 2, List.of(of("X", 1), of("feed", 1)))
                .pattern("feed", 1, List.of(of("ore", 1)))
                .pattern("waste", 1, List.of(of("X", 1), of("wire", 1)));
        var isolated = builder.build();
        // No amount of ore can make the self-loop non-growing. The
        // unrelated outlet does not close the circuit.
        assertFalse(V3SparsePotential.prove(isolated, "X", 4, new CraftPlannerV3.Budget(4_096), true));
        assertTrue(shortOf(isolated, 4));
        assertFalse(shortOf(isolated, 3));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, CraftPlannerV3.solve(isolated, "X", 4).status());
        // Even an indirect path returning only a side output must be seen.
        var linked = builder.pattern("scrap", 1, List.of(of("X", 1)), List.of(CraftOutput.of("ore", 1))).build();
        assertFalse(shortOf(linked, 4));
        assertFalse(shortOf(linked.withSinglePatternOverride("ore", List.of(), true, false, false), 4));
    }

    @Test
    void aQuickBoundMayKeepColdRoutesButCannotDropAnAvailableSupplier() {
        var builder = CraftGraph.<String>builder().stock("bar", 7)
                .pattern("X", 1, List.of(of("bar", 1)))
                .pattern("X", 1, List.of(of("loop", 1)), List.of(CraftOutput.of("loop", 1)));
        var cold = builder.build();
        assertFalse(V3SparsePotential.quick(cold, "X", 8, new CraftPlannerV3.Budget(4_096)));
        assertTrue(shortOf(cold, 8));
        var started = builder.stock("loop", 1).build();
        assertFalse(shortOf(started, 8));
        assertFalse(V3SparsePotential.quick(started, "X", 8, new CraftPlannerV3.Budget(4_096)));
    }

    @Test
    void mandatoryConversionClosesAMultiStepReturnAtItsOriginalPrice() {
        var builder = CraftGraph.<String>builder().stock("metal", 10).stock("flux", 3)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 1, List.of(of("metal", 1)))
                .pattern("metal", 1, List.of(of("plate", 1)))
                .pattern("plate", 2, List.of(of("ore", 1)))
                .pattern("plate", 1, List.of(of("metal", 1), of("flux", 1)));
        var graph = builder.build();
        assertTrue(shortOf(graph, 11));
        assertFalse(shortOf(graph, 10));
        assertTrue(CraftPlannerV3.plan(graph, "X", 10).feasible());
        // A second source removes the obligation to run metal -> ore.
        var alternative = builder.pattern("spent", 1, List.of(of("flux", 1)),
                List.of(CraftOutput.of("ore", 1))).build();
        assertFalse(shortOf(alternative, 13));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("ore", 2L)), 12));
    }

    @Test
    void aDiscountCanFollowAProductWhoseOnlyExitReturnsTheDiscountedInput() {
        var builder = CraftGraph.<String>builder().stock("ore", 3).stock("plate", 2)
                .stock("flux", 8).stock("bolt", 8)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .pattern("sleeve", 1, List.of(of("plate", 1), of("flux", 1)))
                .pattern("plate", 1, List.of(of("sleeve", 1)));
        var graph = builder.build();
        // Taking the packing route does not create a second source of plates.
        assertTrue(shortOf(graph, 8));
        assertFalse(shortOf(graph, 7));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("sleeve", 1L)), 8));

        var outlet = builder.pattern("X", 4, List.of(of("sleeve", 1), of("bolt", 1))).build();
        assertFalse(shortOf(outlet, 8));
        assertTrue(CraftPlannerV3.plan(outlet, "X", 8).feasible());
    }

    @Test
    void aWideColdProducerMayBeExcludedOnlyWithACompleteStartupCheck() {
        var outputs = new ArrayList<CraftOutput<String>>();
        for (int i = 0; i < 96; i++) outputs.add(CraftOutput.of("dust" + i, 1));
        var builder = CraftGraph.<String>builder().stock("ore", 1)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("loop", 1, List.of(of("loop", 1)))
                .pattern("X", 1, List.of(of("loop", 1)), outputs);
        var cold = builder.build();
        assertTrue(V3SparsePotential.quick(cold, "X", 2, new CraftPlannerV3.Budget(4_096)));
        var started = cold.withAdditionalStock(Map.of("loop", 1L));
        assertFalse(V3SparsePotential.quick(started, "X", 2, new CraftPlannerV3.Budget(4_096)));
        assertFalse(V3SparsePotential.quick(started, "X", 2, new CraftPlannerV3.Budget(64)));
        // Another orientation with different inputs can also supply the goal.
        var extra = builder.stock("raw", 1)
                .pattern("dust0", 1, List.of(of("raw", 1)), List.of(CraftOutput.of("X", 1))).build();
        assertEquals(0, extra.stock("loop"));
        assertFalse(V3SparsePotential.quick(extra, "X", 2, new CraftPlannerV3.Budget(4_096)));
    }

    @Test
    void missingIndexOverflowAndExhaustedAllowanceAreNotProofs() {
        var graph = CraftGraph.<String>builder().stock("ore", 3)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("block", 1)))
                .pattern("block", 1, List.of(of("ore", 1))).build();
        assertFalse(V3SparsePotential.proveNonGrowing(graph, "X", 4, new CraftPlannerV3.Budget(1), true, true));
        assertFalse(shortOf(graph, Sat.SAT));
        assertFalse(shortOf(graph.withSinglePatternOverride("ore", graph.patternsFor("ore"), true, false, false), 4));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> shortOf(graph, 4));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aDiscountCanFollowBranchingReturnPathsButCannotCrossAnIndependentOutlet() {
        var builder = CraftGraph.<String>builder().stock("ore", 3).stock("plate", 2)
                .stock("flux", 8).stock("bolt", 8)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("ore", 2, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .pattern("sleeve", 1, List.of(of("plate", 1), of("flux", 1)));
        for (String part : List.of("left", "right")) {
            builder.pattern(part, 1, List.of(of("sleeve", 1)))
                    .pattern("plate", 1, List.of(of(part, 1)));
        }
        var closed = builder.build();
        assertTrue(shortOf(closed, 8));
        assertFalse(shortOf(closed, 7));
        var outlet = builder.pattern("X", 4, List.of(of("right", 1), of("bolt", 1))).build();
        assertFalse(shortOf(outlet, 8));
        assertTrue(CraftPlannerV3.plan(outlet, "X", 8).feasible());
    }
}
