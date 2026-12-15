package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WeightedSingleLeafBatchOptimizerTest {

    @Test void randomizedWeightedSingleLeafMatchesIndependentExactDp() {
        Random rng = new Random(20261201L);
        for (int trial = 0; trial < 40; trial++) {
            int routeCount = 4 + rng.nextInt(45);
            int demand = 40 + rng.nextInt(320);
            var batchSet = new LinkedHashSet<Integer>();
            batchSet.add(1);
            while (batchSet.size() < routeCount) {
                batchSet.add(2 + rng.nextInt(Math.min(180, demand + 40)));
            }
            var batches = new ArrayList<>(batchSet);
            Collections.shuffle(batches, rng);
            int[] sizes = new int[batches.size()];
            int[] costs = new int[batches.size()];
            for (int i = 0; i < batches.size(); i++) {
                sizes[i] = batches.get(i);
                costs[i] = Math.max(1, sizes[i] / 5 + rng.nextInt(15));
            }

            for (int rawStock : new int[] {demand, demand + 17, demand * 2}) {
                var builder = CraftGraph.<String>builder().stock("raw", rawStock);
                for (int i = 0; i < sizes.length; i++) {
                    builder.pattern(CraftPattern.weighted("T", sizes[i],
                            List.of(CraftInput.of("raw", sizes[i])), List.of(), "r" + i, costs[i]));
                }
                CraftGraph<String> graph = builder.build();
                CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", demand);
                assertTrue(plan.feasible(), "trial " + trial + " raw=" + rawStock);
                assertNotNull(MaterialDagReplay.tryPlan(graph, plan.firings(), "T", demand));

                long[] dpOpt = exactDp(sizes, costs, demand, rawStock);
                assertNotNull(dpOpt);
                assertEquals(BigInteger.valueOf(dpOpt[0]), plan.executionCount(),
                        "cost mismatch on trial " + trial + " raw=" + rawStock);
                assertEquals(dpOpt[1], plan.usedStock().getOrDefault("raw", 0L),
                        "raw stock tie-break mismatch on trial " + trial + " raw=" + rawStock);
            }
        }
    }

    @Test void fallsBackToBoundedDpWhenShortestPathRepresentativeExceedsWindow() {
        // Base modulus M = 10 (cost 10, unit cost 1.0).
        // Route A: output 33 (rem 3), cost 34 -> delta = 34*10 - 33*10 = 10 (cheapest delta for rem 3!).
        // Route B: output 13 (rem 3), cost 15 -> delta = 15*10 - 13*10 = 20 (larger delta, smaller output).
        // Route C: output 1, cost 5 -> delta = 40.
        // For demand = 23 with tight rawStock = 23 (rem 3):
        //   Dijkstra representative for rem 3 is Route A with repOut = 33 > 23!
        //   Bounded DP must discover 1*B (13, cost 15) + 1*base (10, cost 10) = 23 at cost 25,
        //   beating 2*base + 3*C = 20 + 15 = 35!
        var base = CraftPattern.weighted("T", 10, List.of(CraftInput.of("raw", 10)), List.of(), "base", 10);
        var routeA = CraftPattern.weighted("T", 33, List.of(CraftInput.of("raw", 33)), List.of(), "A", 34);
        var routeB = CraftPattern.weighted("T", 13, List.of(CraftInput.of("raw", 13)), List.of(), "B", 15);
        var routeC = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "C", 5);
        // Also test rawStock = 40 (so routeA is <= rawStock and enters combRoutes? For demand=43, routeA < 43).
        // Let's craft demand = 43, rawStock = 43 with M = 10, A = 33 (cost 34, rem 3), D = 34 (cost 35, rem 4),
        // so rem 7 has Dijkstra repOut = 33 + 34 = 67 > 47!
        var routeD = CraftPattern.weighted("T", 34, List.of(CraftInput.of("raw", 34)), List.of(), "D", 35);
        var routeSmall7 = CraftPattern.weighted("T", 17, List.of(CraftInput.of("raw", 17)), List.of(), "S7", 20);
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .stock("raw", 47)
                .pattern(routeC)
                .pattern(routeA)
                .pattern(routeD)
                .pattern(routeSmall7)
                .pattern(routeB)
                .pattern(base)
                .build();
        CraftPlan<String> initial = new CraftPlan<>(true, true,
                Map.of(routeC, 47L), Map.of("raw", 47L), Map.of(), Map.of(),
                Map.of("T", 47L, "raw", 47L), 2, false);

        var res = WeightedSingleLeafBatchOptimizer.solve(graph, "T", 47, initial, w -> true);
        assertEquals(BatchOptimizationResult.Status.COMPLETE, res.status());
        // Optimal for 47 with rawStock=47: 3*base (30, cost 30) + 1*S7 (17, cost 20) = 47 at cost 50
        // (while 1*A + 1*D = 67 > 47, and 4*base + 7*C = 75).
        long[] dpOpt = exactDp(new int[] {10, 33, 34, 17, 13, 1}, new int[] {10, 34, 35, 20, 15, 5}, 47, 47);
        assertNotNull(dpOpt);
        assertEquals(BigInteger.valueOf(dpOpt[0]), res.plan().executionCount());
        assertNotNull(MaterialDagReplay.tryPlan(graph, res.plan().firings(), "T", 47));
    }

    @Test void singleOversizedBatchWithinBufferedStockBeatsCombinations() {
        var unit = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "u", 5);
        var mid = CraftPattern.weighted("T", 5, List.of(CraftInput.of("raw", 5)), List.of(), "m", 10);
        var mega = CraftPattern.weighted("T", 12, List.of(CraftInput.of("raw", 12)), List.of(), "mega", 3);
        // Tight stock (10): mega cannot fire -> 2 * mid = cost 20.
        CraftGraph<String> tight = CraftGraph.<String>builder()
                .stock("raw", 10).pattern(unit).pattern(mid).pattern(mega).build();
        CraftPlan<String> tightPlan = CraftPlannerV2.plan(tight, "T", 10);
        assertTrue(tightPlan.feasible());
        assertEquals(BigInteger.valueOf(20), tightPlan.executionCount());
        assertEquals(10L, tightPlan.usedStock().get("raw"));

        // Buffered stock (12): 1 * mega = cost 3 beats 2 * mid = cost 20!
        CraftGraph<String> buffered = CraftGraph.<String>builder()
                .stock("raw", 12).pattern(unit).pattern(mid).pattern(mega).build();
        CraftPlan<String> bufferedPlan = CraftPlannerV2.plan(buffered, "T", 10);
        assertTrue(bufferedPlan.feasible());
        assertEquals(BigInteger.valueOf(3), bufferedPlan.executionCount());
        assertEquals(Map.of(mega, 1L), bufferedPlan.firings());
        assertEquals(12L, bufferedPlan.usedStock().get("raw"));
    }

    @Test void largeWeightedPortfolioMatchesExactCombinationUnderTightStock() {
        // Mirrors stress-batch-frontier S3 structure: 66*57 + 3*86 + 1*73 = 4093.
        var unit = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "u1", 6);
        var b57 = CraftPattern.weighted("T", 57, List.of(CraftInput.of("raw", 57)), List.of(), "b57", 11);
        var b86 = CraftPattern.weighted("T", 86, List.of(CraftInput.of("raw", 86)), List.of(), "b86", 17);
        var b73 = CraftPattern.weighted("T", 73, List.of(CraftInput.of("raw", 73)), List.of(), "b73", 15);
        var builder = CraftGraph.<String>builder().stock("raw", 4093)
                .pattern(unit).pattern(b57).pattern(b86).pattern(b73);
        for (int s = 10; s <= 260; s++) {
            if (s == 57 || s == 86 || s == 73) continue;
            builder.pattern(CraftPattern.weighted("T", s, List.of(CraftInput.of("raw", s)),
                    List.of(), "d" + s, s));
        }
        CraftGraph<String> graph = builder.build();
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", 4093);
        assertTrue(plan.feasible());
        // 66*11 + 3*17 + 1*15 = 726 + 51 + 15 = 792
        assertEquals(BigInteger.valueOf(792), plan.executionCount());
        assertEquals(4093L, plan.usedStock().get("raw"));
        assertNotNull(MaterialDagReplay.tryPlan(graph, plan.firings(), "T", 4093));
    }

    @Test void budgetExhaustionFallsBackSafelyWithoutInvalidPlans() {
        var unit = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "u", 10);
        var b7 = CraftPattern.weighted("T", 7, List.of(CraftInput.of("raw", 7)), List.of(), "b7", 8);
        var b11 = CraftPattern.weighted("T", 11, List.of(CraftInput.of("raw", 11)), List.of(), "b11", 13);
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .stock("raw", 100).pattern(unit).pattern(b7).pattern(b11).build();
        CraftPlan<String> initial = new CraftPlan<>(true, true,
                Map.of(unit, 100L), Map.of("raw", 100L), Map.of(), Map.of(),
                Map.of("T", 100L, "raw", 100L), 2, false);

        for (int limit : new int[] {0, 1, 3, 10, 20}) {
            AtomicInteger rem = new AtomicInteger(limit);
            var res = WeightedSingleLeafBatchOptimizer.solve(graph, "T", 100, initial, w -> {
                if (w > rem.get()) return false;
                rem.addAndGet(-w);
                return true;
            });
            assertTrue(res.plan().feasible());
            assertTrue(res.plan().executionCount().compareTo(initial.executionCount()) <= 0);
            assertNotNull(MaterialDagReplay.tryPlan(graph, res.plan().firings(), "T", 100));
            if (limit <= 10) {
                assertEquals(BatchOptimizationResult.Status.EXHAUSTED, res.status());
            }
        }
    }

    @Test void rejectsNonOneToOneMultiLeafNonLeafByproductAndStatefulGraphs() {
        var unit = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "u", 5);
        var initial = new CraftPlan<>(true, true, Map.of(unit, 10L), Map.of("raw", 10L),
                Map.of(), Map.of(), Map.of("T", 10L, "raw", 10L), 2, false);

        // Non-1:1 ratio
        var nonRatio = CraftPattern.weighted("T", 4, List.of(CraftInput.of("raw", 5)), List.of(), "nr", 2);
        var g1 = CraftGraph.<String>builder().stock("raw", 20).pattern(unit).pattern(nonRatio).build();
        assertEquals(BatchOptimizationResult.Status.UNSUPPORTED,
                WeightedSingleLeafBatchOptimizer.solve(g1, "T", 10, initial, w -> true).status());

        // Second leaf resource
        var otherLeaf = CraftPattern.weighted("T", 4, List.of(CraftInput.of("raw2", 4)), List.of(), "ol", 2);
        var g2 = CraftGraph.<String>builder().stock("raw", 20).stock("raw2", 20)
                .pattern(unit).pattern(otherLeaf).build();
        assertEquals(BatchOptimizationResult.Status.UNSUPPORTED,
                WeightedSingleLeafBatchOptimizer.solve(g2, "T", 10, initial, w -> true).status());

        // Craftable (non-leaf) input
        var makeRaw = new CraftPattern<>("raw", 1, List.of(CraftInput.of("ore", 1)), "mr");
        var b4 = CraftPattern.weighted("T", 4, List.of(CraftInput.of("raw", 4)), List.of(), "b4", 2);
        var g3 = CraftGraph.<String>builder().stock("raw", 20).stock("ore", 20)
                .pattern(unit).pattern(b4).pattern(makeRaw).build();
        assertEquals(BatchOptimizationResult.Status.UNSUPPORTED,
                WeightedSingleLeafBatchOptimizer.solve(g3, "T", 10, initial, w -> true).status());

        // Byproduct route
        var withSide = CraftPattern.weighted("T", 4, List.of(CraftInput.of("raw", 4)),
                List.of(CraftOutput.of("side", 1)), "ws", 2);
        var g4 = CraftGraph.<String>builder().stock("raw", 20).pattern(unit).pattern(withSide).build();
        assertEquals(BatchOptimizationResult.Status.UNSUPPORTED,
                WeightedSingleLeafBatchOptimizer.solve(g4, "T", 10, initial, w -> true).status());
    }

    @Test void propagatesExternalCancellation() {
        var unit = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)), List.of(), "u", 5);
        var b7 = CraftPattern.weighted("T", 7, List.of(CraftInput.of("raw", 7)), List.of(), "b7", 8);
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .stock("raw", 100).pattern(unit).pattern(b7).build();
        CraftPlan<String> initial = new CraftPlan<>(true, true,
                Map.of(unit, 100L), Map.of("raw", 100L), Map.of(), Map.of(),
                Map.of("T", 100L, "raw", 100L), 2, false);
        PlanningAttemptContext expired = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return System.nanoTime() - 1L; }
            @Override public void checkpoint() { throw new PlanningExitException("cancelled"); }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try (var ignored = PlanningCancellation.bind(expired)) {
            assertThrows(PlanningExitException.class,
                    () -> WeightedSingleLeafBatchOptimizer.solve(graph, "T", 100, initial, w -> true));
        }
    }

    private static long[] exactDp(int[] sizes, int[] costs, int demand, int rawStock) {
        int maxSize = 0;
        for (int s : sizes) if (s <= rawStock) maxSize = Math.max(maxSize, s);
        int upper = Math.min(rawStock, demand + maxSize - 1);
        long inf = Long.MAX_VALUE / 4;
        long[] dp = new long[upper + 1];
        Arrays.fill(dp, inf);
        dp[0] = 0;
        for (int i = 0; i < sizes.length; i++) {
            int s = sizes[i], c = costs[i];
            if (s > upper) continue;
            for (int p = s; p <= upper; p++) {
                if (dp[p - s] + c < dp[p]) dp[p] = dp[p - s] + c;
            }
        }
        long bestCost = inf;
        int bestP = -1;
        for (int p = demand; p <= upper; p++) {
            if (dp[p] < bestCost) {
                bestCost = dp[p];
                bestP = p;
            }
        }
        return bestP < 0 ? null : new long[] {bestCost, bestP};
    }
}
