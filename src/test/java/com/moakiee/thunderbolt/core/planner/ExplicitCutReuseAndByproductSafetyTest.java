package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies equivalence of explicit-cut CycleAnalysis/stableRank reuse and
 * deduplicated UnorderedByproductSafety.protect checks.
 */
class ExplicitCutReuseAndByproductSafetyTest {

    @Test
    void explicitCutReuseMatchesFreshCompilationAcrossTieBreakersAndSeeds() throws Exception {
        Random random = new Random(2026112901L);
        for (int trial = 0; trial < 48; trial++) {
            int ringSize = 4 + random.nextInt(5);
            var builder = CraftGraph.<String>builder();
            List<String> nodes = new ArrayList<>(ringSize);
            for (int i = 0; i < ringSize; i++) nodes.add("N" + i);
            // Target pulls multiple ring nodes at equal depth to exercise stableRank tie-breaking.
            List<CraftInput<String>> targetInputs = new ArrayList<>();
            int pullCount = 2 + random.nextInt(Math.min(4, ringSize));
            for (int i = 0; i < pullCount; i++) {
                targetInputs.add(CraftInput.of(nodes.get(random.nextInt(ringSize)), 1));
            }
            builder.pattern("T", 1, targetInputs);
            // Bidirectional ring + random internal cross-chords & external leaves.
            for (int i = 0; i < ringSize; i++) {
                String cur = nodes.get(i);
                String next = nodes.get((i + 1) % ringSize);
                String prev = nodes.get((i + ringSize - 1) % ringSize);
                builder.pattern(cur, 1, List.of(CraftInput.of(next, 1)));
                builder.pattern(cur, 1, List.of(CraftInput.of(prev, 1)));
                if (random.nextBoolean()) {
                    String other = nodes.get((i + 2) % ringSize);
                    String raw = "raw_" + i;
                    builder.pattern(cur, 1, List.of(CraftInput.of(other, 1), CraftInput.of(raw, 1)));
                    if (random.nextBoolean()) builder.stock(raw, 5L);
                }
                if (random.nextBoolean()) {
                    builder.stock(cur, 2L + random.nextInt(4));
                }
            }
            CraftGraph<String> graph = builder.build();
            CycleAnalysis<String> sharedCycles = CycleAnalysis.analyze(graph, "T");
            Map<String, Integer> expectedStableRank = referenceStableRank(graph, "T");

            // Test multiple priority root subsets reusing the same CycleAnalysis and lazy stableRank.
            Map<String, Integer> cachedStableRank = null;
            for (int round = 0; round < Math.min(4, ringSize); round++) {
                List<String> roots = round == 0
                        ? List.of(nodes.get(round))
                        : List.of(nodes.get(round), nodes.get((round + 1) % ringSize));

                BuildDagSnapshot fresh = runBuildDag(graph, "T", roots, null, null);
                BuildDagSnapshot reused = runBuildDag(graph, "T", roots, sharedCycles, cachedStableRank);
                if (cachedStableRank == null) {
                    cachedStableRank = reused.stableRank();
                    assertNotNull(cachedStableRank);
                    assertEquals(expectedStableRank, cachedStableRank, "trial=" + trial);
                } else {
                    assertSame(cachedStableRank, reused.stableRank(), "stableRank instance must be reused");
                }
                assertEquals(fresh.explicitCutMembers(), reused.explicitCutMembers(),
                        "explicitCutMembers mismatch trial=" + trial + " round=" + round);
                assertEquals(fresh.explicitCutRanks(), reused.explicitCutRanks(),
                        "explicitCutRanks mismatch trial=" + trial + " round=" + round);
                assertEquals(fresh.explicitRankMembers(), reused.explicitRankMembers(),
                        "explicitRankMembers mismatch trial=" + trial + " round=" + round);
                assertEquals(fresh.patternsByOutput(), reused.patternsByOutput(),
                        "patternsByOutput mismatch trial=" + trial + " round=" + round);
                assertEquals(fresh.postOrder(), reused.postOrder(),
                        "postOrder mismatch trial=" + trial + " round=" + round);
                assertEquals(fresh.items(), reused.items(),
                        "items mismatch trial=" + trial + " round=" + round);
            }
        }
    }

    @Test
    void indexedDagPreservesDiscoveryOrderWithPendingSiblingsCutsAndAuxiliaryKeys() throws Exception {
        var builder = CraftGraph.<String>builder();
        var root = new ArrayList<CraftInput<String>>();
        root.add(CraftInput.of("A", 1));
        root.add(CraftInput.of("B", 1));
        for (int i = 0; i < 300; i++) root.add(CraftInput.of("raw-" + i, 1));
        builder.pattern("T", 1, root);
        var repeated = new CraftPattern<>("A", 1,
                List.of(CraftInput.of("C", 1), CraftInput.of("raw-5", 1), CraftInput.of("B", 1)), new Object());
        var rejected = new CraftPattern<>("C", 1, List.of(CraftInput.of("A", 1),
                CraftInput.of("T", 1), CraftInput.returned("late-seed", 1)), new Object());
        builder.pattern(repeated).pattern(repeated)
                .pattern(rejected).pattern("C", 1, List.of(CraftInput.of("raw-1", 1)))
                .pattern("B", 1, List.of(CraftInput.of("raw-3", 1)))
                .pattern("outside", 1, List.of(CraftInput.of("raw-9", 1), CraftInput.of("aux", 1),
                        CraftInput.of("B", 1), CraftInput.of("aux", 1)));
        CraftGraph<String> graph = builder.build();
        var inputIndex = PrimaryInputIndex.scanReachable(graph, "T", 8_192).index();
        assertNotNull(inputIndex);
        assertFalse(inputIndex.keyIds.containsKey("outside"));
        assertFalse(inputIndex.keyIds.containsKey("aux"));

        for (var roots : List.of(List.<String>of(), List.of("outside"), List.of("C", "outside"))) {
            for (boolean ranked : List.of(false, true)) {
                var original = runBuildDag(graph, "T", roots, null, null, null, ranked);
                var indexed = runBuildDag(graph, "T", roots, null, null, inputIndex, ranked);
                assertEquals(original.patternsByOutput(), indexed.patternsByOutput());
                assertEquals(original.cutOutputs(), indexed.cutOutputs());
                assertEquals(original.returnedSeeds(), indexed.returnedSeeds());
                assertEquals(original.postOrder(), indexed.postOrder());
                assertEquals(List.copyOf(original.items()), List.copyOf(indexed.items()));
                assertEquals(original.explicitCutRanks(), indexed.explicitCutRanks());
                if (roots.isEmpty() && !ranked) {
                    assertEquals(List.of(repeated, repeated), indexed.patternsByOutput().get("A"));
                    assertTrue(indexed.returnedSeeds().contains("late-seed"));
                    assertFalse(indexed.patternsByOutput().get("C").contains(rejected));
                }
                if (roots.contains("outside")) assertTrue(indexed.postOrder().contains("aux"));
            }
        }
    }

    @Test
    void unorderedByproductSafetyFastPathsNonByproductGraphWithoutScanningFirings() {
        CraftPattern<String> p = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 2)), "p");
        CraftGraph<String> noByproducts = CraftGraph.<String>builder()
                .pattern(p)
                .stock("raw", 10L)
                .build();
        assertFalse(noByproducts.hasByproducts());

        AtomicInteger firingTouches = new AtomicInteger();
        Map<CraftPattern<String>, Long> spyFirings = countingMap(Map.of(p, 3L), firingTouches);
        CraftPlan<String> plan = new CraftPlan<>(
                true, true, spyFirings, Map.of("raw", 6L), Map.of(), Map.of(), Map.of("T", 3L), 2, false);

        CraftPlan<String> result = UnorderedByproductSafety.protect(noByproducts, plan, "T", 3L);
        assertSame(plan, result);
        assertEquals(0, firingTouches.get(), "non-byproduct graph must return before inspecting firings");
    }

    @Test
    void finishProtectedSkipsSecondCheckOnlyForSameFeasiblePlanAndRetainsCheckOtherwise() throws Exception {
        CraftPattern<String> producer = new CraftPattern<>(
                "A", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("bp", 1)), "prod");
        CraftPattern<String> root = new CraftPattern<>(
                "T", 1, List.of(CraftInput.of("A", 1)), "root");
        CraftGraph<String> bpGraph = CraftGraph.<String>builder()
                .pattern(producer)
                .pattern(root)
                .stock("raw", 10L)
                .build();
        assertTrue(bpGraph.hasByproducts());

        // 1. Same feasible plan returned by protect -> finishProtected skips second protect call.
        AtomicInteger sameTouches = new AtomicInteger();
        Map<CraftPattern<String>, Long> sameFirings = countingMap(Map.of(producer, 2L, root, 2L), sameTouches);
        CraftPlan<String> unchanged = new CraftPlan<>(
                true, true, sameFirings, Map.of("raw", 2L), Map.of(), Map.of(), Map.of("T", 2L), 3, false);
        PlanningResult<String> skipped = invokeFinishProtected(bpGraph, unchanged, unchanged, "T", 2L);
        assertSame(unchanged, skipped.plan());
        assertEquals(0, sameTouches.get(), "finishProtected must skip protect when same feasible instance returned");

        // 2. Newly constructed plan (protectedPlan != rawPlan) -> finishProtected retains protect check.
        AtomicInteger newPlanTouches = new AtomicInteger();
        Map<CraftPattern<String>, Long> newFirings = countingMap(Map.of(producer, 2L, root, 2L), newPlanTouches);
        CraftPlan<String> raw = new CraftPlan<>(
                true, true, Map.of(producer, 2L, root, 2L), Map.of("raw", 2L),
                Map.of(), Map.of(), Map.of("T", 2L), 3, false);
        CraftPlan<String> rebuilt = new CraftPlan<>(
                true, true, newFirings, Map.of("raw", 2L),
                Map.of(), Map.of(), Map.of("T", 2L), 3, false);
        assertNotSame(raw, rebuilt);
        PlanningResult<String> rechecked = invokeFinishProtected(bpGraph, raw, rebuilt, "T", 2L);
        assertTrue(rechecked.plan().feasible());
        assertTrue(newPlanTouches.get() > 0, "finishProtected must retain protect for newly constructed plans");

        // 3. Regular finish() (replenishment / projection restore / fallback) always invokes protect.
        AtomicInteger finishTouches = new AtomicInteger();
        Map<CraftPattern<String>, Long> finishFirings = countingMap(Map.of(producer, 2L, root, 2L), finishTouches);
        CraftPlan<String> otherPathPlan = new CraftPlan<>(
                true, true, finishFirings, Map.of("raw", 2L), Map.of(), Map.of(), Map.of("T", 2L), 3, false);
        PlanningResult<String> finished = invokeFinish(bpGraph, otherPathPlan, "T", 2L);
        assertTrue(finished.plan().feasible());
        assertTrue(finishTouches.get() > 0, "regular finish() must always retain UnorderedByproductSafety.protect");
    }

    @Test
    void endToEndByproductReserveDrawingStillProducesSafeFeasiblePlan() {
        // Producer returns seed as byproduct; competing consumer Q draws seed directly.
        // Planning must still reserve the live seed via protect and remain feasible with enough stock.
        long n = 5L;
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .stock("seed", n + 1)
                .pattern("P", 1, List.of(CraftInput.of("seed", 1)), List.of(CraftOutput.of("seed", 1)))
                .pattern("Q", 1, List.of(CraftInput.of("seed", 1)))
                .pattern("T", 1, List.of(CraftInput.of("P", 1), CraftInput.of("Q", 1)))
                .build();
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "T", n);
        assertTrue(plan.feasible(), () -> "expected feasible plan, got " + plan);
        assertEquals(n + 1, plan.usedStock().get("seed"));
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "T", n));
    }

    private static Map<String, Integer> referenceStableRank(CraftGraph<String> graph, String target) {
        Map<String, Integer> stableRank = new LinkedHashMap<>();
        Deque<String> visit = new ArrayDeque<>();
        stableRank.put(target, 0);
        visit.add(target);
        while (!visit.isEmpty()) {
            for (CraftPattern<String> pattern : graph.patternsFor(visit.removeFirst())) {
                for (CraftInput<String> input : pattern.inputs()) {
                    if (!stableRank.containsKey(input.key())) {
                        stableRank.put(input.key(), stableRank.size());
                        visit.addLast(input.key());
                    }
                }
            }
        }
        return stableRank;
    }

    private record BuildDagSnapshot(
            Map<String, Set<String>> explicitCutMembers,
            Map<String, Integer> explicitCutRanks,
            Map<String, Set<String>> explicitRankMembers,
            Map<String, List<CraftPattern<String>>> patternsByOutput,
            List<String> postOrder,
            Set<String> items,
            Map<String, Integer> stableRank,
            Set<String> cutOutputs,
            Set<String> returnedSeeds) {}

    private static BuildDagSnapshot runBuildDag(
            CraftGraph<String> graph, String target, List<String> priorityRoots,
            CycleAnalysis<String> cycleAnalysis, Map<String, Integer> stableRank) throws Exception {
        return runBuildDag(graph, target, priorityRoots, cycleAnalysis, stableRank, null, false);
    }

    @SuppressWarnings("unchecked")
    private static BuildDagSnapshot runBuildDag(
            CraftGraph<String> graph, String target, List<String> priorityRoots,
            CycleAnalysis<String> cycleAnalysis, Map<String, Integer> stableRank,
            PrimaryInputIndex<String> inputIndex, boolean ranked) throws Exception {
        Class<?> diagType = Class.forName(CraftPlannerV2.class.getName() + "$DiagnosticsCollector");
        Class<?> budgetType = Class.forName(CraftPlannerV2.class.getName() + "$SearchBudget");
        Class<?> sharedBudgetType = Class.forName(CraftPlannerV2.class.getName() + "$SharedCounterBudget");
        Constructor<?> diagCtor = diagType.getDeclaredConstructor(
                int.class, int.class, CraftPlannerV2.PlanningSession.class);
        diagCtor.setAccessible(true);
        Object diag = diagCtor.newInstance(1000, 1000, new CraftPlannerV2.PlanningSession<String>());

        Constructor<?> sharedCtor = sharedBudgetType.getDeclaredConstructor(int.class);
        sharedCtor.setAccessible(true);
        Object sharedBudget = sharedCtor.newInstance(10_000);
        Constructor<?> budgetCtor = budgetType.getDeclaredConstructor(int.class, sharedBudgetType, diagType);
        budgetCtor.setAccessible(true);
        Object searchBudget = budgetCtor.newInstance(10_000, sharedBudget, diag);

        Constructor<CraftPlannerV2> plannerCtor = CraftPlannerV2.class.getDeclaredConstructor(
                CraftGraph.class, int.class, budgetType,
                BoundedIntegerLinearSolver.WorkBudget.class, diagType);
        plannerCtor.setAccessible(true);
        CraftPlannerV2<String> planner = (CraftPlannerV2<String>) plannerCtor.newInstance(
                graph, CraftPlannerV2.DEFAULT_VISIT_CAP, searchBudget,
                BoundedIntegerLinearSolver.WorkBudget.unlimited(), diag);

        setField(planner, "objectiveDistances", PlannerGraphHelpers.shortestInputDistances(graph, target));
        setField(planner, "explicitCuts", !priorityRoots.isEmpty());
        setField(planner, "producibilityRanked", ranked);
        setField(planner, "explicitCutCycleAnalysis", cycleAnalysis);
        setField(planner, "explicitCutStableRank", stableRank);

        List<String> postOrder = new ArrayList<>();
        Set<String> items = new LinkedHashSet<>();
        Method buildDag = CraftPlannerV2.class.getDeclaredMethod(
                "buildDag", Object.class, List.class, List.class, Set.class, PrimaryInputIndex.class);
        buildDag.setAccessible(true);
        buildDag.invoke(planner, target, priorityRoots, postOrder, items, inputIndex);

        return new BuildDagSnapshot(
                (Map<String, Set<String>>) getField(planner, "explicitCutMembers"),
                (Map<String, Integer>) getField(planner, "explicitCutRanks"),
                (Map<String, Set<String>>) getField(planner, "explicitRankMembers"),
                (Map<String, List<CraftPattern<String>>>) getField(planner, "patternsByOutput"),
                postOrder,
                items,
                (Map<String, Integer>) getField(planner, "explicitCutStableRank"),
                (Set<String>) getField(planner, "cutOutputs"),
                (Set<String>) getField(planner, "ordinaryReturnedSeedKeys"));
    }

    @SuppressWarnings("unchecked")
    private static PlanningResult<String> invokeFinishProtected(
            CraftGraph<String> graph, CraftPlan<String> raw, CraftPlan<String> protectedPlan,
            String target, long amount) throws Exception {
        Class<?> diagType = Class.forName(CraftPlannerV2.class.getName() + "$DiagnosticsCollector");
        Class<?> budgetType = Class.forName(CraftPlannerV2.class.getName() + "$SearchBudget");
        Class<?> sharedBudgetType = Class.forName(CraftPlannerV2.class.getName() + "$SharedCounterBudget");
        var session = new CraftPlannerV2.PlanningSession<String>();
        Constructor<?> diagCtor = diagType.getDeclaredConstructor(
                int.class, int.class, CraftPlannerV2.PlanningSession.class);
        diagCtor.setAccessible(true);
        Object diag = diagCtor.newInstance(1000, 1000, session);
        Constructor<?> sharedCtor = sharedBudgetType.getDeclaredConstructor(int.class);
        sharedCtor.setAccessible(true);
        Object sharedBudget = sharedCtor.newInstance(10_000);
        Constructor<?> budgetCtor = budgetType.getDeclaredConstructor(int.class, sharedBudgetType, diagType);
        budgetCtor.setAccessible(true);
        Object budget = budgetCtor.newInstance(10_000, sharedBudget, diag);

        Method m = CraftPlannerV2.class.getDeclaredMethod(
                "finishProtected", CraftPlan.class, CraftPlan.class, diagType, budgetType,
                long.class, CraftGraph.class, Object.class, long.class, CraftPlannerV2.PlanningSession.class);
        m.setAccessible(true);
        return (PlanningResult<String>) m.invoke(
                null, raw, protectedPlan, diag, budget, System.nanoTime(), graph, target, amount, session);
    }

    @SuppressWarnings("unchecked")
    private static PlanningResult<String> invokeFinish(
            CraftGraph<String> graph, CraftPlan<String> plan, String target, long amount) throws Exception {
        Class<?> diagType = Class.forName(CraftPlannerV2.class.getName() + "$DiagnosticsCollector");
        Class<?> budgetType = Class.forName(CraftPlannerV2.class.getName() + "$SearchBudget");
        Class<?> sharedBudgetType = Class.forName(CraftPlannerV2.class.getName() + "$SharedCounterBudget");
        var session = new CraftPlannerV2.PlanningSession<String>();
        Constructor<?> diagCtor = diagType.getDeclaredConstructor(
                int.class, int.class, CraftPlannerV2.PlanningSession.class);
        diagCtor.setAccessible(true);
        Object diag = diagCtor.newInstance(1000, 1000, session);
        Constructor<?> sharedCtor = sharedBudgetType.getDeclaredConstructor(int.class);
        sharedCtor.setAccessible(true);
        Object sharedBudget = sharedCtor.newInstance(10_000);
        Constructor<?> budgetCtor = budgetType.getDeclaredConstructor(int.class, sharedBudgetType, diagType);
        budgetCtor.setAccessible(true);
        Object budget = budgetCtor.newInstance(10_000, sharedBudget, diag);

        Method m = CraftPlannerV2.class.getDeclaredMethod(
                "finish", CraftPlan.class, diagType, budgetType,
                long.class, CraftGraph.class, Object.class, long.class, CraftPlannerV2.PlanningSession.class);
        m.setAccessible(true);
        return (PlanningResult<String>) m.invoke(
                null, plan, diag, budget, System.nanoTime(), graph, target, amount, session);
    }

    private static <K, V> Map<K, V> countingMap(Map<K, V> delegate, AtomicInteger touches) {
        return new AbstractMap<>() {
            @Override
            public boolean isEmpty() {
                touches.incrementAndGet();
                return delegate.isEmpty();
            }

            @Override
            public Set<Entry<K, V>> entrySet() {
                touches.incrementAndGet();
                return delegate.entrySet();
            }
        };
    }

    private static void setField(Object owner, String name, Object value) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(owner, value);
    }

    private static Object getField(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }
}
