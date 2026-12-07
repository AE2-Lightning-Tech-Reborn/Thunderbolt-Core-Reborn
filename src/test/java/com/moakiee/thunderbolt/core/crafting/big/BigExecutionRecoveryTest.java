package com.moakiee.thunderbolt.core.crafting.big;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.*;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class BigExecutionRecoveryTest {
    private static final BigInteger AMOUNT = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TWO);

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
