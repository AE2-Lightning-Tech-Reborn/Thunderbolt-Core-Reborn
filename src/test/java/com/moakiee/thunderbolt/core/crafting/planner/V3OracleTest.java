package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Physical execution oracles for ordinary DAGs. Neither calls the planner's replay or flow solver. */
class V3OracleTest {
    @Test
    void sharedInputsAcrossTwoLevelsMatchAllReachableInventories() {
        // Both X routes compete with I for raw materials. Repeated slots must be paid together.
        var graph = CraftGraph.<String>builder()
                .pattern("X", 3, List.of(of("I", 2), of("A", 1)))
                .pattern("X", 2, List.of(of("I", 1), of("B", 1)))
                .pattern("I", 2, List.of(of("A", 1), of("A", 1)))
                .pattern("I", 3, List.of(of("A", 1), of("B", 2)))
                .build();
        for (int a = 0; a <= 4; a++) {
            for (int b = 0; b <= 4; b++) {
                for (int i = 0; i <= 1; i++) {
                    for (int x = 0; x <= 1; x++) {
                        var stock = Map.of("A", (long) a, "B", (long) b, "I", (long) i, "X", (long) x);
                        var stocked = graph.withAdditionalStock(stock);
                        long max = reachableMaximum(graph, stock);
                        for (long goal = 1; goal <= max + 1; goal++) {
                            String context = stock + " X=" + goal + " max=" + max;
                            var v2 = CraftPlannerV2.plan(stocked, "X", goal);
                            var v3 = solve(stocked, goal, goal <= max, context);
                            assertEquals(goal <= max, v2.feasible(), "V2 " + context);
                            if (v2.feasible()) {
                                execute(stocked, v2, goal, "V2 " + context);
                            } else {
                                // A suggestion may differ between engines, but must actually cover the deficit.
                                for (var plan : List.of(v2, v3)) {
                                    var replenished = new HashMap<>(stock);
                                    assertFalse(plan.missing().isEmpty(), context);
                                    plan.missing().forEach((key, count) -> {
                                        assertTrue(count > 0 && graph.patternsFor(key).isEmpty(), context);
                                        replenished.merge(key, count, Long::sum);
                                    });
                                    assertTrue(reachableMaximum(graph, replenished) >= goal, context);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void fiveSharedMaterialsRecoverKnownMixAndRespectCapacityBoundary() {
        // Case 107 (zero based), Random(20261215), 5 materials, 5 routes. Running each
        // recipe [9,1,7,4,8] times consumes the stock exactly and yields 138 X.
        int[][] recipes = {
                {5, 0, 0, 2, 2, 6},
                {2, 1, 4, 1, 0, 5},
                {2, 3, 3, 1, 4, 5},
                {1, 4, 3, 4, 2, 5},
                {2, 5, 3, 2, 2, 3}
        };
        int[] stock = {81, 78, 61, 58, 70};
        var graph = direct(recipes, stock);
        int max = enumerate(recipes, stock, 0);
        assertEquals(150, max);
        solve(graph, 138, true, "known mixture");
        solve(graph, max, true, "exact maximum");
        solve(graph, max + 1, false, "one beyond maximum");
    }

    @Test
    void onlyOneIntegerMixReachesTheMaximum() {
        // Case 3 with demand raised to the exact maximum. The unique mix is 10,0,5,12,2.
        int[][] recipes = {
                {4, 0, 2, 1, 2, 2},
                {5, 0, 1, 4, 5, 1},
                {1, 1, 5, 1, 2, 2},
                {4, 0, 1, 5, 4, 6},
                {2, 5, 2, 0, 2, 4}
        };
        int[] stock = {97, 15, 76, 76, 97};
        var graph = direct(recipes, stock);
        int max = enumerate(recipes, stock, 0);
        assertEquals(110, max);
        var plan = solve(graph, max, true, "unique maximum");
        assertEquals(List.of(10L, 0L, 5L, 12L, 2L), graph.patternsFor("X").stream()
                .map(pattern -> plan.firings().getOrDefault(pattern, 0L)).toList());
        solve(graph, max + 1, false, "one beyond unique maximum");
    }

    private static CraftGraph<String> direct(int[][] recipes, int[] stock) {
        var builder = CraftGraph.<String>builder();
        for (int k = 0; k < stock.length; k++) builder.stock("M" + k, stock[k]);
        for (var recipe : recipes) {
            var inputs = new ArrayList<CraftInput<String>>();
            for (int k = 0; k < stock.length; k++) {
                if (recipe[k] != 0) inputs.add(of("M" + k, recipe[k]));
            }
            builder.pattern("X", recipe[stock.length], inputs);
        }
        return builder.build();
    }

    private static CraftPlan<String> solve(CraftGraph<String> graph, long goal, boolean possible, String context) {
        var result = CraftPlannerV3.solve(graph, "X", goal);
        var plan = result.planning().plan();
        assertEquals(possible, plan.feasible(), () -> context + " " + result);
        if (possible) {
            assertEquals("FEASIBLE", result.status().name(), context);
            execute(graph, plan, goal, "V3 " + context);
        } else {
            // A planner without a proof may report uncertainty even when the oracle knows the answer.
            assertTrue(List.of("PROVEN_INFEASIBLE", "UNRESOLVED").contains(result.status().name()), context);
        }
        return plan;
    }

    /** Enumerate integral firing counts. All routes here consume only raw materials. */
    private static int enumerate(int[][] recipes, int[] stock, int index) {
        var recipe = recipes[index];
        int limit = Integer.MAX_VALUE;
        for (int i = 0; i < stock.length; i++) {
            if (recipe[i] > 0) limit = Math.min(limit, stock[i] / recipe[i]);
        }
        if (index == recipes.length - 1) return limit * recipe[stock.length];
        int best = 0;
        var rest = new int[stock.length];
        for (int count = 0; count <= limit; count++) {
            for (int i = 0; i < stock.length; i++) rest[i] = stock[i] - count * recipe[i];
            best = Math.max(best, count * recipe[stock.length] + enumerate(recipes, rest, index + 1));
        }
        return best;
    }

    /** Exhaust every enabled single firing. The small acyclic fixture has no free recipes. */
    private static long reachableMaximum(CraftGraph<String> graph, Map<String, Long> stock) {
        var seen = new HashSet<Map<String, Long>>();
        var queue = new ArrayDeque<Map<String, Long>>();
        seen.add(stock);
        queue.add(stock);
        long best = 0;
        while (!queue.isEmpty()) {
            var current = queue.removeFirst();
            best = Math.max(best, current.get("X"));
            for (var key : graph.outputKeys()) {
                for (var pattern : graph.patternsFor(key)) {
                    var after = fire(current, pattern);
                    if (after != null && seen.add(after)) queue.addLast(after);
                }
            }
        }
        return best;
    }

    private static Map<String, Long> fire(Map<String, Long> stock, CraftPattern<String> pattern) {
        var next = new HashMap<>(stock);
        for (var input : pattern.inputs()) {
            if (next.merge(input.key(), -input.amount(), Long::sum) < 0) return null;
        }
        next.merge(pattern.output(), pattern.outputAmount(), Long::sum);
        return next;
    }

    /** Run only the submitted withdrawals and original recipe identities, one firing at a time. */
    private static void execute(CraftGraph<String> graph, CraftPlan<String> plan, long goal, String context) {
        assertTrue(plan.supported() && plan.missing().isEmpty() && plan.usedReusableStock().isEmpty(), context);
        var available = plan.usedStock();
        available.forEach((key, count) -> assertTrue(count > 0 && count <= graph.stock(key), context));
        var demand = new HashMap<>(Map.of("X", goal));
        var remaining = new HashMap<>(plan.firings());
        remaining.forEach((pattern, times) -> {
            assertTrue(times > 0 && graph.patternsFor(pattern.output()).contains(pattern), context);
            for (var input : pattern.inputs()) demand.merge(input.key(), input.amount() * times, Long::sum);
        });
        assertEquals(demand, plan.grossDemand(), context);
        while (!remaining.isEmpty()) {
            CraftPattern<String> selected = null;
            for (var pattern : remaining.keySet()) {
                var next = fire(available, pattern);
                if (next == null) continue;
                available = next;
                selected = pattern;
                break;
            }
            assertNotNull(selected, context);
            if (remaining.merge(selected, -1L, Long::sum) == 0) remaining.remove(selected);
        }
        assertTrue(available.getOrDefault("X", 0L) >= goal, context);
    }
}
