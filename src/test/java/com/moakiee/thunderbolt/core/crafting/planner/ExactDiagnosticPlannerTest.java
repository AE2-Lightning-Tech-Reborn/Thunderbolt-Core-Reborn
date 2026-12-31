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

    @Test
    void multiRouteTieOrderDynamicRecomputationByproductsAndPrivateSeedsRemainExact() {
        // 1. Tie-breaking preserves original registration order and dynamically recomputes shared stock
        //    after the first selected route fires.
        CraftPattern<String> r1 = new CraftPattern<>("T", 1, List.of(CraftInput.of("shared", 2), CraftInput.of("a", 1)), "r1");
        CraftPattern<String> r2 = new CraftPattern<>("T", 1, List.of(CraftInput.of("shared", 2), CraftInput.of("b", 1)), "r2");
        CraftPattern<String> r3 = new CraftPattern<>("T", 1, List.of(CraftInput.of("c", 1)), "r3");
        var graph = CraftGraph.<String>builder()
                .pattern(r1).pattern(r2).pattern(r3)
                .stock("shared", 6) // supports 3 firings of r1 OR 3 of r2; after r1 takes 6, r2 must drop to 0!
                .stock("a", 10)
                .stock("b", 10)
                .stock("c", 2)
                .build();
        var plan = solve(graph, "T", BigInteger.valueOf(7));
        // Order: r1 (score 3), r2 (score 3, tie keeps r1 first), r3 (score 2).
        // r1 fires 3 -> consumes shared=6, a=3. remaining=4.
        // r2 recomputed with shared=0 -> supported=0 (must NOT reuse stale score 3!).
        // r3 recomputed with c=2 -> fires 2, remaining=2.
        // The final mix moves the remaining two firings to r3, reducing total shortage to 2.
        assertEquals(BigInteger.valueOf(3), plan.firings().get(r1));
        assertNull(plan.firings().get(r2));
        assertEquals(BigInteger.valueOf(4), plan.firings().get(r3));
        assertEquals(Map.of("c", BigInteger.valueOf(2)), plan.missing());

        // 2. Duplicate normal input slots in both short (<= 8) and wide (> 8) patterns.
        CraftPattern<String> dupShort = new CraftPattern<>("D", 1,
                List.of(CraftInput.of("iron", 2), CraftInput.of("iron", 3)), "dup-short");
        var dupWideInputs = new java.util.ArrayList<CraftInput<String>>();
        for (int i = 0; i < 10; i++) dupWideInputs.add(CraftInput.of(i % 2 == 0 ? "iron" : "coal", 1));
        CraftPattern<String> dupWide = new CraftPattern<>("D", 1, dupWideInputs, "dup-wide");
        var dupGraph = CraftGraph.<String>builder()
                .pattern(dupShort).pattern(dupWide)
                .stock("iron", 15).stock("coal", 20).build();
        var dupPlan = solve(dupGraph, "D", BigInteger.valueOf(4));
        // dupShort needs 5 iron/firing -> supports 3; dupWide needs 5 iron + 5 coal -> supports 3.
        // Tie preserves dupShort first -> fires 3 (uses 15 iron), remaining=1; dupWide recomputed=0; fallback dupShort +1.
        assertEquals(BigInteger.valueOf(4), dupPlan.firings().get(dupShort));
        assertNull(dupPlan.firings().get(dupWide));
        assertEquals(Map.of("iron", BigInteger.valueOf(5)), dupPlan.missing());

        // 3. Private seed deduction after first route dynamically updates subsequent candidate eligibility.
        var source = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource("host", "pool");
        CraftPattern<String> s1 = new CraftPattern<>("S", 1,
                List.of(CraftInput.returnedFrom("seed", 1, source), CraftInput.of("x", 1)), "s1");
        CraftPattern<String> s2 = new CraftPattern<>("S", 1,
                List.of(CraftInput.returnedFrom("seed", 2, source), CraftInput.of("y", 1)), "s2");
        var seedGraph = CraftGraph.<String>builder()
                .pattern(s1).pattern(s2)
                .reusableStock("host", "seed", 1)
                .reusableStockRoute(source, "seed", List.of("seed"))
                .stock("x", 3).stock("y", 10).build();
        var seedPlan = solve(seedGraph, "S", BigInteger.valueOf(5));
        assertEquals(BigInteger.valueOf(5), seedPlan.firings().get(s1));
        assertNull(seedPlan.firings().get(s2));
        assertEquals(Map.of("x", BigInteger.valueOf(2)), seedPlan.missing());
    }

    @Test
    void cachedExactPreviewChecksGraphTargetAndThreadBeforeReuse() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 2)))
                .pattern("T", 1, List.of(CraftInput.of("other", 3))).build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        var expected = CraftPlannerV2.planExactDiagnostic(graph, "T", HUGE, session, Set.of());
        assertNotNull(session.state.defaultPreparation());
        var overlay = graph.withAdditionalStock(Map.of("raw", 1L));
        assertThrows(IllegalArgumentException.class,
                () -> CraftPlannerV2.planExactDiagnostic(overlay, "T", HUGE, session, Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> CraftPlannerV2.planExactDiagnostic(graph, "other", HUGE, session, Set.of()));
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> assertThrows(IllegalStateException.class,
                    () -> CraftPlannerV2.planExactDiagnostic(graph, "T", HUGE, session, Set.of()))).get();
        } finally {
            worker.shutdownNow();
        }
        assertEquals(expected, CraftPlannerV2.planExactDiagnostic(graph, "T", HUGE, session, Set.of()));
    }

    @Test
    void exactDiagnosticPreparesOnlyDefaultOrientationWithoutSpendingSearchBudget() throws Exception {
        // Multi-ring cyclic graph that would trigger orientation retries under a normal shortage probe.
        var builder = CraftGraph.<String>builder();
        var inputs = new java.util.ArrayList<CraftInput<String>>();
        for (int i = 0; i < 4; i++) {
            String a = "A" + i, b = "B" + i;
            inputs.add(CraftInput.of(b, 1));
            inputs.add(CraftInput.of(a, 1));
            builder.pattern(a, 1, List.of(CraftInput.of(b, 3)))
                    .pattern(b, 1, List.of(CraftInput.of(a, 3)))
                    .stock(b, 16);
        }
        var graph = builder.pattern("T", 1, inputs).build();

        var directSession = new CraftPlannerV2.PlanningSession<String>();
        var direct = CraftPlannerV2.planExactDiagnostic(graph, "T", HUGE, directSession, Set.of());

        // Compare against a session that first ran a full planning pass to populate default orientation.
        var fullSession = new CraftPlannerV2.PlanningSession<String>();
        fullSession.state.optimizeFeasible = false;
        CraftPlannerV2.planDetailed(graph, "T", 1, fullSession);
        var fromFull = CraftPlannerV2.planExactDiagnostic(graph, "T", HUGE, fullSession, Set.of());

        assertEquals(fromFull.firings(), direct.firings());
        assertEquals(fromFull.usedStock(), direct.usedStock());
        assertEquals(fromFull.missing(), direct.missing());
        assertEquals(fromFull.grossDemand(), direct.grossDemand());
        assertEquals(fromFull.incomplete(), direct.incomplete());

        var prepField = PlannerSession.class.getDeclaredField("preparedByOrientation");
        prepField.setAccessible(true);
        Map<?, ?> prepared = (Map<?, ?>) prepField.get(directSession.state);
        assertEquals(1, prepared.size(), "exact diagnostic must compile only the default orientation");
        assertEquals(CraftPlannerV2.scaledSearchWorkBudget(graph, "T"), directSession.state.searchWorkBudget.remaining,
                "exact diagnostic preparation must not spend shared search budget");
    }
}
