package com.moakiee.thunderbolt.core.crafting.big;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import com.moakiee.thunderbolt.core.crafting.planner.*;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class BigExecutionRecoveryTest {
    private static final BigInteger AMOUNT = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TWO);

    private static final BigInteger HALF = BigInteger.ONE.shiftLeft(BigAmounts.MAX_BITS - 1);
    private static final BigInteger MAX = HALF.shiftLeft(1).subtract(BigInteger.ONE);

    @Test
    void wholeOrderRejectsUnrepresentableResultsWithoutThrowing() {
        var raw = List.of(CraftInput.of("R", 1));
        var stock = Map.of("R", HALF);
        var side = CraftGraph.<String>builder().stockExact("R", HALF)
                .pattern("X", 1, raw, List.of(CraftOutput.of("S", 2))).build();
        var pair = CraftGraph.<String>builder().stockExact("R", HALF)
                .pattern("X", 2, raw).build();
        var step = CraftGraph.<String>builder().stockExact("R", HALF)
                .pattern("B", 2, raw)
                .pattern("A", 1, List.of(CraftInput.of("B", 1)))
                .pattern("X", 1, List.of(CraftInput.of("A", 2))).build();
        assertFalse(BigCraftingPlanner.plan(side, "X", HALF, stock).executable());
        assertFalse(BigCraftingPlanner.plan(pair, "X", MAX, stock).executable());
        assertFalse(BigCraftingPlanner.plan(step, "X", HALF, stock).executable());
        assertThrows(IllegalArgumentException.class,
                () -> BigCraftingPlanner.plan(pair, "X", MAX.add(BigInteger.ONE), stock));
    }

    @Test
    void abstractToolsAndHostSeedsStayDiagnosticUntilTheirPhysicalArcsAreKnown() {
        var source = new ReusableStockSource("host", "pool");
        for (var input : List.of(CraftInput.finiteUse("tool", 1, 2), CraftInput.returnedFrom("tool", 1, source))) {
            var recipe = new CraftPattern<>("X", 1, List.of(input), null);
            assertThrows(IllegalArgumentException.class, () -> BigExecutionProgram.arcs(recipe));
            for (var amount : List.of(BigInteger.valueOf(4), AMOUNT)) {
                var graph = CraftGraph.<String>builder().stockExact("tool", amount).pattern(recipe).build();
                var stock = Map.of("tool", amount);
                assertTrue(BigExecutionProgram.certify(Map.of(recipe, amount), stock).isEmpty());
                var result = BigCraftingPlanner.plan(graph, "X", amount, stock);
                assertFalse(result.verified());
                assertFalse(result.executable());
                assertNull(result.program());
                assertNotNull(result.diagnostic());
                assertEquals(amount, result.diagnostic().firings().get(recipe));
                assertFalse(repeat(amount, Map.of(recipe, 1L)));
            }
        }
    }

    @Test
    void physicalAlternativeSurvivesAnAbstractWinnerAtEitherDepth() {
        var source = new ReusableStockSource("host", "pool");
        for (var input : List.of(CraftInput.finiteUse("tool", 1, 2), CraftInput.returnedFrom("tool", 1, source))) {
            for (var amount : List.of(BigInteger.valueOf(4), BigInteger.ONE.shiftLeft(64))) {
                for (boolean nested : List.of(false, true)) {
                    String output = nested ? "mid" : "X";
                    var tool = new CraftPattern<>(output, 1, List.of(input), null);
                    var physical = new CraftPattern<>(output, 1, List.of(CraftInput.of("R", 1)), null);
                    var finish = new CraftPattern<>("X", 1, List.of(CraftInput.of("mid", 1)), null);
                    for (boolean toolFirst : List.of(true, false)) {
                        var builder = CraftGraph.<String>builder().stockExact("tool", amount).stockExact("R", amount)
                                .pattern(toolFirst ? tool : physical).pattern(toolFirst ? physical : tool);
                        if (nested) builder.pattern(finish);
                        var graph = builder.build();
                        var stock = Map.of("tool", amount, "R", amount);
                        var result = BigCraftingPlanner.plan(graph, "X", amount, stock);
                        assertTrue(result.executable());
                        assertEquals(Map.of("R", amount), result.program().required());
                        assertEquals(amount, result.program().delta().get("X"));
                        assertEquals(nested ? Map.of(physical, amount, finish, amount) : Map.of(physical, amount),
                                result.diagnostic().firings());
                        var shortStock = Map.of("tool", amount, "R", amount.subtract(BigInteger.ONE), "X", amount);
                        var shortResult = BigCraftingPlanner.plan(graph, "X", amount, shortStock);
                        assertFalse(shortResult.executable());
                        if (toolFirst) {
                            assertFalse(shortResult.verified());
                            assertEquals(amount, shortResult.diagnostic().firings().get(tool));
                        }
                    }
                }
            }
        }
    }

    @Test
    void aSnapshotContainingFinishedGoodsStillRequiresFreshProduction() {
        for (var amount : List.of(BigInteger.valueOf(4), AMOUNT)) {
            var graph = CraftGraph.<String>builder().stockExact("X", amount).stockExact("R", amount)
                    .pattern("X", 1, List.of(CraftInput.of("R", 1))).build();
            var stock = Map.of("X", amount, "R", amount);
            var result = BigCraftingPlanner.plan(graph, "X", amount, stock);
            assertTrue(result.executable());
            assertEquals(Map.of("R", amount), result.program().required());
            assertEquals(amount, result.program().delta().get("X"));
            assertFalse(BigCraftingPlanner.plan(graph, "X", amount, Map.of("X", amount)).executable());
        }
    }

    @Test
    void aStartupReserveCanBeBorrowedButNeverSpent() {
        for (var amount : List.of(BigInteger.valueOf(4), AMOUNT)) {
            var stock = Map.of("R", amount);
            var consumable = CraftGraph.<String>builder().stockExact("R", amount.subtract(BigInteger.ONE))
                    .selfSeedStock("R", 1).pattern("X", 1, List.of(CraftInput.of("R", 1))).build();
            var shortOrder = BigCraftingPlanner.plan(consumable, "X", amount, stock);
            assertFalse(shortOrder.executable());
            assertEquals(Map.of("R", BigInteger.ONE), shortOrder.missing());
            assertEquals(Map.of("R", BigInteger.ONE), shortOrder.diagnostic().missing());
            var mold = CraftGraph.<String>builder().selfSeedStock("R", 1)
                    .pattern("X", 1, List.of(CraftInput.returned("R", 1))).build();
            var borrowed = BigCraftingPlanner.plan(mold, "X", amount, Map.of("R", BigInteger.ONE));
            assertTrue(borrowed.executable());
            assertEquals(Map.of("R", BigInteger.ONE), borrowed.program().required());
            assertEquals(Map.of("X", amount), borrowed.program().delta());
            assertFalse(BigCraftingPlanner.plan(mold, "X", amount, Map.of()).executable());
        }
    }

    @Test
    void unusedWarehouseStockIsNotCommittedToEscrow() {
        var graph = CraftGraph.<String>builder().stockExact("R", HALF).stockExact("S", MAX)
                .pattern("X", 1, List.of(CraftInput.of("R", 1)), List.of(CraftOutput.of("S", 1))).build();
        var stock = Map.of("R", HALF, "S", MAX);
        var result = BigCraftingPlanner.plan(graph, "X", HALF, stock);
        assertTrue(result.executable());
        assertEquals(Map.of("R", HALF), result.program().required());
        assertEquals(HALF, result.program().delta().get("S"));
    }

    @Test
    void repeatedTemplatesRespectEscrowAndDispatchLimits() {
        var raw = List.of(CraftInput.of("R", 1));
        var single = new CraftPattern<>("X", 1, raw, List.of(CraftOutput.of("S", 1)), null);
        var side = new CraftPattern<>("X", 1, raw, List.of(CraftOutput.of("S", 2)), null);
        var pair = new CraftPattern<>("X", 2, raw, null);
        assertTrue(repeat(MAX, Map.of(single, 1L)));
        assertFalse(repeat(HALF, Map.of(side, 1L)));
        assertFalse(repeat(MAX, Map.of(pair, 1L)));

        // Both net inventory and output fit, but this dispatch would require 2^MAX_BITS copies.
        var start = new CraftPattern<>("B", 2, raw, null);
        var convert = new CraftPattern<>("A", 1, List.of(CraftInput.of("B", 1)), null);
        var finish = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 2)), null);
        assertFalse(repeat(HALF, Map.of(start, 1L, convert, 2L, finish, 1L)));
    }

    private static boolean repeat(BigInteger amount, Map<CraftPattern<String>, Long> counts) {
        var builder = CraftGraph.<String>builder().stockExact("R", amount);
        counts.keySet().forEach(builder::pattern);
        var unit = new CraftPlan<>(true, true, counts, Map.of("R", 1L), Map.of(), Map.of(), Map.of(), 0, false);
        return BigExecutionRecovery.fromTemplate(builder.build(), "X", amount, Map.of("R", amount), unit)
                .isPresent();
    }

    @Test
    void finalBalanceCannotHideAnIntermediateEscrowOverflow() {
        var start = new CraftPattern<>("A", 2, List.of(CraftInput.of("R", 1)), null);
        var finish = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 2)), null);
        var first = BigExecutionProgram.block(List.of(new BigExecutionProgram.Step<>(start, HALF)), BigInteger.ONE);
        var last = BigExecutionProgram.block(List.of(new BigExecutionProgram.Step<>(finish, HALF)), BigInteger.ONE);
        var program = BigExecutionProgram.of(List.of(first, last));
        assertEquals(Map.of("R", HALF.negate(), "X", HALF), program.delta());
        assertFalse(program.fitsExecutionBounds());
    }

    @Test
    void unrepresentableShortageRemainsAnUnverifiedExactDiagnostic() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(CraftInput.of("R", 2))).build();
        var result = BigCraftingPlanner.plan(graph, "X", HALF, Map.of());
        assertFalse(result.verified());
        assertFalse(result.executable());
        assertNull(result.program());
        assertTrue(result.missing().isEmpty());
        assertEquals(Map.of("R", HALF.shiftLeft(1)), result.diagnostic().missing());
    }

    @Test
    void cumulativeProductionIncludesConsumedByproductsAcrossBlocks() {
        var start = new CraftPattern<>("A", 1, List.of(CraftInput.of("R", 1)), null);
        var convert = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("A", 1)), null);
        var first = BigExecutionProgram.block(List.of(new BigExecutionProgram.Step<>(start, HALF)), BigInteger.ONE);
        var last = BigExecutionProgram.block(List.of(new BigExecutionProgram.Step<>(convert, HALF)), BigInteger.ONE);
        var program = BigExecutionProgram.of(List.of(first, last));
        assertEquals(HALF, program.delta().get("A"));
        assertFalse(program.fitsExecutionBounds());
    }

    @Test
    void repeatedBlockChecksStreamingPeakInsideLastSweep() {
        var raw = new CraftPattern<>("A", 2, List.of(CraftInput.of("R", 1)), null);
        var use = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 1)), null);
        var finish = new CraftPattern<>("Y", 1, List.of(CraftInput.of("A", 1)), null);
        var sweep = List.of(new BigExecutionProgram.Step<>(raw, BigInteger.ONE),
                new BigExecutionProgram.Step<>(use, BigInteger.ONE));
        var block = BigExecutionProgram.block(sweep, BigInteger.TWO);
        // A later step forces the initial withdrawal of A. The block nets +2 A, but
        // the second sweep reaches +3 A before returning to the block balance.
        for (var n : List.of(MAX, MAX.subtract(BigInteger.ONE))) {
            var end = BigExecutionProgram.block(List.of(new BigExecutionProgram.Step<>(finish, n)), BigInteger.ONE);
            var program = BigExecutionProgram.of(List.of(block, end));
            assertEquals(n.subtract(BigInteger.TWO), program.required().get("A"));
            assertEquals(!n.equals(MAX), program.fitsExecutionBounds());
        }
    }

    @Test
    void mixedShortageAndCertifiedInputsAgreeBeforeAndAfterRestocking() {
        var single = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 2)), null);
        var pair = new CraftPattern<>("X", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)), null);
        for (var n : List.of(BigInteger.valueOf(100), BigInteger.TEN.pow(19))) {
            var amount = n.shiftLeft(1);
            var a = n.multiply(BigInteger.valueOf(3));
            var stock = Map.of("A", a.subtract(BigInteger.ONE), "B", n);
            var required = Map.of("A", a, "B", n);
            for (boolean reverse : List.of(false, true)) {
                var graph = CraftGraph.<String>builder().stockExact("A", stock.get("A")).stockExact("B", n)
                        .pattern(reverse ? pair : single).pattern(reverse ? single : pair).build();
                var plan = BigCraftingPlanner.plan(graph, "X", amount, stock);
                assertTrue(plan.verified());
                assertFalse(plan.executable());
                assertEquals(Map.of("A", BigInteger.ONE), plan.missing());
                assertEquals(plan.missing(), plan.diagnostic().missing());
                assertEquals(stock, plan.diagnostic().usedStock());
                assertEquals(Map.of(single, n, pair, n), plan.diagnostic().firings());
                assertEquals(Map.of("A", a, "B", n, "X", amount), plan.diagnostic().grossDemand());
                assertEquals(required, plan.program().required());
                assertEquals(amount, plan.program().delta().get("X"));
                var refilled = BigCraftingPlanner.plan(graph.withAdditionalStock(Map.of("A", 1L)),
                        "X", amount, required);
                assertTrue(refilled.executable());
                assertEquals(required, refilled.program().required());
            }
        }
    }

    @Test
    void exchangesWholeBatchesAcrossThreeRoutes() {
        var graph = CraftGraph.<String>builder().stock("A", 36).stock("B", 11)
                .pattern("X", 2, List.of(CraftInput.of("A", 4)))
                .pattern("X", 3, List.of(CraftInput.of("A", 3), CraftInput.of("B", 3)))
                .pattern("X", 1, List.of(CraftInput.of("C", 4))).build();
        var plan = BigCraftingPlanner.plan(graph, "X", BigInteger.valueOf(24),
                Map.of("A", BigInteger.valueOf(36), "B", BigInteger.valueOf(11)));
        assertEquals(Map.of("B", BigInteger.ONE), plan.missing());
        assertEquals(Map.of("A", BigInteger.valueOf(36), "B", BigInteger.valueOf(12)), plan.program().required());
        assertEquals(BigInteger.valueOf(24), plan.program().delta().get("X"));
    }

    @Test
    void twoRawRecipesMatchExhaustiveMinimumShortage() {
        var random = new Random(72461);
        for (int trial = 0; trial < 300; trial++) {
            int amount = 1 + random.nextInt(30);
            int a = random.nextInt(60), b = random.nextInt(60);
            int x = 1 + random.nextInt(5), y = 1 + random.nextInt(5);
            var graph = CraftGraph.<String>builder().stock("A", a).stock("B", b)
                    .pattern("X", 1, List.of(CraftInput.of("A", x), CraftInput.of("A", 1)))
                    .pattern("X", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", y))).build();
            int minimum = Integer.MAX_VALUE;
            for (int i = 0; i <= amount; i++) {
                int missingA = Math.max(0, amount + x * i - a);
                int missingB = Math.max(0, y * (amount - i) - b);
                minimum = Math.min(minimum, missingA + missingB);
            }
            var plan = BigCraftingPlanner.plan(graph, "X", BigInteger.valueOf(amount),
                    Map.of("A", BigInteger.valueOf(a), "B", BigInteger.valueOf(b)));
            assertTrue(plan.verified());
            assertEquals(minimum, plan.missing().values().stream().mapToInt(BigInteger::intValueExact).sum(),
                    "trial " + trial);
        }
    }

    @Test
    void mixedOrderSkipsRetriesOnlyBelowTheExactRawStockBound() {
        var n = BigInteger.TEN.pow(19);
        var amount = n.shiftLeft(1);
        var a = n.multiply(BigInteger.valueOf(3));
        var shortStock = Map.of("A", a.subtract(BigInteger.ONE), "B", n, "unrelated", amount);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.of("A", 1), CraftInput.of("A", 1)))
                .pattern("X", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                .stockExact("A", a).stockExact("B", n).build();
        assertTrue(BigExecutionRecovery.insufficientRawStock(graph, "X", amount, shortStock));
        assertFalse(BigCraftingPlanner.plan(graph, "X", amount, shortStock).executable());
        assertFalse(BigExecutionRecovery.insufficientRawStock(graph, "X", amount, Map.of("A", a, "B", n)));
    }

    @Test
    void rawBoundAllowsMixedBatchSizesAndReplenishedInputs() {
        var batches = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(CraftInput.of("A", 2), CraftInput.returned("tool", 1)))
                .pattern("X", 3, List.of(CraftInput.of("B", 3), CraftInput.returned("tool", 1))).build();
        assertFalse(BigExecutionRecovery.insufficientRawStock(batches, "X", BigInteger.valueOf(5),
                Map.of("A", BigInteger.TWO, "B", BigInteger.valueOf(3), "tool", BigInteger.ONE)));
        var intermediate = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.of("A", 1)))
                .pattern("A", 2, List.of(CraftInput.of("ore", 1))).build();
        assertFalse(BigExecutionRecovery.insufficientRawStock(intermediate, "X", AMOUNT, Map.of("ore", AMOUNT)));
        var side = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.of("A", 1)))
                .pattern("Y", 1, List.of(CraftInput.consumedReturning("filled", 1, "A"))).build();
        assertFalse(BigExecutionRecovery.insufficientRawStock(side, "X", AMOUNT, Map.of("filled", AMOUNT)));
    }

    @Test
    void stockRatioMayRequireMixingTwoUnitOutputPatterns() {
        for (var n : List.of(BigInteger.ONE.shiftLeft(62), BigInteger.TEN.pow(19))) {
            var a = n.multiply(BigInteger.valueOf(3));
            for (boolean reverse : List.of(false, true)) {
                var graph = CraftGraph.<String>builder().stockExact("A", a).stockExact("B", n);
                var single = List.of(CraftInput.of("A", 2));
                var pair = List.of(CraftInput.of("A", 1), CraftInput.of("B", 1));
                graph.pattern("X", 1, reverse ? pair : single);
                graph.pattern("X", 1, reverse ? single : pair);
                var stock = Map.of("A", a, "B", n);
                var result = BigCraftingPlanner.plan(graph.build(), "X", n.shiftLeft(1), stock);
                assertTrue(result.executable());
                assertEquals(stock, result.program().required());
                assertEquals(n.shiftLeft(1), result.program().delta().get("X"));
            }
        }
    }

    @Test
    void repeatedTemplateClosesSeedCycleAndPreservesPhysicalFirings() {
        var fixture = fixture(AMOUNT, true);
        var original = new LinkedHashMap<>(fixture.stock());
        var result = BigExecutionRecovery.recover(fixture.graph(), "target", AMOUNT, fixture.stock())
                .orElseThrow();
        var batches = AMOUNT.divide(BigInteger.valueOf(3));
        assertTrue(result.verified());
        assertTrue(result.executable());
        assertFalse(result.diagnostic().incomplete());
        assertEquals(AMOUNT, result.program().delta().get("target"));
        assertEquals(Map.of("seed0", BigInteger.ONE, "raw", batches.multiply(BigInteger.TWO)),
                result.program().required());
        assertEquals(1, result.program().blocks().size());
        for (var recipe : fixture.recipes()) assertEquals(batches, result.diagnostic().firings().get(recipe));
        assertEquals(original, fixture.stock());
    }

    @Test
    void finalBatchRoundsUpAndUsesOnlyTheOriginalExactStock() {
        var amount = AMOUNT.add(BigInteger.ONE);
        var fixture = fixture(amount, true);
        var result = BigExecutionRecovery.recover(fixture.graph(), "target", amount, fixture.stock())
                .orElseThrow();
        assertEquals(AMOUNT.add(BigInteger.valueOf(3)), result.program().delta().get("target"));
        var shortStock = new LinkedHashMap<>(fixture.stock());
        shortStock.compute("raw", (key, value) -> value.subtract(BigInteger.ONE));
        assertTrue(BigExecutionRecovery.recover(fixture.graph(), "target", amount, shortStock).isEmpty());
    }

    @Test
    void existingOutputAndASeedWithoutAReturnRouteCannotFundRepeatedExecution() {
        var fixture = fixture(AMOUNT, false);
        assertTrue(BigExecutionRecovery.recover(fixture.graph(), "target", AMOUNT, fixture.stock()).isEmpty());
        var completed = fixture(AMOUNT, true);
        assertTrue(BigExecutionRecovery.recover(completed.graph(), "target", AMOUNT,
                Map.of("target", AMOUNT)).isEmpty());
        var missingSeed = new LinkedHashMap<>(completed.stock());
        missingSeed.remove("seed0");
        assertTrue(BigExecutionRecovery.recover(completed.graph(), "target", AMOUNT, missingSeed).isEmpty());
    }

    @Test
    void cancellationLeavesTheExactInventoryIntact() {
        var fixture = fixture(AMOUNT, true);
        var before = new LinkedHashMap<>(fixture.stock());
        try {
            Thread.currentThread().interrupt();
            assertThrows(java.util.concurrent.CancellationException.class, () ->
                    BigExecutionRecovery.recover(fixture.graph(), "target", AMOUNT, fixture.stock()));
        } finally {
            Thread.interrupted();
        }
        assertEquals(before, fixture.stock());
    }

    @Test
    void scaledBatchAndRemainderTailRecoverBidirectionalCompressionOrder() {
        // Bidirectional 9:1 ingot <-> block <-> nugget loop; each target needs 8 nuggets + 1 ingot
        // (= 17/9 ingots = 17/81 blocks), so only ceil(2 * amount / 9) blocks are provided.
        BigInteger amount = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(10)); // 2^63 + 9
        BigInteger nine = BigInteger.valueOf(9);
        BigInteger blocksNeeded = amount.multiply(BigInteger.TWO).add(BigInteger.valueOf(8)).divide(nine);
        var b2i = new CraftPattern<>("ingot", 9, List.of(CraftInput.of("block", 1)), new Object());
        var i2b = new CraftPattern<>("block", 1, List.of(CraftInput.of("ingot", 9)), new Object());
        var i2n = new CraftPattern<>("nugget", 9, List.of(CraftInput.of("ingot", 1)), new Object());
        var n2i = new CraftPattern<>("ingot", 1, List.of(CraftInput.of("nugget", 9)), new Object());
        var make = new CraftPattern<>("target", 1,
                List.of(CraftInput.of("ingot", 1), CraftInput.of("nugget", 8)), new Object());
        var stock = Map.of("block", blocksNeeded);
        var builder = CraftGraph.<String>builder();
        for (var p : List.of(b2i, i2b, i2n, n2i, make)) builder.pattern(p);
        stock.forEach(builder::stockExact);

        var result = BigCraftingPlanner.plan(builder.build(), "target", amount, stock);
        assertTrue(result.verified());
        assertTrue(result.executable());
        assertTrue(result.missing().isEmpty());
        assertTrue(result.program().delta().get("target").compareTo(amount) >= 0);
        assertTrue(result.program().required().get("block").compareTo(blocksNeeded) <= 0);

        // Two ingots is a rounded unit quota. Pooling the spare nuggets across batches
        // can still satisfy this order after removing one block from that estimate.
        var pooled = Map.of("block", blocksNeeded.subtract(BigInteger.ONE));
        var pooledBuilder = CraftGraph.<String>builder();
        for (var p : List.of(b2i, i2b, i2n, n2i, make)) pooledBuilder.pattern(p);
        pooled.forEach(pooledBuilder::stockExact);
        var mixed = BigCraftingPlanner.plan(pooledBuilder.build(), "target", amount, pooled);
        assertTrue(mixed.executable());
        assertTrue(mixed.program().required().get("block").compareTo(pooled.get("block")) <= 0);

        // The true conservation bound is 17 nuggets per target, 81 nuggets per block.
        var minimum = amount.multiply(BigInteger.valueOf(17)).add(BigInteger.valueOf(80))
                .divide(BigInteger.valueOf(81));
        var shortStock = Map.of("block", minimum.subtract(BigInteger.ONE));
        var shortBuilder = CraftGraph.<String>builder();
        for (var p : List.of(b2i, i2b, i2n, n2i, make)) shortBuilder.pattern(p);
        shortStock.forEach(shortBuilder::stockExact);
        assertFalse(BigCraftingPlanner.plan(shortBuilder.build(), "target", amount, shortStock).executable());
    }

    @Test
    void scarceSharedQuotaCapsEnergyCellWithoutStarvingBulkStock() {
        BigInteger amount = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TWO);
        // Expensive route consumes 4 energy cells; efficient route consumes 2 energy cells + bulk ore.
        var expensive = new CraftPattern<>("target", 1, List.of(CraftInput.of("energy", 4)), new Object());
        var efficient = new CraftPattern<>("target", 1,
                List.of(CraftInput.of("energy", 2), CraftInput.of("bulk", 1000)), new Object());
        var stock = Map.of(
                "energy", amount.multiply(BigInteger.TWO),
                "bulk", amount.multiply(BigInteger.valueOf(1000)));
        var builder = CraftGraph.<String>builder()
                .pattern(expensive).pattern(efficient)
                .stockExact("energy", stock.get("energy"))
                .stockExact("bulk", stock.get("bulk"));

        var result = BigExecutionRecovery.recover(builder.build(), "target", amount, stock).orElseThrow();
        assertTrue(result.executable());
        assertEquals(amount, result.program().delta().get("target"));
        assertEquals(stock.get("energy"), result.program().required().get("energy"));
    }

    @Test
    void exactDeterministicOrdinaryDagFastPathMatchesGeneralDiagnosticAcrossStockShortageAndEmitters() {
        BigInteger amount = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(17));
        var r1 = new CraftPattern<>("target", 1,
                List.of(CraftInput.of("mid", 2), CraftInput.of("emit", 3)), new Object());
        var r2 = new CraftPattern<>("mid", 2,
                List.of(CraftInput.of("leaf", 5), CraftInput.of("stocked", 4)), new Object());
        var graph = CraftGraph.<String>builder()
                .pattern(r1).pattern(r2)
                .stockExact("mid", BigInteger.valueOf(100))
                .stockExact("stocked", amount.multiply(BigInteger.valueOf(10)))
                .stockExact("leaf", BigInteger.valueOf(50))
                .build();

        var fastSession = new CraftPlannerV2.PlanningSession<String>();
        var fastPlan = CraftPlannerV2.planExactDiagnostic(graph, "target", amount, fastSession, Set.of("emit"));

        // Adding a non-consumed byproduct forces the general ExactDiagnosticPlanner path without changing demand.
        var r1General = new CraftPattern<>("target", 1,
                List.of(CraftInput.of("mid", 2), CraftInput.of("emit", 3)),
                List.of(CraftOutput.of("waste", 1)), new Object());
        var generalGraph = CraftGraph.<String>builder()
                .pattern(r1General).pattern(r2)
                .stockExact("mid", BigInteger.valueOf(100))
                .stockExact("stocked", amount.multiply(BigInteger.valueOf(10)))
                .stockExact("leaf", BigInteger.valueOf(50))
                .build();
        var fullPlan = CraftPlannerV2.planExactDiagnostic(
                generalGraph, "target", amount, new CraftPlannerV2.PlanningSession<>(), Set.of("emit"));

        assertFalse(fastPlan.incomplete());
        assertEquals(fullPlan.incomplete(), fastPlan.incomplete());
        assertEquals(fullPlan.usedStock(), fastPlan.usedStock());
        assertEquals(fullPlan.missing(), fastPlan.missing());
        assertEquals(fullPlan.grossDemand(), fastPlan.grossDemand());
        assertEquals(amount, fastPlan.firings().get(r1));
        assertEquals(fullPlan.firings().get(r2), fastPlan.firings().get(r2));
    }

    private record Fixture(CraftGraph<String> graph, Map<String, BigInteger> stock,
                           List<CraftPattern<String>> recipes) {}

    private static Fixture fixture(BigInteger amount, boolean closeCycle) {
        var make = new CraftPattern<>("target", 3,
                List.of(CraftInput.of("raw", 2), CraftInput.of("seed0", 1)),
                List.of(CraftOutput.of("seed1", 1)), new Object());
        var advance = new CraftPattern<>("seed2", 1, List.of(CraftInput.of("seed1", 1)), new Object());
        var next = new CraftPattern<>("seed3", 1, List.of(CraftInput.of("seed2", 1)), new Object());
        var reset = new CraftPattern<>("seed0", 1, List.of(CraftInput.of("seed3", 1)), new Object());
        var recipes = closeCycle ? List.of(make, advance, next, reset) : List.of(make, advance, next);
        var stock = new LinkedHashMap<String, BigInteger>();
        stock.put("raw", amount.subtract(BigInteger.ONE).divide(BigInteger.valueOf(3))
                .add(BigInteger.ONE).multiply(BigInteger.TWO));
        stock.put("seed0", BigInteger.ONE);
        var builder = CraftGraph.<String>builder();
        recipes.forEach(builder::pattern);
        stock.forEach(builder::stockExact);
        return new Fixture(builder.build(), stock, recipes);
    }
}
