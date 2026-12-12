package com.moakiee.thunderbolt.core.crafting.planner.flow;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RawResourcePotentialTest {
    @Test
    void zeroAndEqualDenominatorBranchesKeepCanonicalWeights() {
        var weights = RawResourcePotential.weights(List.of("F", "E", "D", "C", "B", "A", "R"), Map.of(
                "A", List.of(new CraftPattern<>("A", 6, List.of(CraftInput.of("R", 3)), null)),
                "B", List.of(new CraftPattern<>("B", 4, List.of(CraftInput.of("R", 2)), null)),
                "C", List.of(new CraftPattern<>("C", 1,
                        List.of(CraftInput.of("A", 2), CraftInput.of("B", 1)), null)),
                "D", List.of(new CraftPattern<>("D", 7, List.of(), null)),
                "E", List.of(new CraftPattern<>("E", 3,
                        List.of(CraftInput.of("D", 37), CraftInput.of("C", 2)), null)),
                "F", List.of(new CraftPattern<>("F", 1,
                                List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)), null),
                        new CraftPattern<>("F", 3,
                                List.of(CraftInput.of("C", 1), CraftInput.of("D", 9)), null))));
        assertEquals(Map.of("R", BigInteger.TWO, "A", BigInteger.ONE, "B", BigInteger.ONE,
                "C", BigInteger.valueOf(3), "D", BigInteger.ZERO, "E", BigInteger.TWO,
                "F", BigInteger.ONE), weights);
    }

    @Test
    void batchFractionsRemainPositiveAndScaleToExactIntegers() {
        var weights = RawResourcePotential.weights(List.of("B", "A", "R"), Map.of(
                "A", List.of(new CraftPattern<>("A", 3, List.of(CraftInput.of("R", 1)), null)),
                "B", List.of(new CraftPattern<>("B", 5, List.of(CraftInput.of("A", 1)), null))));
        assertEquals(Map.of("R", BigInteger.valueOf(15), "A", BigInteger.valueOf(5), "B", BigInteger.ONE), weights);
    }

    @Test
    void everyRandomBatchRecipeSatisfiesTheCommonMaterialLowerBound() {
        Random random = new Random(0x524157434F5354L);
        for (int sample = 0; sample < 200; sample++) {
            var order = new ArrayList<String>();
            var patterns = new HashMap<String, List<CraftPattern<String>>>();
            for (int i = 0; i < 10; i++) {
                order.add("M" + i);
                if (i >= 8) continue;
                var recipes = new ArrayList<CraftPattern<String>>();
                for (int choice = 0; choice < 2; choice++) recipes.add(new CraftPattern<>("M" + i,
                        1 + random.nextInt(7), List.of(
                        CraftInput.of("M" + (i + 1 + random.nextInt(9 - i)), 1 + random.nextInt(3)),
                        CraftInput.of("M" + (i + 1 + random.nextInt(9 - i)), 1 + random.nextInt(3))), null));
                patterns.put("M" + i, recipes);
            }
            var weights = RawResourcePotential.weights(order, patterns);
            assertEquals(order.size(), weights.size());
            assertTrue(weights.values().stream().allMatch(weight -> weight.signum() > 0));
            for (var recipes : patterns.values()) for (var recipe : recipes) {
                BigInteger input = BigInteger.ZERO;
                for (var in : recipe.inputs()) input = input.add(weights.get(in.key()).multiply(BigInteger.valueOf(in.amount())));
                assertTrue(weights.get(recipe.output()).multiply(BigInteger.valueOf(recipe.outputAmount())).compareTo(input) <= 0);
            }
        }
    }

    @Test
    void excessiveFractionSizeDeclinesOnlyTheOptionalBound() {
        var order = new ArrayList<String>();
        var patterns = new HashMap<String, List<CraftPattern<String>>>();
        for (int i = 0; i < 49; i++) {
            order.add("M" + i);
            if (i < 48) patterns.put("M" + i, List.of(new CraftPattern<>("M" + i, 97,
                    List.of(CraftInput.of("M" + (i + 1), 1)), null)));
        }
        assertTrue(RawResourcePotential.weights(order, patterns).isEmpty());
    }

    @Test
    void longFastPathSeamlesslyFallsBackToBigIntegerNearOverflowBoundary() {
        // Chain of coprime divisors whose LCM exceeds Long.MAX_VALUE (~9.2e18) but fits in 256 bits.
        long[] primes = {1_000_000_007L, 1_000_000_009L, 1_000_000_021L};
        var order = List.of("A", "B", "C", "R");
        var patterns = Map.<String, List<CraftPattern<String>>>of(
                "C", List.of(new CraftPattern<>("C", primes[0], List.of(CraftInput.of("R", 3)), null)),
                "B", List.of(new CraftPattern<>("B", primes[1], List.of(CraftInput.of("C", 5)), null)),
                "A", List.of(new CraftPattern<>("A", primes[2], List.of(CraftInput.of("B", 7)), null)));
        var weights = RawResourcePotential.weights(order, patterns);
        BigInteger p0 = BigInteger.valueOf(primes[0]);
        BigInteger p1 = BigInteger.valueOf(primes[1]);
        BigInteger p2 = BigInteger.valueOf(primes[2]);
        assertEquals(p0.multiply(p1).multiply(p2), weights.get("R"));
        assertEquals(BigInteger.valueOf(3).multiply(p1).multiply(p2), weights.get("C"));
        assertEquals(BigInteger.valueOf(15).multiply(p2), weights.get("B"));
        assertEquals(BigInteger.valueOf(105), weights.get("A"));
    }
}
