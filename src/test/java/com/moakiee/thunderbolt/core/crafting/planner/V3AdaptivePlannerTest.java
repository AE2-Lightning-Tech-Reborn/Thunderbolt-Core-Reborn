package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class V3AdaptivePlannerTest {
    @Test
    void aDeferredReplayCannotReplaceABetterSharedIncumbent() {
        long[] root = {
                0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0,
                0, 6, 1, 7, 8, 3, 2, 5, 3, 2, 5, 0,
                -168_000_000, 2, 2, 8, 6, 4, 4, 8, 3, 8, 3, 11,
                62_000_000, -3, 0, -2, -3, -3, -1, 0, -2, -3, -1, 12,
                108_000_000, -5, -5, -2, 0, -5, -1, -5, -1, -5, 0, 13,
                71_000_000, -1, -5, -3, -4, -5, 0, -3, 0, 0, -1, 14};
        try (var enabled = property("adaptiveScheduling", "true");
                var neutral = property("neutralPriors", "true")) {
            for (int quantum : new int[]{1, 7, 256, 1_024, 4_096}) {
                try (var slice = property("searchQuantum", Integer.toString(quantum))) {
                    var accepted = new ArrayList<Long>();
                    var budget = new CraftPlannerV3.Budget(65_536);
                    var result = V3IntegerDictionary.minimizeValidated(root.clone(), 12, 10, budget, 65_536,
                            (vector, cost) -> {
                                if (!accepted.isEmpty()) assertTrue(cost < com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(accepted), accepted.toString());
                                accepted.add(cost);
                                return true;
                            }, 32);
                    assertNotNull(result);
                    assertFalse(accepted.isEmpty());
                    assertEquals(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(accepted).longValue(), result.cost());
                    assertTrue(budget.used <= 65_536);
                }
            }
        }
    }

    @Test
    void repeatedPatternIdentitiesKeepOneAggregatedPhysicalFiringCount() {
        var repeated = CraftPattern.weighted("X", 3, List.of(of("A", 2)), List.of(), "same", 2);
        var graph = CraftGraph.<String>builder().pattern(repeated).pattern(repeated)
                .pattern("X", 2, List.of(of("B", 1))).stock("A", 8).stock("B", 5).build();
        try (var enabled = property("adaptiveScheduling", "true");
                var neutral = property("neutralPriors", "true")) {
            for (int quantum : new int[]{1, 7, 256, 1_024, 4_096}) {
                try (var slice = property("searchQuantum", Integer.toString(quantum))) {
                    var search = V3MaterialSearch.compile(graph, "X");
                    assertNotNull(search);
                    var result = search.solve(19, new CraftPlannerV3.Budget(131_072));
                    assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
                    assertEquals(BigInteger.valueOf(11), result.plan().executionCount());
                    assertEquals(3L, result.plan().firings().get(repeated));
                    assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 19));
                }
            }
        }
    }

    @Test
    void aCertifiedIntegerOptimumStopsWithAStillFractionalRootBound() {
        var graph = V3MaterialQuantityTest.fullRequestGraph();
        var observations = new ArrayList<V3SolverStatistics.Observation>();
        try (var enabled = property("adaptiveScheduling", "true");
                var neutral = property("neutralPriors", "true");
                var stats = V3SolverStatistics.observe(observations::add)) {
            var budget = new CraftPlannerV3.Budget(131_072);
            var result = V3MaterialSearch.compile(graph, 0).solve(128, budget);
            assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
            assertEquals(CraftPlannerV3.Path.BULK, result.path());
            assertEquals(BigInteger.valueOf(76), result.plan().executionCount());
            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), 0, 128));
            assertTrue(observations.stream().anyMatch(o -> o.exhausted() && o.lowerBound() < 76));
            assertTrue(budget.used < 65_536);
        }
    }

    @Test
    void quantityPricingResumesTheSameSearchWithoutRepeatingItsModel() {
        var graph = V3MaterialQuantityTest.fullRequestGraph();
        try (var enabled = property("adaptiveScheduling", "true");
                var neutral = property("neutralPriors", "true")) {
            var shared = new CraftPlannerV2.SharedCounterBudget(65_536);
            var models = new ArrayList<V3SolverStatistics.Model>();
            var search = V3MaterialSearch.compile(graph, 0);
            try (var capture = V3SolverStatistics.observeModels(models::add)) {
                var first = search.solve(128, new CraftPlannerV3.Budget(shared, 16_384));
                assertEquals(CraftPlannerV3.Status.UNRESOLVED, first.status());
                var resumed = search.bulk(128, new CraftPlannerV3.Budget(shared, shared.remaining));
                assertNotNull(resumed);
                assertEquals(CraftPlannerV3.Path.BULK, resumed.path());
                assertEquals(BigInteger.valueOf(76), resumed.plan().executionCount());
                assertNotNull(CraftPlannerV3.replay(graph, resumed.plan().firings(), 0, 128));
                assertEquals(1, models.size());
                var complete = new CraftPlannerV3.Budget(shared, shared.remaining);
                assertNotNull(search.solve(128, complete).plan());
                assertEquals(0, complete.used);
                assertTrue(shared.remaining > 0);
            }
        }
    }

    @Test
    void aLaterSliceMayAdmitTheDictionaryAfterASmallMaterialOnlyProbe() {
        var graph = V3MaterialQuantityTest.fullRequestGraph();
        try (var enabled = property("adaptiveScheduling", "true")) {
            var search = V3MaterialSearch.compile(graph, 0);
            var models = new ArrayList<V3SolverStatistics.Model>();
            try (var capture = V3SolverStatistics.observeModels(models::add)) {
                var first = new CraftPlannerV3.Budget(1);
                assertEquals(CraftPlannerV3.Status.UNRESOLVED, search.solve(128, first).status());
                assertTrue(models.isEmpty());
                var result = search.solve(128, new CraftPlannerV3.Budget(131_072));
                assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
                assertEquals(1, models.size());
                assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), 0, 128));
            }
        }
    }

    @Test
    void everyIntegerStrategySurvivesOneWorkQuantaWithoutRestarting() {
        // Minimize 3*a + 5*b, 4*a + 7*b >= 41, a <= 8, b <= 5.
        long[] root = {0, 1, 2, 0, 0, 3, 5, 0, -41, 4, 7, 3, 8, -1, 0, 4, 5, 0, -1, 5};
        try (var enabled = property("adaptiveScheduling", "true")) {
            for (var pass : V3IntegerDictionary.Pass.values()) {
                int expectedWork = -1;
                for (int quantum : new int[]{1, 7, 256, 4_096}) {
                    try (var strategy = property("dictionaryPass", pass.name());
                            var slice = property("searchQuantum", Integer.toString(quantum))) {
                        var budget = new CraftPlannerV3.Budget(65_536);
                        var result = V3IntegerDictionary.minimize(root.clone(), 4, 2, budget,
                                V3IntegerDictionary.Mode.COST, 65_536);
                        assertNotNull(result, pass + "/" + quantum);
                        assertEquals(30, result.cost());
                        assertTrue(result.optimal());
                        if (expectedWork < 0) expectedWork = budget.used;
                        assertEquals(expectedWork, budget.used, pass + "/" + quantum);
                    }
                }
            }
        }
    }

    @Test
    void adaptiveMixesMatchIndependentWholeBatchEnumeration() {
        var random = new Random(0xADAF71E20261217L);
        try (var enabled = property("adaptiveScheduling", "true")) {
            for (int sample = 0; sample < 2_000; sample++) {
                int a = random.nextInt(10), b = random.nextInt(10), goal = 1 + random.nextInt(24);
                int[][] recipes = new int[2 + random.nextInt(4)][4];
                var graph = CraftGraph.<String>builder().stock("A", a).stock("B", b);
                for (var recipe : recipes) {
                    recipe[0] = random.nextInt(4);
                    recipe[1] = recipe[0] == 0 ? 1 + random.nextInt(3) : random.nextInt(4);
                    recipe[2] = 1 + random.nextInt(7);
                    recipe[3] = 1 + random.nextInt(9);
                    var inputs = new ArrayList<CraftInput<String>>();
                    for (int i = 0; i < recipe[0]; i++) inputs.add(of("A", 1));
                    for (int i = 0; i < recipe[1]; i++) inputs.add(of("B", 1));
                    graph.pattern(CraftPattern.weighted("X", recipe[2], inputs, List.of(), recipe, recipe[3]));
                }
                long minimum = enumerate(recipes, 0, a, b, goal);
                var input = graph.build();
                var budget = new CraftPlannerV3.Budget(131_072);
                var result = V3MaterialSearch.compile(input, "X").solve(goal, budget);
                String context = "sample=" + sample;
                if (minimum == Long.MAX_VALUE) {
                    assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status(), context);
                } else {
                    assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status(), context);
                    assertEquals(BigInteger.valueOf(minimum), result.plan().executionCount(), context);
                    assertTrue(result.plan().missing().isEmpty(), context);
                    result.plan().usedStock().forEach((key, count) -> assertTrue(count <= input.stock(key), context));
                }
                assertTrue(budget.used <= 131_072);
            }
        }
    }

    @Test
    void materialContinuationAlonePreservesItsTrailAcrossQuanta() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("I", 2), of("J", 1)))
                .pattern("I", 3, List.of(of("A", 2))).pattern("I", 2, List.of(of("B", 1)))
                .pattern("J", 2, List.of(of("A", 1))).pattern("J", 3, List.of(of("B", 2)))
                .stock("A", 7).stock("B", 8).build();
        BigInteger cost = null;
        int expectedWork = -1;
        try (var enabled = property("adaptiveScheduling", "true"); var only = property("dictionaryPass", "MATERIAL")) {
            for (int quantum : new int[]{1, 7, 256}) {
                try (var slice = property("searchQuantum", Integer.toString(quantum))) {
                    var budget = new CraftPlannerV3.Budget(131_072);
                    var result = V3MaterialSearch.compile(graph, "X").solve(8, budget);
                    assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
                    if (cost == null) { cost = result.plan().executionCount(); expectedWork = budget.used; }
                    assertEquals(cost, result.plan().executionCount());
                    assertEquals(expectedWork, budget.used);
                }
            }
        }
    }

    @Test
    void exhaustedWorkNeverProvesAFeasibleSplitImpossible() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1))).pattern("X", 1, List.of(of("B", 1)))
                .stock("A", 1).stock("B", 1).build();
        try (var enabled = property("adaptiveScheduling", "true")) {
            var budget = new CraftPlannerV3.Budget(1);
            var result = V3MaterialSearch.compile(graph, "X").solve(2, budget);
            assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
            if (result.plan() != null)
                assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 2));
            assertEquals(1, budget.used);
        }
    }

    @Test
    void anOverflowingExecutionCostRetainsItsPhysicalWitness() {
        long amount = Sat.SAT / 4;
        var route = CraftPattern.weighted("X", 1, List.of(of("A", 1)), List.of(), "huge", Integer.MAX_VALUE);
        var graph = CraftGraph.<String>builder().pattern(route).stock("A", amount).build();
        try (var enabled = property("adaptiveScheduling", "true")) {
            var result = V3MaterialSearch.compile(graph, "X").solve(amount, new CraftPlannerV3.Budget(65_536));
            assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
            assertEquals(BigInteger.valueOf(amount).multiply(BigInteger.valueOf(Integer.MAX_VALUE)),
                    result.plan().executionCount());
        }
    }

    @Test
    void aRejectedNumericVectorDoesNotPruneExecutableAlternatives() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)), List.of(CraftOutput.of("dust", Sat.SAT - 1)))
                .pattern(CraftPattern.weighted("X", 1, List.of(of("B", 1)), List.of(), "costly", 2))
                .stock("A", 3).stock("B", 2).build();
        try (var enabled = property("adaptiveScheduling", "true")) {
            var result = V3MaterialSearch.compile(graph, "X").solve(3, new CraftPlannerV3.Budget(10_000));
            assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
            assertEquals(BigInteger.valueOf(5), result.plan().executionCount());
            assertEquals(1L, result.plan().usedStock().get("A"));
            assertEquals(2L, result.plan().usedStock().get("B"));
        }
    }

    private static long enumerate(int[][] recipes, int position, int a, int b, int need) {
        if (need <= 0) return 0;
        if (position == recipes.length) return Long.MAX_VALUE;
        int[] recipe = recipes[position];
        int cap = com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(need, recipe[2]);
        if (recipe[0] > 0) cap = Math.min(cap, a / recipe[0]);
        if (recipe[1] > 0) cap = Math.min(cap, b / recipe[1]);
        long best = Long.MAX_VALUE;
        for (int times = 0; times <= cap; times++) {
            long rest = enumerate(recipes, position + 1, a - times * recipe[0], b - times * recipe[1],
                    need - times * recipe[2]);
            if (rest < Long.MAX_VALUE) best = Math.min(best, rest + (long) times * recipe[3]);
        }
        return best;
    }

    private static PlanningCancellation.Scope property(String name, String value) {
        String key = "thunderbolt.plannerV3." + name, previous = System.getProperty(key);
        System.setProperty(key, value);
        return () -> { if (previous == null) System.clearProperty(key); else System.setProperty(key, previous); };
    }
}
