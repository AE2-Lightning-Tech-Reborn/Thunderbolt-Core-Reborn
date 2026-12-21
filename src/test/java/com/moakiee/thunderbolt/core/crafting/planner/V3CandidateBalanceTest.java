package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class V3CandidateBalanceTest {
    @Test
    void variableDemandReleasesTheLastBatchAnchorAndKeepsAnIntegerWitness() {
        var route = new CraftPattern<>("X", 3, List.of(of("ore", 2)), null);
        for (int stock = 1; stock <= 20; stock++) {
            var graph = CraftGraph.<String>builder().stock("ore", stock).pattern(route).build();
            var batch = V3CandidateBalance.partialSupply(graph::ordinaryStock, List.of(route), "X", 1_000_000,
                    new CraftPlannerV3.Budget(8_192),
                    (counts, amount) -> CraftPlannerV3.replay(graph, counts, "X", amount));
            if (stock < 2) {
                assertNull(batch);
                continue;
            }
            assertNotNull(batch, "stock=" + stock);
            assertFalse(batch.maximum());
            assertEquals(3L * (stock / 2), batch.amount());
            assertEquals(Map.of(route, (long) (stock / 2)), batch.plan().firings());
            assertEquals(Map.of("ore", 2L * (stock / 2)), batch.plan().usedStock());
        }
    }

    @Test
    void reducedDemandsStillRequireAnExactVerifierAndAnIndependentBudget() {
        var route = new CraftPattern<>("X", 1, List.of(of("ore", 1)), null);
        var graph = CraftGraph.<String>builder().stock("ore", 10).pattern(route).build();
        var rejected = new AtomicInteger();
        assertNull(V3CandidateBalance.partialSupply(graph::ordinaryStock, List.of(route), "X", 1_000,
                new CraftPlannerV3.Budget(8_192), (counts, amount) -> {
                    assertTrue(amount > 0 && amount <= 10);
                    rejected.incrementAndGet();
                    return null;
                }));
        assertTrue(rejected.get() > 0);
        var tiny = new CraftPlannerV3.Budget(1);
        assertNull(V3CandidateBalance.partialSupply(graph::ordinaryStock, List.of(route), "X", 1_000,
                tiny, (counts, amount) -> fail("budget exhausted")));
        assertTrue(tiny.refused);
    }

    @Test
    void sparseSubstitutionsLeaveWorkForExactVerificationOnLongChains() {
        var builder = CraftGraph.<Integer>builder().stock(128, 1_000_000);
        var patterns = new ArrayList<CraftPattern<Integer>>();
        for (int k = 0; k < 128; k++) {
            var route = new CraftPattern<>(k, 1, List.of(of(k + 1, 1)), k);
            patterns.add(route);
            builder.pattern(route);
        }
        var graph = builder.build();
        var budget = new CraftPlannerV3.Budget(12_000);
        var plan = V3CandidateBalance.tryPlan(graph, patterns, 0, 1_000_000, List.of(), budget,
                counts -> CraftPlannerV3.replay(graph, counts, 0, 1_000_000));
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertEquals(128_000_000L, plan.executionCount().longValueExact());
        assertTrue(budget.remaining() > 0);
    }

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
            var patterns = new ArrayList<CraftPattern<String>>();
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
            checkCounts(patterns, possible, goal, r, s, sample, plan);
            for (boolean mixed : List.of(false, true)) {
                var projected = V3CandidateBalance.allocateBatches(graph, patterns, "target", goal,
                        new CraftPlannerV3.Budget(262_144), mixed);
                checkCounts(patterns, possible, goal, r, s, sample, projected);
            }
            int exact = goal;
            while (exact > 0 && !enumerate(patterns, new long[4], 0, exact, r, s)) exact--;
            var partial = V3CandidateBalance.partialSupply(graph::ordinaryStock, patterns, "target", goal,
                    new CraftPlannerV3.Budget(65_536),
                    (counts, amount) -> MaterialDagReplay.tryPlan(graph, counts, "target", amount));
            assertEquals(exact, partial == null ? 0 : partial.amount(), "sample=" + sample);
            checkCounts(patterns, exact > 0, exact, r, s, sample, partial == null ? null : partial.plan());
            if (partial != null) assertFalse(partial.maximum());
        }
    }

    private static void checkCounts(List<CraftPattern<String>> patterns, boolean possible, int goal,
            int r, int s, int sample, CraftPlan<String> plan) {
        assertEquals(possible, plan != null, "sample=" + sample);
        if (plan == null) return;
        assertEquals((long) goal, plan.firings().get(patterns.getFirst()));
        long[] counts = new long[4];
        for (int i = 0; i < counts.length; i++) counts[i] = plan.firings().getOrDefault(patterns.get(i + 1), 0L);
        assertTrue(allowed(patterns, counts, goal, r, s), "sample=" + sample);
    }

    @Test
    void soleProducerCanRoundTheLastBatchButCannotRunJustForTheSideOutput() {
        var part = new CraftPattern<>("part", 3, List.of(of("raw", 1)), List.of(CraftOutput.of("side", 1)), null);
        for (int need : List.of(3, 4)) {
            var finish = new CraftPattern<>("X", 1, List.of(of("part", need), of("side", 2)), null);
            var graph = CraftGraph.<String>builder().stock("raw", 2).pattern(finish).pattern(part).build();
            for (boolean mixed : List.of(false, true)) {
                var plan = V3CandidateBalance.allocateBatches(graph, List.of(finish, part), "X", 1,
                        new CraftPlannerV3.Budget(4096), mixed);
                if (need == 3) assertNull(plan);
                else {
                    assertNotNull(plan);
                    assertEquals(Map.of(part, 2L, finish, 1L), plan.firings());
                    assertEquals(Map.of("raw", 2L), plan.usedStock());
                }
            }
        }
    }

    @Test
    void unrelatedChainRowsStaySharedWhileFortyIndependentBatchesRoundUp() {
        // Copying a whole tableau per split would hit the live cell bound well before depth 40.
        var builder = CraftGraph.<Integer>builder().stock(276, 1).stock(277, 40);
        var routes = new ArrayList<CraftPattern<Integer>>();
        var inputs = new ArrayList<CraftInput<Integer>>();
        for (int k = 1; k <= 40; k++) {
            inputs.add(of(k, 1));
            routes.add(new CraftPattern<>(k, 2, List.of(of(277, 1)), k));
        }
        inputs.add(of(41, 1));
        for (int k = 41; k < 276; k++) routes.add(new CraftPattern<>(k, 1, List.of(of(k + 1, 1)), k));
        routes.addFirst(new CraftPattern<>(0, 1, inputs, 0));
        routes.forEach(builder::pattern);
        var graph = builder.build();
        var insufficient = new CraftPlannerV3.Budget(10_000);
        assertNull(V3CandidateBalance.allocateBatches(graph, routes, 0, 1, insufficient, false));
        assertTrue(insufficient.refused);
        var budget = new CraftPlannerV3.Budget(262_144);
        var plan = V3CandidateBalance.allocateBatches(graph, routes, 0, 1, budget, false);
        assertNotNull(plan);
        assertEquals(routes.size(), plan.firings().size());
        assertEquals(Map.of(276, 1L, 277, 40L), plan.usedStock());
        assertEquals(276, plan.executionCount().intValueExact());
        assertTrue(budget.remaining() > 0 && !budget.refused);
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
        assertNull(V3CandidateBalance.tryPlan(graph.withAdditionalStock(Map.of("raw", 1L << 51)),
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
