package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

class CraftInputScalingTest {
    @Test
    void scalingKeepsExactAmountsAndStateAcrossProjectionBoundaries() {
        var source = new ReusableStockSource("host", "pool");
        for (long amount : new long[] {1, 17, Sat.SAT - 1, Sat.SAT, Sat.SAT + 1, Long.MAX_VALUE}) {
            var exact = BigInteger.ONE.shiftLeft(100).add(BigInteger.valueOf(amount));
            var inputs = List.of(
                    new CraftInput<>("ordinary", amount, false, 1, null, null, exact),
                    new CraftInput<>("container", amount, false, 1, "empty", null, exact),
                    new CraftInput<>("finite", amount, true, 7, null, null, exact),
                    new CraftInput<>("private", amount, true, CraftInput.INFINITE_USES, null, source, exact));
            for (var input : inputs) {
                for (long multiplier : new long[] {1, 2, 19, Sat.SAT, Long.MAX_VALUE}) {
                    var scaled = input.scaled(multiplier);
                    assertEquals(BigInteger.valueOf(amount).multiply(BigInteger.valueOf(multiplier))
                            .min(BigInteger.valueOf(Sat.SAT)).longValueExact(), scaled.amount());
                    assertEquals(exact.multiply(BigInteger.valueOf(multiplier)), scaled.exactAmount());
                    assertEquals(input.key(), scaled.key());
                    assertEquals(input.returned(), scaled.returned());
                    assertEquals(input.uses(), scaled.uses());
                    assertEquals(input.remainder(), scaled.remainder());
                    assertEquals(input.reusableStockSource(), scaled.reusableStockSource());
                    assertEquals(amount, input.amount());
                    assertEquals(exact, input.exactAmount());
                }
            }
        }
    }

    @Test
    void scaledContainerRemaindersAndFiniteToolsRetainBatchAccounting() {
        var container = CraftInput.consumedReturning("filled", 3, "empty");
        var tool = CraftInput.finiteUse("tool", 2, 7);
        for (long multiplier : new long[] {1, 4}) {
            var scaledContainer = container.scaled(multiplier);
            var scaledTool = tool.scaled(multiplier);
            var pattern = new CraftPattern<>("target", 1, List.of(scaledContainer, scaledTool), null);
            assertEquals(List.of(CraftOutput.of("empty", 3 * multiplier)), pattern.byproducts());
            assertEquals(BigInteger.valueOf(30 * multiplier), scaledContainer.unitsForExact(BigInteger.TEN));
            assertEquals(BigInteger.valueOf(4 * multiplier), scaledTool.unitsForExact(BigInteger.TEN));
            assertEquals(30 * multiplier, scaledContainer.unitsFor(10));
            assertEquals(4 * multiplier, scaledTool.unitsFor(10));
        }
    }

    @Test
    void zeroScalingStillRejectsAnEmptyInput() {
        assertThrows(IllegalArgumentException.class, () -> CraftInput.of("raw", 1).scaled(0));
    }
}
