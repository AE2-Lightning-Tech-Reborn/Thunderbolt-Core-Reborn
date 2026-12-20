package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.FEASIBLE;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.PROVEN_INFEASIBLE;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.UNRESOLVED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Exercise the material solver directly, including cases already solved by V2. */
class V3MaterialProofTest {
    @Test
    void duplicateLeafCapacityFindsTheOnlySplitAfterRestocking() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("J", 1), of("A", 1)))
                .pattern("X", 1, List.of(of("B", 1), of("J", 1), of("B", 1)))
                .stock("A", 40_959).stock("B", 40_959).stock("J", 100_000).build();
        var search = V3MaterialSearch.compile(graph, "X");
        // Each route can run 20,479 times. The spare unit in each pool cannot be combined.
        assertEquals(PROVEN_INFEASIBLE, search.solve(40_960, new CraftPlannerV3.Budget(512)).status());
        var extra = Map.of("B", 3L);
        var supplied = search.withSupply(graph.withAdditionalStock(extra), extra);
        var result = supplied.solve(40_960, new CraftPlannerV3.Budget(512));
        assertEquals(FEASIBLE, result.status());
        assertEquals(CraftPlannerV3.Path.INTEGER_SEARCH, result.path());
        var routes = graph.patternsFor("X");
        assertEquals(Map.of(routes.get(0), 20_479L, routes.get(1), 20_481L), result.plan().firings());
        assertEquals(Map.of("A", 40_958L, "B", 40_962L, "J", 40_960L), result.plan().usedStock());
        assertEquals(PROVEN_INFEASIBLE, search.solve(40_960, new CraftPlannerV3.Budget(512)).status());
    }

    @Test
    void leafCapacityKeepsDistinctKeysAndAllowsCraftableRepeatedInputs() {
        var builder = CraftGraph.<String>builder();
        var inputs = new ArrayList<CraftInput<String>>();
        for (int i = 1; i <= 65; i++) {
            inputs.add(of("R" + i, 1));
            builder.stock("R" + i, 1);
        }
        inputs.add(of("P", 1));
        inputs.add(of("P", 1));
        var graph = builder.pattern("X", 1, inputs).pattern("X", 1, List.of(of("absent", 1)))
                .pattern("P", 1, List.of(of("T", 1))).stock("T", 2).build();
        var result = V3MaterialSearch.compile(graph, "X").solve(1, new CraftPlannerV3.Budget(8));
        assertEquals(FEASIBLE, result.status());
        assertEquals(CraftPlannerV3.Path.INTEGER_SEARCH, result.path());
        assertEquals(1L, result.plan().usedStock().get("R1"));
        assertEquals(1L, result.plan().usedStock().get("R65"));
        assertEquals(2L, result.plan().usedStock().get("T"));
    }

    @Test
    void repeatedLeafAmountBeyondLongRangeCannotUseTheAlternativeBudget() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, Collections.nCopies(9, of("A", Sat.SAT - 1)))
                .pattern("X", 1, List.of(of("B", 1))).stock("A", Sat.SAT - 1).stock("B", 1).build();
        var result = V3MaterialSearch.compile(graph, "X").solve(1, new CraftPlannerV3.Budget(5));
        assertEquals(FEASIBLE, result.status());
        assertEquals(Map.of("B", 1L), result.plan().usedStock());
    }

    @Test
    void firstChoiceSharesIntermediateStockAndRoundsSiblingDemandOnce() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1), of("C", 1)))
                .pattern("A", 1, List.of(of("R", 1), of("J", 1)))
                .pattern("A", 1, List.of(of("S", 1), of("J", 1)))
                .pattern("B", 1, List.of(of("D", 1)))
                .pattern("C", 1, List.of(of("D", 1)))
                .pattern("D", 3, List.of(of("R", 1)))
                .stock("D", 4).stock("J", 100_000).stock("R", 47_784).stock("S", 20_481).build();
        var search = V3MaterialSearch.compile(graph, "X");
        // Four D require 27,306 R for B and C. A would be one short.
        assertEquals(PROVEN_INFEASIBLE, search.solve(40_960, new CraftPlannerV3.Budget(512)).status());
        var extra = Map.of("D", 1L);
        var supplied = search.withSupply(graph.withAdditionalStock(extra), extra);
        assertEquals(UNRESOLVED, supplied.solve(40_960, new CraftPlannerV3.Budget(1)).status());
        var result = supplied.solve(40_960, new CraftPlannerV3.Budget(512));
        assertEquals(FEASIBLE, result.status());
        assertEquals(CraftPlannerV3.Path.INTEGER_SEARCH, result.path());
        var fired = result.plan().firings();
        assertEquals(27_305L, fired.get(graph.patternsFor("D").get(0)));
        assertEquals(20_479L, fired.get(graph.patternsFor("A").get(0)));
        assertEquals(20_481L, fired.get(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(graph.patternsFor("A"))));
    }

    @Test
    void saturatedIntermediateDemandCannotTurnAnOversizedMixIntoAFalseShortage() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1), of("U", 1)))
                .pattern("A", 1, List.of(of("R", 1)))
                .pattern("A", 1, List.of(of("S", 1)))
                .pattern("B", 1, Collections.nCopies(2, of("U", Sat.SAT - 1)))
                .pattern("U", Sat.SAT - 2, List.of(of("R", 1))).stock("R", 10).build();
        var result = V3MaterialSearch.compile(graph, "X").solve(1, new CraftPlannerV3.Budget(512));
        assertEquals(UNRESOLVED, result.status());
        assertNull(result.plan());
    }

    @Test
    void simultaneousEquationsCountEachRepeatedSlot() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1), of("A", 1)))
                .pattern("X", 1, List.of(of("B", 1), of("A", 1), of("B", 1)))
                .stock("A", 7).stock("B", 5).build();
        var search = V3MaterialSearch.compile(graph, "X");
        assertNotNull(search);
        var result = search.solve(4, new CraftPlannerV3.Budget(100));
        assertEquals(FEASIBLE, result.status());
        assertEquals(CraftPlannerV3.Path.MATERIAL_BALANCE, result.path());
        var routes = graph.patternsFor("X");
        assertEquals(Map.of(routes.get(0), 3L, routes.get(1), 1L), result.plan().firings());
        assertEquals(Map.of("A", 7L, "B", 5L), result.plan().usedStock());
    }

    @Test
    void tightBalanceHonorsTheProbeBudgetAndLeavesRoomForCheaperBranches() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 24; i++)
            builder.pattern("X", 1, List.of(of("A" + i, 1))).stock("A" + i, 1);
        var search = V3MaterialSearch.compile(builder.build(), "X");
        var empty = new CraftPlannerV3.Budget(0);
        assertEquals(UNRESOLVED, search.solve(24, empty).status());
        assertEquals(0, empty.used);

        var small = new CraftPlannerV3.Budget(2);
        var direct = search.solve(1, small);
        assertEquals(FEASIBLE, direct.status());
        assertEquals(CraftPlannerV3.Path.INTEGER_SEARCH, direct.path());
        assertEquals(2, small.used);

        var enough = new CraftPlannerV3.Budget(512);
        var full = search.solve(24, enough);
        assertEquals(FEASIBLE, full.status());
        assertEquals(CraftPlannerV3.Path.MATERIAL_BALANCE, full.path());
        assertTrue(enough.used > small.used && enough.used <= 512);
    }

    @Test
    void saturatedSideOutputOnlyDisqualifiesThatMix() {
        var recipes = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("dust", Sat.SAT - 1)))
                .pattern("X", 1, List.of(of("B", 1))).stock("A", 3).build();
        var oversized = V3MaterialSearch.compile(recipes, "X").solve(3, new CraftPlannerV3.Budget(100));
        assertEquals(UNRESOLVED, oversized.status());
        assertNull(oversized.plan());

        var stocked = recipes.withAdditionalStock(Map.of("B", 2L));
        var plan = V3MaterialSearch.compile(stocked, "X").solve(3, new CraftPlannerV3.Budget(100));
        assertEquals(FEASIBLE, plan.status());
        assertEquals(Map.of("A", 1L, "B", 2L), plan.plan().usedStock());
    }

    @Test
    void failedDuplicateSlotAndBudgetCutoffLeaveTheNextProbeIntact() {
        // With three A, every positive count of the first route prevents reaching five X.
        // The second route must still be able to spend all three A and leave one X surplus.
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("A", 1)))
                .pattern("X", 2, List.of(of("A", 1))).stock("A", 3).build();
        var search = V3MaterialSearch.compile(graph, "X");
        assertNotNull(search);
        var cutoff = search.solve(5, new CraftPlannerV3.Budget(1));
        assertEquals(UNRESOLVED, cutoff.status());
        assertNull(cutoff.plan());
        assertEquals(PROVEN_INFEASIBLE, search.solve(7, new CraftPlannerV3.Budget(100)).status());
        var result = search.solve(5, new CraftPlannerV3.Budget(100));
        assertEquals(FEASIBLE, result.status());
        assertEquals(Map.of(graph.patternsFor("X").get(1), 3L), result.plan().firings());
    }

    @Test
    void completedCostSearchMatchesAllAffordablePairsOfSharedBatches() {
        var p1 = CraftPattern.weighted("P", 1, List.of(of("A", 1)), List.of(), "p1", 2);
        var p2 = CraftPattern.weighted("P", 3, List.of(of("B", 1), of("B", 1)), List.of(), "p2", 3);
        var q1 = CraftPattern.weighted("Q", 1, List.of(of("B", 1)), List.of(), "q1", 3);
        var q2 = CraftPattern.weighted("Q", 2, List.of(of("A", 1), of("B", 1)), List.of(), "q2", 2);
        var product = new CraftPattern<>("X", 1, List.of(of("P", 2), of("Q", 1)), "assembly");
        for (boolean reverse : List.of(false, true)) {
            var recipes = CraftGraph.<String>builder().pattern(product)
                    .pattern(reverse ? p2 : p1).pattern(reverse ? p1 : p2)
                    .pattern(reverse ? q2 : q1).pattern(reverse ? q1 : q2).build();
            for (int a = 0; a <= 6; a++) {
                for (int b = 0; b <= 6; b++) {
                    var stock = Map.of("A", (long) a, "B", (long) b, "P", 1L);
                    var search = V3MaterialSearch.compile(recipes.withAdditionalStock(stock), "X");
                    for (int goal = 1; goal <= 4; goal++) {
                        String context = stock + " X=" + goal + " reversed=" + reverse;
                        int minimum = Integer.MAX_VALUE;
                        // For each pair of bulk counts, produce the exact residual with unit recipes.
                        for (int p = 0; 2 * p <= b; p++) {
                            for (int q = 0; q <= a; q++) {
                                int singlesP = Math.max(0, 2 * goal - 1 - 3 * p);
                                int singlesQ = Math.max(0, goal - 2 * q);
                                if (singlesP + q > a || singlesQ + q + 2 * p > b) continue;
                                minimum = Math.min(minimum, goal + 2 * singlesP + 3 * singlesQ + 3 * p + 2 * q);
                            }
                        }
                        var first = search.solve(goal, new CraftPlannerV3.Budget(10_000));
                        if (minimum == Integer.MAX_VALUE) {
                            assertEquals(PROVEN_INFEASIBLE, first.status(), context);
                            continue;
                        }
                        assertEquals(FEASIBLE, first.status(), context);
                        var result = search.reduceCost(goal, first.plan(), new CraftPlannerV3.Budget(10_000));
                        assertTrue(result.completed(), context);
                        assertEquals(minimum, result.plan().executionCount().intValueExact(), context);
                        verify(result.plan(), List.of(p1, p2, q1, q2, product), stock, goal, context);
                    }
                }
            }
        }
    }

    @Test
    void tagBundlesAndCompetingIntermediatesMatchExhaustiveMaximumInEveryRouteOrder() {
        var tagA = CraftPattern.tagConversion("A", 2, "T", null);
        var tagB = CraftPattern.tagConversion("B", "T", null);
        var partA = new CraftPattern<>("P", 2, List.of(of("A", 1), of("A", 1)), null);
        var partB = new CraftPattern<>("P", 1, List.of(of("B", 1), of("T", 1)), null);
        // T is discovered before P but must cover demand from both P and X.
        var product = new CraftPattern<>("X", 1,
                List.of(of("T", 1), of("A", 1), of("P", 3), of("T", 1)), null);
        var productionOrder = List.of(tagA, tagB, partA, partB, product);
        for (int order = 0; order < 4; order++) {
            var recipes = CraftGraph.<String>builder().pattern(product)
                    .pattern((order & 1) == 0 ? tagA : tagB).pattern((order & 1) == 0 ? tagB : tagA)
                    .pattern((order & 2) == 0 ? partA : partB).pattern((order & 2) == 0 ? partB : partA)
                    .build();
            for (int a = 0; a <= 7; a++) {
                for (int b = 0; b <= 5; b++) {
                    for (int extras = 0; extras < 4; extras++) {
                        int p = extras & 1, t = extras >> 1;
                        var stock = Map.of("A", (long) a, "B", (long) b, "P", (long) p, "T", (long) t, "X", 1L);
                        var search = V3MaterialSearch.compile(recipes.withAdditionalStock(stock), "X");
                        String context = "order=" + order + " stock=" + stock;
                        assertNotNull(search, context);
                        int maximum = 1 + additionalProducts(a, b, p, t);
                        var above = search.solve(maximum + 1, new CraftPlannerV3.Budget(10_000));
                        assertEquals(PROVEN_INFEASIBLE, above.status(), context);
                        assertNull(above.plan(), context);
                        var at = search.solve(maximum, new CraftPlannerV3.Budget(10_000));
                        assertEquals(FEASIBLE, at.status(), context);
                        verify(at.plan(), productionOrder, stock, maximum, context);
                    }
                }
            }
        }
    }

    // Enumerate member bundles, then every affordable pair of P firing counts.
    private static int additionalProducts(int a, int b, int p, int t) {
        int best = 0;
        for (int ta = 0; 2 * ta <= a; ta++) {
            for (int tb = 0; tb <= b; tb++) {
                int availableTags = t + ta + tb;
                for (int pa = 0; 2 * (ta + pa) <= a; pa++) {
                    for (int pb = 0; pb <= availableTags && tb + pb <= b; pb++) {
                        int byA = a - 2 * (ta + pa);
                        int byTags = (availableTags - pb) / 2;
                        int byParts = (p + 2 * pa + pb) / 3;
                        best = Math.max(best, Math.min(byA, Math.min(byTags, byParts)));
                    }
                }
            }
        }
        return best;
    }

    private static void verify(CraftPlan<String> plan, List<CraftPattern<String>> order,
            Map<String, Long> stock, int goal, String context) {
        assertTrue(plan.feasible() && plan.missing().isEmpty() && plan.usedReusableStock().isEmpty(), context);
        var inventory = new HashMap<>(plan.usedStock());
        inventory.forEach((key, count) -> assertTrue(count > 0 && count <= stock.getOrDefault(key, 0L), context));
        assertTrue(order.containsAll(plan.firings().keySet()), context);
        for (var route : order) {
            if (!plan.firings().containsKey(route)) continue;
            long count = plan.firings().get(route);
            assertTrue(count > 0, context);
            for (var slot : route.inputs()) {
                assertTrue(inventory.merge(slot.key(), -count * slot.amount(), Long::sum) >= 0, context);
            }
            inventory.merge(route.output(), count * route.outputAmount(), Long::sum);
        }
        assertEquals((long) goal, inventory.get("X"), context);
    }
}
