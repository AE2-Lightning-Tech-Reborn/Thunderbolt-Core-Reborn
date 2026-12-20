package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3JointComponentsTest {
    private static final int LIMIT = 131_072;

    private static V3BulkMix.JointResult<String> solve(CraftGraph<String> graph, long amount) {
        var index = PrimaryInputIndex.build(graph, "X");
        assertTrue(V3JointComponents.admits(graph, "X", index));
        return V3JointComponents.solve(graph, "X", amount, index, new CraftPlannerV3.Budget(LIMIT));
    }

    private static void addPart(CraftGraph.Builder<String> b, int i) {
        String a = "A" + i, side = "B" + i;
        b.pattern("P" + i, 1, List.of(of(a, 3), of(side, 2)))
                .pattern(a, 2, List.of(of("R", 1)), List.of(CraftOutput.of(side, 1)))
                .pattern(a, 1, List.of(of("S", 1)), List.of(CraftOutput.of(side, 1)))
                .pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), i, 5));
    }

    @Test
    void fourComponentsNeedBothBatchSizesInEachPart() {
        var b = CraftGraph.<String>builder().stock("R", 4).stock("S", 4).stock("T", 12);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 4; i++) {
            addPart(b, i);
            inputs.add(of("P" + i, 1));
        }
        var graph = b.pattern("X", 1, inputs).build();
        var result = CraftPlannerV3.solve(graph, "X", 1);
        assertEquals(CraftPlannerV3.Path.BULK, result.path());
        assertEquals(BigInteger.valueOf(13), result.planning().plan().executionCount());
        assertEquals(Map.of("R", 4L, "S", 4L), result.planning().plan().usedStock());
    }

    @Test
    void unrelatedTagBindingCannotDisableAnUnconnectedAssembly() {
        var b = CraftGraph.<String>builder().stock("R", 8).stock("S", 8).stock("T", 24);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            addPart(b, i);
            inputs.add(of("P" + i, 1));
        }
        b.pattern("X", 1, inputs);
        var plain = CraftPlannerV3.solve(b.build(), "X", 1);
        var unrelated = b.pattern(CraftPattern.tagConversion("member", "tag", "binding")).build();
        var withTag = CraftPlannerV3.solve(unrelated, "X", 1);
        assertEquals(CraftPlannerV3.Path.BULK, withTag.path());
        assertEquals(BigInteger.valueOf(25), withTag.planning().plan().executionCount());
        assertEquals(plain.planning().plan().firings(), withTag.planning().plan().firings());
        var reachable = b.pattern(CraftPattern.tagConversion("other", "R", "binding")).build();
        var index = PrimaryInputIndex.build(reachable, "X");
        assertNull(V3JointComponents.solve(reachable, "X", 1, index, new CraftPlannerV3.Budget(LIMIT)));
    }

    @Test
    void repeatedLargePartsShareOneAssemblyAndReserveItsDirectRawSlots() {
        long n = 1_000_000_000_000L;
        int parts = 240;
        var b = CraftGraph.<String>builder().stock("R", (parts + 2) * n).stock("S", parts * n);
        var inputs = new ArrayList<>(List.of(of("R", 1), of("R", 1)));
        for (int i = 0; i < parts; i++) {
            addPart(b, i);
            inputs.add(of("P" + i, 1));
        }
        var root = CraftPattern.weighted("X", 3, inputs, List.of(), "assembly", 7);
        var graph = b.pattern(root).build();
        var index = PrimaryInputIndex.build(graph, "X");
        var budget = new CraftPlannerV3.Budget(32_768);
        var result = V3JointComponents.solve(graph, "X", 3 * n - 1, index, budget);
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(BigInteger.valueOf((3 * parts + 7) * n), result.plan().executionCount());
        assertEquals(n, result.plan().firings().get(root));
        assertEquals((parts + 2) * n, result.plan().usedStock().get("R"));
        assertFalse(budget.refused);
        assertFalse(V3BulkMix.admitsJoint(index));
        var publicResult = CraftPlannerV3.solve(graph, "X", 3 * n - 1);
        assertEquals(CraftPlannerV3.Path.BULK, publicResult.path());
        assertEquals(result.plan().firings(), publicResult.planning().plan().firings());
        assertEquals(result.plan().usedStock(), publicResult.planning().plan().usedStock());
    }

    @Test
    void exactJointAssemblySupportsMoreThanSixtyFourRootBatches() {
        int parts = 40;
        long batches = 80;
        var b = CraftGraph.<String>builder().stock("R", parts * batches / 2);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < parts; i++) {
            String primary = "A" + i, side = "B" + i;
            b.pattern(primary, 2, List.of(of("R", 1)), List.of(CraftOutput.of(side, 2)));
            inputs.add(of(primary, 1));
            inputs.add(of(side, 1));
        }
        var graph = b.pattern("T", 1, inputs).build();
        var index = PrimaryInputIndex.build(graph, "T");
        assertTrue(V3JointComponents.admits(graph, "T", index));
        var result = V3JointComponents.solve(graph, "T", batches, index,
                new CraftPlannerV3.Budget(LIMIT));

        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(batches, result.plan().firings().get(graph.patternsFor("T").get(0)));
        assertEquals(parts * batches / 2, result.plan().usedStock().get("R"));
        assertEquals(parts * batches / 2,
                result.plan().firings().entrySet().stream()
                        .filter(entry -> entry.getKey().output().startsWith("A"))
                        .mapToLong(Map.Entry::getValue).sum());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "T", batches));
    }

    @Test
    void duplicateSlotsAndInventoryDifferencesSurviveLocalMemoization() {
        var b = CraftGraph.<String>builder().stock("R", 10).stock("S", 10)
                .stock("P0", 2).stock("P1", 1).stock("A2", 6).stock("B2", 4)
                .stock("A3", 3).stock("B3", 2).stock("U", 1).pattern("Z", 1, List.of(of("U", 1)));
        var inputs = new ArrayList<>(List.of(of("Z", 1)));
        for (int i = 0; i < 8; i++) {
            addPart(b, i);
            inputs.add(of("P" + i, 1));
            inputs.add(of("P" + i, 1));
        }
        var graph = b.pattern("X", 1, inputs).build();
        var result = solve(graph, 1);
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(BigInteger.valueOf(35), result.plan().executionCount());
        assertEquals(1L, result.plan().firings().get(graph.patternsFor("P1").get(0)));
        assertEquals(10L, result.plan().usedStock().get("R"));
        assertEquals(10L, result.plan().usedStock().get("S"));
    }

    @Test
    void crossLaneByproductsCoupleSiblingsAndOnlyDistinctObjectsEarnExtraRounding() {
        var b = CraftGraph.<String>builder().stock("R", 12).stock("T", 8);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            String a = "A" + i, side = "B" + i;
            inputs.add(of("P" + i, 1));
            b.pattern("P" + i, 1, List.of(of(a, 2), of(side, 2)));
            var first = new CraftPattern<>(a, 3, List.of(of("R", 1)), List.of(CraftOutput.of("B" + (i ^ 1), 1)), "same");
            var second = new CraftPattern<>(a, 3, first.inputs(), first.byproducts(), first.source());
            b.pattern(first).pattern(i < 4 ? first : second);
            b.pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), i, 5));
        }
        var result = solve(b.pattern("X", 1, inputs).build(), 1);
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(Map.of("R", 12L, "T", 4L), result.plan().usedStock());
        assertEquals(BigInteger.valueOf(41), result.plan().executionCount());
    }

    @Test
    void exchangingMaterialBundlesRoundsUpAndRespectsTheAlternativeStock() {
        var b = CraftGraph.<String>builder().stock("R", 25).stock("S", 36).stock("C", 24);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            String a = "A" + i, side = "B" + i;
            var byproducts = List.of(CraftOutput.of(side, 1));
            inputs.add(of("P" + i, 1));
            b.pattern("P" + i, 1, List.of(of(a, 3), of(side, 2)))
                    .pattern(a, 2, List.of(of("R", 2)), byproducts)
                    .pattern(CraftPattern.weighted(a, 2, List.of(of("S", 3)), byproducts, "alternative", 2))
                    .pattern(a, 1, List.of(of("C", 1)), byproducts);
        }
        var graph = b.pattern("X", 1, inputs).build();
        var result = solve(graph, 3);
        assertNotNull(result);
        assertEquals(Map.of("R", 24L, "S", 36L, "C", 24L), result.plan().usedStock());
        assertEquals(BigInteger.valueOf(87), result.plan().executionCount());
        var shortGraph = graph.withStockLimits(Map.of("R", 25L, "S", 35L, "C", 24L));
        assertNull(solve(shortGraph, 3));
    }

    @Test
    void localCertificatesCannotAuthorizeSaturatedTotalsOnTheOriginalGraph() {
        var b = CraftGraph.<String>builder().stock("R", 8);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            String a = "A" + i, side = "B" + i;
            inputs.add(of("P" + i, 1));
            b.pattern("P" + i, 1, List.of(of(a, 1), of(side, 1)))
                    .pattern(a, 1, List.of(of("R", 1)),
                            List.of(CraftOutput.of(side, 1), CraftOutput.of("dust", Sat.SAT / 8 + 1)))
                    .pattern(side, 1, List.of(of("T", 1)));
        }
        assertNull(solve(b.pattern("X", 1, inputs).build(), 1));
    }

    @Test
    void flexibleBatchesReleaseTheOnlySourceForAConstrainedSibling() {
        long n = 1_000_000;
        var b = CraftGraph.<String>builder().stock("R", 13 * n).stock("S", 3 * n)
                .stock("T", 4 * n).stock("C", 8 * n);
        var inputs = new ArrayList<>(List.of(of("R", 1)));
        for (int i = 0; i < 8; i++) {
            String a = "A" + i, side = "B" + i;
            var byproducts = List.of(CraftOutput.of(side, 1));
            inputs.add(of("P" + i, 1));
            b.pattern("P" + i, 1, List.of(of(a, 3), of(side, 2)))
                    .pattern(a, 2, List.of(of("R", 2)), byproducts)
                    .pattern(a, 1, List.of(of("C", 1)), byproducts);
            if (i < 2) b.pattern(CraftPattern.weighted(a, 2, List.of(of("S", 3)), byproducts, "S", 2));
            if (i == 0) b.pattern(CraftPattern.weighted(a, 2, List.of(of("T", 4)), byproducts, "T", 3));
        }
        var graph = b.pattern("X", 1, inputs).build();
        // The cheapest first exchange assigns S to part 0, leaving part 1 stranded.
        var result = solve(graph, n);
        assertNotNull(result);
        // Each P needs two B. All 8 C, 6 remaining R bundles, one S and one T
        // must be used per assembly. Their cost is 19, plus eight P and one X.
        assertTrue(result.optimal());
        assertEquals(Map.of("R", 13 * n, "S", 3 * n, "T", 4 * n, "C", 8 * n), result.plan().usedStock());
        assertEquals(BigInteger.valueOf(28 * n), result.plan().executionCount());
        assertEquals(n, result.plan().firings().get(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(graph.patternsFor("A0"))));
        assertEquals(n, result.plan().firings().get(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(graph.patternsFor("A1"))));
        var oneShort = graph.withStockLimits(Map.of("R", 13 * n - 1, "S", 3 * n, "T", 4 * n, "C", 8 * n));
        assertNull(solve(oneShort, n));
    }

    private static CraftGraph<String> competing(int pools, int price, long amount) {
        var b = CraftGraph.<String>builder().stock("C", 8 * amount);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            String a = "A" + i, side = "B" + i;
            var byproducts = List.of(CraftOutput.of(side, 1));
            inputs.add(of("P" + i, 1));
            b.pattern("P" + i, 1, List.of(of(a, 3), of(side, 2)))
                    .pattern(a, 2, List.of(of("R" + i % pools, 1)), byproducts)
                    .pattern(CraftPattern.weighted(a, 2, List.of(of("S" + i % pools, 1)), byproducts,
                            "alternative", price == 0 ? 2 + i : price))
                    .pattern(a, 1, List.of(of("C", 1)), byproducts);
        }
        for (int pool = 0; pool < pools; pool++)
            b.stock("R" + pool, 4 * amount / pools).stock("S" + pool, 4 * amount / pools);
        return b.pattern("X", 1, inputs).build();
    }

    @Test
    void scarceRawGoesToTheMostExpensiveAlternatives() {
        var graph = competing(1, 0, 1_000_000);
        var result = solve(graph, 1_000_000);
        assertNotNull(result);
        assertTrue(result.optimal());
        // 25 million compulsory operations, plus 1+2+3+4 per set of substituted batches.
        assertEquals(BigInteger.valueOf(35_000_000), result.plan().executionCount());
        assertEquals(Map.of("R0", 4_000_000L, "S0", 4_000_000L, "C", 8_000_000L), result.plan().usedStock());
    }

    @Test
    void conflictsAndOverflowingPenaltiesNeedAnIndependentProof() {
        for (int price : new int[] {2, Integer.MAX_VALUE}) {
            int pools = price == 2 ? 2 : 1;
            // A single order needs 16 B, exhausting all 8 C, 4 R and 4 S.
            // Only the S batches cost more than one. Include 8 P and one root.
            var unitCost = BigInteger.valueOf(21L + 4L * price);
            var one = competing(pools, price, 1);
            var proof = V3JointComponents.solve(one, "X", 1, PrimaryInputIndex.build(one, "X"),
                    new CraftPlannerV3.Budget(4_096));
            assertNotNull(proof);
            assertTrue(proof.optimal());
            assertEquals(unitCost, proof.plan().executionCount());

            // Doubling the order removes the rounding guarantee for B. It
            // has no primary recipe, so every part must check its own supply.
            var graph = competing(pools, price, 2);
            var index = PrimaryInputIndex.build(graph, "X");
            assertFalse(V3BulkMix.admitsJoint(index));
            var expected = unitCost.multiply(BigInteger.TWO);
            var shortBudget = new CraftPlannerV3.Budget(5_000);
            var candidate = V3JointComponents.solve(graph, "X", 2, index, shortBudget);
            assertNotNull(candidate);
            assertTrue(candidate.plan().feasible());
            // Three shared materials fit the component frontier. Five need
            // the independent integer search, which this slice cannot finish.
            assertEquals(pools == 1, candidate.optimal());
            assertEquals(expected, candidate.plan().executionCount());
            assertTrue(shortBudget.used <= 5_000);

            var result = solve(graph, 2);
            assertNotNull(result);
            assertTrue(result.optimal());
            assertEquals(expected, result.plan().executionCount());
        }
    }

    @Test
    void unfinishedComponentJoinKeepsItsWitnessWithoutClaimingAnOptimum() {
        var graph = competing(1, Integer.MAX_VALUE, 2);
        var index = PrimaryInputIndex.build(graph, "X");
        var budget = new CraftPlannerV3.Budget(3_072);
        var result = V3JointComponents.solve(graph, "X", 2, index, budget);
        assertNotNull(result);
        assertFalse(result.optimal());
        assertTrue(budget.used <= 3_072);
        assertEquals(Map.of("R0", 8L, "S0", 8L, "C", 16L), result.plan().usedStock());
        assertEquals(BigInteger.valueOf(42L + 8L * Integer.MAX_VALUE), result.plan().executionCount());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 2));
        assertNull(solve(graph.withStockLimits(Map.of("R0", 7L, "S0", 8L, "C", 16L)), 2));
    }

    @Test
    void stockedPrimaryUnitsCannotEarnCoProducts() {
        var b = CraftGraph.<String>builder().stock("R", 4).stock("T", 4);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 4; i++) {
            String part = "P" + i, a = "A" + i, side = "B" + i;
            var products = List.of(CraftOutput.of(side, 2));
            inputs.add(of(part, 1));
            b.stock(a, 2).pattern(part, 1, List.of(of(side, 3), of(a, 4)))
                    .pattern(a, 2, List.of(of("R", 1)), products)
                    .pattern(a, 2, List.of(of("S", 1)), products)
                    .pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), i, 4));
        }
        var graph = b.pattern("X", 1, inputs).build();
        // Four newly produced A would cover B. Only two are produced per
        // part, so each part still needs a separate T firing for the third B.
        var result = V3JointComponents.solve(graph, "X", 1, PrimaryInputIndex.build(graph, "X"),
                new CraftPlannerV3.Budget(4_096));
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(BigInteger.valueOf(25), result.plan().executionCount());
        assertEquals(4L, result.plan().usedStock().get("T"));
        assertEquals(4L, result.plan().usedStock().get("R"));
    }

    @Test
    void stockedPartsStillAllowExtraBatchesWhenTheyUnlockCoProducts() {
        for (int sideYield : new int[] {2, 3}) {
            var b = CraftGraph.<String>builder().stock("R", 8).stock("T", 4).stock("U", 4);
            var inputs = new ArrayList<>(List.of(of("U", 1)));
            for (int i = 0; i < 4; i++) {
                String part = "P" + i, a = "A" + i, side = "B" + i;
                var products = List.of(CraftOutput.of(side, sideYield));
                inputs.add(of(part, 2));
                b.stock(part, 2).pattern(part, 2, List.of(of(a, 1), of(side, 1)))
                        .pattern(a, 3, List.of(of("R", 1)), products)
                        .pattern(a, 3, List.of(of("S", 1)), products)
                        .pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), i, 6));
            }
            var root = CraftPattern.weighted("X", 2, inputs, List.of(), "root", 3);
            var graph = b.pattern(root).build();
            var index = PrimaryInputIndex.build(graph, "X");
            // Stock leaves three P batches per part. Three A justify one R
            // firing. If it supplies only two B, a fourth P permits a second
            // R firing and saves the much more expensive T route.
            var result = V3JointComponents.solve(graph, "X", 7, index, new CraftPlannerV3.Budget(5_000));
            assertNotNull(result);
            assertTrue(result.optimal());
            assertEquals(BigInteger.valueOf(sideYield == 2 ? 36 : 28), result.plan().executionCount());
            assertEquals(4L, result.plan().firings().get(root));
            assertEquals(4L, result.plan().usedStock().get("U"));
            assertEquals(sideYield == 2 ? 8L : 4L, result.plan().usedStock().get("R"));
            assertFalse(result.plan().usedStock().containsKey("T"));
            for (int i = 0; i < 4; i++) {
                String key = "P" + i;
                assertEquals(sideYield == 2 ? 4L : 3L, result.plan().firings().get(graph.patternsFor(key).get(0)));
                assertEquals(sideYield == 2 ? 0L : 2L, result.plan().usedStock().getOrDefault(key, 0L));
            }
        }
    }

    @Test
    void onlyIdenticalUnitRoutesCanUseTheCheapestPatternObject() {
        var b = CraftGraph.<String>builder().stock("R", 4).stock("T", 4);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 4; i++) {
            String part = "P" + i, a = "A" + i, side = "B" + i;
            var products = List.of(CraftOutput.of(side, 1));
            inputs.add(of(part, 1));
            b.pattern(part, 1, List.of(of(a, 1), of(side, 1)))
                    .pattern(CraftPattern.weighted(a, 1, List.of(of("R", 1)), products, "costly", 7))
                    .pattern(CraftPattern.weighted(a, 1, List.of(of("R", 1)), products, "cheap", 2))
                    .pattern(a, 1, List.of(of("R", 1)))
                    .pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), i, 5));
        }
        var graph = b.pattern("X", 1, inputs).build();
        var result = solve(graph, 1);
        assertNotNull(result);
        assertTrue(result.optimal());
        assertEquals(BigInteger.valueOf(13), result.plan().executionCount());
        for (int i = 0; i < 4; i++)
            assertEquals(1L, result.plan().firings().get(graph.patternsFor("A" + i).get(1)));
    }

    @Test
    void differingYieldsRequireRebalancingAcrossAllParts() {
        for (int parts : new int[] {4, 8, 10}) {
            var b = CraftGraph.<String>builder().stock("R", parts).stock("S", parts);
            var inputs = new ArrayList<CraftInput<String>>();
            for (int i = 0; i < parts; i++) {
                String a = "A" + i, side = "B" + i;
                var byproducts = List.of(CraftOutput.of(side, 1));
                inputs.add(of("P" + i, 1));
                b.pattern("P" + i, 1, List.of(of(a, 3), of(side, 2)))
                        .pattern(a, 2, List.of(of("R", 1)), byproducts)
                        .pattern(CraftPattern.weighted(a, 1, List.of(of("S", 1)), byproducts, "S", 2))
                        .pattern(CraftPattern.weighted(side, 1, List.of(of("T", 1)), List.of(), "T", 5));
            }
            var graph = b.pattern("X", 1, inputs).build();
            var index = PrimaryInputIndex.build(graph, "X");
            int limit = parts == 4 ? 4_096 : LIMIT;
            if (parts > 4) {
                assertFalse(V3BulkMix.admitsJoint(index));
                assertNull(V3BulkMix.tryJointResult(graph, "X", 1, index, new CraftPlannerV3.Budget(limit)));
            }
            // Each isolated part prefers two R batches. Together the 3 * parts
            // demand for A forces one R and one S per part with no stock left.
            var budget = new CraftPlannerV3.Budget(limit);
            var result = V3JointComponents.solve(graph, "X", 1, index, budget);
            assertNotNull(result);
            assertTrue(result.optimal());
            assertTrue(budget.used <= limit);
            assertEquals(BigInteger.valueOf(4L * parts + 1), result.plan().executionCount());
            assertEquals(Map.of("R", (long) parts, "S", (long) parts), result.plan().usedStock());
            assertEquals(result.plan().executionCount(), CraftPlannerV3.solve(graph, "X", 1)
                    .planning().plan().executionCount());
            var shortStock = graph.withStockLimits(Map.of("R", parts - 1L, "S", (long) parts));
            assertNull(solve(shortStock, 1));
        }
    }

    @Test
    void stockIsNotDuplicatedAcrossComponentsOrRequestsAndShortBudgetsCannotProveFailure() {
        var b = CraftGraph.<String>builder().stock("R", 7).stock("S", 8);
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 8; i++) {
            addPart(b, i);
            inputs.add(of("P" + i, 1));
        }
        var shortGraph = b.pattern("X", 1, inputs).build();
        var graph = shortGraph.withAdditionalStock(Map.of("R", 1L));
        assertNull(solve(shortGraph, 1));
        assertTrue(solve(graph, 1).optimal());
        assertNull(solve(shortGraph, 1));
        var index = PrimaryInputIndex.build(graph, "X");
        var budget = new CraftPlannerV3.Budget(512);
        assertNull(V3JointComponents.solve(graph, "X", 1, index, budget));
        assertEquals(512, budget.remaining());
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () ->
                    V3JointComponents.solve(graph, "X", 1, index, new CraftPlannerV3.Budget(LIMIT)));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void oversizedAssemblyChecksEverySourceBeforeProvingShortage() {
        var b = CraftGraph.<String>builder().stock("R", 23).stock("Z", 1)
                .pattern("X", 1, List.of(of("P", 24), of("E", 1)));
        // Side outputs push the complete scan past the component partition limit.
        var sides = List.of(CraftOutput.of("E", 1), CraftOutput.of("J", 1), CraftOutput.of("K", 1));
        for (int i = 0; i < 840; i++) b.pattern("P", 1, List.of(of("R", 1)), sides);
        var graph = b.build();
        var tiny = CraftPlannerV3.solve(graph, "X", 1, new CraftPlannerV3.Session<>(1));
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, tiny.status());
        var shortResult = CraftPlannerV3.solve(graph, "X", 1, new CraftPlannerV3.Session<>(8_192));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortResult.status());
        assertEquals(shortResult.searchWork(), shortResult.planning().diagnostics().consumedSearchBudget());
        assertTrue(shortResult.searchWork() < 8_192);
        var missing = shortResult.planning().plan().missing();
        assertEquals(Map.of("R", 1L), missing);
        assertTrue(CraftPlannerV3.plan(graph.withAdditionalStock(missing), "X", 1).feasible());
        assertTrue(CraftPlannerV3.plan(graph.withAdditionalStock(Map.of("P", 1L)), "X", 1).feasible());

        // This late route bypasses the 23-unit raw ceiling through its side output.
        var alternate = b.pattern("E", 1, List.of(of("Z", 1)), List.of(CraftOutput.of("P", 1))).build();
        assertTrue(CraftPlannerV3.plan(alternate, "X", 1).feasible());
    }

    private static void jointOutputs(CraftGraph.Builder<String> b, String... outputs) {
        var source = new Object();
        for (String primary : outputs) {
            var sides = new ArrayList<CraftOutput<String>>();
            for (String key : outputs) if (!primary.equals(key)) sides.add(CraftOutput.of(key, 1));
            b.pattern(new CraftPattern<>(primary, 1, List.of(of("R", 1)), sides, source));
        }
    }

    private static CraftGraph<String> assemblyWithDecoys(int copies, boolean splitFirstPair) {
        var b = CraftGraph.<String>builder().stock("R", 14);
        var inputs = new ArrayList<>(List.of(of("P", 16)));
        for (int i = 0; i < 16; i++) {
            inputs.add(of("A" + i, 1));
            inputs.add(of("B" + i, 1));
        }
        b.pattern("X", 1, inputs);
        // Every decoy repeats A0, leaving a later A without its matching B.
        for (int j = 0; j < copies; j++)
            for (int i = 1; i < 16; i++) jointOutputs(b, "P", "A0", "B" + i);
        if (splitFirstPair) {
            jointOutputs(b, "P", "A0");
            jointOutputs(b, "P", "B0");
        } else jointOutputs(b, "P", "A0", "B0");
        for (int i = 1; i < 16; i++) jointOutputs(b, "P", "A" + i, "B" + i);
        return b.build();
    }

    @Test
    void replenishmentMustFindAnExecutableCoverAtTheRawLowerBound() {
        for (int copies : new int[] {3, 25}) {
            var graph = assemblyWithDecoys(copies, false);
            var result = CraftPlannerV3.solve(graph, "X", 1);
            var preview = result.planning().plan();
            assertFalse(preview.feasible());
            assertEquals(Map.of("R", 2L), preview.missing());
            assertEquals(Map.of("R", 14L), preview.usedStock());
            assertEquals(BigInteger.valueOf(17), preview.executionCount());
            var filled = graph.withAdditionalStock(preview.missing());
            assertNotNull(CraftPlannerV3.replay(filled, preview.firings(), "X", 1));
            assertTrue(CraftPlannerV3.plan(filled, "X", 1).feasible());
        }
    }

    @Test
    void insufficientLowerBoundCannotReplaceAReplenishmentWitness() {
        // P needs two more R. The split pair forces at least 17 supplier batches in total.
        var graph = assemblyWithDecoys(3, true);
        var bound = InfeasibilityCertificate.assemblySupplyBound(graph, "X", 1, PrimaryInputIndex.build(graph, "X"));
        assertEquals(new InfeasibilityCertificate.AssemblyBound<>("R", 2L), bound);
        var preview = CraftPlannerV3.plan(graph, "X", 1);
        assertFalse(preview.feasible());
        assertTrue(preview.missing().getOrDefault("R", 0L) >= 3);
        var filled = graph.withAdditionalStock(preview.missing());
        assertNotNull(CraftPlannerV3.replay(filled, preview.firings(), "X", 1));
        assertTrue(CraftPlannerV3.plan(filled, "X", 1).feasible());
    }
}
