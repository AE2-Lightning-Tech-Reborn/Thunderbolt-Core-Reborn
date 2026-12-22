package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import com.moakiee.thunderbolt.core.crafting.planner.Java17Compat;
import static org.junit.jupiter.api.Assertions.*;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;

import java.math.BigInteger;
import java.util.*;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import com.moakiee.thunderbolt.api.crafting.*;

class FeedbackFiringVectorTest {
    @Test
    void repeatedLossyPrefixesChargeRefillsOnceAndKeepBothStarts() {
        var makeB = new CraftPattern<>("B", 1, List.of(CraftInput.of("A", 2)), null);
        var makeA = new CraftPattern<>("A", 1, List.of(CraftInput.of("B", 1)), null);
        for (long n : List.of(1L, 2L, 7L, 1_000_000_000_000L)) {
            var schedules = ConservativeFeedbackAnalysis.fixedCountSchedules(Set.of("A", "B"),
                    List.of(makeB, makeA), Map.of(makeB, n, makeA, n));
            assertEquals(2, schedules.size());
            assertEquals(Map.of("A", BigInteger.valueOf(n + 1)), schedules.get(0).required());
            // Starting from B, the scheduler refills B before introducing a second stock key.
            assertEquals(Map.of("B", BigInteger.valueOf(n / 2 + 1), "A", BigInteger.valueOf(n)),
                    com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(schedules).required());
        }
    }

    @Test
    void balancedAndLossyCyclesMatchEveryLegacyRotation() throws Exception {
        var random = new Random(20261024);
        for (int trial = 0; trial < 80; trial++) {
            int size = 2 + random.nextInt(9);
            var cycle = new ArrayList<ConservativeFeedbackAnalysis.Transition<Integer>>();
            for (int i = 0; i < size; i++) {
                long amount = 1 + random.nextInt(7);
                long input = amount * (trial % 2 == 0 && i == 0 ? 2 : 1);
                var pattern = new CraftPattern<Integer>((i + 1) % size, amount,
                        List.of(CraftInput.of(i, input)), null);
                cycle.add(new ConservativeFeedbackAnalysis.Transition<>(pattern, i, input, (i + 1) % size, amount));
            }
            var expected = new LinkedHashSet<Map<CraftPattern<Integer>, Long>>();
            var single = method("primitiveFiringVector");
            for (int start = 0; start < size; start++) {
                var rotated = new ArrayList<>(cycle);
                Collections.rotate(rotated, -start);
                @SuppressWarnings("unchecked") var vector = (Map<CraftPattern<Integer>, Long>) single.invoke(null, rotated);
                if (vector != null) expected.add(vector);
            }
            @SuppressWarnings("unchecked") var result = (List<ConservativeFeedbackAnalysis.RoundVector<Integer>>)
                    method("primitiveFiringVectors").invoke(null, cycle);
            assertEquals(expected, new LinkedHashSet<>(result.stream().map(ConservativeFeedbackAnalysis.RoundVector::firings).toList()));
        }
    }

    @Test
    void balancedThousandStateCycleUsesLinearCheckpoints() throws Exception {
        var cycle = new ArrayList<ConservativeFeedbackAnalysis.Transition<Integer>>();
        for (int i = 0; i < 1000; i++) {
            var pattern = new CraftPattern<Integer>((i + 1) % 1000, 1, List.of(CraftInput.of(i, 1)), null);
            cycle.add(new ConservativeFeedbackAnalysis.Transition<>(pattern, i, 1, (i + 1) % 1000, 1));
        }
        int[] checkpoints = {0};
        var context = new PlanningAttemptContext() {
            public long deadlineNanos() { return Long.MAX_VALUE; }
            public void checkpoint() { assertTrue(++checkpoints[0] < 10_000, "balanced cycle must not repeat each rotation"); }
            public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            var result = (List<?>) method("primitiveFiringVectors").invoke(null, cycle);
            assertEquals(1, result.size());
        }
        assertTrue(checkpoints[0] >= 1000);
    }

    @Test
    void largeCountsThatOverflowLongArithmeticFallBackToExactBigIntegerReplay() {
        long halfMax = Long.MAX_VALUE / 2L;
        var makeB = new CraftPattern<>("B", 3, List.of(CraftInput.of("A", 5)), null);
        var makeA = new CraftPattern<>("A", 3, List.of(CraftInput.of("B", 3)), null);
        var schedules = ConservativeFeedbackAnalysis.fixedCountSchedules(
                Set.of("A", "B"), List.of(makeB, makeA), Map.of(makeB, halfMax, makeA, halfMax));
        assertFalse(schedules.isEmpty());
        // Starting from A->B: each (makeB, makeA) round nets -2 A, needing 2*(halfMax-1) + 5 = 2*halfMax + 3 A.
        BigInteger expectedA = BigInteger.valueOf(halfMax).multiply(BigInteger.TWO).add(BigInteger.valueOf(3));
        assertEquals(Map.of("A", expectedA), schedules.get(0).required());

        // Single pattern whose repeated same-key input slots overflow signed 64-bit during compilation.
        var hugeIn = new CraftPattern<>("B", 1,
                List.of(CraftInput.of("A", halfMax), CraftInput.of("A", halfMax), CraftInput.of("A", 10)), null);
        var hugeBack = new CraftPattern<>("A", 1, List.of(CraftInput.of("B", 1)), null);
        var overflowCompiled = ConservativeFeedbackAnalysis.fixedCountSchedules(
                Set.of("A", "B"), List.of(hugeIn, hugeBack), Map.of(hugeIn, 2L, hugeBack, 1L));
        assertFalse(overflowCompiled.isEmpty());
        BigInteger oneIn = BigInteger.valueOf(halfMax).multiply(BigInteger.TWO).add(BigInteger.TEN);
        // 2 firings of hugeIn + 1 firing of hugeBack returns 1 A between them: 2*oneIn - 1.
        assertEquals(Map.of("A", oneIn.multiply(BigInteger.TWO).subtract(BigInteger.ONE)),
                overflowCompiled.get(0).required());
    }

    @Test
    void pooledCheckpointTableReusesCleanlyAcrossMultipleStartsAndGrowth() {
        // 5-state lossy cycle with large firing counts exercises pooled LongReplayScratch fast-forward
        // across all 5 starting rotations, while small counts exercise the zero-checkpoint fast path.
        int n = 5;
        var states = new LinkedHashSet<String>();
        var patterns = new ArrayList<CraftPattern<String>>();
        for (int i = 0; i < n; i++) states.add("S" + i);
        for (int i = 0; i < n; i++) {
            long inAmt = (i == 0) ? 3 : 2;
            patterns.add(new CraftPattern<>("S" + ((i + 1) % n), 2,
                    List.of(CraftInput.of("S" + i, inAmt)), null));
        }
        Map<CraftPattern<String>, Long> smallFirings = new LinkedHashMap<>();
        Map<CraftPattern<String>, Long> largeFirings = new LinkedHashMap<>();
        for (var p : patterns) {
            smallFirings.put(p, 5L);
            largeFirings.put(p, 50_000L);
        }
        var smallSchedules = ConservativeFeedbackAnalysis.fixedCountSchedules(states, patterns, smallFirings);
        var largeSchedules = ConservativeFeedbackAnalysis.fixedCountSchedules(states, patterns, largeFirings);
        assertEquals(n, smallSchedules.size());
        assertEquals(n, largeSchedules.size());
        // Starting from S0->S1: each full round consumes 3 S0 and produces 2 S0 (net -1 S0), so k rounds need k + 2 S0.
        assertEquals(Map.of("S0", BigInteger.valueOf(7L)), smallSchedules.get(0).required());
        assertEquals(Map.of("S0", BigInteger.valueOf(50_002L)), largeSchedules.get(0).required());
    }

    private static Method method(String name) throws Exception {
        var method = ConservativeFeedbackAnalysis.class.getDeclaredMethod(name, List.class);
        method.setAccessible(true);
        return method;
    }
}
