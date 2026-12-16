package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.FEASIBLE;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.PROVEN_INFEASIBLE;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status.UNRESOLVED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Exercise the material solver directly, including cases already solved by V2. */
class V3MaterialProofTest {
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
