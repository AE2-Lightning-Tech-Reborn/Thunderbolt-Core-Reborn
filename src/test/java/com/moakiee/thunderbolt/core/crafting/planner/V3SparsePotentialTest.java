package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3SparsePotentialTest {
    private static boolean shortOf(CraftGraph<String> graph, long target) {
        return V3SparsePotential.prove(graph, "X", target, new CraftPlannerV3.Budget(4_096), false);
    }

    @Test
    void sharedStockAndJointOutputsAreChargedOnceAcrossAllOrientations() {
        var batch = new Object();
        var raw = List.of(of("ore", 1), of("ore", 1));
        var graph = CraftGraph.<String>builder().stock("ore", 6).stock("X", 3)
                .pattern("X", 2, List.of(of("A", 3), of("B", 2)))
                .pattern(new CraftPattern<>("A", 3, raw, List.of(CraftOutput.of("B", 2)), batch))
                .pattern(new CraftPattern<>("B", 2, raw, List.of(CraftOutput.of("A", 3)), batch)).build();
        assertFalse(shortOf(graph, 9));
        assertTrue(shortOf(graph, 10));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("ore", 2L)), 10));
    }

    @Test
    void aFractionalSurplusDoesNotFinishTheLastRequiredLot() {
        var graph = CraftGraph.<String>builder().stock("bar", 15)
                .pattern("X", 3, List.of(of("plate", 6)))
                .pattern("plate", 1, List.of(of("bar", 1))).build();
        // The first quote would cover 7.5 units. Follow it through the
        // conversion before judging the three batches needed to deliver 7.
        assertFalse(shortOf(graph, 6));
        assertTrue(shortOf(graph, 7));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("bar", 3L)), 7));
    }

    @Test
    void openingASecondProducerCanInvalidateAnEarlierPrice() {
        var builder = CraftGraph.<String>builder().stock("ore", 2)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .pattern("B", 1, List.of(of("ore", 1)));
        assertTrue(shortOf(builder.build(), 2));
        var coupled = builder.pattern("waste", 1, List.of(of("ore", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("B", 1))).build();
        assertFalse(shortOf(coupled, 2));
        assertTrue(shortOf(coupled, 3));
        assertFalse(shortOf(builder.pattern("idle", 1, List.of(),
                List.of(CraftOutput.of("A", 2), CraftOutput.of("B", 2))).build(), 3));
    }

    @Test
    void aColdCycleIsExcludedOnlyUntilItCanStart() {
        var builder = CraftGraph.<String>builder().stock("ore", 1)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("A", 1, List.of(of("B", 1)));
        assertTrue(shortOf(builder.build(), 2));
        assertFalse(shortOf(builder.stock("B", 1).build(), 2));
    }

    @Test
    void aFractionalConversionPriceNeedsAnExactLastBatchComparison() {
        var graph = CraftGraph.<String>builder().stock("ore", 21)
                .pattern("X", 5, List.of(of("feed", 3)))
                .pattern("feed", 2, List.of(of("ore", 7))).build();
        assertFalse(shortOf(graph, 10));
        assertTrue(shortOf(graph, 11));
        assertFalse(V3SparsePotential.prove(graph, "X", 11, new CraftPlannerV3.Budget(1), false));
        var changed = graph.withSinglePatternOverride("X", List.of(new CraftPattern<>("X", 5,
                List.of(of("feed", 3)), List.of(CraftOutput.of("dust", 1)), "joint")), true, false, false);
        assertFalse(shortOf(changed, 11));
    }

    @Test
    void addingManyCompetingSuppliersKeepsTheEarlierPricesAndTheLastAlternative() {
        var builder = CraftGraph.<String>builder().pattern("X", 1, List.of(of("part", 1)));
        for (int i = 0; i < 150; i++) {
            builder.stock("ore" + i, 1).pattern("part", 1, List.of(of("ore" + i, 1)));
        }
        var graph = builder.build();
        assertTrue(V3SparsePotential.prove(graph, "X", 151, new CraftPlannerV3.Budget(32_768), false));
        assertFalse(V3SparsePotential.prove(graph, "X", 150, new CraftPlannerV3.Budget(32_768), false));
        var extra = builder.pattern("scrap", 1, List.of(), List.of(CraftOutput.of("part", 1))).build();
        assertFalse(V3SparsePotential.prove(extra, "X", 151, new CraftPlannerV3.Budget(32_768), false));
    }

    @Test
    void onlyWholeNetChangesCanPayForTheOrder() {
        var graph = CraftGraph.<String>builder().stock("ore", 5).stock("X", 4)
                .pattern("X", 2, List.of(of("ore", 3))).build();
        // Continuous capacity is 3 1/3 additional units. The third unit
        // needs the second batch, and the last two ore cannot pay for it.
        assertTrue(shortOf(graph, 7));
        assertFalse(shortOf(graph, 6));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("ore", 1L)), 7));

        var split = CraftGraph.<String>builder().stock("A", 3).stock("B", 3)
                .pattern("X", 1, List.of(of("A", 2)))
                .pattern("X", 1, List.of(of("B", 2))).build();
        assertTrue(shortOf(split, 3));
        assertFalse(shortOf(split, 2));
    }

    @Test
    void unaffordableBatchDisconnectsTwoReversiblePools() {
        var builder = CraftGraph.<String>builder().stock("ingot", 1)
                .pattern("bar", 1, List.of(of("ingot", 1)))
                .pattern("ingot", 1, List.of(of("bar", 1)))
                .pattern("X", 100, List.of(of("bar", 10)))
                .pattern("piece", 1, List.of(of("X", 1)))
                .pattern("X", 1, List.of(of("piece", 1)));
        // All net steps have gcd one. Fractional balance allows ten X,
        // but no reachable inventory can pay for ten bars in one go.
        var graph = builder.build();
        assertTrue(shortOf(graph, 5));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("bar", 9L)), 5));
        var side = builder.stock("spare", 1).pattern("waste", 1, List.of(of("spare", 1)),
                List.of(CraftOutput.of("piece", 5))).build();
        assertFalse(shortOf(side, 5));
    }

    @Test
    void theFirstBatchMayBorrowExistingTargetStock() {
        var graph = CraftGraph.<String>builder().stock("X", 9).stock("bar", 1)
                .pattern("bar", 1, List.of(of("X", 1)))
                .pattern("X", 10, List.of(of("bar", 10))).build();
        assertFalse(shortOf(graph, 10));
        assertTrue(shortOf(graph, 11));
    }

    @Test
    void targetDrawsAndSideOutputsCanChangeTheNetStep() {
        var graph = CraftGraph.<String>builder().stock("B", 3).stock("ore", 1)
                .pattern("X", 4, List.of(of("ore", 1)))
                .pattern("X", 4, List.of(of("B", 4)))
                .pattern("B", 1, List.of(of("X", 1))).build();
        // Make four, trade one for the fourth B, make four more.
        assertFalse(shortOf(graph, 7));
        assertTrue(shortOf(graph, 8));
        var extra = CraftGraph.<String>builder().stock("A", 1).stock("B", 1)
                .pattern("X", 2, List.of(of("A", 1)))
                .pattern("Y", 1, List.of(of("B", 1)), List.of(CraftOutput.of("X", 1))).build();
        assertFalse(shortOf(extra, 3));
    }

    @Test
    void exposureCanPreferASmallProofButCannotReplaceTheInventoryCheck() {
        var builder = CraftGraph.<String>builder().stock("ore", 1023)
                .pattern("X", 1, List.of(of("ore", 1), of("many", 1)));
        for (int i = 0; i < 128; i++) {
            builder.stock("dust" + i, 10).pattern("many", 1, List.of(of("dust" + i, 1)));
        }
        var graph = builder.build();
        var budget = new CraftPlannerV3.Budget(512);
        assertTrue(V3SparsePotential.prove(graph, "X", 1024, budget, true));
        assertTrue(budget.used <= 512);
        assertFalse(V3SparsePotential.prove(graph.withAdditionalStock(Map.of("ore", 1L)),
                "X", 1024, new CraftPlannerV3.Budget(32_768), true));
    }

    @Test
    void incompleteAndOversizedPricesCannotCertifyAShortage() {
        var graph = CraftGraph.<String>builder().stock("ore", Sat.SAT - 1)
                .pattern("X", Sat.SAT - 1, List.of(of("ore", Sat.SAT - 1))).build();
        assertFalse(shortOf(graph, Sat.SAT - 1));
        assertFalse(shortOf(graph, Sat.SAT));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> shortOf(graph, 1));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aTinyPriceCanBeNeededAfterRoundingToWholeInputUnits() {
        long lot = 100_000_000L;
        var graph = CraftGraph.<String>builder().stock("raw", 1)
                .pattern("X", 1, List.of(of("A", lot)))
                .pattern("A", 1, List.of(of("B", lot)))
                .pattern("B", 1, List.of(of("raw", 1))).build();
        // One B is worth only 1e-16 X. Rounding still needs its producer.
        assertTrue(shortOf(graph, 1));
        var funded = graph.withAdditionalStock(Map.of("raw", lot * lot - 1));
        assertFalse(shortOf(funded, 1));
        assertFalse(V3SparsePotential.prove(graph, "X", 1, new CraftPlannerV3.Budget(16), false));
    }

    @Test
    void largeFluidRatesDoNotPreventACompactStockProof() {
        var builder = CraftGraph.<String>builder().stock("ore", 99)
                .pattern("X", 1, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("ore", 1), of("fluid", 1_000_000)));
        for (int i = 0; i < 80; i++) {
            builder.stock("tank" + i, 2).pattern("fluid", 1_000_000, List.of(of("tank" + i, 1)));
        }
        var graph = builder.build();
        var budget = new CraftPlannerV3.Budget(512);
        assertTrue(V3SparsePotential.prove(graph, "X", 100, budget, true));
        assertFalse(V3SparsePotential.prove(graph.withAdditionalStock(Map.of("ore", 1L)),
                "X", 100, new CraftPlannerV3.Budget(32_768), true));
    }

    @Test
    void reversibleLotsWithCoprimeRatesNeedOneConsistentUnit() {
        var builder = CraftGraph.<String>builder();
        for (int lot : List.of(7, 11, 13, 17)) {
            String material = "part" + lot;
            builder.stock(material, lot)
                    .pattern("X", 1, List.of(of(material, lot)))
                    .pattern(material, lot, List.of(of("X", 1)));
        }
        var graph = builder.build();
        assertTrue(V3SparsePotential.prove(graph, "X", 5, new CraftPlannerV3.Budget(512), false));
        assertFalse(V3SparsePotential.prove(graph, "X", 4, new CraftPlannerV3.Budget(512), false));
        var more = graph.withAdditionalStock(Map.of("part13", 13L));
        assertFalse(V3SparsePotential.prove(more, "X", 5, new CraftPlannerV3.Budget(512), false));
    }
}
