package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3SparseSupplyTest {
    // Eliminating column zero fills the other rows. In the only row
    // still in deficit, column one is dense and column nine is local.
    private static V3SparseDictionary filled(int coefficient, double localPrice, int work) {
        var table = new V3SparseDictionary(10, 16, new CraftPlannerV3.Budget(work));
        table.supply(0, -100);
        table.add(0, 0, 1);
        for (int col = 1; col <= 8; col++) table.add(0, col, -1);
        table.add(1, 0, -1);
        table.add(1, 1, coefficient + 1);
        table.add(1, 9, 1);
        for (int row = 2; row < 16; row++) table.add(row, 0, 1);
        table.cost(1, coefficient);
        table.cost(9, localPrice);
        return table;
    }

    @Test
    void aSparseNumericalTieCanSaveAFullSubstitutionButCannotWeakenThePivot() {
        var local = filled(1, 1 + 5e-10, 22);
        assertTrue(local.solve());
        assertEquals(100, local.value(9));
        assertEquals(0, local.value(1));
        var stronger = filled(2, 1, 128);
        assertTrue(stronger.solve());
        assertEquals(50, stronger.value(1));
        assertEquals(0, stronger.value(9));
        var cheaper = filled(1, 1 + 1e-6, 128);
        assertTrue(cheaper.solve());
        assertEquals(100, cheaper.value(1));
        assertEquals(0, cheaper.value(9));
        assertFalse(filled(1, 1, 19).solve());
    }

    private static CraftPlan<String> solve(CraftGraph<String> graph, long amount) {
        return V3SparseSupply.tryPlan(graph, PrimaryInputIndex.build(graph, "X"), amount,
                new CraftPlannerV3.Budget(131_072));
    }

    @Test
    void sharedConsumersSplitWholeBundlesEvenWithMoreColumnsThanRows() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("left", 1), of("right", 1)))
                .pattern("left", 1, List.of(of("A", 1)))
                .pattern("right", 1, List.of(of("A", 1)))
                .stock("A", 100).stock("B", 100);
        for (int i = 0; i < 12; i++) {
            graph.pattern("left", 2, List.of(of("B", 1), of("B", 1)));
            graph.pattern("right", 2, List.of(of("B", 2)));
        }
        var snapshot = graph.build();
        var result = solve(snapshot, 80);
        assertNotNull(result);
        assertTrue(result.feasible());
        assertNotNull(CraftPlannerV3.replay(snapshot, result.firings(), "X", 80));
        assertTrue(result.usedStock().get("A") <= 100);
        assertTrue(result.usedStock().get("B") <= 100);
        assertTrue(result.usedStock().get("A") + result.usedStock().get("B") >= 160);
        assertNull(solve(snapshot, 101));
    }

    @Test
    void sourceDagsCanPayASeedButReturnedToolsStillNeedARealInitialFiring() {
        var tool = new CraftPattern<>("die", 1, List.of(), "shape");
        var product = new CraftPattern<>("X", 2, List.of(of("die", 1), of("ore", 4)),
                List.of(CraftOutput.of("die", 1)), "stamp");
        var graph = CraftGraph.<String>builder().pattern(product).stock("ore", 1_000_000);
        assertNull(solve(graph.build(), 10_000));
        var snapshot = graph.pattern(tool).build();
        var result = solve(snapshot, 10_000);
        assertNotNull(result);
        assertEquals(Map.of(product, 5_000L, tool, 1L), result.firings());
        assertEquals(Map.of("ore", 20_000L), result.usedStock());
        assertEquals(5_000L, result.grossDemand().get("die"));
        assertTrue(UnorderedByproductSafety.protect(snapshot, result, "X", 10_000).feasible());
    }

    @Test
    void anIdenticalPhysicalSourceCanUseEitherRegisteredOutputExactlyOnce() {
        var source = new Object();
        var left = new CraftPattern<>("L", 2, List.of(of("ore", 1)), List.of(CraftOutput.of("R", 3)), source);
        var right = new CraftPattern<>("R", 3, List.of(of("ore", 1)), List.of(CraftOutput.of("L", 2)), source);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("L", 1), of("R", 3)))
                .pattern(left).pattern(right).stock("ore", 1_000).build();
        var result = solve(graph, 100);
        assertNotNull(result);
        assertFalse(result.firings().containsKey(left));
        assertEquals(100L, result.firings().get(right));
        assertEquals(BigInteger.valueOf(200), result.executionCount());
        assertNotNull(CraftPlannerV3.replay(graph, result.firings(), "X", 100));
    }

    @Test
    void growthMayNotFundAnOrderEvenWhenThereIsALegalFirstFiring() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 2, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1))).stock("B", 10);
        assertNull(solve(builder.build(), 100));
        var supplied = builder.pattern("A", 1, List.of(of("ore", 1))).stock("ore", 500).build();
        var paid = solve(supplied, 100);
        assertNotNull(paid);
        assertNotNull(CraftPlannerV3.replay(supplied, paid.firings(), "X", 100));
        assertTrue(paid.usedStock().get("ore") >= 80);
    }

    @Test
    void saturationStatefulInputsAndTruncatedWorkNeverAuthorizeAPlan() {
        var special = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.returned("tool", 1))).stock("tool", 1).build();
        assertNull(solve(special, 1));
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 1)))
                .stock("A", 10_000).build();
        var index = PrimaryInputIndex.build(graph, "X");
        assertNull(V3SparseSupply.tryPlan(graph, index, Sat.SAT, new CraftPlannerV3.Budget(10_000)));
        assertNull(V3SparseSupply.tryPlan(graph, index, 100, new CraftPlannerV3.Budget(1)));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class,
                    () -> V3SparseSupply.tryPlan(graph, index, 100, new CraftPlannerV3.Budget(10_000)));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void replenishmentQuoteIncludesTheRealUpstreamBatchRegardlessOfRegistrationOrder() {
        var source = new CraftPattern<>("water", 1, List.of(), "source");
        var small = new CraftPattern<>("steam", 1, List.of(of("water", 50)), "small");
        var large = new CraftPattern<>("steam", 8, List.of(of("water", 4)), "large");
        var product = new CraftPattern<>("X", 1, List.of(of("steam", 1), of("ore", 1)), "product");
        for (boolean reversed : new boolean[]{false, true}) {
            var graph = CraftGraph.<String>builder().pattern(product).pattern(source)
                    .pattern(reversed ? small : large).pattern(reversed ? large : small)
                    .stock("ore", 101).build();
            var plan = solve(graph, 97);
            assertNotNull(plan);
            assertEquals(Map.of(product, 97L, large, 13L, source, 52L), plan.firings());
            assertEquals(Map.of("ore", 97L), plan.usedStock());
        }
    }

    @Test
    void basisMembershipTracksExclusionsAndSubUnitResidualsHaveNoProofAuthority() {
        var table = new V3SparseDictionary(3, 1, new CraftPlannerV3.Budget(4_096));
        table.supply(0, -5);
        table.add(0, 0, 2);
        table.cost(0, 1);
        table.add(0, 2, 1);
        table.cost(2, 1);
        assertEquals(-1, table.nextRecipe(0));
        assertTrue(table.solve());
        assertEquals(0, table.nextRecipe(0));
        assertEquals(2.5, table.value(0));
        assertTrue(table.exclude(0));
        assertTrue(table.solve());
        assertEquals(2, table.nextRecipe(0));
        assertEquals(-1, table.nextRecipe(3));
        assertEquals(5.0, table.value(2));
        assertEquals(0.0, table.value(0));
        var graph = CraftGraph.<String>builder().pattern("X", 3, List.of(of("ore", 2)))
                .stock("ore", 3).build();
        assertNull(solve(graph, 5));
    }

    @Test
    void oversizeRepeatedSlotsCannotWrapIntoAnAffordableSupplyColumn() {
        var slot = of("ore", Sat.SAT - 1);
        var graph = CraftGraph.<String>builder().pattern("X", 1, java.util.Collections.nCopies(8, slot))
                .stock("ore", 32).build();
        assertNull(solve(graph, 1));
    }

    @Test
    void aRefundedBundleIsSuppliedOnceEvenAcrossRepeatedSlots() {
        for (long units : new long[]{2, 5, 13}) {
            var refill = new CraftPattern<>("container", 2, List.of(), "refill");
            var product = new CraftPattern<>("X", 1,
                    List.of(of("container", units - 1), of("ore", 1), of("container", 1)),
                    List.of(CraftOutput.of("container", units)), "print");
            var graph = CraftGraph.<String>builder().stock("ore", 1_000_000).pattern(product).pattern(refill);
            var plan = solve(graph.build(), 1_000_000);
            assertNotNull(plan);
            assertEquals(Java17Compat.ceilDiv(units, 2), plan.firings().get(refill));
            assertEquals(units * 1_000_000, plan.grossDemand().get("container"));
            assertEquals(1_000_000, plan.usedStock().get("ore"));
        }
    }
}
