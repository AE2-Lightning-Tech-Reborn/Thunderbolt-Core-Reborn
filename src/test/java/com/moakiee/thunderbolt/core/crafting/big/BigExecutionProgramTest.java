package com.moakiee.thunderbolt.core.crafting.big;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.*;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.*;

class BigExecutionProgramTest {
    static final BigInteger N = BigInteger.TEN.pow(100);

    @Test
    void reverseDependencyOrderKeepsExactCountsAndDoesNotMutateCallerInputs() {
        var counts = reverseChain(128, N);
        var original = new LinkedHashMap<>(counts);
        var supplied = Map.of("p0", N);
        var program = BigExecutionProgram.certify(Collections.unmodifiableMap(counts), supplied).orElseThrow();

        assertEquals(original, counts);
        assertEquals(Map.of("p0", N), program.required());
        assertEquals(Map.of("p0", N.negate(), "p128", N), program.delta());
        assertEquals(1, program.blocks().size());
        assertCounts(program, counts);
        for (int i = 0; i < 128; i++) {
            assertEquals("p" + (i + 1), program.blocks().getFirst().steps().get(i).recipe().output());
        }
    }

    @Test
    void partialIntermediateStockDoesNotSplitAWholeOrderDag() {
        var source = new CraftPattern<>("part", 1, List.of(CraftInput.of("raw", 1)), null);
        var consumer = new CraftPattern<>("goal", 1, List.of(CraftInput.of("part", 1)), null);
        var partial = N.divide(BigInteger.TWO);
        var stock = Map.of("part", partial, "raw", partial);
        for (boolean reverse : List.of(false, true)) {
            var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
            if (reverse) counts.put(consumer, N);
            counts.put(source, partial);
            if (!reverse) counts.put(consumer, N);
            var program = BigExecutionProgram.certify(counts, stock).orElseThrow();
            assertEquals(1, program.blocks().size());
            assertSame(source, program.blocks().getFirst().steps().getFirst().recipe());
            assertEquals(stock, program.required());
            assertCounts(program, counts);
        }
    }

    @Test
    void thousandLevelCompressionChainCertifiesOneExactOrder() {
        var target = BigInteger.valueOf(9).multiply(BigInteger.TEN.pow(99));
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        var copies = target;
        for (int i = 1000; i > 0; i--) {
            counts.put(new CraftPattern<>("p" + i, 1,
                    List.of(CraftInput.of("p" + (i - 1), 9)), null), copies);
            copies = copies.multiply(BigInteger.valueOf(9));
        }
        var raw = copies;
        var program = BigExecutionProgram.certify(counts, Map.of("p0", raw)).orElseThrow();
        assertEquals(Map.of("p0", raw), program.required());
        assertEquals(Map.of("p0", raw.negate(), "p1000", target), program.delta());
        assertEquals(1, program.blocks().size());
        assertEquals(1000, program.blocks().getFirst().steps().size());
        assertCounts(program, counts);
        assertTrue(BigExecutionProgram.certify(counts, Map.of("p0", raw.subtract(BigInteger.ONE))).isEmpty());
    }

    @Test
    void aSharedPredecessorLinkCountsOnceForSeveralInputs() {
        var source = new CraftPattern<>("A", 1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("B", 1)), null);
        var merge = new CraftPattern<>("goal", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)), null);
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        counts.put(merge, N);
        counts.put(source, N);
        var program = BigExecutionProgram.certify(counts, Map.of("raw", N)).orElseThrow();
        assertEquals(1, program.blocks().size());
        assertSame(source, program.blocks().getFirst().steps().getFirst().recipe());
        assertCounts(program, counts);
    }

    @Test
    void branchingDagIncludesByproductDependenciesAndSharedInputs() {
        var source = new CraftPattern<>("left", 1, List.of(CraftInput.of("raw", 2)),
                List.of(CraftOutput.of("right", 1)), null);
        var left = new CraftPattern<>("A", 1, List.of(CraftInput.of("left", 1), CraftInput.of("fuel", 1)), null);
        var right = new CraftPattern<>("B", 1, List.of(CraftInput.of("right", 1), CraftInput.of("fuel", 1)), null);
        var merge = new CraftPattern<>("result", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)), null);
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        for (var recipe : List.of(merge, right, left, source)) counts.put(recipe, N);
        var supplied = Map.of("raw", N.multiply(BigInteger.TWO), "fuel", N.multiply(BigInteger.TWO));
        var program = BigExecutionProgram.certify(counts, supplied).orElseThrow();
        assertEquals(supplied, program.required());
        assertEquals(N, program.delta().get("result"));
        assertCounts(program, counts);
        assertTrue(BigExecutionProgram.certify(counts, Map.of("raw", N.multiply(BigInteger.TWO), "fuel", N)).isEmpty());
    }

    @Test
    void cyclicFallbackKeepsWorkLimitAndDoesNotPublishPartialCertificate() {
        var counts = reverseChain(640, N);
        counts.put(new CraftPattern<>("seed", 2, List.of(CraftInput.of("seed", 1)), null), BigInteger.ONE);
        // An unseeded self-dependent producer retains the bounded general sweep algorithm.
        assertTrue(BigExecutionProgram.certify(counts, Map.of("p0", N)).isEmpty());
    }

    @Test
    void suppliedSeedKeepsAnIndependentDeepChainInDependencyOrder() {
        var counts = reverseChain(640, N);
        counts.put(new CraftPattern<>("seed", 2, List.of(CraftInput.of("seed", 1)), null), BigInteger.ONE);
        var program = BigExecutionProgram.certify(counts, Map.of("p0", N, "seed", BigInteger.ONE))
                .orElseThrow();
        assertCounts(program, counts);
        assertEquals(Map.of("p0", N, "seed", BigInteger.ONE), program.required());
        assertEquals(Map.of("p0", N.negate(), "p640", N, "seed", BigInteger.ONE), program.delta());
    }

    @Test
    void recipeIdentityAndFreshInventoryRemainIndependentAcrossAttempts() {
        var sharedSource = new Object();
        var a = new CraftPattern<>("A", 1, List.of(CraftInput.of("raw", 1)), sharedSource);
        var b = new CraftPattern<>("B", 2, List.of(CraftInput.of("raw", 1)), sharedSource);
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        counts.put(a, N);
        counts.put(b, N);
        var enough = Map.of("raw", N.multiply(BigInteger.TWO));
        var first = BigExecutionProgram.certify(counts, enough).orElseThrow();
        assertEquals(N, first.delta().get("A"));
        assertEquals(N.multiply(BigInteger.TWO), first.delta().get("B"));
        assertTrue(BigExecutionProgram.certify(counts, Map.of("raw", N)).isEmpty());
        assertEquals(first, BigExecutionProgram.certify(counts, enough).orElseThrow());
    }

    @Test
    void catalyticCycleSpanningTwoSweepsCertifiesWithoutExpandingTheOrder() {
        var make = new CraftPattern<>("product", 1,
                List.of(CraftInput.of("seed0", 1), CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("seed1", 1)), null);
        var second = new CraftPattern<>("seed2", 1, List.of(CraftInput.of("seed1", 1)), null);
        var third = new CraftPattern<>("seed3", 1, List.of(CraftInput.of("seed2", 1)), null);
        var reset = new CraftPattern<>("seed0", 1, List.of(CraftInput.of("seed3", 1)), null);
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        for (var recipe : List.of(make, third, second, reset)) counts.put(recipe, N);
        var before = new LinkedHashMap<>(counts);
        var stock = Map.of("seed0", BigInteger.ONE, "raw", N);
        var program = BigExecutionProgram.certify(counts, stock).orElseThrow();
        assertCounts(program, counts);
        assertEquals(before, counts);
        assertEquals(stock, program.required());
        assertEquals(Map.of("raw", N.negate(), "product", N), program.delta());
        assertTrue(program.blocks().size() <= 4);
        assertTrue(BigExecutionProgram.certify(counts,
                Map.of("seed0", BigInteger.ONE, "raw", N.subtract(BigInteger.ONE))).isEmpty());
        assertTrue(BigExecutionProgram.certify(counts, Map.of("raw", N)).isEmpty());
    }

    @Test
    void cancellationDoesNotConsumeCountsOrInventory() {
        var counts = reverseChain(8, N);
        var before = new LinkedHashMap<>(counts);
        var supplied = new LinkedHashMap<>(Map.of("p0", N));
        try {
            Thread.currentThread().interrupt();
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> BigExecutionProgram.certify(counts, supplied));
        } finally {
            Thread.interrupted();
        }
        assertEquals(before, counts);
        assertEquals(Map.of("p0", N), supplied);
        assertTrue(BigExecutionProgram.certify(counts, supplied).isPresent());
    }

    @Test
    void supportedHandlesZeroLimitUnitLimitExactConsumptionAndMultiInputShortfall() {
        var multi = new CraftPattern<>("out", 1, List.of(
                CraftInput.of("a", 1),
                CraftInput.of("b", 3),
                CraftInput.returned("cat", 2),
                CraftInput.of("c", 5)), null);
        var arcs = BigExecutionProgram.arcs(multi);
        var fullStock = Map.of(
                "a", BigInteger.valueOf(100),
                "b", BigInteger.valueOf(19),
                "cat", BigInteger.valueOf(2),
                "c", BigInteger.valueOf(40));
        assertEquals(BigInteger.ZERO, BigExecutionProgram.supported(arcs, fullStock, BigInteger.ZERO));
        assertEquals(BigInteger.ONE, BigExecutionProgram.supported(arcs, fullStock, BigInteger.ONE));
        assertEquals(BigInteger.valueOf(6), BigExecutionProgram.supported(arcs, fullStock, BigInteger.valueOf(50)));

        var shortLast = Map.of(
                "a", BigInteger.valueOf(100),
                "b", BigInteger.valueOf(19),
                "cat", BigInteger.valueOf(2),
                "c", BigInteger.valueOf(4));
        assertEquals(BigInteger.ZERO, BigExecutionProgram.supported(arcs, shortLast, BigInteger.valueOf(50)));

        // Non-trivial net delta (-delta != required): input 5, byproduct 3 -> net -2, req 5.
        // With stock 11: 1 + (11 - 5) / 2 = 4.
        var partialReturn = new CraftPattern<>("p", 1, List.of(CraftInput.of("x", 5)),
                List.of(CraftOutput.of("x", 3)), null);
        var prArcs = BigExecutionProgram.arcs(partialReturn);
        assertEquals(BigInteger.valueOf(4),
                BigExecutionProgram.supported(prArcs, Map.of("x", BigInteger.valueOf(11)), BigInteger.valueOf(10)));
        assertEquals(BigInteger.ONE,
                BigExecutionProgram.supported(prArcs, Map.of("x", BigInteger.valueOf(6)), BigInteger.valueOf(10)));
        assertEquals(BigInteger.ZERO,
                BigExecutionProgram.supported(prArcs, Map.of("x", BigInteger.valueOf(4)), BigInteger.valueOf(10)));
        assertSame(prArcs, BigExecutionProgram.repeat(prArcs, BigInteger.ONE));
    }

    @Test
    void randomCertificatesReplayAllFiringsWithCatalystsContainersAndByproducts() {
        var random = new Random(0xB16CE47L);
        for (int run = 0; run < 500; run++) {
            var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
            for (int recipe = 0; recipe < 8; recipe++) {
                var inputs = new ArrayList<CraftInput<String>>();
                inputs.add(CraftInput.of("m" + random.nextInt(4), 1 + random.nextInt(3)));
                if (random.nextBoolean()) inputs.add(CraftInput.returned("catalyst", 1));
                if (random.nextBoolean()) inputs.add(CraftInput.consumedReturning("full", 1, "empty"));
                var pattern = new CraftPattern<>("m" + random.nextInt(4), 1 + random.nextInt(3),
                        inputs, List.of(CraftOutput.of("byproduct", 1 + random.nextInt(2))), null);
                counts.put(pattern, BigInteger.valueOf(1 + random.nextInt(5)));
            }
            var supplied = new HashMap<String, BigInteger>();
            for (int key = 0; key < 4; key++) supplied.put("m" + key, BigInteger.valueOf(120));
            supplied.put("full", BigInteger.valueOf(40));
            supplied.put("catalyst", BigInteger.ONE);
            var program = BigExecutionProgram.certify(counts, supplied).orElseThrow();
            assertCounts(program, counts);
            var sequential = replay(program, supplied);
            var aggregate = new HashMap<>(supplied);
            BigExecutionProgram.apply(aggregate, program.delta(), BigInteger.ONE);
            assertEquals(sequential, aggregate);
            // The advertised prefix requirement alone must be enough for the same execution.
            var minimumFinal = replay(program, program.required());
            var aggregateMinimum = new HashMap<>(program.required());
            BigExecutionProgram.apply(aggregateMinimum, program.delta(), BigInteger.ONE);
            assertEquals(minimumFinal, aggregateMinimum);
        }
    }

    private static LinkedHashMap<CraftPattern<String>, BigInteger> reverseChain(int length, BigInteger copies) {
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        for (int i = length; i > 0; i--) {
            counts.put(new CraftPattern<>("p" + i, 1, List.of(CraftInput.of("p" + (i - 1), 1)), null), copies);
        }
        return counts;
    }

    private static void assertCounts(BigExecutionProgram<String> program,
            Map<CraftPattern<String>, BigInteger> expected) {
        var actual = new IdentityHashMap<CraftPattern<String>, BigInteger>();
        for (var block : program.blocks()) for (var step : block.steps()) {
            actual.merge(step.recipe(), step.copies().multiply(block.repetitions()), BigInteger::add);
        }
        assertEquals(expected, actual);
    }

    /** Direct single-firing oracle: no production arcs, summary, repeat or apply helpers. */
    private static Map<String, BigInteger> replay(BigExecutionProgram<String> program,
            Map<String, BigInteger> supplied) {
        var stock = new HashMap<>(supplied);
        for (var block : program.blocks()) for (int round = 0; round < block.repetitions().intValueExact(); round++) {
            for (var step : block.steps()) for (int firing = 0; firing < step.copies().intValueExact(); firing++) {
                var recipe = step.recipe();
                var needed = new HashMap<String, BigInteger>();
                for (var input : recipe.inputs()) needed.merge(input.key(), input.exactAmount(), BigInteger::add);
                for (var entry : needed.entrySet()) {
                    assertTrue(stock.getOrDefault(entry.getKey(), BigInteger.ZERO).compareTo(entry.getValue()) >= 0);
                    stock.merge(entry.getKey(), entry.getValue().negate(), BigInteger::add);
                }
                stock.merge(recipe.output(), recipe.exactOutputAmount(), BigInteger::add);
                for (var output : recipe.byproducts()) stock.merge(output.key(), output.exactAmount(), BigInteger::add);
                for (var input : recipe.inputs()) {
                    if (input.returned()) stock.merge(input.key(), input.exactAmount(), BigInteger::add);
                }
            }
        }
        stock.values().removeIf(value -> value.signum() == 0);
        return stock;
    }

    @Test
    void repeatedCycleKeepsOneSeedAndNeverExpandsTheQuantity() {
        var a =
                new CraftPattern<>(
                        "B", 1, List.of(CraftInput.of("A", 1), CraftInput.of("raw", 1)), "a");
        var b =
                new CraftPattern<>(
                        "T",
                        1,
                        List.of(CraftInput.of("B", 1)),
                        List.of(CraftOutput.of("A", 1)),
                        "b");
        var counts = new LinkedHashMap<CraftPattern<String>, BigInteger>();
        counts.put(a, N);
        counts.put(b, N);
        var program =
                BigExecutionProgram.certify(counts, Map.of("A", BigInteger.ONE, "raw", N))
                        .orElseThrow();
        assertEquals(1, program.blocks().size());
        assertEquals(N, program.blocks().getFirst().repetitions());
        assertEquals(Map.of("A", BigInteger.ONE, "raw", N), program.required());
        var stock = new HashMap<>(program.required());
        BigExecutionProgram.apply(stock, program.delta(), BigInteger.ONE);
        assertEquals(Map.of("A", BigInteger.ONE, "T", N), stock);
    }

    @Test
    void unseededConservativeCycleIsNotCertifiedByBalanceAlone() {
        var a = new CraftPattern<>("B", 1, List.of(CraftInput.of("A", 1)), "a");
        var b = new CraftPattern<>("A", 1, List.of(CraftInput.of("B", 1)), "b");
        assertTrue(
                BigExecutionProgram.certify(Map.of(a, N, b, N), Map.<String, BigInteger>of())
                        .isEmpty());
    }

    @Test
    void longOverflowChainProducesAnExecutableExactPlan() {
        var b = CraftGraph.<String>builder().stockExact("raw", N.multiply(BigInteger.TEN.pow(25)));
        String previous = "raw";
        for (int i = 0; i < 25; i++) {
            String next = "p" + i;
            b.pattern(next, 1, List.of(CraftInput.of(previous, 10)));
            previous = next;
        }
        var result =
                BigCraftingPlanner.plan(
                        b.build(), previous, N, Map.of("raw", N.multiply(BigInteger.TEN.pow(25))));
        assertTrue(result.executable());
        assertEquals(N, result.program().delta().get(previous));
        assertEquals(N.multiply(BigInteger.TEN.pow(25)), result.program().required().get("raw"));
    }

    @Test
    void catalystReturnsOnceAndContainerReturnScalesExactly() {
        var p =
                new CraftPattern<>(
                        "T",
                        1,
                        List.of(
                                CraftInput.returned("tool", 1),
                                CraftInput.consumedReturning("full", 1, "empty")),
                        null);
        var program =
                BigExecutionProgram.certify(Map.of(p, N), Map.of("full", N, "tool", BigInteger.ONE))
                        .orElseThrow();
        assertEquals(BigInteger.ONE, program.required().get("tool"));
        assertFalse(program.delta().containsKey("tool"));
        assertEquals(N, program.delta().get("empty"));
    }

    @Test
    void summaryCannotBeForgedAndFailedCommitDoesNotMutateStock() {
        var recipe = new CraftPattern<>("out", 1, List.of(CraftInput.of("raw", 2)), null);
        var forged =
                new BigExecutionProgram.Block<>(
                        List.of(new BigExecutionProgram.Step<>(recipe, N)),
                        BigInteger.ONE,
                        Map.of(),
                        Map.of("out", N));
        var verified = BigExecutionProgram.of(List.of(forged));
        assertEquals(
                N.multiply(BigInteger.TWO), verified.blocks().getFirst().required().get("raw"));
        var stock = new LinkedHashMap<String, BigInteger>();
        stock.put("first", BigInteger.TEN);
        var delta = new LinkedHashMap<String, BigInteger>();
        delta.put("first", BigInteger.ONE);
        delta.put("second", BigInteger.ONE.negate());
        assertThrows(
                IllegalArgumentException.class,
                () -> BigExecutionProgram.apply(stock, delta, BigInteger.ONE));
        assertEquals(Map.of("first", BigInteger.TEN), stock);
    }

    @Test
    void composedPrefixAgreesWithIndependentSequentialExecution() {
        var random = new Random(918);
        for (int run = 0; run < 500; run++) {
            var steps = new ArrayList<BigExecutionProgram.Step<String>>();
            for (int i = 0; i < 8; i++) {
                String raw = "m" + random.nextInt(4), out = "m" + random.nextInt(4);
                var p =
                        new CraftPattern<>(
                                out,
                                1 + random.nextInt(3),
                                List.of(CraftInput.of(raw, 1 + random.nextInt(3))),
                                null);
                steps.add(
                        new BigExecutionProgram.Step<>(
                                p, BigInteger.valueOf(1 + random.nextInt(4))));
            }
            var repetitions = BigInteger.valueOf(1 + random.nextInt(4));
            var block = BigExecutionProgram.block(steps, repetitions);
            var stock = new HashMap<>(block.required());
            for (int cycle = 0; cycle < repetitions.intValueExact(); cycle++)
                for (var step : steps)
                    for (int n = 0; n < step.copies().intValueExact(); n++) {
                        var p = step.recipe();
                        var input = p.inputs().getFirst();
                        assertTrue(
                                stock.getOrDefault(input.key(), BigInteger.ZERO)
                                                .compareTo(input.exactAmount())
                                        >= 0);
                        stock.merge(input.key(), input.exactAmount().negate(), BigInteger::add);
                        stock.merge(p.output(), p.exactOutputAmount(), BigInteger::add);
                    }
            stock.values().removeIf(n -> n.signum() == 0);
            var bulk = new HashMap<>(block.required());
            BigExecutionProgram.apply(bulk, block.delta(), BigInteger.ONE);
            assertEquals(stock, bulk);
        }
    }

    @Test
    void multiRawOverflowSharedChainCertifiesAndReplaysAcrossStockAndScaleCases() {
        BigInteger maxLong = BigInteger.valueOf(Long.MAX_VALUE);
        BigInteger mainN = BigInteger.valueOf(1_000_001L);
        var main = multiRawFormula(mainN);
        assertEquals(new BigInteger("68630445995260364883"), main.p0Demand);
        assertEquals(new BigInteger("17157611498815091221"), main.p0Batches);
        assertEquals(new BigInteger("51472834496445273663"), main.rawStock.get("iron"));
        assertEquals(new BigInteger("85788057494075456105"), main.rawStock.get("copper"));
        assertEquals(new BigInteger("120103280491705638547"), main.rawStock.get("silicon"));

        // 1. N = 1,000,001 with exact sufficient stock.
        var exactResult = planMultiRaw(mainN, main.rawStock);
        assertTrue(exactResult.verified());
        assertTrue(exactResult.executable());
        assertTrue(exactResult.missing().isEmpty());
        assertEquals(main.rawStock, exactResult.program().required());
        assertMultiRawProgramFirings(exactResult.program(), main.firingsByOutput);
        assertEquals(
                Map.of("T", mainN, "P0", BigInteger.ONE),
                batchReplayMultiRawOriginalOrder(main.rawStock, main.firingsByOutput));
        assertEquals(
                Map.of("T", mainN, "P0", BigInteger.ONE),
                batchReplayProgram(exactResult.program(), main.rawStock));

        // 2. Same request, copper short by 1: certified order with diagnostic supplement, not executable.
        var copperShort = new LinkedHashMap<>(main.rawStock);
        copperShort.put("copper", main.rawStock.get("copper").subtract(BigInteger.ONE));
        var shortResult = planMultiRaw(mainN, copperShort);
        assertTrue(shortResult.verified());
        assertFalse(shortResult.executable());
        assertEquals(Map.of("copper", BigInteger.ONE), shortResult.missing());
        assertEquals(main.rawStock, shortResult.program().required());
        assertMultiRawProgramFirings(shortResult.program(), main.firingsByOutput);
        var supplemented = new LinkedHashMap<>(copperShort);
        supplemented.merge("copper", BigInteger.ONE, BigInteger::add);
        assertEquals(
                Map.of("T", mainN, "P0", BigInteger.ONE),
                batchReplayMultiRawOriginalOrder(supplemented, main.firingsByOutput));
        assertEquals(
                Map.of("T", mainN, "P0", BigInteger.ONE),
                batchReplayProgram(shortResult.program(), supplemented));

        // 3. Same request, empty stock.
        var emptyResult = planMultiRaw(mainN, Map.of());
        assertTrue(emptyResult.verified());
        assertFalse(emptyResult.executable());
        assertEquals(main.rawStock, emptyResult.missing());
        assertEquals(main.rawStock, emptyResult.program().required());
        emptyResult.missing().values().forEach(amount -> assertTrue(amount.compareTo(maxLong) > 0));

        // 4. N = 1 and N = 2^63 + 1 stocked by formula.
        for (BigInteger order : List.of(BigInteger.ONE, BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE))) {
            var expected = multiRawFormula(order);
            var result = planMultiRaw(order, expected.rawStock);
            assertTrue(result.verified());
            assertTrue(result.executable());
            assertTrue(result.missing().isEmpty());
            assertEquals(expected.rawStock, result.program().required());
            assertMultiRawProgramFirings(result.program(), expected.firingsByOutput);
            BigInteger expectedLeftoverP0 = expected.p0Batches.multiply(BigInteger.valueOf(4)).subtract(expected.p0Demand);
            assertEquals(BigInteger.ONE, expectedLeftoverP0);
            assertEquals(
                    Map.of("T", order, "P0", expectedLeftoverP0),
                    batchReplayMultiRawOriginalOrder(expected.rawStock, expected.firingsByOutput));
            assertEquals(
                    Map.of("T", order, "P0", expectedLeftoverP0),
                    batchReplayProgram(result.program(), expected.rawStock));
        }
    }

    private record MultiRawFormula(
            BigInteger p0Demand,
            BigInteger p0Batches,
            Map<String, BigInteger> rawStock,
            Map<String, BigInteger> firingsByOutput) {}

    private static MultiRawFormula multiRawFormula(BigInteger n) {
        BigInteger nine = BigInteger.valueOf(9);
        BigInteger threeN = n.multiply(BigInteger.valueOf(3));
        BigInteger p0Demand = threeN.multiply(nine.pow(14));
        BigInteger p0Batches = p0Demand.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(4));
        var rawStock = new LinkedHashMap<String, BigInteger>();
        rawStock.put("iron", p0Batches.multiply(BigInteger.valueOf(3)));
        rawStock.put("copper", p0Batches.multiply(BigInteger.valueOf(5)));
        rawStock.put("silicon", p0Batches.multiply(BigInteger.valueOf(7)));
        var firings = new LinkedHashMap<String, BigInteger>();
        firings.put("P0", p0Batches);
        for (int i = 1; i <= 14; i++) {
            firings.put("P" + i, threeN.multiply(nine.pow(14 - i)));
        }
        firings.put("A", n);
        firings.put("B", n);
        firings.put("T", n);
        return new MultiRawFormula(p0Demand, p0Batches, Map.copyOf(rawStock), Map.copyOf(firings));
    }

    private static BigCraftingPlanner.Result<String> planMultiRaw(
            BigInteger n, Map<String, BigInteger> stock) {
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
        return BigCraftingPlanner.plan(builder.build(), "T", n, stock);
    }

    private static void assertMultiRawProgramFirings(
            BigExecutionProgram<String> program, Map<String, BigInteger> expectedByOutput) {
        var actual = new LinkedHashMap<String, BigInteger>();
        for (var block : program.blocks()) {
            for (var step : block.steps()) {
                actual.merge(step.recipe().output(), step.copies().multiply(block.repetitions()), BigInteger::add);
            }
        }
        assertEquals(18, actual.size());
        assertEquals(expectedByOutput, actual);
    }

    /** Independent batch replay over the 18 original recipes in P0..P14, A, B, T order. */
    private static Map<String, BigInteger> batchReplayMultiRawOriginalOrder(
            Map<String, BigInteger> initialStock, Map<String, BigInteger> firings) {
        var pool = new HashMap<>(initialStock);
        BigInteger k = firings.get("P0");
        consume(pool, "iron", k.multiply(BigInteger.valueOf(3)));
        consume(pool, "copper", k.multiply(BigInteger.valueOf(5)));
        consume(pool, "silicon", k.multiply(BigInteger.valueOf(7)));
        pool.merge("P0", k.multiply(BigInteger.valueOf(4)), BigInteger::add);
        for (int i = 1; i <= 14; i++) {
            BigInteger count = firings.get("P" + i);
            consume(pool, "P" + (i - 1), count.multiply(BigInteger.valueOf(9)));
            pool.merge("P" + i, count, BigInteger::add);
        }
        BigInteger a = firings.get("A");
        consume(pool, "P14", a);
        pool.merge("A", a, BigInteger::add);
        BigInteger b = firings.get("B");
        consume(pool, "P14", b.multiply(BigInteger.TWO));
        pool.merge("B", b, BigInteger::add);
        BigInteger t = firings.get("T");
        consume(pool, "A", t);
        consume(pool, "B", t);
        pool.merge("T", t, BigInteger::add);
        pool.values().removeIf(v -> v.signum() == 0);
        return pool;
    }

    /** Independent batch replay walking the returned BigExecutionProgram blocks directly. */
    private static Map<String, BigInteger> batchReplayProgram(
            BigExecutionProgram<String> program, Map<String, BigInteger> initialStock) {
        var pool = new HashMap<>(initialStock);
        for (var block : program.blocks()) {
            assertEquals(BigInteger.ONE, block.repetitions());
            for (var step : block.steps()) {
                var recipe = step.recipe();
                for (var input : recipe.inputs()) {
                    consume(pool, input.key(), input.exactAmount().multiply(step.copies()));
                }
                pool.merge(recipe.output(), recipe.exactOutputAmount().multiply(step.copies()), BigInteger::add);
                for (var out : recipe.byproducts()) {
                    pool.merge(out.key(), out.exactAmount().multiply(step.copies()), BigInteger::add);
                }
            }
        }
        pool.values().removeIf(v -> v.signum() == 0);
        return pool;
    }

    private static void consume(Map<String, BigInteger> pool, String key, BigInteger amount) {
        BigInteger remaining = pool.getOrDefault(key, BigInteger.ZERO).subtract(amount);
        assertTrue(remaining.signum() >= 0, () -> "underflow for " + key + ": " + remaining);
        pool.put(key, remaining);
    }
}
