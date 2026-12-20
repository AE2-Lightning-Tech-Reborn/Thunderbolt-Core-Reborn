package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class V3ProducibilityOrientationSearchTest {
    /** Minimal AW/NAST fixture retaining the cycle and source recipe. Default unit costs keep this a topology test. */
    private static final String[] V2_FOUND_RECIPES = {
            "1760: 1x1072 <- 5x5754 1x9768 3x9798",
            "1772: 1x1077 <- 1x1078",
            "1778: 1x1078 <- 100x11625 20x11704",
            "4212: 1x2224 <- 1000x11624 1000x11713",
            "4213: 1x2224 <- 1x4614",
            "4230: 3x2229 <- 1x11704",
            "10063: 1x4614 <- 8x12158",
            "12619: 1x5754 <- 1x9325",
            "12623: 5x5754 <- 100x11625 20x11704",
            "12847: 4x5906 <- 1x11704",
            "12848: 1x5907 <- 2x5911",
            "12873: 24x5911 <- 3x5906",
            "18274: 1x8990 <- 1x4359",
            "18275: 8x8990 <- 100x11625 20x11704",
            "18770: 1x9314 <- 1x11704",
            "18778: 1x9317 <- 1x7378 4x9314",
            "19482: 1x9768 <- 1x4614 3x5754 4x8990 1x10834",
            "19542: 1x9798 <- 1x2224",
            "19557: 1x9809 <-",
            "21464: 1x10834 <- 4x5754 5x12098",
            "23041: 250x11624 <- 1x1077",
            "23042: 250x11624 <- 1x6559",
            "23056: 250x11625 <- 1000x11713 1x12199",
            "23209: 1000x11675 <- 1000x11713",
            "23348: 1000x11704 <- 1000x11675",
            "23371: 8000x11713 <- 2x3418 2x3431 1x6458 2x8079 1x9317 8000x11629",
            "23380: 250x11713 <- 1x9809",
            "25547: 1x12098 <- 1x4349",
            "25548: 1x12098 <- 1x5907",
            "27653: 1x12158 <- 1x2224",
            "27930: 1x12199 <- 1x2229",
    };

    private static CraftInput<String> in(String key, long amount) {
        return CraftInput.of(key, amount);
    }

    private static CraftGraph<String> v2FoundGraph() {
        var builder = CraftGraph.<String>builder();
        for (String line : V2_FOUND_RECIPES) {
            String[] sides = line.split(" <-");
            String[] head = sides[0].split(": |x");
            var inputs = new ArrayList<CraftInput<String>>();
            if (sides.length > 1) for (String token : sides[1].trim().split(" ")) {
                if (token.isEmpty()) continue;
                String[] part = token.split("x");
                inputs.add(CraftInput.of(part[1], Long.parseLong(part[0])));
            }
            builder.pattern(new CraftPattern<>(head[2], Long.parseLong(head[1]), inputs, head[0]));
        }
        return builder.build();
    }

    @Test
    void repeatedSlotsAndBothSeedModesMatchTheGenericDependencyOrder() {
        var random = new java.util.Random(20261219);
        for (int trial = 0; trial < 256; trial++) {
            var b = CraftGraph.<Integer>builder();
            for (int key = 0; key < 14; key++) {
                if (random.nextBoolean()) b.stock(key, 1);
                for (int remaining = random.nextInt(4); remaining > 0; remaining--) {
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    for (int n = random.nextInt(6); n > 0; n--) {
                        int id = random.nextInt(16);
                        inputs.add(CraftInput.of(id, 1));
                        if (random.nextBoolean()) inputs.add(CraftInput.of(id, 2));
                    }
                    b.pattern(key, 1, inputs);
                }
            }
            var graph = b.build();
            var index = PrimaryInputIndex.build(graph, 0);
            var structure = ProducibleRouteOrder.buildStructuralIndex(index);
            var dependencies = new ProducibleRouteOrder.PrimaryDependencies<>(index);
            for (boolean seeded : new boolean[] {false, true, false}) {
                var expected = ProducibleRouteOrder.rankIndexed(graph, structure, index.distancesMap(),
                        seeded, (pattern, slot) -> true);
                var actual = dependencies.rank(graph, seeded);
                assertEquals(expected.rankedCount(), actual.rankedCount());
                org.junit.jupiter.api.Assertions.assertArrayEquals(expected.ordinals(), actual.ordinals());
            }
        }
    }

    @Test
    void v2FoundAwnastCycleIsSolvedByTheIndependentV3ModuleWithoutByproducts() {
        var graph = v2FoundGraph();
        assertFalse(graph.hasByproducts());
        var index = PrimaryInputIndex.build(graph, "1072");
        var budget = new CraftPlannerV3.Budget(65_536);

        var result = V3ProducibilityOrientationSearch.search(graph, "1072", 1, index, budget);

        assertNotNull(result.plan(), result + " budget=" + budget.used);
        assertEquals(1, result.orientations());
        assertTrue(result.retainedPatterns() < index.patternCount);
        assertTrue(result.plan().feasible());
        assertTrue(result.plan().usedStock().isEmpty());
        assertEquals(479L, result.plan().executionCount().longValueExact());
        var replayed = CraftPlannerV3.replay(graph, result.plan().firings(), "1072", 1);
        assertNotNull(replayed);
        assertTrue(replayed.feasible());
        assertTrue(budget.used <= 65_536);
    }

    @Test
    void requestSchedulerAdmitsTheV2FoundCycleToTheV3Module() {
        var graph = v2FoundGraph();
        var result = CraftPlannerV3.solve(graph, "1072", 1, new CraftPlannerV3.Session<>(262_144));

        assertEquals(CraftPlannerV3.Path.PRODUCIBILITY_ORIENTATION, result.path(), result::toString);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.PRODUCIBILITY_ORIENTATION), result::toString);
        assertTrue(result.planning().plan().feasible(), result::toString);
        assertTrue(result.planning().plan().usedStock().isEmpty(), result::toString);
        assertNotNull(CraftPlannerV3.replay(graph, result.planning().plan().firings(), "1072", 1));
    }

    @Test
    void acyclicAlternativeGraphSkipsTheCycleOrientationModule() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(in("A", 1)))
                .pattern("target", 1, List.of(in("B", 1)))
                .stock("A", 1).stock("B", 1).build();
        var index = PrimaryInputIndex.build(graph, "target");

        assertFalse(V3ProducibilityOrientationSearch.mayContainCycle(index));
        var result = CraftPlannerV3.solve(graph, "target", 1, new CraftPlannerV3.Session<>(65_536));
        assertFalse(result.attempts().contains(CraftPlannerV3.Path.PRODUCIBILITY_ORIENTATION), result::toString);
        assertTrue(result.planning().plan().feasible(), result::toString);
    }

    @Test
    void unseededProducibilityOrderFindsAndReplaysACyclicByproductWitness() {
        var aFromB = new CraftPattern<>("A", 1, List.of(in("B", 1)),
                List.of(CraftOutput.of("slag", 1)), "A from B");
        var bFromA = new CraftPattern<>("B", 1, List.of(in("A", 1)), "B from A");
        var bFromRaw = new CraftPattern<>("B", 1, List.of(in("raw", 1)), "B from raw");
        var targetFromA = new CraftPattern<>("target", 1, List.of(in("A", 1)), "target from A");
        var graph = CraftGraph.<String>builder().pattern(aFromB).pattern(bFromA)
                .pattern(bFromRaw).pattern(targetFromA).stock("raw", 1).build();
        var index = PrimaryInputIndex.build(graph, "target");
        var result = V3ProducibilityOrientationSearch.search(graph, "target", 1, index,
                new CraftPlannerV3.Budget(20_000));

        assertNotNull(result.plan());
        assertTrue(result.plan().feasible());
        assertEquals(1, result.orientations());
        assertTrue(result.retainedPatterns() < index.patternCount);
        assertTrue(result.plan().firings().containsKey(bFromRaw));
        assertFalse(result.plan().firings().containsKey(bFromA));
        var replayed = CraftPlannerV3.replay(graph, result.plan().firings(), "target", 1);
        assertNotNull(replayed);
        assertTrue(replayed.feasible());
    }

    @Test
    void orientedCycleUsesV3JointProductSearchForARequiredByproduct() {
        var aFromB = new CraftPattern<>("A", 1, List.of(in("B", 1)),
                List.of(CraftOutput.of("slag", 1)), "A from B");
        var bFromA = new CraftPattern<>("B", 1, List.of(in("A", 1)), "B from A");
        var bFromRaw = new CraftPattern<>("B", 1, List.of(in("raw", 1)), "B from raw");
        var targetFromAAndSlag = new CraftPattern<>("target", 1,
                List.of(in("A", 1), in("slag", 1)), "target from A and slag");
        var graph = CraftGraph.<String>builder().pattern(aFromB).pattern(bFromA).pattern(bFromRaw)
                .pattern(targetFromAAndSlag).stock("raw", 1).build();
        // This is the DAG view obtained by cutting B <- A. Verify V3's joint-output solver can
        // solve that view before exercising the producibility-ranked orchestration end to end.
        var oriented = CraftGraph.<String>builder().pattern(aFromB).pattern(bFromRaw)
                .pattern(targetFromAAndSlag).stock("raw", 1).build();
        var orientedIndex = PrimaryInputIndex.build(oriented, "target");
        var joint = V3BulkMix.tryJoint(oriented, "target", 1, orientedIndex,
                new CraftPlannerV3.Budget(65_536));
        assertNotNull(joint);
        assertTrue(joint.feasible());

        var result = V3ProducibilityOrientationSearch.search(graph, "target", 1,
                PrimaryInputIndex.build(graph, "target"), new CraftPlannerV3.Budget(65_536));

        assertNotNull(result.plan());
        assertTrue(result.plan().feasible());
        assertEquals(joint.executionCount(), result.plan().executionCount());
        assertTrue(result.plan().firings().containsKey(bFromRaw));
        assertFalse(result.plan().firings().containsKey(bFromA));
        var replayed = CraftPlannerV3.replay(graph, result.plan().firings(), "target", 1);
        assertNotNull(replayed);
        assertTrue(replayed.feasible());
    }

    @Test
    void statefulCycleIsLeftToItsDedicatedPlanner() {
        var loop = new CraftPattern<>("A", 1, List.of(CraftInput.returned("tool", 1)), "loop");
        var graph = CraftGraph.<String>builder().pattern(loop)
                .pattern("tool", 1, List.of(in("A", 1))).stock("tool", 1).build();
        var index = PrimaryInputIndex.build(graph, "A");
        var budget = new CraftPlannerV3.Budget(20_000);
        var result = V3ProducibilityOrientationSearch.search(graph, "A", 1, index,
                budget);

        assertNull(result.plan());
        assertEquals(0, result.orientations());
        assertEquals(0, budget.used);
    }

    @Test
    void retriesWithStockSeededReadinessWhenAStockedCycleMemberStartsTheRing() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(in("B", 1)))
                .pattern("B", 1, List.of(in("A", 1)))
                .pattern("target", 1, List.of(in("B", 1)))
                .stock("A", 1)
                .build();
        var index = PrimaryInputIndex.build(graph, "target");

        var result = V3ProducibilityOrientationSearch.search(graph, "target", 1, index,
                new CraftPlannerV3.Budget(65_536));

        assertNotNull(result.plan(), result::toString);
        assertEquals(2, result.orientations(), result::toString);
        assertTrue(result.plan().feasible(), result::toString);
        var replayed = CraftPlannerV3.replay(graph, result.plan().firings(), "target", 1);
        assertNotNull(replayed, result::toString);
        assertTrue(replayed.feasible(), result::toString);
    }

    @Test
    void rankedViewCutoffDoesNotReturnAPlanOrConsumeBeyondItsAllowance() {
        var graph = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(in("B", 1)), List.of(CraftOutput.of("slag", 1)))
                .pattern("B", 1, List.of(in("A", 1)))
                .pattern("B", 1, List.of(in("raw", 1)))
                .pattern("target", 1, List.of(in("A", 1)))
                .stock("raw", 1).build();
        var index = PrimaryInputIndex.build(graph, "target");
        int allowance = 10;
        var budget = new CraftPlannerV3.Budget(allowance);
        var result = V3ProducibilityOrientationSearch.search(graph, "target", 1, index,
                budget);

        assertNull(result.plan());
        assertTrue(result.cutoff());
        assertTrue(result.orientations() <= 1);
        assertTrue(budget.used <= allowance);
    }

}
