package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CraftPatternByproductNormalizationTest {
    @Test
    void ordinaryDeclarationsKeepOrderDuplicatesExactAmountsAndIndependentSnapshots() {
        var inputs = new ArrayList<>(List.of(CraftInput.of("raw", 1)));
        var huge = CraftOutput.exact("side", BigInteger.ONE.shiftLeft(100));
        var small = CraftOutput.of("side", 3);
        var other = CraftOutput.of("other", 4);
        var declared = new ArrayList<>(List.of(huge, small, other));
        var pattern = CraftPattern.weighted("target", 1, inputs, declared, "source", 17);
        inputs.clear();
        declared.clear();

        assertFalse(pattern.hasStatefulInputs());
        assertEquals(List.of(CraftInput.of("raw", 1)), pattern.inputs());
        assertEquals(List.of(huge, small, other), pattern.byproducts());
        assertEquals(BigInteger.ONE.shiftLeft(100), pattern.byproducts().get(0).exactAmount());
        assertThrows(UnsupportedOperationException.class, () -> pattern.byproducts().add(small));
    }

    @Test
    void containerRemaindersMergeExactlyAndFollowDeclaredOutputs() {
        var huge = BigInteger.ONE.shiftLeft(100);
        var inputs = List.of(CraftInput.consumedReturning("full-a", 2, "empty"),
                new CraftInput<>("full-b", 1, false, 1, "empty", null, huge),
                CraftInput.returned("tool", 1));
        var side = CraftOutput.of("side", 5);
        var pattern = new CraftPattern<>("target", 1, inputs, List.of(side), null);

        assertTrue(pattern.hasStatefulInputs());
        assertEquals(List.of(side, CraftOutput.exact("empty", huge.add(BigInteger.TWO))),
                pattern.byproducts());
        assertEquals(Sat.SAT, pattern.byproducts().get(pattern.byproducts().size() - 1).amount());
        assertThrows(UnsupportedOperationException.class, () -> pattern.byproducts().clear());
    }

    @Test
    void explicitRemaindersKeepTheirDeclaredAmountsAndDuplicateOrder() {
        var inputs = List.of(CraftInput.consumedReturning("full-a", 2, "empty"),
                CraftInput.consumedReturning("full-b", 3, "empty"),
                CraftInput.consumedReturning("other-full", 5, "other-empty"));
        var first = CraftOutput.of("empty", 7);
        var side = CraftOutput.of("side", 3);
        var repeated = CraftOutput.of("empty", 11);
        var pattern = new CraftPattern<>("target", 1, inputs, List.of(first, side, repeated), null);

        assertTrue(pattern.hasStatefulInputs());
        assertEquals(List.of(first, side, repeated, CraftOutput.of("other-empty", 5)),
                pattern.byproducts());
    }
}
