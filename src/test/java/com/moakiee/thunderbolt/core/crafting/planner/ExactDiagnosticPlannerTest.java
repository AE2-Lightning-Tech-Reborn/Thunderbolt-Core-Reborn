package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ExactDiagnosticPlannerTest {
    private static final BigInteger HUGE = BigInteger.TEN.pow(40).add(BigInteger.ONE);

    private ExactCraftPlan<String> solve(CraftGraph<String> graph, String output, BigInteger amount) {
        return CraftPlannerV2.planExactDiagnostic(graph, output, amount,
                new CraftPlannerV2.PlanningSession<>(), Set.of());
    }

    @Test
    void intermediateDemandAndBatchCeilingRemainExactBeyondLong() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("part", 7)))
                .pattern("part", 3, List.of(CraftInput.of("raw", 11)))
                .stock("raw", 13).build();
        var plan = solve(graph, "target", HUGE);
        BigInteger parts = HUGE.multiply(BigInteger.valueOf(7));
        BigInteger batches = parts.add(BigInteger.TWO).divide(BigInteger.valueOf(3));
        assertEquals(parts, plan.grossDemand().get("part"));
        assertEquals(batches.multiply(BigInteger.valueOf(11)).subtract(BigInteger.valueOf(13)),
                plan.missing().get("raw"));
        assertEquals(BigInteger.valueOf(13), plan.usedStock().get("raw"));
        assertFalse(plan.incomplete());
    }

    @Test
    void ordinaryTargetCanHaveAnIntermediateLargerThanLong() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("part", Long.MAX_VALUE)))
                .pattern("part", Long.MAX_VALUE, List.of(CraftInput.of("raw", 1)))
                .stock("raw", 2).build();
        var plan = solve(graph, "target", BigInteger.TWO);
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO), plan.grossDemand().get("part"));
        assertEquals(BigInteger.TWO, plan.usedStock().get("raw"));
        assertTrue(plan.missing().isEmpty());
    }

    @Test
    void coefficientMultiplicationIsPreservedBeforePlanning() {
        var input = CraftInput.of("raw", Long.MAX_VALUE).scaled(17);
        var graph = CraftGraph.<String>builder().pattern("target", 1, List.of(input)).build();
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(34)),
                solve(graph, "target", BigInteger.TWO).missing().get("raw"));
    }

    @Test
    void stockAboveOldSaturationLimitIsNotLost() {
        var graph = CraftGraph.<String>builder().pattern("target", 1, List.of(CraftInput.of("raw", 1)))
                .stock("raw", Long.MAX_VALUE).build();
        var plan = solve(graph, "target", BigInteger.valueOf(Long.MAX_VALUE));
        assertTrue(plan.missing().isEmpty());
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE), plan.usedStock().get("raw"));
    }

    @Test
    void catalystsAreReservedOnceWhileConsumablesScale() {
        var graph = CraftGraph.<String>builder().pattern("target", 1,
                List.of(CraftInput.returned("catalyst", 2), CraftInput.of("raw", 3)))
                .stock("catalyst", 2).build();
        var plan = solve(graph, "target", HUGE);
        assertEquals(BigInteger.TWO, plan.usedStock().get("catalyst"));
        assertEquals(HUGE.multiply(BigInteger.valueOf(3)), plan.missing().get("raw"));
    }

    @Test
    void finiteDurabilityUsesExactCeiling() {
        var input = CraftInput.finiteUse("tool", 2, 7);
        assertEquals(HUGE.add(BigInteger.valueOf(6)).divide(BigInteger.valueOf(7)).multiply(BigInteger.TWO),
                input.unitsForExact(HUGE));
        assertEquals(BigInteger.ZERO, input.unitsForExact(BigInteger.ZERO));
    }

    @Test
    void siblingByproductOffsetsHugeDemand() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("b", 3), CraftInput.of("a", 1)))
                .pattern("a", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("b", 2)))
                .build();
        var plan = solve(graph, "target", HUGE);
        assertEquals(HUGE, plan.missing().get("b"));
        assertEquals(HUGE, plan.missing().get("raw"));
    }

    @Test
    void byproductOnlySubstituteWinsOverMissingCapturedTemplateBeyondLong() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("a", 1), CraftInput.of("same-id", 1)))
                .pattern("a", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("b", 1)))
                .pattern(CraftPattern.tagConversion("captured", "same-id", "captured-route"))
                .pattern(CraftPattern.tagConversion("b", "same-id", "byproduct-route"))
                .build();
        var plan = solve(graph, "target", HUGE);
        assertEquals(java.util.Map.of("raw", HUGE), plan.missing());
        assertEquals(HUGE, plan.grossDemand().get("b"));
        assertFalse(plan.grossDemand().containsKey("captured"));
    }

    @Test
    void sharedDagAggregatesBeforeRounding() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("a", 1), CraftInput.of("b", 1)))
                .pattern("a", 1, List.of(CraftInput.of("shared", 2)))
                .pattern("b", 1, List.of(CraftInput.of("shared", 3)))
                .pattern("shared", 9, List.of(CraftInput.of("raw", 1))).build();
        var plan = solve(graph, "target", HUGE);
        assertEquals(HUGE.multiply(BigInteger.valueOf(5)).add(BigInteger.valueOf(8)).divide(BigInteger.valueOf(9)),
                plan.missing().get("raw"));
    }

    @Test
    void cyclicRecipeDoesNotCreateFreeMaterial() {
        var graph = CraftGraph.<String>builder()
                .pattern("a", 1, List.of(CraftInput.of("b", 2)))
                .pattern("b", 1, List.of(CraftInput.of("a", 1))).build();
        var plan = solve(graph, "a", HUGE);
        assertFalse(plan.missing().isEmpty());
        assertTrue(plan.incomplete());
    }

    @Test
    void normalOrderCanExpandToHundredsOfDigitsWithoutPerCraftLoops() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 1000; i++) {
            builder.pattern("p" + i, 1, List.of(CraftInput.of("p" + (i + 1), 9)));
        }
        var plan = solve(builder.build(), "p0", BigInteger.ONE);
        assertEquals(BigInteger.valueOf(9).pow(1000), plan.missing().get("p1000"));
        assertEquals(1000, plan.firings().size());
    }

    @Test
    void representationGuardIsExplicit() {
        assertThrows(IllegalArgumentException.class, () -> solve(CraftGraph.<String>builder().build(),
                "a", BigInteger.ONE.shiftLeft(32768)));
    }

    @Test
    void multiRawOverflowSharedChainMatchesExactFormulaAcrossStockAndScaleCases() {
        BigInteger maxLong = BigInteger.valueOf(Long.MAX_VALUE);
        BigInteger mainN = BigInteger.valueOf(1_000_001L);
        var main = multiRawExpected(mainN);
        assertEquals(new BigInteger("68630445995260364883"), main.p0Demand);
        assertEquals(new BigInteger("17157611498815091221"), main.p0Batches);
        assertEquals(new BigInteger("51472834496445273663"), main.rawStock.get("iron"));
        assertEquals(new BigInteger("85788057494075456105"), main.rawStock.get("copper"));
        assertEquals(new BigInteger("120103280491705638547"), main.rawStock.get("silicon"));
        main.rawStock.values().forEach(amount -> assertTrue(amount.compareTo(maxLong) > 0));

        // 1. N = 1,000,001 with exact sufficient stock.
        assertMultiRawDiagnostic(mainN, main.rawStock, main.rawStock, Map.of(), main);

        // 2. Same request, copper short by 1.
        var copperShortByOne = new LinkedHashMap<>(main.rawStock);
        copperShortByOne.put("copper", main.rawStock.get("copper").subtract(BigInteger.ONE));
        assertMultiRawDiagnostic(mainN, copperShortByOne, copperShortByOne, Map.of("copper", BigInteger.ONE), main);

        // 3. Same request, empty stock.
        var emptyPlan = assertMultiRawDiagnostic(mainN, Map.of(), Map.of(), main.rawStock, main);
        emptyPlan.missing().values().forEach(amount -> assertTrue(amount.compareTo(maxLong) > 0));

        // 4. N = 1 and N = 2^63 + 1 stocked by formula.
        for (BigInteger order : List.of(BigInteger.ONE, BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE))) {
            var expected = multiRawExpected(order);
            assertMultiRawDiagnostic(order, expected.rawStock, expected.rawStock, Map.of(), expected);
        }
    }

    private record MultiRawExpected(
            BigInteger p0Demand,
            BigInteger p0Batches,
            Map<String, BigInteger> rawStock,
            Map<String, BigInteger> grossDemand,
            Map<String, BigInteger> firingsByOutput) {}

    private static MultiRawExpected multiRawExpected(BigInteger n) {
        BigInteger nine = BigInteger.valueOf(9);
        BigInteger threeN = n.multiply(BigInteger.valueOf(3));
        BigInteger p0Demand = threeN.multiply(nine.pow(14));
        BigInteger p0Batches = p0Demand.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(4));
        Map<String, BigInteger> rawStock = new LinkedHashMap<>();
        rawStock.put("iron", p0Batches.multiply(BigInteger.valueOf(3)));
        rawStock.put("copper", p0Batches.multiply(BigInteger.valueOf(5)));
        rawStock.put("silicon", p0Batches.multiply(BigInteger.valueOf(7)));

        Map<String, BigInteger> gross = new LinkedHashMap<>();
        Map<String, BigInteger> firings = new LinkedHashMap<>();
        gross.put("T", n);
        gross.put("A", n);
        gross.put("B", n);
        firings.put("T", n);
        firings.put("A", n);
        firings.put("B", n);
        for (int i = 14; i >= 1; i--) {
            BigInteger count = threeN.multiply(nine.pow(14 - i));
            gross.put("P" + i, count);
            firings.put("P" + i, count);
        }
        gross.put("P0", p0Demand);
        firings.put("P0", p0Batches);
        gross.putAll(rawStock);
        return new MultiRawExpected(p0Demand, p0Batches, Map.copyOf(rawStock), Map.copyOf(gross), Map.copyOf(firings));
    }

    private static CraftGraph<String> multiRawGraph(Map<String, BigInteger> stock) {
        var builder = CraftGraph.<String>builder()
                .pattern("P0", 4, List.of(
                        CraftInput.of("iron", 3),
                        CraftInput.of("copper", 5),
                        CraftInput.of("silicon", 7)));
        for (int i = 1; i <= 14; i++) {
            builder.pattern("P" + i, 1, List.of(CraftInput.of("P" + (i - 1), 9)));
        }
        builder.pattern("A", 1, List.of(CraftInput.of("P14", 1)))
                .pattern("B", 1, List.of(CraftInput.of("P14", 2)))
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)));
        stock.forEach(builder::stockExact);
        return builder.build();
    }

    private ExactCraftPlan<String> assertMultiRawDiagnostic(
            BigInteger n,
            Map<String, BigInteger> stock,
            Map<String, BigInteger> expectedUsed,
            Map<String, BigInteger> expectedMissing,
            MultiRawExpected expected) {
        var plan = solve(multiRawGraph(stock), "T", n);
        assertFalse(plan.incomplete());
        assertEquals(expected.grossDemand, plan.grossDemand());
        assertEquals(expectedUsed, plan.usedStock());
        assertEquals(expectedMissing, plan.missing());
        assertEquals(18, plan.firings().size());
        var actualFirings = new LinkedHashMap<String, BigInteger>();
        plan.firings().forEach((pattern, count) -> assertNull(actualFirings.put(pattern.output(), count)));
        assertEquals(expected.firingsByOutput, actualFirings);
        return plan;
    }
}
