package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3QuantitySearchTest {
    private static CraftGraph<String> joint(int main, int side, int raw, boolean intermediate) {
        var builder = CraftGraph.<String>builder().stock("R", raw)
                .pattern("A", main, List.of(of("R", 1)), List.of(CraftOutput.of("C", side)));
        if (intermediate) builder.pattern("P", 1, List.of(of("A", 1)));
        return builder.pattern("T", 1, List.of(of(intermediate ? "P" : "A", 1), of("C", 1))).build();
    }

    private static V3BulkMix.Quantity<String> largest(CraftGraph<String> graph, long amount) {
        return V3BulkMix.largest(graph, "T", amount, PrimaryInputIndex.build(graph, "T"),
                new CraftPlannerV3.Budget(131_072));
    }

    @Test
    void binaryProbesCanMissAnIslandButNeverReplaceTheRequestedPreview() {
        var graph = joint(4, 3, 2, false);
        var session = new CraftPlannerV3.Session<String>();
        session.preparePartial(8);
        var full = CraftPlannerV3.solve(graph, "T", 8, session);
        assertFalse(full.planning().plan().feasible());
        assertFalse(full.planning().plan().missing().isEmpty());
        assertEquals(6, session.certifiedAmountBelow(8));
        assertEquals(0, session.certifiedAmountBelow(7));
        assertThrows(IllegalArgumentException.class, () -> session.preparePartial(9));

        // 4 T would require a second batch just for C. The ordinary walk 4, 2, 3 stops at 3.
        int used = full.searchWork();
        for (int n : new int[]{4, 2, 3}) {
            var result = CraftPlannerV3.solve(graph, "T", n, session);
            assertEquals(n != 4, result.planning().plan().feasible());
            used += result.searchWork();
        }
        assertTrue(used <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
        assertEquals(6, session.certifiedAmountBelow(8));
        var chosen = CraftPlannerV3.solve(graph, "T", 6, session);
        assertEquals(CraftPlannerV3.Path.REUSED, chosen.path());
        assertEquals(0, chosen.searchWork());
        var plan = chosen.planning().plan();
        assertTrue(plan.feasible());
        assertEquals(Map.of("R", 2L), plan.usedStock());
        assertEquals(Map.of(graph.patternsFor("T").getFirst(), 6L,
                graph.patternsFor("A").getFirst(), 2L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "T", 6));
        assertTrue(CraftPlannerV3.plan(graph, "T", 6).feasible());

        // Reading the stored vector is still subject to request identity and cancellation.
        var other = graph.withAdditionalStock(Map.of("R", 1L));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(other, "T", 6, session));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> CraftPlannerV3.solve(graph, "T", 6, session));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void smallJointOrdersCanProveTheMaximumBelowTheUsualQuantityReserve() {
        // The extra C recipe prevents a fixed-route ceiling. Spending both R
        // on it leaves no A, so a joint quantity model must still select six.
        var graph = CraftGraph.<String>builder().stock("R", 2)
                .pattern("A", 4, List.of(of("R", 1)), List.of(CraftOutput.of("C", 3)))
                .pattern("C", 1, List.of(of("R", 2)))
                .pattern("T", 1, List.of(of("A", 1), of("C", 1))).build();
        for (int limit : new int[]{4_096, 8_192, 16_384}) {
            var session = new CraftPlannerV3.Session<String>(limit);
            session.preparePartial(8);
            var full = CraftPlannerV3.solve(graph, "T", 8, session);
            assertFalse(full.planning().plan().feasible());
            assertFalse(full.planning().plan().missing().isEmpty());
            assertTrue(full.searchWork() <= limit);
            assertEquals(6, session.maximumBelow(8));
            var chosen = CraftPlannerV3.solve(graph, "T", 6, session);
            assertEquals(CraftPlannerV3.Path.REUSED, chosen.path());
            assertEquals(0, chosen.searchWork());
            assertNotNull(CraftPlannerV3.replay(graph, chosen.planning().plan().firings(), "T", 6));
        }
    }

    @Test
    void exactRetriesNeverSubstituteASmallerQuantity() {
        var graph = joint(4, 3, 2, false);
        var index = PrimaryInputIndex.build(graph, "T");
        for (int amount : new int[]{4, 7, 8}) {
            assertNull(V3BulkMix.exact(graph, "T", amount, index, new CraftPlannerV3.Budget(65_536)));
        }
        for (int amount : new int[]{1, 2, 3, 5, 6}) {
            var result = V3BulkMix.exact(graph, "T", amount, index, new CraftPlannerV3.Budget(65_536));
            assertNotNull(result);
            assertEquals(amount, result.amount());
            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", amount));
        }
    }

    @Test
    void aDualBoundWithoutAnIntegerVectorNeverAuthorizesOutput() {
        // Two inputs buy three outputs. With stock three the relaxation allows 1.5
        // batches for an order of eight. Its rounded gap of four cannot be filled.
        long[] root = {
                0, 1, 2, 0,
                0, 0, 1, 0,
                -8, 3, 1, 3,
                3, -2, 0, 4,
                7, 0, -1, 5
        };
        var mode = V3IntegerDictionary.Mode.QUANTITY;
        var limited = V3IntegerDictionary.minimize(root.clone(), 4, 1, new CraftPlannerV3.Budget(12), mode, 12);
        assertNotNull(limited);
        assertFalse(limited.hasVector());
        assertFalse(limited.optimal());
        assertEquals(4, limited.lowerBound());
        var solved = V3IntegerDictionary.minimize(root, 4, 1, new CraftPlannerV3.Budget(4_096), mode, 4_096);
        assertNotNull(solved);
        assertTrue(solved.optimal());
        assertEquals(5, solved.cost());
        assertEquals(1, solved.counts()[0]);
    }

    @Test
    void anOrdinarySessionHasNoCrossQuantityResult() {
        var graph = joint(4, 3, 2, true);
        var session = new CraftPlannerV3.Session<String>();
        assertTrue(CraftPlannerV3.solve(graph, "T", 6, session).planning().plan().feasible());
        assertFalse(CraftPlannerV3.solve(graph, "T", 8, session).planning().plan().feasible());
        assertEquals(0, session.certifiedAmountBelow(8));
    }

    @Test
    void overproducingAnIntermediateCannotJustifyANewJointBatch() {
        var graph = joint(4, 3, 2, true);
        // P is a pure recipe but its ingredient A is a joint producer. Four P may
        // not be inflated to five to make a second A batch legal.
        assertFalse(CraftPlannerV3.plan(graph, "T", 4).feasible());
        assertEquals(3, largest(graph, 4).amount());
        assertEquals(6, largest(graph, 8).amount());
    }

    @Test
    void jointQuantitiesMatchExhaustiveBatchCountsAcrossHolesAndIntermediateDepths() {
        int holes = 0;
        for (int main = 1; main <= 6; main++) {
            for (int side = 1; side <= 5; side++) {
                for (int raw = 1; raw <= 3; raw++) {
                    for (boolean intermediate : List.of(false, true)) {
                        var graph = joint(main, side, raw, intermediate);
                        int best = 0;
                        for (int n = 1; n <= raw * main + 1; n++) {
                            int batches = (n + main - 1) / main;
                            if (batches <= raw && n <= side * batches) {
                                if (best != n - 1) holes++;
                                best = n;
                            }
                            var result = largest(graph, n);
                            String context = main + "/" + side + "/" + raw + "/" + n + "/" + intermediate;
                            assertNotNull(result, context);
                            assertTrue(result.optimal(), context);
                            assertEquals(best, result.amount(), context);
                            assertEquals(best, result.upper(), context);
                            assertEquals((best + main - 1) / main, result.plan().usedStock().get("R"), context);
                            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", best), context);
                        }
                    }
                }
            }
        }
        assertTrue(holes > 0);
    }

    @Test
    void pureBranchesTrimSurplusToNeededWholeBatchesAndKeepPatternIdentity() {
        var fast = new CraftPattern<>("M", 5, List.of(of("A", 2), of("B", 1)), "fast");
        var slow = new CraftPattern<>("M", 2, List.of(of("A", 1), of("B", 2)), "slow");
        for (int a = 1; a <= 10; a++) {
            for (int b = 1; b <= 10; b++) {
                var graph = CraftGraph.<String>builder().stock("A", a).stock("B", b).stock("M", 3)
                        .pattern("T", 3, List.of(of("M", 2))).pattern(fast).pattern(slow).pattern(fast).build();
                long max = 0;
                for (int x = 0; x <= a / 2; x++) {
                    for (int y = 0; y <= b / 2; y++) {
                        if (2 * x + y <= a && x + 2 * y <= b)
                            max = Math.max(max, 3 * ((3 + 5 * x + 2 * y) / 2));
                    }
                }
                for (int request : new int[]{1, 4, 17, 80}) {
                    var result = largest(graph, request);
                    assertNotNull(result);
                    assertEquals(Math.min(request, max), result.amount());
                    assertTrue(result.optimal());
                    var fired = result.plan().firings();
                    assertEquals((result.amount() + 2) / 3, fired.get(graph.patternsFor("T").getFirst()));
                    assertNotNull(CraftPlannerV3.replay(graph, fired, "T", result.amount()));
                    if (request == 1) assertEquals(1, fired.size());
                }
            }
        }
    }

    @Test
    void reducedAdmissionBudgetAppliesOnlyToCompactCoProductQuantities() {
        var graph = joint(4, 3, 2, false);
        var index = PrimaryInputIndex.build(graph, "T");
        var result = V3BulkMix.largest(graph, "T", 8, index, new CraftPlannerV3.Budget(1_024));
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(6, result.amount());
        assertEquals(6, result.upper());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", 6));

        var budget = new CraftPlannerV3.Budget(4_095);
        assertNull(V3BulkMix.exact(graph, "T", 6, index, budget));
        assertNull(V3BulkMix.tryJointResult(graph, "T", 6, index, budget));
        var ordinary = CraftGraph.<String>builder().stock("R", 2).pattern("T", 1, List.of(of("R", 1))).build();
        assertNull(V3BulkMix.largest(ordinary, "T", 8, PrimaryInputIndex.build(ordinary, "T"), budget));
        var tagged = wideTags(25, 5, 2, 7);
        assertNull(V3BulkMix.largest(tagged, "T", 8, PrimaryInputIndex.build(tagged, "T"), budget));
        assertEquals(0, budget.used);
    }

    @Test
    void rejectedModelsDoNotAuthorizeAPartialBatch() {
        var graph = joint(4, 3, 2, false);
        var index = PrimaryInputIndex.build(graph, "T");
        var budget = new CraftPlannerV3.Budget(1_023);
        assertNull(V3BulkMix.largest(graph, "T", 8, index, budget));
        assertEquals(0, budget.used);
        for (long amount : new long[]{0, -1, Sat.SAT, Long.MAX_VALUE}) assertNull(largest(graph, amount));
        assertNull(largest(joint(4, 3, 0, true), 8));
        var saturated = CraftGraph.<String>builder().stock("R", 2)
                .pattern("T", 1, List.of(of("R", 1)), List.of(CraftOutput.of("waste", Sat.SAT - 1))).build();
        assertNull(largest(saturated, 2));
    }

    @Test
    void wideBindingsCountDirectInputsOnceAndStillRequireWholeBundles() {
        // Stocks 1..25 sum to 325. A batch takes 6 singles, 9 pairs and one direct
        // member. The quantity limit 13 is attainable, with no stock left over.
        var mixed = wideTags(25, 5, 2, 7);
        var result = largest(mixed, 4_096);
        assertNotNull(result);
        assertEquals(13, result.amount());
        assertEquals(325, result.plan().usedStock().values().stream().mapToLong(Long::longValue).sum());
        assertNotNull(CraftPlannerV3.replay(mixed, result.plan().firings(), "T", 13));

        // Stocks 1..32 sum to 528. The aggregate limit is 21, but a direct draw
        // of 21 from the 32-stack leaves only 245 whole pairs for a demand of 252.
        var paired = wideTags(32, 4, 0, 6);
        result = largest(paired, 4_096);
        assertNotNull(result);
        assertEquals(20, result.amount());
        assertNotNull(CraftPlannerV3.replay(paired, result.plan().firings(), "T", 20));

        // Many equal-price bindings compete for the same stack. 561 units at 19
        // per batch permit at most 29 and the tighter model must find a witness.
        var tied = wideTags(33, 4, 2, 7);
        result = largest(tied, 4_096);
        assertNotNull(result);
        assertEquals(29, result.amount());
        assertNotNull(CraftPlannerV3.replay(tied, result.plan().firings(), "T", 29));
    }

    @Test
    void aFreshWideOrderRetriesItsOwnQuantityOnly() {
        // 595 physical units suffice for 31 batches of 19 but cannot cover 32.
        var graph = wideTags(34, 4, 2, 5);
        var exact = CraftPlannerV3.solve(graph, "T", 31);
        assertTrue(exact.planning().plan().feasible());
        assertNotNull(CraftPlannerV3.replay(graph, exact.planning().plan().firings(), "T", 31));
        assertFalse(CraftPlannerV3.plan(graph, "T", 32).feasible());
    }

    private static CraftGraph<String> wideTags(int members, int groups, int singles, int stride) {
        var builder = CraftGraph.<String>builder();
        var inputs = new ArrayList<CraftInput<String>>();
        for (int k = 1; k <= groups; k++) {
            inputs.add(of("tag" + k, 3));
            for (int m = 1; m <= members; m++) {
                if ((k + groups + m) % stride != 0)
                    builder.pattern(CraftPattern.tagConversion("raw" + m, k <= singles ? 1 : 2, "tag" + k, null));
            }
        }
        for (int m = 1; m <= members; m++) builder.stock("raw" + m, members + 1 - m);
        inputs.add(of("raw1", 1));
        return builder.pattern("T", 1, inputs).build();
    }
}
