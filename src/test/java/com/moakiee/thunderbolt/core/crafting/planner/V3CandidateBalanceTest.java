package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class V3CandidateBalanceTest {
    @Test
    void exactVerifierRejectionStillAllowsAnotherIntegerCandidate() {
        var unfunded = new CraftPattern<>("target", 2, List.of(of("target", 1)), null);
        var safe = CraftPattern.weighted("target", 1, List.of(of("raw", 1)), List.of(), null, 3);
        var graph = CraftGraph.<String>builder().stock("raw", 1).pattern(unfunded).pattern(safe).build();
        var plan = V3CandidateBalance.tryPlan(graph, List.of(unfunded, safe), "target", 1, List.of(),
                new CraftPlannerV3.Budget(10_000),
                counts -> MaterialDagReplay.tryPlan(graph, counts, "target", 1));
        assertNotNull(plan);
        assertEquals(1L, plan.firings().get(safe));
        assertFalse(plan.firings().containsKey(unfunded));
    }

    @Test
    void sharedFeedAndLastBatchConstraintsMatchSmallIntegerEnumeration() {
        var random = new Random(20261217);
        for (int sample = 0; sample < 500; sample++) {
            int goal = 1 + random.nextInt(3);
            int r = random.nextInt(8), s = random.nextInt(8);
            var target = new CraftPattern<>("target", 1,
                    List.of(of("A", 1), of("B", 1), of("C", 1)), null);
            var patterns = new java.util.ArrayList<CraftPattern<String>>();
            patterns.add(target);
            for (int i = 0; i < 4; i++) patterns.add(CraftPattern.weighted(i < 2 ? "A" : "B",
                    1 + random.nextInt(3), List.of(of(i % 2 == 0 ? "R" : "S", 1 + random.nextInt(2))),
                    List.of(CraftOutput.of("C", 1 + random.nextInt(2))), null, 1 + random.nextInt(3)));
            var builder = CraftGraph.<String>builder().stock("R", r).stock("S", s);
            patterns.forEach(builder::pattern);
            var graph = builder.build();
            boolean possible = enumerate(patterns, new long[4], 0, goal, r, s);
            var budget = new CraftPlannerV3.Budget(262_144);
            var plan = V3CandidateBalance.tryPlan(graph, patterns, "target", goal, List.of(), budget,
                    counts -> MaterialDagReplay.tryPlan(graph, counts, "target", goal));
            assertEquals(possible, plan != null, "sample=" + sample + " work=" + budget.used);
            if (plan != null) {
                assertEquals((long) goal, plan.firings().get(target));
                long[] counts = new long[4];
                for (int i = 0; i < counts.length; i++) counts[i] = plan.firings().getOrDefault(patterns.get(i + 1), 0L);
                assertTrue(allowed(patterns, counts, goal, r, s));
            }
        }
    }

    // Each supplier's primary is demanded only by the final assembly. Positive counts
    // cannot exceed goal, including a supplier with a larger final-batch yield.
    private static boolean enumerate(List<CraftPattern<String>> patterns, long[] counts, int index,
            int goal, int r, int s) {
        if (index == counts.length) return allowed(patterns, counts, goal, r, s);
        for (int n = 0; n <= goal; n++) {
            counts[index] = n;
            if (enumerate(patterns, counts, index + 1, goal, r, s)) return true;
        }
        return false;
    }

    private static boolean allowed(List<CraftPattern<String>> patterns, long[] counts, int goal, int r, int s) {
        long a = 0, b = 0, c = 0, primaryA = 0, primaryB = 0;
        long usedR = 0, usedS = 0;
        for (int i = 0; i < counts.length; i++) {
            long n = counts[i];
            var p = patterns.get(i + 1);
            long made = p.outputAmount() * n;
            long minimum = n == 0 ? 0 : (n - 1) * p.outputAmount() + 1;
            if (i < 2) { a += made; primaryA += minimum; }
            else { b += made; primaryB += minimum; }
            c += p.byproducts().getFirst().amount() * n;
            if (i % 2 == 0) usedR += p.inputs().getFirst().amount() * n;
            else usedS += p.inputs().getFirst().amount() * n;
        }
        return a >= goal && b >= goal && c >= goal && primaryA <= goal && primaryB <= goal
                && usedR <= r && usedS <= s;
    }

    @Test
    void macroQuotaCannotSpendOneReservedSeedTwice() {
        var macro = new CraftPattern<>("target", 1, List.of(of("raw", 1)), null);
        var graph = CraftGraph.<String>builder().stock("raw", 2).pattern(macro).build();
        assertNull(V3CandidateBalance.tryPlan(graph, List.of(macro), "target", 2, List.of(List.of(macro)),
                new CraftPlannerV3.Budget(10_000),
                counts -> MaterialDagReplay.tryPlan(graph, counts, "target", 2)));
    }

    @Test
    void exhaustedBudgetAndOutOfRangeNumbersNeverAuthorizeACandidate() {
        var route = new CraftPattern<>("target", 1, List.of(of("raw", 1)), null);
        var graph = CraftGraph.<String>builder().stock("raw", 1).pattern(route).build();
        var calls = new AtomicInteger();
        var budget = new CraftPlannerV3.Budget(1);
        assertNull(V3CandidateBalance.tryPlan(graph, List.of(route), "target", 1, List.of(), budget,
                counts -> { calls.incrementAndGet(); return null; }));
        assertTrue(budget.refused);
        assertTrue(budget.used <= 1);
        assertNull(V3CandidateBalance.tryPlan(graph.withAdditionalStock(java.util.Map.of("raw", 1L << 51)),
                List.of(route), "target", 1, List.of(), new CraftPlannerV3.Budget(10_000),
                counts -> { calls.incrementAndGet(); return null; }));
        assertEquals(0, calls.get());
    }

    @Test
    void interruptionEscapesCandidateSearch() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> V3CandidateBalance.tryPlan(
                    CraftGraph.<String>builder().build(), List.of(), "target", 1, List.of(),
                    new CraftPlannerV3.Budget(10_000), counts -> null));
        } finally {
            Thread.interrupted();
        }
    }
}
