package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.CraftGraph;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftOutput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class PositiveFeedbackIndexTest {
    @Test
    void ratioBoundUsesExactProductsAcrossTheEntireNonnegativeLongRange() {
        long[] edges = {0, 1, 2, Integer.MAX_VALUE, 1L << 32, Sat.SAT, Long.MAX_VALUE};
        for (long a : edges) for (long b : edges) for (long c : edges) for (long d : edges)
            assertEquals(BigInteger.valueOf(a).multiply(BigInteger.valueOf(b))
                            .compareTo(BigInteger.valueOf(c).multiply(BigInteger.valueOf(d))) > 0,
                    PositiveFeedbackIndex.positiveProductGreater(a, b, c, d));
        var random = new Random(2026101523L);
        for (int i = 0; i < 10000; i++) {
            long a = random.nextLong() & Long.MAX_VALUE, b = random.nextLong() & Long.MAX_VALUE;
            long c = random.nextLong() & Long.MAX_VALUE, d = random.nextLong() & Long.MAX_VALUE;
            assertEquals(BigInteger.valueOf(a).multiply(BigInteger.valueOf(b))
                            .compareTo(BigInteger.valueOf(c).multiply(BigInteger.valueOf(d))) > 0,
                    PositiveFeedbackIndex.positiveProductGreater(a, b, c, d));
        }
    }

    @Test
    void aSaturatedMaximumRatioCannotHideAGainThroughASmallerBatch() {
        var consumer = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", Sat.SAT / 2)),
                List.of(CraftOutput.of("B", 1)), "consumer");
        var small = new CraftPattern<>("A", Sat.SAT - 1, List.of(CraftInput.of("B", 1)), "small");
        var largestRatio = new CraftPattern<>("A", Long.MAX_VALUE,
                List.of(CraftInput.of("B", 4)), "largest-ratio");
        var onlyLargest = CraftGraph.<String>builder().pattern(consumer).pattern(largestRatio).build();
        assertTrue(suppressed(onlyLargest, Map.of(), "T", false).isEmpty());
        for (var alternatives : List.of(List.of(small, largestRatio), List.of(largestRatio, small))) {
            var builder = CraftGraph.<String>builder().pattern(consumer);
            alternatives.forEach(builder::pattern);
            assertEquals(Set.of("B"), suppressed(builder.build(), Map.of(), "T", false).get(consumer));
        }
    }

    @Test
    void wideRecipesVisitSparseFeedbackEdgesWithoutAnInputByproductCrossProduct() {
        long small = sparseFeedbackWork(128), large = sparseFeedbackWork(512);
        assertTrue(large <= small * 5, () -> "key lookups grew from " + small + " to " + large);
    }

    private static long sparseFeedbackWork(int width) {
        var builder = CraftGraph.<CountingKey>builder();
        var inputs = new ArrayList<CraftInput<CountingKey>>();
        var sides = new ArrayList<CraftOutput<CountingKey>>();
        for (int i = 0; i < width; i++) {
            var input = new CountingKey(i);
            var side = new CountingKey(width + i);
            inputs.add(CraftInput.of(input, 1));
            sides.add(CraftOutput.of(side, 1));
            builder.pattern(input, 2, List.of(CraftInput.of(side, 1)));
        }
        var root = new CountingKey(width * 2);
        var consumer = new CraftPattern<>(root, 1, inputs, sides, null);
        var graph = builder.pattern(consumer).build();
        CountingKey.lookups = 0;
        var actual = suppressed(graph, Map.of(), root, false);
        long work = CountingKey.lookups;
        assertEquals(1, actual.size());
        assertEquals(width, actual.get(consumer).size());
        return work;
    }

    private record CountingKey(int id) {
        static long lookups;
        @Override public int hashCode() { lookups++; return id; }
    }

    @Test
    void indexedPairsMatchIndependentSaturatedRoundArithmetic() {
        var random = new Random(2026101509L);
        long[] quantities = {1, 2, 7, Sat.SAT - 1, Sat.SAT, Long.MAX_VALUE};
        for (int sample = 0; sample < 256; sample++) {
            var builder = CraftGraph.<Integer>builder();
            var patterns = new ArrayList<CraftPattern<Integer>>();
            Map<Integer, List<CraftPattern<Integer>>> selected = new HashMap<>();
            for (int output = 0; output < 6; output++) {
                for (int route = 0; route < 3; route++) {
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    for (int slot = 0; slot < 1 + random.nextInt(6); slot++) {
                        int key = random.nextInt(8);
                        long amount = quantities[random.nextInt(quantities.length)];
                        inputs.add(switch (random.nextInt(5)) {
                            case 0 -> CraftInput.returned(key, amount);
                            case 1 -> CraftInput.finiteUse(key, amount, 3);
                            case 2 -> CraftInput.consumedReturning(key, amount, random.nextInt(8));
                            default -> CraftInput.of(key, amount);
                        });
                    }
                    var sides = new ArrayList<CraftOutput<Integer>>();
                    for (int slot = 0; slot < random.nextInt(4); slot++)
                        sides.add(CraftOutput.of(random.nextInt(8), quantities[random.nextInt(quantities.length)]));
                    var pattern = new CraftPattern<>(output, quantities[random.nextInt(quantities.length)],
                            inputs, sides, "shared source");
                    patterns.add(pattern); builder.pattern(pattern);
                    if (random.nextBoolean()) selected.computeIfAbsent(output, ignored -> new ArrayList<>()).add(pattern);
                }
            }
            var rootInputs = new ArrayList<CraftInput<Integer>>();
            for (int key = 0; key < 8; key++) rootInputs.add(CraftInput.of(key, 1));
            var graph = builder.pattern(100, 1, rootInputs).build();
            for (boolean compiled : List.of(false, true)) {
                var actual = suppressed(graph, selected, 100, compiled);
                var expected = oracle(patterns, compiled ? selected : null, graph);
                String label = "sample=" + sample + ", compiled=" + compiled;
                assertEquals(expected.size(), actual.size(), label);
                expected.forEach((pattern, keys) -> assertEquals(keys, actual.get(pattern), label));
            }
        }
    }

    @Test
    void aRefillRemovedByTheDagCannotSuppressItsFormerReturn() {
        var consumer = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1)), "consumer");
        var refill = new CraftPattern<>("A", 2, List.of(CraftInput.of("B", 1)), "refill");
        var graph = CraftGraph.<String>builder().pattern(consumer).pattern(refill).build();
        var selected = Map.of("T", List.of(consumer), "A", List.<CraftPattern<String>>of());
        assertEquals(Map.of(consumer, Set.of("B")), suppressed(graph, selected, "T", false));
        assertTrue(suppressed(graph, selected, "T", true).isEmpty());
    }

    @Test
    void aCutConsumerRetainsFeedbackMetadataWhileItsRefillSurvives() {
        var consumer = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1)), "consumer");
        var refill = new CraftPattern<>("A", 2, List.of(CraftInput.of("B", 1)), "refill");
        var graph = CraftGraph.<String>builder().pattern(consumer).pattern(refill).build();
        var selected = Map.of("T", List.<CraftPattern<String>>of(), "A", List.of(refill));
        assertEquals(Map.of(consumer, Set.of("B")), suppressed(graph, selected, "T", true));
    }

    @Test
    void buildingAnInputIndexPropagatesExternalCancellation() {
        var graph = CraftGraph.<String>builder().pattern("T", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1))).pattern("A", 2, List.of(CraftInput.of("B", 1))).build();
        var exit = new PlanningExitException("cancel refill indexing");
        var context = new PlanningAttemptContext() {
            public long deadlineNanos() { return Long.MAX_VALUE; }
            public void report(PlanningDiagnosticSnapshot snapshot) {}
            public void checkpoint() {
                if (StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                        frame.getClassName().equals(PositiveFeedbackIndex.class.getName())
                                && frame.getMethodName().equals("feedbackRefills")))) throw exit;
            }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertSame(exit, assertThrows(PlanningExitException.class,
                    () -> suppressed(graph, Map.of(), "T", false)));
        }
    }

    @Test
    void ringGraphWithAlternateRefillRoutesMatchesPerRecipeSuppressedKeys() {
        var c1 = new CraftPattern<>("T1", 1, List.of(CraftInput.of("A", 2)),
                List.of(CraftOutput.of("B", 1), CraftOutput.of("D", 1)), "c1");
        var c2 = new CraftPattern<>("T2", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1), CraftOutput.of("E", 1)), "c2");
        var c3 = new CraftPattern<>("T3", 1, List.of(CraftInput.of("X", Sat.SAT / 2)),
                List.of(CraftOutput.of("Y", 1)), "c3");

        // Alternate refill routes for A (including duplicate-slot Sat.add aggregation and ring back-edges).
        var refillNonGainDup = new CraftPattern<>("A", 2,
                List.of(CraftInput.of("B", 1), CraftInput.of("B", 1)), "refill-non-gain-dup");
        var refillAltC2Only = new CraftPattern<>("A", 3, List.of(CraftInput.of("B", 2)), "refill-c2-only");
        var refillAltBoth = new CraftPattern<>("A", 3, List.of(CraftInput.of("B", 1)), "refill-both");
        var refillRingD = new CraftPattern<>("A", 5, List.of(CraftInput.of("D", 1)), "refill-d");
        var refillRingENonGain = new CraftPattern<>("A", 3, List.of(CraftInput.of("E", 3)), "refill-e");
        // Close a multi-node ring through T1 -> A -> B -> T1.
        var ringLink = new CraftPattern<>("B", 1, List.of(CraftInput.of("T1", 1)),
                List.of(CraftOutput.of("A", 1)), "ring-link");

        // Multi-candidate refill bucket for X: largest ratio saturates while smaller batch still gains.
        var refillXSat = new CraftPattern<>("X", Long.MAX_VALUE, List.of(CraftInput.of("Y", 4)), "refill-x-sat");
        var refillXSmallGain = new CraftPattern<>("X", Sat.SAT - 1, List.of(CraftInput.of("Y", 1)), "refill-x-small");
        var refillXNoGain = new CraftPattern<>("X", 1, List.of(CraftInput.of("Y", 2)), "refill-x-nogain");

        var root = new CraftPattern<>("ROOT", 1,
                List.of(CraftInput.of("T1", 1), CraftInput.of("T2", 1), CraftInput.of("T3", 1)), "root");
        var allPatterns = List.of(c1, c2, c3, refillNonGainDup, refillAltC2Only, refillAltBoth,
                refillRingD, refillRingENonGain, ringLink, refillXSat, refillXSmallGain, refillXNoGain, root);
        var builder = CraftGraph.<String>builder();
        allPatterns.forEach(builder::pattern);
        var graph = builder.build();

        // 1. Uncut graph: verify exact per-recipe suppressed byproduct sets.
        var uncut = suppressed(graph, Map.of(), "ROOT", false);
        assertEquals(Set.of("B", "D"), uncut.get(c1));
        assertEquals(Set.of("B"), uncut.get(c2));
        assertEquals(Set.of("Y"), uncut.get(c3));
        assertNull(uncut.get(ringLink));
        assertSuppressedEquals(oracle(allPatterns, null, graph), uncut, "uncut");

        // 2. Cut removes refillAltBoth & refillXSmallGain; alternate refillAltC2Only keeps C2's B suppressed,
        //    while C1 loses B (retaining D) and C3 loses Y because refillXSat saturates both sides.
        Map<String, List<CraftPattern<String>>> cut1 = Map.of(
                "ROOT", List.of(root),
                "T1", List.of(c1),
                "T2", List.of(c2),
                "T3", List.of(c3),
                "A", List.of(refillNonGainDup, refillAltC2Only, refillRingD, refillRingENonGain),
                "B", List.of(ringLink),
                "X", List.of(refillXSat, refillXNoGain));
        var afterCut1 = suppressed(graph, cut1, "ROOT", true);
        assertEquals(Set.of("D"), afterCut1.get(c1));
        assertEquals(Set.of("B"), afterCut1.get(c2));
        assertNull(afterCut1.get(c3));
        assertSuppressedEquals(oracle(allPatterns, cut1, graph), afterCut1, "cut1");

        // 3. Cut also removes refillAltC2Only; only C1 retains D.
        Map<String, List<CraftPattern<String>>> cut2 = Map.of(
                "ROOT", List.of(root),
                "T1", List.of(c1),
                "T2", List.of(c2),
                "T3", List.of(c3),
                "A", List.of(refillNonGainDup, refillRingD, refillRingENonGain),
                "B", List.of(ringLink),
                "X", List.of(refillXNoGain));
        var afterCut2 = suppressed(graph, cut2, "ROOT", true);
        assertEquals(Set.of("D"), afterCut2.get(c1));
        assertNull(afterCut2.get(c2));
        assertNull(afterCut2.get(c3));
        assertSuppressedEquals(oracle(allPatterns, cut2, graph), afterCut2, "cut2");
    }

    @Test
    void singleSlotFastPathAndReusedScratchBuffersMatchOracleAcrossCutAndUncutViews() {
        // 1x1 ordinary gain, 1x1 ordinary non-gain, 1x1 returned, 1x1 finite-use, 1x1 remainder.
        var oneGain = new CraftPattern<>("O1", 1, List.of(CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1)), "1x1-gain");
        var oneNoGain = new CraftPattern<>("O2", 1, List.of(CraftInput.of("A", 3)),
                List.of(CraftOutput.of("B", 1)), "1x1-nogain");
        var oneReturned = new CraftPattern<>("O3", 1, List.of(CraftInput.returned("A", 1)),
                List.of(CraftOutput.of("B", 1)), "1x1-returned");
        var oneFinite = new CraftPattern<>("O4", 1, List.of(CraftInput.finiteUse("A", 1, 5)),
                List.of(CraftOutput.of("B", 1)), "1x1-finite");
        var oneRemainder = new CraftPattern<>("O5", 1, List.of(CraftInput.consumedReturning("A", 1, "C")),
                List.of(CraftOutput.of("B", 1)), "1x1-remainder");

        // Multi-slot recipes in decreasing/varying slot counts to detect any stale scratch reuse.
        var fourByFour = new CraftPattern<>("M4", 1,
                List.of(CraftInput.of("A", 1), CraftInput.of("X", 2),
                        CraftInput.returned("Z", 1), CraftInput.consumedReturning("W", 1, "C")),
                List.of(CraftOutput.of("B", 1), CraftOutput.of("Y", 1),
                        CraftOutput.of("Y", 1), CraftOutput.of("U", 1)), "4x4");
        var twoByOneDup = new CraftPattern<>("M2", 1,
                List.of(CraftInput.of("A", 1), CraftInput.of("A", 1)),
                List.of(CraftOutput.of("B", 1)), "2x1-dup");
        var dupSat = new CraftPattern<>("MS", 1,
                List.of(CraftInput.of("S", Sat.SAT - 2), CraftInput.of("S", 5)),
                List.of(CraftOutput.of("SB", Sat.SAT - 1), CraftOutput.of("SB", 10)), "sat-dup");
        var wideBp = new CraftPattern<>("MW", 1,
                List.of(CraftInput.of("A", 1), CraftInput.of("X", 1)),
                List.of(CraftOutput.of("B", 1), CraftOutput.of("Y", 1),
                        CraftOutput.of("P1", 1), CraftOutput.of("P2", 1), CraftOutput.of("P3", 1)), "2x5");
        // No ordinary inputs at all after filtering.
        var onlySpecial = new CraftPattern<>("M0", 1,
                List.of(CraftInput.returned("A", 1), CraftInput.consumedReturning("X", 1, "C")),
                List.of(CraftOutput.of("B", 2), CraftOutput.of("Y", 2)), "0-ord");

        var refillA = new CraftPattern<>("A", 2, List.of(CraftInput.of("B", 1)), "refillA");
        var refillX = new CraftPattern<>("X", 3, List.of(CraftInput.of("Y", 2)), "refillX");
        var refillS = new CraftPattern<>("S", Sat.SAT, List.of(CraftInput.of("SB", 1)), "refillS");

        var root = new CraftPattern<>("ROOT", 1, List.of(
                CraftInput.of("M4", 1), CraftInput.of("O1", 1), CraftInput.of("O2", 1),
                CraftInput.of("O3", 1), CraftInput.of("O4", 1), CraftInput.of("O5", 1),
                CraftInput.of("M2", 1), CraftInput.of("MS", 1), CraftInput.of("MW", 1),
                CraftInput.of("M0", 1)), "root");

        var allPatterns = List.of(oneGain, oneNoGain, oneReturned, oneFinite, oneRemainder,
                fourByFour, twoByOneDup, dupSat, wideBp, onlySpecial,
                refillA, refillX, refillS, root);
        var builder = CraftGraph.<String>builder();
        allPatterns.forEach(builder::pattern);
        var graph = builder.build();

        var uncut = suppressed(graph, Map.of(), "ROOT", false);
        assertEquals(Set.of("B"), uncut.get(oneGain));
        assertNull(uncut.get(oneNoGain));
        assertNull(uncut.get(oneReturned));
        assertNull(uncut.get(oneFinite));
        assertNull(uncut.get(oneRemainder));
        assertNull(uncut.get(onlySpecial));
        // twoByOneDup consumes A=2, returns B=1, refillA produces A=2 from B=1 -> equal, no strict gain!
        assertNull(uncut.get(twoByOneDup));
        assertEquals(Set.of("B", "Y"), uncut.get(fourByFour));
        assertEquals(Set.of("B", "Y"), uncut.get(wideBp));
        assertSuppressedEquals(oracle(allPatterns, null, graph), uncut, "uncut-fast-and-scratch");

        // Cut removes refillA while retaining refillX and refillS.
        Map<String, List<CraftPattern<String>>> cut = Map.ofEntries(
                Map.entry("ROOT", List.of(root)),
                Map.entry("O1", List.of(oneGain)),
                Map.entry("O2", List.of(oneNoGain)),
                Map.entry("O3", List.of(oneReturned)),
                Map.entry("O4", List.of(oneFinite)),
                Map.entry("O5", List.of(oneRemainder)),
                Map.entry("M4", List.of(fourByFour)),
                Map.entry("M2", List.of(twoByOneDup)),
                Map.entry("MS", List.of(dupSat)),
                Map.entry("MW", List.of(wideBp)),
                Map.entry("M0", List.of(onlySpecial)),
                Map.entry("X", List.of(refillX)),
                Map.entry("S", List.of(refillS)));
        var afterCut = suppressed(graph, cut, "ROOT", true);
        assertNull(afterCut.get(oneGain));
        assertEquals(Set.of("Y"), afterCut.get(fourByFour));
        assertEquals(Set.of("Y"), afterCut.get(wideBp));
        assertSuppressedEquals(oracle(allPatterns, cut, graph), afterCut, "cut-fast-and-scratch");
    }

    @Test
    void wideRecipesAboveEightSlotsReuseScratchTablesWithoutStaleEntries() {
        var c1Inputs = new ArrayList<CraftInput<String>>();
        var c1Sides = new ArrayList<CraftOutput<String>>();
        var c2Inputs = new ArrayList<CraftInput<String>>();
        var c2Sides = new ArrayList<CraftOutput<String>>();
        var extraRefills = new ArrayList<CraftPattern<String>>();
        for (int i = 0; i < 11; i++) {
            c1Inputs.add(CraftInput.of("I" + i, 2));
            c1Sides.add(CraftOutput.of("B" + i, 1));
            c2Inputs.add(CraftInput.of("J" + i, 3));
            c2Sides.add(CraftOutput.of("C" + i, 1));
        }
        // Duplicate slots to exercise KeyLongTable.merge saturation and accumulation.
        c1Inputs.add(CraftInput.of("I0", 1));
        c1Sides.add(CraftOutput.of("B0", 1));
        c2Sides.add(CraftOutput.of("C2", 2));

        // Refills with >8 inputs to exercise refillTable() reuse across multiple output buckets.
        var refillI0Inputs = new ArrayList<CraftInput<String>>();
        var refillJ2Inputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 10; i++) {
            refillI0Inputs.add(CraftInput.of("PAD_A" + i, 1));
            refillJ2Inputs.add(CraftInput.of("PAD_B" + i, 1));
        }
        refillI0Inputs.add(CraftInput.of("B0", 1)); // B0=2 vs I0=3, out=2 -> recovered 4 > 3 (gain!)
        refillI0Inputs.add(CraftInput.of("B1", 1)); // B1=1 vs I0=3, out=2 -> recovered 2 <= 3 (no gain)
        refillJ2Inputs.add(CraftInput.of("C2", 2)); // C2=3 vs J2=3, out=3 -> recovered 9 > 6 (gain!)
        var refillI0 = new CraftPattern<>("I0", 2, refillI0Inputs, "refill-i0");
        var refillJ2 = new CraftPattern<>("J2", 3, refillJ2Inputs, "refill-j2");
        extraRefills.add(refillI0);
        extraRefills.add(refillJ2);

        var c1 = new CraftPattern<>("OUT1", 1, c1Inputs, c1Sides, "wide-c1");
        var c2 = new CraftPattern<>("OUT2", 1, c2Inputs, c2Sides, "wide-c2");
        var root = new CraftPattern<>("ROOT", 1,
                List.of(CraftInput.of("OUT1", 1), CraftInput.of("OUT2", 1)), "root");

        var allPatterns = new ArrayList<CraftPattern<String>>();
        allPatterns.addAll(List.of(c1, c2, root));
        allPatterns.addAll(extraRefills);
        var builder = CraftGraph.<String>builder();
        allPatterns.forEach(builder::pattern);
        var graph = builder.build();

        var uncut = suppressed(graph, Map.of(), "ROOT", false);
        assertEquals(Set.of("B0"), uncut.get(c1));
        assertEquals(Set.of("C2"), uncut.get(c2));
        assertSuppressedEquals(oracle(allPatterns, null, graph), uncut, "wide-uncut");

        Map<String, List<CraftPattern<String>>> cut = Map.of(
                "ROOT", List.of(root),
                "OUT1", List.of(c1),
                "OUT2", List.of(c2),
                "J2", List.of(refillJ2));
        var afterCut = suppressed(graph, cut, "ROOT", true);
        assertNull(afterCut.get(c1));
        assertEquals(Set.of("C2"), afterCut.get(c2));
        assertSuppressedEquals(oracle(allPatterns, cut, graph), afterCut, "wide-cut");
    }

    private static <K> void assertSuppressedEquals(Map<CraftPattern<K>, Set<K>> expected,
            Map<CraftPattern<K>, Set<K>> actual, String label) {
        assertEquals(expected.size(), actual.size(), label);
        expected.forEach((pattern, keys) -> assertEquals(keys, actual.get(pattern), label));
    }

    private static final BigInteger CAP = BigInteger.valueOf(Sat.SAT);

    private static <K> Map<CraftPattern<K>, Set<K>> oracle(List<CraftPattern<K>> consumers,
            Map<K, List<CraftPattern<K>>> selected, CraftGraph<K> graph) {
        var expected = new IdentityHashMap<CraftPattern<K>, Set<K>>();
        for (var consumer : consumers) {
            Map<K, BigInteger> inputs = new LinkedHashMap<>(), sides = new LinkedHashMap<>();
            for (var input : consumer.inputs()) if (!input.returned() && input.remainder() == null)
                inputs.merge(input.key(), BigInteger.valueOf(input.amount()), (a, b) -> a.add(b).min(CAP));
            for (var side : consumer.byproducts())
                sides.merge(side.key(), BigInteger.valueOf(side.amount()), (a, b) -> a.add(b).min(CAP));
            for (var input : inputs.entrySet()) for (var side : sides.entrySet()) {
                var refills = selected == null ? graph.patternsFor(input.getKey())
                        : selected.getOrDefault(input.getKey(), List.of());
                for (var refill : refills) {
                    BigInteger amount = refill.inputs().stream()
                            .filter(i -> !i.returned() && i.remainder() == null && i.key().equals(side.getKey()))
                            .map(i -> BigInteger.valueOf(i.amount())).reduce(BigInteger.ZERO, BigInteger::add).min(CAP);
                    if (amount.signum() <= 0) continue;
                    BigInteger gcd = side.getValue().gcd(amount);
                    BigInteger consumed = input.getValue().multiply(amount.divide(gcd)).min(CAP);
                    BigInteger recovered = BigInteger.valueOf(refill.outputAmount())
                            .multiply(side.getValue().divide(gcd)).min(CAP);
                    if (recovered.compareTo(consumed) > 0)
                        expected.computeIfAbsent(consumer, ignored -> new LinkedHashSet<>()).add(side.getKey());
                }
            }
        }
        return expected;
    }

    private static <K> Map<CraftPattern<K>, Set<K>> suppressed(CraftGraph<K> graph,
            Map<K, List<CraftPattern<K>>> selected, K target, boolean compiled) {
        var raw = new IdentityHashMap<CraftPattern<K>, Set<K>>();
        PositiveFeedbackIndex.scan(graph, target, raw);
        if (!compiled) return raw;
        var result = new IdentityHashMap<CraftPattern<K>, Set<K>>();
        PositiveFeedbackIndex.recheck(selected, raw, result);
        return result;
    }
}
