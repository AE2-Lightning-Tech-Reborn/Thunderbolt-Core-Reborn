package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

class V3BulkMixTest {
    @Test
    void millionsWithSurplusStockDuplicateSlotsAndAOneItemRemainder() {
        var six = CraftPattern.weighted("X", 6, List.of(of("A", 2), of("B", 1)), List.of(), "six", 5);
        var four = CraftPattern.weighted("X", 4, List.of(of("A", 1), of("B", 1), of("B", 1)), List.of(), "four", 3);
        var single = new CraftPattern<>("X", 1, List.of(of("A", 1)), "single");
        var graph = CraftGraph.<String>builder().pattern(six).pattern(four).pattern(single)
                .stock("X", 7).stock("A", 3_000_003).stock("B", 3_000_001).build();

        // Every firing costs at least (7 * produced X - 2 * consumed B) / 8.
        // One million of each large batch and one single attains the rounded bound.
        var result = CraftPlannerV3.solve(graph, "X", 10_000_008);
        assertEquals(CraftPlannerV3.Path.BULK, result.path());
        var plan = result.planning().plan();
        assertEquals(BigInteger.valueOf(8_000_001), plan.executionCount());
        assertTrue(plan.feasible());
        assertTrue(result.searchWork() > 0);
        assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
        assertFalse(result.attempts().contains(CraftPlannerV3.Path.OPTIMIZED));
        assertFalse(result.attempts().contains(CraftPlannerV3.Path.FIXED));
    }

    @Test
    void oversizedPivotProductsNeedNotOverflowTheExactQuotient() {
        // A * 5,000,000,001 minus 9,000,000,000 * 6,000,000,000 fits only for the first stock.
        checkPivot(12_000_000_000L, true);
        checkPivot(14_000_000_000L, false);
    }

    private static void checkPivot(long stock, boolean fits) {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 5_000_000_001L, List.of(of("A", 3_000_000_000L), of("A", 3_000_000_000L)))
                .pattern("X", 1, List.of(of("B", 1))).stock("A", stock).build();
        var budget = new CraftPlannerV3.Budget(10_000);
        var result = V3MaterialSearch.compile(graph, "X").solve(9_000_000_000L, budget);
        if (fits) assertEquals(CraftPlannerV3.Path.BULK, result.path());
        else assertNotEquals(CraftPlannerV3.Path.BULK, result.path());
        assertFalse(budget.refused);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(Map.of(graph.patternsFor("X").get(0), 2L), result.plan().firings());
        assertEquals(Map.of("A", 12_000_000_000L), result.plan().usedStock());
    }

    @Test
    void saturatedSideOutputInvalidatesTheCheapestCandidate() {
        var costly = CraftPattern.weighted("X", 1, List.of(of("B", 1)), List.of(), "costly", 2);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("dust", Sat.SAT - 1)))
                .pattern(costly).stock("A", 3).stock("B", 2).build();
        var result = V3MaterialSearch.compile(graph, "X").solve(3, new CraftPlannerV3.Budget(10_000));
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertNotEquals(CraftPlannerV3.Path.BULK, result.path());
        assertEquals(Map.of("A", 1L, "B", 2L), result.plan().usedStock());
    }

    @Test
    void weightedMixesMatchIndependentEnumerationIncludingUnreachableGoals() {
        var random = new Random(0x4E0DBA7CL);
        int feasible = 0;
        for (int sample = 0; sample < 1_000; sample++) {
            int a = random.nextInt(11), b = random.nextInt(11), stored = random.nextInt(4);
            int goal = stored + 1 + random.nextInt(22);
            var recipes = new Recipe[2 + random.nextInt(4)];
            var builder = CraftGraph.<String>builder().stock("A", a).stock("B", b).stock("X", stored);
            for (int i = 0; i < recipes.length; i++) {
                int needA = random.nextInt(4);
                int needB = needA == 0 ? 1 + random.nextInt(3) : random.nextInt(4);
                var recipe = new Recipe(needA, needB, 1 + random.nextInt(6), 1 + random.nextInt(9));
                recipes[i] = recipe;
                var inputs = new ArrayList<CraftInput<String>>();
                for (int k = 0; k < needA; k++) inputs.add(of("A", 1));
                for (int k = 0; k < needB; k++) inputs.add(of("B", 1));
                builder.pattern(CraftPattern.weighted("X", recipe.output, inputs, List.of(), i, recipe.cost));
            }

            long minimum = enumerate(recipes, 0, a, b, goal - stored);
            var graph = builder.build();
            var search = V3MaterialSearch.compile(graph, "X");
            assertNotNull(search);
            var result = search.solve(goal, new CraftPlannerV3.Budget(131_072));
            String context = "sample " + sample;
            if (minimum == Long.MAX_VALUE) {
                assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status(), context);
                continue;
            }
            feasible++;
            assertEquals(CraftPlannerV3.Path.BULK, result.path(), context);
            var plan = result.plan();
            assertEquals(BigInteger.valueOf(minimum), plan.executionCount(), context);
            long usedA = 0, usedB = 0, produced = 0;
            for (int i = 0; i < recipes.length; i++) {
                long count = plan.firings().getOrDefault(graph.patternsFor("X").get(i), 0L);
                usedA += count * recipes[i].a;
                usedB += count * recipes[i].b;
                produced += count * recipes[i].output;
            }
            assertTrue(usedA <= a && usedB <= b && produced + stored >= goal, context);
            assertEquals(usedA, plan.usedStock().getOrDefault("A", 0L), context);
            assertEquals(usedB, plan.usedStock().getOrDefault("B", 0L), context);
            assertEquals(Math.max(0L, goal - produced), plan.usedStock().getOrDefault("X", 0L), context);
        }
        assertTrue(feasible > 0 && feasible < 1_000);
    }

    private static CraftPlan<String> joint(CraftGraph<String> graph, long amount) {
        return V3BulkMix.tryJoint(graph, "X", amount, PrimaryInputIndex.build(graph, "X"),
                new CraftPlannerV3.Budget(131_072));
    }

    @Test
    void freeBindingsCannotTurnBatchSurplusIntoExtraTagDemand() {
        var bind = CraftPattern.tagConversion("B", "T", "binding");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("T", 1), of("T", 1), of("B", 1)))
                .pattern(bind).pattern("B", 2, List.of(of("R", 1))).stock("R", 2).build();
        // Four B are made. Just two T are needed even though converting a third is free.
        var outcome = V3MaterialSearch.compile(graph, "X").solve(1, new CraftPlannerV3.Budget(8192));
        assertEquals(CraftPlannerV3.Path.BULK, outcome.path());
        assertEquals(2L, outcome.plan().firings().get(bind));
        assertEquals(Map.of("X", 1L, "T", 2L, "B", 3L, "R", 2L), outcome.plan().grossDemand());
        assertEquals(BigInteger.valueOf(3), outcome.plan().executionCount());
    }

    @Test
    void sharedBundlesMatchExhaustiveAssignmentWithDirectStockAndCoProducts() {
        var recipes = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("T", 1), of("A", 1), of("T", 1), of("U", 1)))
                .pattern(CraftPattern.tagConversion("A", 2, "T", null))
                .pattern(CraftPattern.tagConversion("B", "T", null))
                .pattern(CraftPattern.tagConversion("A", "U", null))
                .pattern(CraftPattern.tagConversion("B", 2, "U", null))
                .pattern("A", 2, List.of(of("R", 1)), List.of(CraftOutput.of("B", 1))).build();
        for (long a = 0; a <= 3; a++) {
            for (long b = 0; b <= 4; b++) {
                for (long r = 0; r <= 3; r++) {
                    for (long t = 0; t <= 1; t++) {
                        var stock = Map.of("A", a, "B", b, "R", r, "T", t);
                        var graph = recipes.withAdditionalStock(stock);
                        var session = new CraftPlannerV3.Session<String>();
                        for (int n : new int[]{2, 3, 1, 2}) {
                            long minimum = minimumBatches(n, a, b, r, t);
                            var result = CraftPlannerV3.solve(graph, "X", n, session);
                            var plan = result.planning().plan();
                            String context = "n=" + n + " stock=" + stock;
                            assertEquals(minimum <= r, plan.feasible(), context);
                            if (minimum > r) continue;
                            assertEquals(BigInteger.valueOf(n + minimum), plan.executionCount(), context);
                            assertEquals(minimum, plan.usedStock().getOrDefault("R", 0L), context);
                            assertEquals(2L * n, plan.grossDemand().get("T"), context);
                        }
                    }
                }
            }
        }
    }

    // Split each tag between its two members. One R yields two A and a B. The B
    // may cover a competing binding only while A demand justifies the whole batch.
    private static long minimumBatches(int n, long a, long b, long r, long t) {
        long best = r + 1;
        for (long bindings = 2L * n - t; bindings <= 2L * n; bindings++) {
            for (long ta = 0; ta <= bindings; ta++) {
                for (long ua = 0; ua <= n; ua++) {
                    long neededA = n + 2 * ta + ua;
                    long neededB = bindings - ta + 2 * (n - ua);
                    long batches = Math.max(0, Math.max(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(neededA - a, 2), neededB - b));
                    if (batches <= com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(neededA, 2)) best = Math.min(best, batches);
                }
            }
        }
        return best;
    }

    @Test
    void aCutoffKeepsAnExecutableCoProductMixWithoutClaimingMinimumCost() {
        var base = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("T", 2), of("U", 1), of("B", 1)))
                .pattern(CraftPattern.tagConversion("C", 3, "T", null))
                .pattern(CraftPattern.tagConversion("B", 2, "T", null))
                .pattern(CraftPattern.tagConversion("A", 3, "U", null))
                .pattern("A", 3, List.of(of("R", 1)), List.of(CraftOutput.of("B", 2)))
                .pattern("B", 3, List.of(of("S", 1)), List.of(CraftOutput.of("A", 1)))
                .pattern("C", 3, List.of(of("R", 1)), List.of(CraftOutput.of("A", 2)))
                .pattern("C", 3, List.of(of("R", 1)), List.of(CraftOutput.of("A", 1)))
                .stock("A", 2).stock("C", 2).stock("R", 4).stock("S", 1).build();
        // With three B, the first cut already closes the gap. Two X, one A batch
        // and one B batch suffice for both inventories, including all bindings.
        var easy = base.withAdditionalStock(Map.of("T", 1L, "B", 3L));
        var quick = V3BulkMix.tryJointResult(easy, "X", 2, PrimaryInputIndex.build(easy, "X"),
                new CraftPlannerV3.Budget(4096));
        assertNotNull(quick);
        assertTrue(quick.optimal());
        assertEquals(BigInteger.valueOf(4), quick.plan().executionCount());

        var graph = base.withAdditionalStock(Map.of("T", 2L, "B", 1L));
        var index = PrimaryInputIndex.build(graph, "X");
        var budget = new CraftPlannerV3.Budget(4096);
        var candidate = V3BulkMix.tryJointResult(graph, "X", 2, index, budget);
        assertNotNull(candidate);
        assertTrue(candidate.plan().feasible());
        // A different search order may close the gap inside this slice. A
        // still-suboptimal witness must never acquire an optimality flag.
        if (candidate.optimal()) assertEquals(BigInteger.valueOf(4), candidate.plan().executionCount());
        else assertTrue(candidate.plan().executionCount().compareTo(BigInteger.valueOf(5)) <= 0);
        if (!V3SearchScheduler.enabled()) {
            assertFalse(candidate.optimal());
            assertEquals(BigInteger.valueOf(5), candidate.plan().executionCount());
        }
        assertTrue(budget.used > 0 && budget.remaining() > 0);
        var complete = V3BulkMix.tryJointResult(graph, "X", 2, index, new CraftPlannerV3.Budget(131_072));
        assertNotNull(complete);
        assertTrue(complete.optimal());
        assertEquals(BigInteger.valueOf(4), complete.plan().executionCount());
    }

    @Test
    void sharedTagsAndDirectDemandCanUseTheSameCoProductInChangingRequests() {
        var joint = new CraftPattern<>("C", 1, List.of(of("S", 1)), List.of(CraftOutput.of("B", 2)), "joint");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("P", 1), of("T", 1), of("U", 1), of("V", 1), of("B", 1)))
                .pattern("P", 1, List.of(of("C", 1))).pattern("P", 1, List.of(of("D", 1)))
                .pattern(CraftPattern.tagConversion("B", "T", null))
                .pattern(CraftPattern.tagConversion("A", "T", null))
                .pattern(CraftPattern.tagConversion("A", "U", null))
                .pattern(CraftPattern.tagConversion("D", "U", null))
                .pattern(CraftPattern.tagConversion("D", "V", null))
                .pattern(CraftPattern.tagConversion("C", "V", null))
                .pattern("A", 1, List.of(of("S", 1))).pattern("A", 1, List.of(of("R", 1)))
                .pattern("B", 1, List.of(of("S", 1))).pattern("B", 1, List.of(of("R", 1)))
                .pattern(joint).pattern("C", 3, List.of(of("S", 1)))
                .pattern("D", 2, List.of(of("R", 1))).pattern("D", 1, List.of(of("R", 1)))
                .stock("R", 2).stock("S", 4).build();
        // 17 routes, including 6 virtual bindings. Each R supplies at most two members
        // and each S at most three. Four X would need 20 members but only 16 are available.
        var session = new CraftPlannerV3.Session<String>();
        var expected = CraftPlannerV3.Path.BULK;
        for (int n : new int[]{3, 4, 1, 3}) {
            var result = CraftPlannerV3.solve(graph, "X", n, session);
            assertEquals(n <= 3, result.planning().plan().feasible());
            assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
            if (n != 3) continue;
            var plan = result.planning().plan();
            assertEquals(expected, result.path());
            expected = CraftPlannerV3.Path.REUSED;
            assertEquals(Map.of("S", 4L, "R", 2L), plan.usedStock());
            assertEquals(3L, plan.firings().get(joint));
            assertEquals(BigInteger.valueOf(12), plan.executionCount());
        }
    }

    @Test
    void jointModelCombinesSameKeySideOutputsAndPreservesOrdinaryAdmission() {
        var duplicate = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("X", 1)))
                .stock("A", 1).build();
        assertNull(V3MaterialSearch.compile(duplicate, "X"));
        assertEquals(Map.of(duplicate.patternsFor("X").get(0), 1L), joint(duplicate, 2).firings());
        assertNull(joint(duplicate, 3));
        var indirect = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)), List.of(CraftOutput.of("X", 1)))
                .stock("B", 1).build();
        var candidate = joint(indirect, 2);
        assertNotNull(candidate);
        assertEquals(BigInteger.TWO, candidate.executionCount());
        assertEquals(Map.of("A", 1L, "X", 2L, "B", 1L), candidate.grossDemand());
    }

    @Test
    void jointModelSkipsByproductOnlyFiringsEvenWhenTheyWouldBeCheaper() {
        var costly = CraftPattern.weighted("C", 1, List.of(of("S", 1)), List.of(), "costly", 7);
        var graph = CraftGraph.<String>builder().pattern(costly)
                .pattern("X", 1, List.of(of("A", 3), of("C", 2)))
                .pattern("A", 3, List.of(of("R", 1)), List.of(CraftOutput.of("C", 1)))
                .stock("R", 2).build();
        // Two joint firings could cover both C, but would require at least four A of demand.
        assertNull(joint(graph, 1));
        var funded = graph.withAdditionalStock(Map.of("S", 1L));
        var candidate = joint(funded, 1);
        assertNotNull(candidate);
        assertEquals(BigInteger.valueOf(9), candidate.executionCount());
        assertEquals(1L, candidate.firings().get(costly));
        assertEquals(Map.of("R", 1L, "S", 1L), candidate.usedStock());
    }

    @Test
    void simultaneousTargetRoutesUnlockAValidCoProductMix() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("X", 2, List.of(of("C", 1)))
                .pattern("A", 2, List.of(of("R", 1)))
                .pattern("B", 2, List.of(of("R", 1)), List.of(CraftOutput.of("C", 2)))
                .stock("R", 2).build();
        // A C-only order supplies no primary demand for B, and R cannot cover four of A and B.
        var candidate = joint(graph, 4);
        assertNotNull(candidate);
        var targets = graph.patternsFor("X");
        // (2, 1) produces exactly four X. (1, 2) produces five with a single
        // last-batch surplus. Both need the same two raw items and five firings.
        long single = candidate.firings().getOrDefault(targets.get(0), 0L);
        long pair = candidate.firings().getOrDefault(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(targets), 0L);
        assertTrue(single == 2 && pair == 1 || single == 1 && pair == 2);
        assertEquals(Map.of("X", 4L, "A", single, "B", single, "C", pair, "R", 2L), candidate.grossDemand());
        assertEquals(Map.of("R", 2L), candidate.usedStock());
        assertEquals(BigInteger.valueOf(5), candidate.executionCount());
    }

    @Test
    void cyclicBalancesNeedRealSeedsAndMustSurviveEveryEnabledOrder() {
        var loop = new CraftPattern<>("A", 1, List.of(of("U", 1), of("R", 1)), List.of(CraftOutput.of("U", 1)), "loop");
        var graph = CraftGraph.<String>builder().pattern(loop).pattern("X", 1, List.of(of("A", 1)))
                .stock("R", 2).build();
        assertNull(joint(graph, 2));
        var seeded = graph.withAdditionalStock(Map.of("U", 1L));
        var plan = joint(seeded, 2);
        assertNotNull(plan);
        assertEquals(2L, plan.firings().get(loop));
        assertEquals(Map.of("U", 1L, "R", 2L), plan.usedStock());
        var race = CraftGraph.<String>builder().pattern(loop)
                .pattern("B", 1, List.of(of("U", 1)))
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .stock("R", 1).stock("U", 1).build();
        assertNull(joint(race, 1));
    }

    @Test
    void equallyPricedMillionBatchAlternativesReachTheRoundedLowerBound() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("C", 2)))
                .pattern("X", 3, List.of(of("A", 2), of("C", 2)))
                .pattern("X", 6, List.of(of("A", 2), of("C", 5)))
                .pattern("X", 6, List.of(of("C", 5)))
                .pattern("X", 6, List.of(of("A", 2), of("C", 2)))
                .stock("A", 42_000_000).stock("C", 107_000_000).build();
        var result = V3MaterialSearch.compile(graph, "X").solve(142_000_000, new CraftPlannerV3.Budget(131_072));
        assertEquals(CraftPlannerV3.Path.BULK, result.path());
        assertEquals(BigInteger.valueOf(23_666_667), result.plan().executionCount());
    }

    @Test
    void repeatedRegistrationsCannotSpendTheLastBatchAllowanceTwice() {
        var source = new Object();
        var joint = new CraftPattern<>("A", 3, List.of(of("R", 1)), List.of(CraftOutput.of("C", 1)), source);
        var other = new CraftPattern<>("A", 3, List.of(of("T", 1)), List.of(CraftOutput.of("C", 1)), source);
        var costly = CraftPattern.weighted("C", 1, List.of(of("S", 1)), List.of(), "costly", 7);
        var builder = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 2), of("C", 2)))
                .pattern(joint).pattern(joint).pattern(costly).stock("R", 2);
        assertNull(joint(builder.build(), 1));
        // A second copy of the same object must not hide the more expensive valid solution.
        var plan = joint(builder.stock("S", 1).build(), 1);
        assertNotNull(plan);
        assertEquals(Map.of("R", 1L, "S", 1L), plan.usedStock());
        assertEquals(1L, plan.firings().get(joint));
        assertEquals(BigInteger.valueOf(9), plan.executionCount());
        // Different patterns sharing a source may each supply one justified final batch.
        var expanded = joint(builder.pattern(other).stock("T", 1).build(), 1);
        assertNotNull(expanded);
        assertEquals(1L, expanded.firings().get(joint));
        assertEquals(1L, expanded.firings().get(other));
        assertEquals(BigInteger.valueOf(3), expanded.executionCount());
    }

    @Test
    void repeatedOrdinaryRouteKeepsItsStockLimitAndIndependentAlternatives() {
        var batch = new CraftPattern<>("X", 3, List.of(of("R", 1), of("R", 1)), "batch");
        var unit = new CraftPattern<>("X", 1, List.of(of("T", 1)), "single");
        var graph = CraftGraph.<String>builder().pattern(batch).pattern(unit).pattern(batch)
                .stock("R", 5).stock("T", 2).build();
        var search = V3MaterialSearch.compile(graph, "X");
        for (int allowance : new int[]{100, 131_072}) {
            var feasible = search.solve(8, new CraftPlannerV3.Budget(allowance));
            assertEquals(CraftPlannerV3.Status.FEASIBLE, feasible.status());
            assertEquals(Map.of(batch, 2L, unit, 2L), feasible.plan().firings());
            assertEquals(Map.of("R", 4L, "T", 2L), feasible.plan().usedStock());
            var impossible = search.solve(9, new CraftPlannerV3.Budget(allowance));
            assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, impossible.status());
            assertNull(impossible.plan());
        }
    }

    private record Recipe(int a, int b, int output, int cost) {}

    private static long enumerate(Recipe[] recipes, int index, int a, int b, int demand) {
        if (demand <= 0) return 0;
        if (index == recipes.length) return Long.MAX_VALUE;
        var route = recipes[index];
        long best = Long.MAX_VALUE;
        for (int count = 0; count * route.a <= a && count * route.b <= b; count++) {
            long suffix = enumerate(recipes, index + 1, a - count * route.a, b - count * route.b,
                    demand - count * route.output);
            if (suffix != Long.MAX_VALUE) best = Math.min(best, suffix + (long) count * route.cost);
        }
        return best;
    }
}
