package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class FeasibleConsumptionOptimizerTest {
    @Test
    void alternativeLimitIsLocalToOnePassEvenWithASharedIndex() {
        var builder = CraftGraph.<String>builder().stock("raw", 100)
                .pattern("T", 1, List.of(CraftInput.of("part", 1)));
        for (int cost = 12; cost > 0; cost--)
            builder.pattern(CraftPattern.weighted("part", 1, List.of(CraftInput.of("raw", 1)),
                    List.of(), "part-" + cost, cost));
        var graph = builder.build();
        var initial = MaterialDagReplay.tryPlan(graph, Map.of(graph.patternsFor("T").get(0), 10L,
                graph.patternsFor("part").get(0), 10L), "T", 10);
        assertNotNull(initial);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        for (int width : new int[] {2, 4, 8, 2}) {
            var alternatives = new AtomicInteger();
            var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 10, initial, 8, projected -> {
                alternatives.accumulateAndGet(projected.patternsFor("part").size(), Math::max);
                return initial;
            }, cache, work -> true, width);
            assertSame(initial, result.plan());
            assertEquals(width, alternatives.get());
            assertTrue(result.probes() <= 8);
        }
    }

    private static CraftGraph<String> jointGraph(long mainStock, long oreStock, boolean alternateAnchor) {
        var inputs = List.of(CraftInput.of("ore", 3));
        Object source = new Object();
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(CraftInput.of("main", 1), CraftInput.of("side", 1),
                        CraftInput.of("exact", 1), CraftInput.of("tag", 1)))
                .pattern(CraftPattern.weighted("main", 1, inputs, List.of(CraftOutput.of("side", 1)), source, 3))
                .pattern(CraftPattern.weighted("side", 1, List.of(CraftInput.of("ore", 2)), List.of(), null, 4))
                .pattern(CraftPattern.tagConversion("exact", "tag", "exact"))
                .pattern(CraftPattern.tagConversion("alternate", "tag", "alternate"))
                .stock("main", mainStock).stock("ore", oreStock).stock("exact", 8).stock("alternate", 8);
        if (alternateAnchor)
            graph.pattern(CraftPattern.weighted("side", 1, inputs, List.of(CraftOutput.of("main", 1)), source, 3));
        return graph.build();
    }

    @Test
    void sharedPropagationMatchesColdSearchAcrossDifferentCapsQuantitiesAndSnapshots() {
        var shared = new FeasibleConsumptionOptimizer.PropagationCache();
        var index = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var graph = jointGraph(8, 24, false);
        var restricted = graph.withStockLimits(Map.of("main", 2L, "ore", 24L, "exact", 8L, "alternate", 8L));
        int total = 0;
        for (var snapshot : List.of(graph, restricted, graph)) {
            for (int amount : new int[] {8, 6, 8}) {
                for (int main : new int[] {0, 2, 1, 2}) {
                    var stock = Map.of("main", (long) main, "ore", 24L, "exact", 8L, "alternate", 8L);
                    var seed = baseline(snapshot.withStockLimits(stock), "target", amount);
                    assertTrue(seed.feasible());
                    for (boolean detours : new boolean[] {false, true}) {
                        var cold = FeasibleConsumptionOptimizer.optimizeRegions(snapshot, "target", amount, seed,
                                8, reduced -> baseline(reduced, "target", amount),
                                new FeasibleConsumptionOptimizer.IndexCache<>(), work -> true, 8, detours, null);
                        var warm = FeasibleConsumptionOptimizer.optimizeRegions(snapshot, "target", amount, seed,
                                8, reduced -> baseline(reduced, "target", amount), index, work -> true, 8, detours, shared);
                        assertEquals(cold.probes(), warm.probes());
                        assertEquals(cold.plan().firings(), warm.plan().firings());
                        assertEquals(cold.plan().usedStock(), warm.plan().usedStock());
                        assertEquals(cold.plan().executionCount(), warm.plan().executionCount());
                        assertBalance(snapshot, warm.plan(), "target", amount);
                        total += warm.probes();
                    }
                }
            }
        }
        assertTrue(total > 0);
    }

    @Test
    void jointProductionAvoidsSeparateSideRecipeWithEitherRegistrationModel() {
        for (boolean alternateAnchor : new boolean[] {false, true}) {
            for (long stock : new long[] {1, 4, 8}) {
                var graph = jointGraph(stock, 24, alternateAnchor);
                var initial = baseline(graph, "target", 8);
                assertTrue(initial.feasible());
                var result = CraftPlannerV2.planDetailed(graph, "target", 8);
                assertTrue(result.plan().feasible());
                assertBalance(graph, result.plan(), "target", 8);
                assertEquals(BigInteger.valueOf(32), result.plan().executionCount());
                assertEquals(Map.of("ore", 24L, "exact", 8L, "alternate", 8L), result.plan().usedStock());
                assertEquals(stock, graph.stock("main"));
                assertEquals(1, result.diagnostics().consumptionOptimizationProbes());
                assertEquals(1, result.diagnostics().consumptionOptimizationImprovements());
            }
        }
    }

    @Test
    void insufficientOreKeepsTheStockedMainAndSeparateSidePlan() {
        var graph = jointGraph(8, 16, false);
        var initial = baseline(graph, "target", 8);
        assertTrue(initial.feasible());
        var result = CraftPlannerV2.planDetailed(graph, "target", 8);
        assertTrue(result.plan().feasible());
        assertBalance(graph, result.plan(), "target", 8);
        assertEquals(initial.executionCount(), result.plan().executionCount());
        assertEquals(8L, result.plan().usedStock().get("main"));
        assertEquals(16L, result.plan().usedStock().get("ore"));
    }

    @Test
    void provesJointShortageBeforeCallingTheOracleWithReducedStock() {
        for (boolean alternateAnchor : new boolean[] {false, true}) {
            for (long ore : new long[] {16, 23}) {
                var graph = jointGraph(8, ore, alternateAnchor);
                var initial = baseline(graph, "target", 8);
                assertTrue(initial.feasible());
                var result = FeasibleConsumptionOptimizer.optimize(graph, "target", 8, initial, 32, projected -> {
                    assertTrue(projected.stock("main") > 0, "infeasible joint probe reached the oracle");
                    var tags = projected.patternsFor("tag");
                    if (tags.size() == 1) {
                        assertNotEquals("exact", tags.get(0).inputs().get(0).key(),
                                "the exact slot already consumes every exact member");
                    }
                    return baseline(projected, "target", 8);
                });
                assertTrue(result.pruned() > 0);
                assertBalance(graph, result.plan(), "target", 8);
                assertEquals(initial.executionCount(), result.plan().executionCount());
            }
        }
    }

    @Test
    void sharedOreIsAggregatedAfterAllowingForIntermediateStockAndBatchRounding() {
        for (long ore : new long[] {11, 12}) {
            var graph = CraftGraph.<String>builder()
                    .pattern("target", 1, List.of(CraftInput.of("main", 1), CraftInput.of("side", 1)))
                    .pattern("main", 1, List.of(CraftInput.of("washed", 1), CraftInput.of("ore", 1)),
                            List.of(CraftOutput.of("side", 1)))
                    .pattern("washed", 2, List.of(CraftInput.of("ore", 3)))
                    .pattern(CraftPattern.weighted("side", 1, List.of(CraftInput.of("ore", 1)), List.of(), null, 5))
                    .pattern(CraftPattern.weighted("side", 1, List.of(CraftInput.of("ore", 2)), List.of(), null, 6))
                    .stock("main", 6).stock("washed", 3).stock("ore", ore).build();
            var initial = baseline(graph, "target", 6);
            assertTrue(initial.feasible());
            var calls = new AtomicInteger();
            var result = FeasibleConsumptionOptimizer.optimize(graph, "target", 6, initial, 1, projected -> {
                if (projected.stock("main") == 0) calls.incrementAndGet();
                return baseline(projected, "target", 6);
            });
            assertEquals(ore == 11 ? 0 : 1, calls.get());
            assertBalance(graph, result.plan(), "target", 6);
            if (ore == 12) assertTrue(result.plan().executionCount().compareTo(initial.executionCount()) < 0);
        }
    }

    @Test
    void differentSecondarySupplyDoesNotForceThePrimaryRawCost() {
        var target = new CraftPattern<>("target", 1, List.of(CraftInput.of("main", 1), CraftInput.of("side", 1)), null);
        var separate = CraftPattern.weighted("side", 1, List.of(CraftInput.of("ore", 2)), List.of(), null, 5);
        var joint = new CraftPattern<>("side", 1, List.of(CraftInput.of("dust", 1)),
                List.of(CraftOutput.of("main", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(target).pattern(separate).pattern(joint)
                .pattern("main", 1, List.of(CraftInput.of("ore", 3)), List.of(CraftOutput.of("side", 1)))
                .stock("main", 1).stock("ore", 2).stock("dust", 1).build();
        var initial = new CraftPlan<>(true, true, Map.of(target, 1L, separate, 1L),
                Map.of("main", 1L, "ore", 2L), Map.of(), Map.of(),
                Map.of("target", 1L, "main", 1L, "side", 1L), 0, false);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "target", 1, initial, 1, projected -> {
            assertEquals(0, projected.stock("main"));
            assertEquals(1, projected.stock("dust"));
            return new CraftPlan<>(true, true, Map.of(target, 1L, joint, 1L),
                    Map.of("dust", 1L), Map.of(), Map.of(), Map.of(), 0, false);
        });
        assertEquals(1, result.improvements());
        assertBalance(graph, result.plan(), "target", 1);
    }

    @Test
    void jointProposalHonorsTheProbeBudgetAndPreservesTheOriginalOnCutoff() {
        var graph = jointGraph(8, 24, false);
        var initial = baseline(graph, "target", 8);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "target", 8, initial, 1, projected -> {
            assertEquals(0, projected.stock("main"));
            assertEquals(24, projected.stock("ore"));
            return null;
        });
        assertSame(initial, result.plan());
        assertEquals(1, result.probes());
        assertEquals(0, result.improvements());
    }

    @Test
    void configuredAllowanceMatchesTheRetainedForgeJvmOverride() {
        assertEquals(Math.max(1_000_000L,
                Long.getLong("thunderbolt.maxConsumptionOptimizationNanos", 2_800_000_000L)),
                FeasibleConsumptionOptimizer.MAX_NANOS);
    }

    @Test
    void entryIndexPreservesCostTablesForBothModes() throws ReflectiveOperationException {
        var rng = new Random(916228);
        var source = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource("host", "pool");
        for (int trial = 0; trial < 60; trial++) {
            boolean byproducts = trial % 3 != 0;
            boolean stateful = trial % 4 != 0;
            var graph = CraftGraph.<String>builder().pattern("k0", 1, List.of(CraftInput.of("k0", 1)));
            for (int k = 0; k < 24; k++) {
                String out = "k" + k;
                var first = new CraftPattern<>(out, 2, List.of(CraftInput.of("k" + (k + 1) % 24, 1)), null);
                graph.pattern(first).pattern(first);
                var inputs = new ArrayList<CraftInput<String>>();
                for (int slot = 0, slots = trial % 5 == 0 ? 35 : 6 + rng.nextInt(4); slot < slots; slot++) {
                    String in = "k" + rng.nextInt(28);
                    inputs.add(stateful && k % 5 == 0
                            ? CraftInput.returnedFrom(in, 1, source)
                            : CraftInput.of(in, slot % 2 == 0 ? Sat.SAT / 2 + 1 : 2));
                }
                var sides = new ArrayList<CraftOutput<String>>();
                if (byproducts) {
                    sides.add(CraftOutput.of(out, 1));
                    sides.add(CraftOutput.of("k" + (k + 3) % 24, 2));
                    for (int slot = 0; slot < (trial % 5 == 0 ? 34 : 2); slot++) {
                        sides.add(CraftOutput.of("side" + slot, 1));
                        // Side-only keys are numbered, and the one below becomes reachable only as an input.
                        graph.pattern("side" + slot, 1, List.of(CraftInput.of("unreachable", 1)));
                    }
                    if (k % 2 == 0) inputs.add(CraftInput.of("side0", 1));
                }
                graph.pattern(new CraftPattern<>(out, 1, inputs, sides, null));
                if (k % 7 == 0) graph.pattern(CraftPattern.tagConversion("tag" + k, out, null));
            }
            assertEntryCostTables(graph.build(), "k0");
        }
    }

    @Test
    void entryIndexPreservesSaturationAndLightweightAdmission() throws ReflectiveOperationException {
        for (int saturatedSlot = 0; saturatedSlot < 3; saturatedSlot++) {
            var graph = CraftGraph.<String>builder()
                    .pattern("target", saturatedSlot == 0 ? Sat.SAT : 1,
                            List.of(CraftInput.of("target", 1),
                                    CraftInput.of("raw", saturatedSlot == 1 ? Sat.SAT : 1)),
                            List.of(CraftOutput.of("saturated", saturatedSlot == 2 ? Sat.SAT : 1)));
            for (int k = 0; k < 90; k++) graph.pattern("target", 1, List.of(CraftInput.of("raw" + k, 1)));
            assertEntryCostTables(graph.build(), "target");
        }
        var small = CraftGraph.<String>builder().pattern("target", 1, List.of(CraftInput.of("raw", 1))).build();
        assertNull(PrimaryInputIndex.scanReachable(small, "target", 1_000).index());
    }

    private static void assertEntryCostTables(CraftGraph<String> graph, String target)
            throws ReflectiveOperationException {
        var scan = PrimaryInputIndex.scanReachable(graph, target, 100_000);
        assertNotNull(scan.index());
        for (boolean primary : new boolean[] {false, true}) {
            var original = new FeasibleConsumptionOptimizer.IndexCache<String>(primary);
            var shared = new FeasibleConsumptionOptimizer.IndexCache<String>(primary);
            for (var cache : List.of(original, shared))
                cache.expectSize(graph, target, scan.distances().size(), scan.patternCount(),
                        scan.inputCount(), scan.byproductCount());
            shared.shareEntryIndex(scan.index());
            Object expected = original.get(graph, target);
            Object actual = shared.get(graph, target);
            if (expected == null) {
                assertNull(actual);
                continue;
            }
            assertNotNull(actual);
            for (String field : List.of("keys", "ids", "choices", "choiceCount", "out", "executionCost", "outAmount",
                    "stateful", "needStart", "needKey", "useStart", "useKey", "useAmount", "selfUseAmount",
                    "zeroExternalUsePatterns", "sideStart", "sideKey", "producerStart", "producer")) {
                assertTrue(java.util.Objects.deepEquals(indexField(expected, field), indexField(actual, field)),
                        () -> "primary=" + primary + " field=" + field);
            }
            var expectedPatterns = (List<?>) indexField(expected, "patterns");
            var actualPatterns = (List<?>) indexField(actual, "patterns");
            var expectedIds = checkedPatternIds(expected);
            var actualIds = checkedPatternIds(actual);
            assertEquals(expectedPatterns.size(), actualPatterns.size());
            assertEquals(expectedIds.size(), actualIds.size());
            for (int i = 0; i < expectedPatterns.size(); i++) {
                assertSame(expectedPatterns.get(i), actualPatterns.get(i));
                assertEquals(expectedIds.get(expectedPatterns.get(i)), actualIds.get(actualPatterns.get(i)));
            }
        }
    }

    @Test
    void graftExpandsSharedDependenciesOnceIncludingPreselectedRoots() throws ReflectiveOperationException {
        int layers = 12;
        var builder = CraftGraph.<String>builder().stock("raw", 1L << layers);
        for (int level = 0; level < layers; level++) {
            var inputs = level == 0 ? List.of(CraftInput.of("raw", 1))
                    : List.of(CraftInput.of("left" + (level - 1), 1),
                            CraftInput.of("right" + (level - 1), 1));
            builder.pattern("left" + level, 1, inputs).pattern("right" + level, 1, inputs);
        }
        var graph = builder.pattern("T", 1, List.of(CraftInput.of("left" + (layers - 1), 1),
                CraftInput.of("right" + (layers - 1), 1))).build();
        var initial = baseline(graph, "T", 1);
        assertTrue(initial.feasible());
        assertBalance(graph, initial, "T", 1);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        Object index = cache.get(graph, "T");
        var search = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var constructor = search.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var state = constructor.newInstance(graph, "T", 1L, initial, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) candidate -> {
                    throw new AssertionError("unchanged graft must not enter oracle");
                }, cache, (java.util.function.IntPredicate) work -> true, null);
        var indexMember = search.getDeclaredField("index");
        indexMember.setAccessible(true);
        indexMember.set(state, index);
        var graft = search.getDeclaredMethod("graft", int[].class, CraftPlan.class);
        graft.setAccessible(true);
        var ids = checkedPatternIds(index);
        int withdrawn = ids.get(graph.patternsFor("left" + (layers / 2)).get(0));
        int[] checks = {0};
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            public long deadlineNanos() { return Long.MAX_VALUE; }
            public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot snapshot) {}
            public void checkpoint() {
                assertTrue(++checks[0] <= 8 * layers, "shared graft traversal must be linear");
            }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertEquals(false, graft.invoke(state, new int[] {withdrawn}, initial));
            assertTrue(checks[0] >= 2 * layers);
            checks[0] = 0;
            int targetRoute = (Integer) ids.get(graph.patternsFor("T").get(0));
            assertEquals(false, graft.invoke(state, new int[] {targetRoute}, initial));
        }
        // The withdrawal root is preselected before traversal, but its upstream cone still needs visiting.
        assertTrue(checks[0] >= 2 * layers);
    }

    @Test
    void savingStockNeverJustifiesMoreMachineExecutions() {
        var batch = new CraftPattern<>("T", 10, List.of(CraftInput.of("raw", 10)), null);
        var unit = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 1)), null);
        var initial = plan(batch, Map.of("raw", 10L));
        var cheaperButSlower = new CraftPlan<String>(true, true, Map.of(unit, 2L),
                Map.of("raw", 2L), Map.of(), Map.of(), Map.of(), 0, false);
        assertFalse(FeasibleConsumptionOptimizer.improves(initial, cheaperButSlower));
        assertTrue(FeasibleConsumptionOptimizer.improves(cheaperButSlower, plan(unit, Map.of("raw", 1L))));
    }

    @Test
    void invalidProbesNeverReplaceTheCertifiedWitness() {
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        var calls = new AtomicInteger();
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32, candidate -> {
            calls.incrementAndGet();
            return new CraftPlan<>(true, false, Map.of(), Map.of(), Map.of(), Map.of("T", 1L),
                    Map.of(), 0, false);
        }, work -> false); // Isolate oracle rejection from independently certified batch search.
        assertSame(initial, result.plan());
        assertEquals(0, result.improvements());
        assertEquals(calls.get(), result.probes());
        assertTrue(result.probes() > 0 && result.probes() <= FeasibleConsumptionOptimizer.MAX_PROBES);
    }

    @Test
    void exhaustedProbeBudgetStopsWithoutReplayingTheOracle() {
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        var calls = new AtomicInteger();
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32, candidate -> {
            calls.incrementAndGet();
            return null;
        });
        assertSame(initial, result.plan());
        assertEquals(1, calls.get());
        assertEquals(1, result.probes());
        assertEquals(0, result.improvements());
    }

    @Test
    void overdrawnCandidateCannotBecomeTheNewIncumbent() {
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32,
                candidate -> plan(graph.patternsFor("T").get(1), Map.of("raw", 11L)),
                work -> false); // A separate valid batch witness must not mask oracle rejection.
        assertSame(initial, result.plan());
        assertEquals(0, result.improvements());
    }

    @Test
    void indexCacheIsCalculationScopedAndCancellationDoesNotPublishPartialState() {
        var graph = batchGraph(1);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        try (var ignored = PlanningCancellation.limitOptionalWork(0)) {
            assertThrows(PlanningCancellation.OptionalWorkLimit.class, () -> cache.get(graph, "T"));
        }
        Object index = cache.get(graph, "T");
        assertNotNull(index);
        assertSame(index, cache.get(graph, "T"));
        assertNotSame(index, cache.get(graph.withStockLimits(Map.of("raw", 2L)), "T"));
        assertNotSame(index, cache.get(graph, "raw"));
        assertNotSame(index, cache.get(graph, "T"));
        try (var ignored = PlanningCancellation.limitOptionalWork(0)) {
            assertThrows(PlanningCancellation.OptionalWorkLimit.class, () -> cache.get(graph, "T"));
        }
    }

    @Test
    void cachedIndexRecomputesQuantityAndStockPropagation() {
        var graph = batchGraph(1);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        cache.expectSize(graph, "T", 2, 2, 2, 0);
        for (long amount : new long[] {1, 2, 1}) {
            var initial = baseline(graph, "T", amount);
            var uncached = FeasibleConsumptionOptimizer.optimize(graph, "T", amount, initial,
                    32, candidate -> baseline(candidate, "T", amount));
            var cached = FeasibleConsumptionOptimizer.optimize(graph, "T", amount, initial,
                    32, candidate -> baseline(candidate, "T", amount), cache);
            assertEquals(uncached.plan().usedStock(), cached.plan().usedStock());
            assertEquals(executions(uncached.plan()), executions(cached.plan()));
            assertBalance(graph, cached.plan(), "T", amount);
        }
    }

    @Test
    void cachedIndexDoesNotReuseMixedBatchWorkOrBudgetRejection() {
        var graph = mixedBatchGraph();
        var initial = baseline(graph, "T", 8);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var rejectedWork = new AtomicInteger();
        var denied = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 32,
                candidate -> baseline(candidate, "T", 8), cache, units -> {
                    rejectedWork.addAndGet(units);
                    return false;
                });
        assertTrue(rejectedWork.get() > 0);
        assertEquals(3, executions(denied.plan()));
        assertEquals(9, denied.plan().usedStock().get("raw"));
        assertBalance(graph, denied.plan(), "T", 8);

        for (int repeat = 0; repeat < 2; repeat++) {
            var work = new AtomicInteger();
            var accepted = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 32,
                    candidate -> baseline(candidate, "T", 8), cache, units -> {
                        work.addAndGet(units);
                        return true;
                    });
            assertTrue(work.get() > 0);
            assertEquals(3, executions(accepted.plan()));
            assertEquals(7, accepted.plan().usedStock().get("raw"));
            assertTrue(accepted.probes() <= FeasibleConsumptionOptimizer.MAX_PROBES);
            assertBalance(graph, accepted.plan(), "T", 8);
        }
    }

    @Test
    void wideGraphsStillOptimizeWhenOnlyTheLocalProbeFitsTheSearchBudget() {
        var builder = CraftGraph.<String>builder().stock("raw", 1)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)));
        // Unfunded alternatives enlarge the reachable graph, but cannot fire inside the
        // incumbent's stock limits. A useful probe only needs the direct raw -> T route.
        for (int i = 0; i < 6_000; i++) {
            builder.pattern("T", 1, List.of(CraftInput.of("unavailable" + i, 1)));
        }
        var graph = builder.build();
        assertTrue(CraftPlannerV2.reachableWorkEstimate(graph, "T") > 16_384);
        var initial = baseline(graph, "T", 1);
        assertEquals(2, executions(initial));
        var result = CraftPlannerV2.planDetailed(graph, "T", 1, CraftPlannerV2.DEFAULT_VISIT_CAP, 256);
        assertTrue(result.plan().feasible(), result::toString);
        assertEquals(1, executions(result.plan()), () -> result.diagnostics()
                + " trace=" + FeasibleConsumptionOptimizer.LAST_TRACE.get());
        assertEquals(initial.usedStock(), result.plan().usedStock());
        assertTrue(result.diagnostics().consumptionOptimizationProbes() > 0);
        assertBalance(graph, result.plan(), "T", 1);
    }

    @Test
    void insufficientSearchBudgetRetainsTheCertifiedIncumbent() {
        var graph = CraftGraph.<String>builder().stock("raw", 1)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1))).build();
        var result = CraftPlannerV2.planDetailed(graph, "T", 1, CraftPlannerV2.DEFAULT_VISIT_CAP, 1);
        assertTrue(result.plan().feasible());
        assertEquals(2, executions(result.plan()));
        assertEquals(0, result.diagnostics().consumptionOptimizationImprovements());
        assertBalance(graph, result.plan(), "T", 1);
    }

    @Test
    void priceInputsRoundOnceAfterDuplicateSlotsAreMerged() {
        long unit = 1L << 53;
        var builder = CraftGraph.<String>builder();
        for (int width : new int[]{2, 17, 33, 1, 3, 257, 2}) {
            var inputs = new ArrayList<CraftInput<String>>();
            inputs.add(CraftInput.of("ore", unit + 1L));
            for (int i = 1; i < width; i++) inputs.add(CraftInput.of("ore", 1));
            builder.pattern("T", 1, inputs);
        }
        var graph = builder.build();
        var primary = PrimaryInputIndex.build(graph, "T");
        for (boolean shared : new boolean[]{false, true}) {
            var index = ConsumptionIndex.build(graph, "T", 2, 7, 315, 0, shared, shared ? primary : null);
            assertArrayEquals(new double[]{unit + 2, unit + 17, unit + 33, unit + 1, unit + 3, unit + 257, unit + 2},
                    index.useAmount);
        }
    }

    @Test
    void narrowAndWideSlotsPreserveIndexOrderAndExactMergedAmounts() throws ReflectiveOperationException {
        var source = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource("host", "pool");
        for (int inputSlots : new int[] {16, 32, 33, 257}) {
            // The inferred container remainder adds one more normalized side-output slot.
            for (int sideSlots : new int[] {15, 31, 32, 256}) {
                var inputs = new ArrayList<>(List.of(CraftInput.returned("held", 1),
                        CraftInput.of("rawA", Sat.SAT / 2 + 1), CraftInput.returnedFrom("private", 1, source),
                        CraftInput.consumedReturning("filled", 2, "container"), CraftInput.of("rawB", 3),
                        CraftInput.of("rawA", Sat.SAT / 2 + 1)));
                while (inputs.size() < inputSlots) inputs.add(inputs.size() % 3 == 0
                        ? CraftInput.returned("held", 1) : CraftInput.of("rawB", 2));
                var sides = new ArrayList<>(List.of(CraftOutput.of("T", 2), CraftOutput.of("side", 1)));
                while (sides.size() < sideSlots) sides.add(CraftOutput.of(
                        sides.size() % 3 == 0 ? "side" : "side" + sides.size(), 1));
                var wide = new CraftPattern<>("T", 1, inputs, sides, null);
                var other = new CraftPattern<>("T", 1,
                        List.of(CraftInput.of("rawB", 1), CraftInput.of("rawA", 2)), null);
                var graph = CraftGraph.<String>builder().pattern(wide).pattern(wide).pattern(other).build();
                assertIndexSlots(ConsumptionIndex.build(graph, "T"), List.of(wide, other));
            }
        }
    }

    @Test
    void cancellationInsideWideInputAndSideLoopsDoesNotWaitForTheNextItem() throws ReflectiveOperationException {
        for (boolean sideOnly : new boolean[] {false, true}) {
            var target = new IndexCancelKey(0);
            var inputs = new ArrayList<CraftInput<IndexCancelKey>>();
            var sides = new ArrayList<CraftOutput<IndexCancelKey>>();
            for (int i = 1; i <= 4096; i++) {
                var key = new IndexCancelKey(i);
                if (sideOnly) sides.add(CraftOutput.of(key, 1));
                else inputs.add(CraftInput.of(key, 1));
            }
            var graph = CraftGraph.<IndexCancelKey>builder().pattern(target, 1, inputs, sides).build();
            IndexCancelKey.calls = 0;
            IndexCancelKey.armed = true;
            try {
                assertThrows(CancellationException.class,
                        () -> ConsumptionIndex.build(graph, target), "sideOnly=" + sideOnly);
                assertTrue(IndexCancelKey.calls < 1024,
                        "cancellation was delayed across wide slots: " + IndexCancelKey.calls);
            } finally {
                IndexCancelKey.armed = false;
                Thread.interrupted();
            }
        }
    }

    private static final class IndexCancelKey {
        private final int id;
        private static int calls;
        private static boolean armed;

        private IndexCancelKey(int id) { this.id = id; }

        @Override
        public int hashCode() {
            if (armed && ++calls == 100) Thread.currentThread().interrupt();
            return id;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IndexCancelKey key && id == key.id;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<CraftPattern<String>, Integer> checkedPatternIds(Object index)
            throws ReflectiveOperationException {
        var lookup = index.getClass().getDeclaredMethod("patternId", CraftPattern.class);
        lookup.setAccessible(true);
        var patterns = (List<CraftPattern<String>>) indexField(index, "patterns");
        var ids = new java.util.IdentityHashMap<CraftPattern<String>, Integer>();
        for (int i = 0; i < patterns.size(); i++) {
            assertEquals(i, lookup.invoke(index, patterns.get(i)));
            assertNull(ids.put(patterns.get(i), i));
        }
        return ids;
    }

    @Test
    void cancelledWideLookupCanRebuildWithoutPublishingPartialIds() throws ReflectiveOperationException {
        var graph = CraftGraph.<String>builder();
        for (int i = 0; i < 1100; i++) graph.pattern("T", 1, List.of(CraftInput.of("raw", i + 1)));
        var snapshot = graph.build();
        var index = ConsumptionIndex.build(snapshot, "T");
        var last = snapshot.patternsFor("T").get(snapshot.patternsFor("T").size() - 1);
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            int checks;
            public long deadlineNanos() { return Long.MAX_VALUE; }
            public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot snapshot) {}
            public void checkpoint() {
                if (++checks == 2) throw new CancellationException();
            }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertThrows(CancellationException.class, () -> index.patternId(last));
        }
        assertEquals(1099, index.patternId(last));
    }

    @Test
    void patternLookupPreservesRegistrationIdentityAcrossWideAndNarrowOutputs() throws ReflectiveOperationException {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("narrow", 1), CraftInput.of("wide", 1)));
        var inputs = List.of(CraftInput.of("raw", 1));
        for (int i = 0; i < 65; i++) {
            var pattern = new CraftPattern<>(i < 32 ? "narrow" : "wide", 1, inputs, "same-source");
            graph.pattern(pattern);
            if (i >= 32) graph.pattern(pattern);
        }
        var index = ConsumptionIndex.build(graph.build(), "T");
        assertEquals(66, checkedPatternIds(index).size());
        for (String key : List.of("narrow", "wide", "absent"))
            assertEquals(-1, index.patternId(new CraftPattern<>(key, 1, inputs, "same-source")));
    }

    private static Object indexField(Object index, String name) throws ReflectiveOperationException {
        var field = index.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(index);
    }

    private static List<?> indexKeyVector(Object index, String name) throws ReflectiveOperationException {
        var keys = (List<?>) indexField(index, "keys");
        return Arrays.stream((int[]) indexField(index, name)).mapToObj(keys::get).toList();
    }

    /** Independent collection/BigInteger oracle for the index's compact slot arrays. */
    private static void assertIndexSlots(Object index, List<CraftPattern<String>> patterns)
            throws ReflectiveOperationException {
        var keys = new LinkedHashSet<String>();
        keys.add("T");
        var needs = new ArrayList<String>();
        var uses = new ArrayList<String>();
        var amounts = new ArrayList<Long>();
        var sides = new ArrayList<String>();
        var needStart = new ArrayList<>(List.of(0));
        var useStart = new ArrayList<>(List.of(0));
        var sideStart = new ArrayList<>(List.of(0));
        var produced = new ArrayList<Long>();
        for (var pattern : patterns) {
            var sideKeys = new LinkedHashSet<String>();
            var totalOutput = pattern.exactOutputAmount();
            for (var side : pattern.byproducts()) {
                keys.add(side.key());
                if (side.key().equals("T")) totalOutput = totalOutput.add(side.exactAmount());
                else sideKeys.add(side.key());
            }
            var needKeys = new LinkedHashSet<String>();
            var consumed = new LinkedHashMap<String, BigInteger>();
            for (var input : pattern.inputs()) {
                keys.add(input.key());
                if (input.reusableStockSource() == null) needKeys.add(input.key());
                if (!input.returned()) consumed.merge(input.key(), input.exactAmount(), BigInteger::add);
            }
            needs.addAll(needKeys);
            consumed.forEach((key, value) -> {
                uses.add(key);
                amounts.add(value.min(BigInteger.valueOf(Sat.SAT)).longValueExact());
            });
            sides.addAll(sideKeys);
            needStart.add(needs.size());
            useStart.add(uses.size());
            sideStart.add(sides.size());
            produced.add(totalOutput.min(BigInteger.valueOf(Sat.SAT)).longValueExact());
        }
        assertEquals(new ArrayList<>(keys), indexField(index, "keys"));
        assertEquals(patterns, indexField(index, "patterns"));
        assertEquals(Map.of(patterns.get(0), 0, patterns.get(1), 1), checkedPatternIds(index));
        assertEquals(true, indexField(index, "choices"));
        assertEquals(List.of("T", "T"), indexKeyVector(index, "out"));
        assertArrayEquals(produced.stream().mapToDouble(Long::doubleValue).toArray(), (double[]) indexField(index, "outAmount"));
        assertArrayEquals(new boolean[] {true, false}, (boolean[]) indexField(index, "stateful"));
        assertEquals(needs, indexKeyVector(index, "needKey"));
        assertEquals(uses, indexKeyVector(index, "useKey"));
        assertEquals(sides, indexKeyVector(index, "sideKey"));
        assertArrayEquals(amounts.stream().mapToDouble(Long::doubleValue).toArray(), (double[]) indexField(index, "useAmount"));
        assertArrayEquals(needStart.stream().mapToInt(Integer::intValue).toArray(), (int[]) indexField(index, "needStart"));
        assertArrayEquals(useStart.stream().mapToInt(Integer::intValue).toArray(), (int[]) indexField(index, "useStart"));
        assertArrayEquals(sideStart.stream().mapToInt(Integer::intValue).toArray(), (int[]) indexField(index, "sideStart"));
        int[] producerStart = new int[keys.size() + 1];
        Arrays.fill(producerStart, 1, producerStart.length, 2);
        assertArrayEquals(producerStart, (int[]) indexField(index, "producerStart"));
        assertArrayEquals(new int[] {0, 1}, (int[]) indexField(index, "producer"));
    }

    @Test
    void targetAndStockLowerBoundsSkipBothOracleAndMixedBatchWork() {
        var graph = CraftGraph.<String>builder().stock("raw", 100)
                .pattern("T", 1_000, List.of(CraftInput.of("raw", 1)))
                .pattern("T", 500, List.of(CraftInput.of("raw", 1))).build();
        var initial = MaterialDagReplay.tryPlan(graph, Map.of(graph.patternsFor("T").get(0), 100L), "T", 100_000);
        assertNotNull(initial);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 100_000, initial, 32,
                candidate -> { throw new AssertionError("optimal target-only plan entered oracle"); },
                work -> { throw new AssertionError("optimal target-only plan entered mixed-batch work"); });
        assertSame(initial, result.plan());
        assertEquals(0, result.probes());
    }

    @Test
    void wholeInventoryPolicyReachingBothBoundsStopsBeforeFurtherSearch() {
        var graph = keroseneGraph(100);
        var initial = baseline(graph, "kerosene", 100_000);
        var calls = new AtomicInteger();
        var result = FeasibleConsumptionOptimizer.optimize(graph, "kerosene", 100_000, initial, 32,
                candidate -> {
                    assertEquals(1, calls.incrementAndGet(), "the first policy already reaches both bounds");
                    return baseline(candidate, "kerosene", 100_000);
                }, work -> { throw new AssertionError("certified target-only policy entered mixed-batch work"); });
        assertEquals(1, result.probes());
        assertEquals(100, executions(result.plan()));
        assertEquals(Map.of("darkTank", 100L), result.plan().usedStock());
    }

    @Test
    void minimumTargetFiringsAloneDoNotHideAnEqualExecutionStockSaving() {
        var graph = CraftGraph.<String>builder().stock("raw", 6)
                .pattern("T", 2, List.of(CraftInput.of("raw", 3)))
                .pattern("T", 2, List.of(CraftInput.of("raw", 1))).build();
        var initial = MaterialDagReplay.tryPlan(graph, Map.of(graph.patternsFor("T").get(0), 2L), "T", 4);
        assertNotNull(initial);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 4, initial, 32,
                candidate -> baseline(candidate, "T", 4));
        assertEquals(2, executions(result.plan()));
        assertEquals(Map.of("raw", 2L), result.plan().usedStock());
        assertTrue(result.improvements() > 0);
    }

    @Test
    void targetOnlyProofExcludesTargetStockSelfConsumptionAndSpecialRoutes() throws ReflectiveOperationException {
        var ordinary = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 1)), null);
        var initial = plan(ordinary, Map.of("raw", 1L));
        var control = CraftGraph.<String>builder().stock("raw", 1).pattern(ordinary).build();
        assertTrue(targetOnlyBound(control, "T", 1, initial));
        assertFalse(targetOnlyBound(CraftGraph.<String>builder().stock("raw", 1).stock("T", 1)
                .pattern(ordinary).build(), "T", 1, initial));
        var source = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource("host", "pool");
        var excluded = List.of(
                new CraftPattern<>("T", 2, List.of(CraftInput.of("T", 1)), null),
                new CraftPattern<>("T", 2, List.of(CraftInput.returned("tool", 1)), null),
                new CraftPattern<>("T", 2, List.of(CraftInput.finiteUse("tool", 1, 2)), null),
                new CraftPattern<>("T", 2, List.of(CraftInput.returnedFrom("tool", 1, source)), null),
                new CraftPattern<>("T", 2, List.of(CraftInput.consumedReturning("raw", 1, "container")), null),
                new CraftPattern<>("T", 2, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("side", 1)), null));
        for (var special : excluded) {
            var graph = CraftGraph.<String>builder().stock("raw", 1).pattern(ordinary).pattern(special).build();
            assertFalse(targetOnlyBound(graph, "T", 1, initial), special.toString());
        }
        var upstreamSide = CraftGraph.<String>builder().stock("raw", 1).pattern(ordinary)
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)), List.of(CraftOutput.of("T", 99))).build();
        assertFalse(targetOnlyBound(upstreamSide, "T", 1, initial));
    }

    @Test
    void targetOnlyProofSumsInventoryExactlyBeyondTheSaturationSentinel() throws ReflectiveOperationException {
        long q = Sat.SAT / 2;
        var graph = CraftGraph.<String>builder().stock("A", q).stock("B", q).stock("C", q)
                .pattern("T", 1, List.of(CraftInput.of("A", q), CraftInput.of("B", q), CraftInput.of("C", q)))
                .pattern("T", 1, List.of(CraftInput.of("A", q - 1), CraftInput.of("B", q), CraftInput.of("C", q))).build();
        var initial = MaterialDagReplay.tryPlan(graph, Map.of(graph.patternsFor("T").get(0), 1L), "T", 1);
        assertNotNull(initial);
        assertFalse(targetOnlyBound(graph, "T", 1, initial));
    }

    @Test
    void normalizedContainerRemaindersContributeToPrimaryYieldOnce() throws ReflectiveOperationException {
        var returning = List.of(
                new CraftPattern<>("T", 1, List.of(CraftInput.consumedReturning("filled", 1, "T")), null),
                new CraftPattern<>("T", 1, List.of(CraftInput.consumedReturning("filled", 2, "T")),
                        List.of(CraftOutput.of("T", 5)), null),
                new CraftPattern<>("T", 1, List.of(CraftInput.consumedReturning("filledA", 2, "T"),
                        CraftInput.consumedReturning("filledB", 3, "T")), null));
        long[] expected = {2, 6, 6};
        for (int i = 0; i < returning.size(); i++) {
            var graph = CraftGraph.<String>builder().pattern(returning.get(i))
                    .pattern("T", 2, List.of(CraftInput.of("raw", 1))).build();
            var index = ConsumptionIndex.build(graph, "T");
            assertNotNull(index);
            assertArrayEquals(new double[] {expected[i], 2}, index.outAmount);
        }
    }

    private static boolean targetOnlyBound(CraftGraph<String> graph, String target, long amount,
            CraftPlan<String> initial) throws ReflectiveOperationException {
        return FeasibleConsumptionOptimizer.targetOnlyBound(graph, target, amount, initial);
    }

    @Test
    void improvesAnAlreadyFeasibleBatchChoiceAtUnitAndTrillionScale() {
        for (long scale : new long[] {1, 1_000_000, 1_000_000_000_000L}) {
            var graph = batchGraph(scale);
            var initial = baseline(graph, "T", scale);
            assertEquals(10 * scale, initial.usedStock().get("raw"));
            var result = CraftPlannerV2.planDetailed(graph, "T", scale);
            assertTrue(result.plan().feasible());
            assertEquals(2 * scale, result.plan().usedStock().get("raw"));
            assertTrue(result.diagnostics().consumptionOptimizationImprovements() > 0);
            assertTrue(result.diagnostics().consumptionOptimizationProbes() <= 5);
            assertBalance(graph, result.plan(), "T", scale);
        }
    }

    @Test
    void equalMaterialsPreferFewerExecutions() {
        var graph = CraftGraph.<String>builder().stock("raw", 1)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1))).build();
        var initial = baseline(graph, "T", 1);
        var result = CraftPlannerV2.planDetailed(graph, "T", 1);
        assertEquals(2, executions(initial));
        assertEquals(1, executions(result.plan()));
        assertEquals(initial.usedStock(), result.plan().usedStock());
        assertBalance(graph, result.plan(), "T", 1);
    }

    @Test
    void equalExecutionsDoNotExchangeIronForDiamonds() {
        var graph = CraftGraph.<String>builder().stock("iron", 100).stock("diamond", 1)
                .pattern("T", 1, List.of(CraftInput.of("iron", 8)))
                .pattern("T", 1, List.of(CraftInput.of("diamond", 1))).build();
        var initial = baseline(graph, "T", 1);
        assertEquals(Map.of("iron", 8L), initial.usedStock());
        var result = CraftPlannerV2.plan(graph, "T", 1);
        assertEquals(initial.usedStock(), result.usedStock());
        assertBalance(graph, result, "T", 1);
    }

    @Test
    void issue5UsesPreviouslyUntouchedStockToReplaceAStockFreeRoute() {
        var graph = keroseneGraph(100);
        var initial = baseline(graph, "kerosene", 100_000);
        assertTrue(initial.feasible());
        assertTrue(initial.usedStock().isEmpty());
        assertEquals(373_341, executions(initial));

        var result = CraftPlannerV2.planDetailed(graph, "kerosene", 100_000);
        assertTrue(result.plan().feasible());
        assertEquals(100, executions(result.plan()));
        assertEquals(Map.of("darkTank", 100L), result.plan().usedStock());
        assertTrue(result.diagnostics().consumptionOptimizationImprovements() > 0);
        assertBalance(graph, result.plan(), "kerosene", 100_000);
    }

    @Test
    void issue5OptimizesStockFreeAlternativesWithoutAnyInventory() {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("T", 1_000, List.of(CraftInput.of("B", 1)))
                .pattern("A", 1, List.of())
                .pattern("B", 1, List.of()).build();
        var initial = baseline(graph, "T", 100_000);
        assertEquals(200_000, executions(initial));
        var result = CraftPlannerV2.plan(graph, "T", 100_000);
        assertTrue(result.feasible());
        assertEquals(200, executions(result));
        assertTrue(result.usedStock().isEmpty());
        assertBalance(graph, result, "T", 100_000);
    }

    @Test
    void issue5CannotOverdrawTheNewlyAvailableStock() {
        for (long tanks : new long[] {0, 1, 99}) {
            var graph = keroseneGraph(tanks);
            var initial = baseline(graph, "kerosene", 100_000);
            var result = CraftPlannerV2.plan(graph, "kerosene", 100_000);
            assertTrue(result.feasible());
            assertTrue(executions(result) <= executions(initial));
            assertTrue(result.usedStock().getOrDefault("darkTank", 0L) <= tanks);
            assertBalance(graph, result, "kerosene", 100_000);
        }
    }

    @Test
    void fewerExecutionsMayUseMoreOfAnExistingMaterial() {
        var graph = CraftGraph.<String>builder().stock("raw", 100)
                .pattern("T", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("T", 100, List.of(CraftInput.of("raw", 100))).build();
        var initial = baseline(graph, "T", 10);
        assertEquals(10, initial.usedStock().get("raw"));
        var result = CraftPlannerV2.plan(graph, "T", 10);
        assertTrue(result.feasible());
        assertEquals(1, executions(result));
        assertEquals(100, result.usedStock().get("raw"));
        assertBalance(graph, result, "T", 10);
    }

    @Test
    void fewerExecutionsStillRequireValidInventoryDraws() {
        var graph = keroseneGraph(100);
        var initial = baseline(graph, "kerosene", 100_000);
        for (long invalid : new long[] {-1, 101}) {
            var candidate = plan(graph.patternsFor("kerosene").get(1), Map.of("darkTank", invalid));
            var result = FeasibleConsumptionOptimizer.optimize(graph, "kerosene", 100_000,
                    initial, 1, ignored -> candidate);
            assertSame(initial, result.plan());
            assertEquals(0, result.improvements());
        }
    }

    private static CraftGraph<String> keroseneGraph(long tanks) {
        return CraftGraph.<String>builder().stock("darkTank", tanks)
                .pattern("kerosene", 3, List.of(CraftInput.of("oilTag", 10)))
                .pattern("kerosene", 1_000, List.of(CraftInput.of("darkTank", 1)))
                .pattern("oilTag", 1, List.of(CraftInput.of("oil", 1)))
                .pattern("oil", 50, List.of()).build();
    }

    @Test
    void reducingDrawsMustNotIncreaseNetConsumptionByDiscardingReturns() {
        var returning = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 3)),
                List.of(CraftOutput.of("A", 2)), null);
        var consuming = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 2)), null);
        assertFalse(FeasibleConsumptionOptimizer.improves(plan(returning, Map.of("A", 3L)),
                plan(consuming, Map.of("A", 2L))));
    }

    @Test
    void ordinaryBranchesCanImproveWithoutChangingDurabilityUse() {
        var graph = CraftGraph.<String>builder().stock("raw", 100).stock("tool", 1)
                .pattern("T", 1, List.of(CraftInput.of("P", 1), CraftInput.finiteUse("tool", 1, 5)))
                .pattern("P", 10, List.of(CraftInput.of("raw", 10)))
                .pattern("P", 1, List.of(CraftInput.of("raw", 2))).build();
        var initial = baseline(graph, "T", 1);
        var result = CraftPlannerV2.plan(graph, "T", 1);
        assertTrue(result.feasible());
        assertEquals(2, result.usedStock().get("raw"));
        assertEquals(initial.usedStock().get("tool"), result.usedStock().get("tool"));
        assertEquals(initial.firings().get(graph.patternsFor("T").get(0)),
                result.firings().get(graph.patternsFor("T").get(0)));
    }

    @Test
    void optionalTimeoutRetainsTheLatestCompletedWitness() {
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        var better = plan(graph.patternsFor("T").get(1), Map.of("raw", 2L));
        var calls = new AtomicInteger();
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32, candidate -> {
            if (calls.incrementAndGet() == 1) return better;
            try (var ignored = PlanningCancellation.limitOptionalWork(0)) { PlanningCancellation.check(); }
            throw new AssertionError();
        });
        assertSame(better, result.plan());
        assertEquals(1, result.improvements());
        assertEquals(2, result.probes());
    }

    @Test
    void optionalTimeoutBeforeTheFirstCandidateRetainsOriginalAndExternalCancelPropagates() {
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        try (var ignored = PlanningCancellation.limitOptionalWork(0)) {
            assertSame(initial, FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32,
                    candidate -> { throw new AssertionError(); }).plan());
        }
        assertThrows(CancellationException.class, () -> FeasibleConsumptionOptimizer.optimize(
                graph, "T", 1, initial, 32, candidate -> { throw new CancellationException("user"); }));
        assertThrows(com.moakiee.thunderbolt.api.crafting.PlanningExitException.class,
                () -> FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32,
                        candidate -> { throw new com.moakiee.thunderbolt.api.crafting.PlanningExitException("router"); }));
    }

    @Test
    @SuppressWarnings("unchecked")
    void oracleInheritsTheRemainingStallDeadlineAndRestoresItsCallerScope() throws Exception {
        var field = PlanningCancellation.class.getDeclaredField("OPTIONAL_DEADLINE");
        field.setAccessible(true);
        var deadline = (ThreadLocal<Long>) field.get(null);
        var graph = batchGraph(1);
        var initial = baseline(graph, "T", 1);
        var calls = new AtomicInteger();
        try (var parent = PlanningCancellation.limitOptionalWork(5_000_000_000L)) {
            long parentDeadline = deadline.get();
            try (var budget = new FeasibleOptimizationBudget(FeasibleConsumptionOptimizer.MAX_NANOS)) {
                long stageDeadline = deadline.get();
                var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32, candidate -> {
                    calls.incrementAndGet();
                    long probeDeadline = deadline.get();
                    assertTrue(probeDeadline < parentDeadline);
                    assertTrue(probeDeadline <= stageDeadline,
                            "a planning probe must inherit the installed absolute stage cutoff");
                    // Expire the installed probe directly; no wall-clock delay or relaxed budget.
                    deadline.set(System.nanoTime() - 1L);
                    PlanningCancellation.check();
                    throw new AssertionError("the expired probe continued");
                }, new FeasibleConsumptionOptimizer.IndexCache<>(), units -> true, budget);
                assertEquals(1, calls.get());
                assertSame(initial, result.plan());
                assertEquals(stageDeadline, deadline.get());
            }
            assertEquals(parentDeadline, deadline.get());
            assertDoesNotThrow(PlanningCancellation::check);
        }
        assertDoesNotThrow(PlanningCancellation::check);
    }

    @Test
    void fixedChainsAndMissingPlansDoNotEnterFeasibleOptimization() {
        var chain = CraftGraph.<String>builder().stock("raw", 100)
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("T", 1, List.of(CraftInput.of("A", 1))).build();
        assertEquals(0, CraftPlannerV2.planDetailed(chain, "T", 1).diagnostics().consumptionOptimizationProbes());
        var missing = batchGraph(1).withStockLimits(Map.of());
        var result = CraftPlannerV2.planDetailed(missing, "T", 1);
        assertFalse(result.plan().feasible());
        assertEquals(0, result.diagnostics().consumptionOptimizationProbes());
    }

    @Test
    void quantityProbesShareTheOptionalProbeBudget() {
        var graph = batchGraph(1);
        var session = new CraftPlannerV2.PlanningSession<String>();
        int probes = 0;
        for (int i = 0; i < 20; i++) {
            var result = CraftPlannerV2.planDetailed(graph, "T", 1, session);
            assertTrue(result.plan().feasible());
            probes += result.diagnostics().consumptionOptimizationProbes();
        }
        assertTrue(probes > 0 && probes <= FeasibleConsumptionOptimizer.MAX_PROBES, () -> "probes exceeded");
    }

    @Test
    void smallMixedBatchesShareTheProbeAndWorkBudgets() {
        var graph = mixedBatchGraph();
        var initial = baseline(graph, "T", 8);
        var work = new AtomicInteger();
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 32,
                candidate -> baseline(candidate, "T", 8), units -> {
                    work.addAndGet(units);
                    return true;
                });
        assertEquals(3, executions(result.plan()));
        assertEquals(7, result.plan().usedStock().get("raw"));
        assertTrue(work.get() > 0);
        assertTrue(result.probes() <= 32);

        var denied = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 32,
                candidate -> baseline(candidate, "T", 8), units -> false);
        assertEquals(3, executions(denied.plan()));
        assertEquals(9, denied.plan().usedStock().get("raw"));
        assertBalance(graph, denied.plan(), "T", 8);

        var oneProbe = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 1,
                candidate -> baseline(candidate, "T", 8), units -> {
                    throw new AssertionError("mixing exceeded the probe budget");
                });
        assertEquals(1, oneProbe.probes());
        assertEquals(9, oneProbe.plan().usedStock().get("raw"));
    }

    @Test
    void smallMixedBatchTimeoutKeepsTheCompletedPolicyAndExternalCancellationPropagates() {
        var graph = mixedBatchGraph();
        var initial = baseline(graph, "T", 8);
        var timedOut = FeasibleConsumptionOptimizer.optimize(graph, "T", 8, initial, 32,
                candidate -> baseline(candidate, "T", 8), units -> {
                    try (var ignored = PlanningCancellation.limitOptionalWork(0)) {
                        PlanningCancellation.check();
                    }
                    throw new AssertionError();
                });
        assertEquals(3, executions(timedOut.plan()));
        assertEquals(9, timedOut.plan().usedStock().get("raw"));
        assertBalance(graph, timedOut.plan(), "T", 8);
        assertThrows(CancellationException.class, () -> FeasibleConsumptionOptimizer.optimize(
                graph, "T", 8, initial, 32, candidate -> baseline(candidate, "T", 8), units -> {
                    throw new CancellationException("user");
                }));
    }

    private static CraftGraph<String> mixedBatchGraph() {
        return CraftGraph.<String>builder().stock("raw", 128)
                .pattern("T", 3, List.of(CraftInput.of("raw", 3)))
                .pattern("T", 2, List.of(CraftInput.of("raw", 1))).build();
    }

    @Test
    void nearOuterDeadlineSkipsOptimizationAndReturnsInitial() {
        var graph = batchGraph(1);
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            public long deadlineNanos() { return System.nanoTime() + 1_000_000L; }
            public void checkpoint() {}
            public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot ignored) {}
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            var result = CraftPlannerV2.planDetailed(graph, "T", 1);
            assertTrue(result.plan().feasible());
            assertEquals(0, result.diagnostics().consumptionOptimizationProbes());
        }
    }

    @Test
    void saturatedDisplayAmountsAreNotTreatedAsExecutableOptimizationBounds() {
        var graph = batchGraph(1);
        var initial = plan(graph.patternsFor("T").get(0), Map.of("raw", Sat.SAT));
        assertSame(initial, FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32,
                candidate -> { throw new AssertionError("display-only amount was probed"); }).plan());
    }

    @Test
    void randomBatchAlternativesAgreeWithIndependentMinimumAndNeverLoseFeasibility() {
        var random = new Random(180926);
        int improved = 0;
        for (int sample = 0; sample < 256; sample++) {
            int n = 1 + random.nextInt(8);
            int aOut = 1 + random.nextInt(8), bOut = 1 + random.nextInt(8);
            int aCost = 1 + random.nextInt(8), bCost = 1 + random.nextInt(8);
            var graph = CraftGraph.<String>builder().stock("raw", 128)
                    .pattern("T", aOut, List.of(CraftInput.of("raw", aCost)))
                    .pattern("T", bOut, List.of(CraftInput.of("raw", bCost))).build();
            var initial = baseline(graph, "T", n);
            var optimized = CraftPlannerV2.plan(graph, "T", n);
            assertTrue(optimized.feasible());
            long limit = initial.usedStock().get("raw"), raw = optimized.usedStock().get("raw");
            long executions = executions(optimized), before = executions(initial);
            // Fewer executions may spend additional stock; equal executions must not do so.
            assertTrue(raw <= graph.stock("raw"), "sample="+sample);
            assertTrue(executions < before || executions == before && raw <= limit, "sample="+sample);
            long fewest = Long.MAX_VALUE, optimum = Long.MAX_VALUE;
            for (int a = 0; a <= n; a++) for (int b = 0; b <= n; b++) {
                long cost = a*aCost+b*bCost;
                if (a*aOut+b*bOut < n || cost > graph.stock("raw")) continue;
                if (a+b < fewest || a+b == fewest && cost < optimum) {
                    fewest = a+b;
                    optimum = cost;
                }
            }
            assertEquals(fewest, executions, "executions sample=" + sample);
            assertEquals(optimum, raw, "stock sample=" + sample);
            if (executions < before || raw < limit) improved++;
            assertBalance(graph, optimized, "T", n);
        }
        assertTrue(improved > 20, "the corpus must exercise real optimization");
    }

    @Test
    void finalStockNormalizationPreservesExecutionQualityOnAuditRegressions() {
        // FinalAudit's previously feasible plans bound quality across the complete optimization pipeline.
        int[][] regressions = {{876, 18, 8}, {974, 13, 8}, {2261, 20, 11}, {2849, 16, 6}};
        for (int[] regression : regressions) {
            int sampleId = regression[0];
            var sample = auditSample(sampleId);
            assertEquals(regression[1], sample.amount(), "generator amount sample=" + sampleId);
            var detailed = CraftPlannerV2.planDetailed(sample.graph(), 6, sample.amount());
            var result = detailed.plan();
            assertTrue(result.feasible(), "feasibility sample=" + sampleId);
            assertTrue(executions(result) <= regression[2],
                    () -> "executions sample=" + sampleId + ": " + executions(result)
                            + " diagnostics=" + detailed.diagnostics()
                            + " trace=" + FeasibleConsumptionOptimizer.LAST_TRACE.get());
            assertBalance(sample.graph(), result, 6, sample.amount());
        }
    }

    @Test
    void finalStockNormalizationPreservesEqualExecutionTargetStockVector() {
        var sample = auditSample(783);
        assertEquals(8, sample.amount());
        var result = CraftPlannerV2.plan(sample.graph(), 6, sample.amount());
        assertTrue(result.feasible());
        assertEquals(2, executions(result));
        var previousStock = Map.of(1, 5L, 6, 1L);
        result.usedStock().forEach((key, amount) -> assertTrue(
                amount <= previousStock.getOrDefault(key, 0L),
                () -> "sample=783 stock=" + key + ": " + amount + " > "
                        + previousStock.getOrDefault(key, 0L)));
        assertBalance(sample.graph(), result, 6, sample.amount());
    }

    private record AuditSample(CraftGraph<Integer> graph, long amount) {}

    @Test
    @SuppressWarnings("unchecked")
    void smallBatchExecutionProofSurvivesExpiryOfTheFirstWholePlannerProbe() throws Exception {
        var field = PlanningCancellation.class.getDeclaredField("OPTIONAL_DEADLINE");
        field.setAccessible(true);
        var deadline = (ThreadLocal<Long>) field.get(null);
        for (int[] regression : new int[][] {{876, 8}, {2261, 11}}) {
            var sample = auditSample(regression[0]);
            var original = baseline(sample.graph(), 6, sample.amount());
            var calls = new AtomicInteger();
            FeasibleConsumptionOptimizer.Result<Integer> result;
            try (var budget = new FeasibleOptimizationBudget(FeasibleConsumptionOptimizer.MAX_NANOS)) {
                result = FeasibleConsumptionOptimizer.optimize(sample.graph(), 6, sample.amount(), original, 32,
                    candidate -> {
                        calls.incrementAndGet();
                        deadline.set(System.nanoTime() - 1L);
                        PlanningCancellation.check();
                        throw new AssertionError("expired planner probe continued");
                    }, new FeasibleConsumptionOptimizer.IndexCache<>(), units -> true, budget, true);
            }
            assertTrue(executions(result.plan()) <= regression[1],
                    () -> "sample=" + regression[0] + " executions=" + executions(result.plan()));
            assertTrue(result.improvements() > 0);
            assertTrue(result.probes() <= 32);
            assertTrue(calls.get() <= 1);
            assertNull(deadline.get());
            assertBalance(sample.graph(), result.plan(), 6, sample.amount());
        }
    }

    private static AuditSample auditSample(int sampleId) {
        var random = new Random(725318L + sampleId);
        int mode = sampleId % 3;
        var builder = CraftGraph.<Integer>builder();
        builder.stock(0, mode == 2 ? random.nextInt(16) : 128);
        builder.stock(1, mode == 2 ? random.nextInt(16) : 128);
        for (int item = 2; item <= 6; item++) {
            builder.stock(item, random.nextInt(4));
            // FinalAudit draws a fresh loop bound at each condition check; keep that exact sequence.
            for (int recipe = 0; recipe < 2 + random.nextInt(2); recipe++) {
                var inputs = new ArrayList<CraftInput<Integer>>();
                inputs.add(CraftInput.of(random.nextInt(item), 1 + random.nextInt(4)));
                if (random.nextBoolean()) {
                    inputs.add(CraftInput.of(random.nextInt(item), 1 + random.nextInt(3)));
                }
                var byproducts = mode == 1 && random.nextInt(3) == 0
                        ? List.of(CraftOutput.of(random.nextInt(item), 1 + random.nextInt(2)))
                        : List.<CraftOutput<Integer>>of();
                builder.pattern(new CraftPattern<>(item, 1 + random.nextInt(5), inputs, byproducts, null));
            }
        }
        return new AuditSample(builder.build(), 1 + random.nextInt(20));
    }

    @Test
    void withdrawCursorMatchesFullScanAcrossRandomMultiRoutePlansImprovementsAndRegionExtension()
            throws ReflectiveOperationException {
        var random = new Random(20261129L);
        var searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var indexField = searchClass.getDeclaredField("index");
        var bestField = searchClass.getDeclaredField("best");
        var regionVersionField = searchClass.getDeclaredField("regionVersion");
        var withdrawVersionField = searchClass.getDeclaredField("withdrawVersion");
        var withdrawSingleScanVersionField = searchClass.getDeclaredField("withdrawSingleScanVersion");
        var nextCandidate = searchClass.getDeclaredMethod("nextWithdrawCandidate", java.util.HashSet.class);
        indexField.setAccessible(true);
        bestField.setAccessible(true);
        regionVersionField.setAccessible(true);
        withdrawVersionField.setAccessible(true);
        withdrawSingleScanVersionField.setAccessible(true);
        nextCandidate.setAccessible(true);

        int[] routeCounts = {0, 1, 2, 3, 15, 16, 17, 32, 64};
        for (int trial = 0; trial < routeCounts.length * 4; trial++) {
            int n = routeCounts[trial % routeCounts.length];
            var builder = CraftGraph.<String>builder().stock("raw", 10_000).stock("tool", 1);
            var patterns = new ArrayList<CraftPattern<String>>();
            for (int i = 0; i < Math.max(n, 4); i++) {
                boolean stateful = (i % 7 == 6);
                var inputs = stateful
                        ? List.of(CraftInput.of("raw", 1), CraftInput.returned("tool", 1))
                        : List.of(CraftInput.of("raw", 1));
                var pattern = new CraftPattern<>("T", 1, inputs, null);
                builder.pattern(pattern);
                patterns.add(pattern);
            }
            var graph = builder.build();
            var index = new FeasibleConsumptionOptimizer.IndexCache<String>().get(graph, "T");
            var patternIds = checkedPatternIds(index);
            var statefulArr = (boolean[]) indexField(index, "stateful");

            var initialFirings = new LinkedHashMap<CraftPattern<String>, Long>();
            var order = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) order.add(i);
            java.util.Collections.shuffle(order, random);
            for (int idx : order) {
                long count = (idx % 5 == 0) ? 10L : 1L + random.nextInt(4);
                initialFirings.put(patterns.get(idx), count);
            }
            var plan1 = new CraftPlan<String>(true, true, initialFirings, Map.of("raw", 1L),
                    Map.of(), Map.of(), Map.of(), 0, false);
            var state = ctor.newInstance(graph, "T", 1L, plan1, 32,
                    (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                    new FeasibleConsumptionOptimizer.IndexCache<String>(),
                    (java.util.function.IntPredicate) w -> true, null);
            indexField.set(state, index);

            var triedActual = new java.util.HashSet<Integer>();
            var triedOracle = new java.util.HashSet<Integer>();
            // Step partially through first incumbent, then simulate an incumbent improvement.
            int stepsBeforeImprove = n <= 2 ? n + 1 : 1 + random.nextInt(n);
            for (int step = 0; step < stepsBeforeImprove; step++) {
                int expected = referenceNextWithdraw(plan1, patternIds, statefulArr, triedOracle);
                int actual = (int) nextCandidate.invoke(state, triedActual);
                assertEquals(expected, actual, "phase1 trial=" + trial + " step=" + step);
                if (expected >= 0) {
                    triedOracle.add(expected);
                    triedActual.add(actual);
                }
            }

            // Simulate accepting an improved plan sharing some tried routes and adding new ones.
            var improvedFirings = new LinkedHashMap<CraftPattern<String>, Long>();
            for (int i = 0; i < patterns.size(); i++) {
                if (random.nextBoolean()) {
                    improvedFirings.put(patterns.get(i), 1L + random.nextInt(3));
                }
            }
            var plan2 = new CraftPlan<String>(true, true, improvedFirings, Map.of("raw", 1L),
                    Map.of(), Map.of(), Map.of(), 0, false);
            bestField.set(state, plan2);
            regionVersionField.setInt(state, regionVersionField.getInt(state) + 1);
            while (true) {
                int expected = referenceNextWithdraw(plan2, patternIds, statefulArr, triedOracle);
                int actual = (int) nextCandidate.invoke(state, triedActual);
                assertEquals(expected, actual, "phase2 trial=" + trial);
                if (expected < 0) break;
                triedOracle.add(expected);
                triedActual.add(actual);
            }

            // Simulate extendRegion clearing tried and resetting cursor.
            triedOracle.clear();
            triedActual.clear();
            withdrawVersionField.setInt(state, -1);
            withdrawSingleScanVersionField.setInt(state, -1);
            while (true) {
                int expected = referenceNextWithdraw(plan2, patternIds, statefulArr, triedOracle);
                int actual = (int) nextCandidate.invoke(state, triedActual);
                assertEquals(expected, actual, "extended trial=" + trial);
                if (expected < 0) break;
                triedOracle.add(expected);
                triedActual.add(actual);
            }
        }
    }

    @Test
    void withdrawOrderPreservesSingleRoutesBeforeCombinedChainsAndReplaysAfterExtendRegion() {
        // Construct a multi-item graph with distinct firing counts and equal-count ties so single
        // withdrawals, combined chains and extended-region resets are all exercised end-to-end.
        var pA0 = new CraftPattern<>("A", 1, List.of(CraftInput.of("rawA", 3)), null);
        var pA1 = new CraftPattern<>("A", 1, List.of(CraftInput.of("midA", 1)), null);
        var pA2 = new CraftPattern<>("A", 1, List.of(CraftInput.of("rawA", 2)), null);
        var pMidA0 = new CraftPattern<>("midA", 1, List.of(CraftInput.of("rawA", 2)), null);
        var pMidA1 = new CraftPattern<>("midA", 1, List.of(CraftInput.of("rawA", 3)), null);
        var pB0 = new CraftPattern<>("B", 1, List.of(CraftInput.of("rawB", 3)), null);
        var pB1 = new CraftPattern<>("B", 1, List.of(CraftInput.of("rawB", 2)), null);
        var pC0 = new CraftPattern<>("C", 1, List.of(CraftInput.of("rawC", 3)), null);
        var pC1 = new CraftPattern<>("C", 1, List.of(CraftInput.of("rawC", 2)), null);
        var pT = new CraftPattern<>("T", 1, List.of(
                CraftInput.of("A", 5), CraftInput.of("B", 3), CraftInput.of("C", 3)), null);
        var graph = CraftGraph.<String>builder()
                .stock("rawA", 100).stock("rawB", 100).stock("rawC", 100)
                .pattern(pT)
                .pattern(pA0).pattern(pA1).pattern(pA2)
                .pattern(pMidA0).pattern(pMidA1)
                .pattern(pB0).pattern(pB1)
                .pattern(pC0).pattern(pC1)
                .build();
        var initialFirings = new LinkedHashMap<CraftPattern<String>, Long>();
        initialFirings.put(pT, 1L);
        initialFirings.put(pA0, 5L);
        initialFirings.put(pB0, 3L);
        initialFirings.put(pC0, 3L);
        var initial = new CraftPlan<String>(true, true, initialFirings,
                Map.of("rawA", 15L, "rawB", 9L, "rawC", 9L),
                Map.of(), Map.of(), Map.of(), 0, false);

        var seenWithdrawn = new ArrayList<List<CraftPattern<String>>>();
        var tracked = List.of(pT, pA0, pA1, pA2, pB0, pB1, pC0, pC1);
        var result = FeasibleConsumptionOptimizer.optimize(graph, "T", 1, initial, 32, candidate -> {
            // Identify which tracked incumbent/substitute patterns were removed from the region.
            var removed = new ArrayList<CraftPattern<String>>();
            for (var p : tracked) {
                if (!candidate.patternsFor(p.output()).contains(p)) removed.add(p);
            }
            seenWithdrawn.add(removed);
            // When pA0 is withdrawn alone, return a non-improving substitute using pA1 so a chain
            // [pA0, pA1] is enqueued; it must only run AFTER single withdrawals pB0, pC0, pT.
            if (removed.equals(List.of(pA0))) {
                var subFirings = new LinkedHashMap<CraftPattern<String>, Long>();
                subFirings.put(pT, 1L);
                subFirings.put(pA1, 5L);
                subFirings.put(pMidA0, 5L);
                subFirings.put(pB0, 3L);
                subFirings.put(pC0, 3L);
                return new CraftPlan<>(true, true, subFirings,
                        Map.of("rawA", 15L, "rawB", 9L, "rawC", 9L),
                        Map.of(), Map.of(), Map.of(), 0, false);
            }
            return new CraftPlan<>(true, false, Map.of(), Map.of(), Map.of(), Map.of("T", 1L),
                    Map.of(), 0, false);
        }, work -> false);
        assertSame(initial, result.plan());
        // Expected single-withdrawal order: pA0 (5), pB0 (3, lower id than pC0), pC0 (3), pT (1),
        // followed by combined chain [pA0, pA1], and then repeated after extendRegion.
        int firstA0 = seenWithdrawn.indexOf(List.of(pA0));
        int firstB0 = seenWithdrawn.indexOf(List.of(pB0));
        int firstC0 = seenWithdrawn.indexOf(List.of(pC0));
        int firstChain = seenWithdrawn.indexOf(List.of(pA0, pA1));
        assertTrue(firstA0 >= 0 && firstB0 > firstA0 && firstC0 > firstB0,
                () -> "single withdrawal order mismatch: " + seenWithdrawn);
        assertTrue(firstChain > firstC0,
                () -> "combined chain ran before single withdrawals finished: " + seenWithdrawn);
        // Extended region must replay pA0 after the closed-region chain.
        int extendedA0 = seenWithdrawn.lastIndexOf(List.of(pA0));
        assertTrue(extendedA0 > firstChain,
                () -> "extended region did not reset single withdrawal cursor: " + seenWithdrawn);
    }

    @Test
    void sharedRegionTop8MatchesStableSortAcrossEqualCostTiesExtendedRegionAndQuotaBoundary()
            throws ReflectiveOperationException {
        var searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var propagateStock = searchClass.getDeclaredMethod("propagateStock");
        var sharedRegion = searchClass.getDeclaredMethod("sharedRegion");
        var sharedRegionLength = searchClass.getDeclaredMethod("sharedRegionLength");
        var availableStockField = searchClass.getDeclaredField("availableStock");
        var indexField = searchClass.getDeclaredField("index");
        var regionField = searchClass.getDeclaredField("region");
        var regionClosedLengthField = searchClass.getDeclaredField("regionClosedLength");
        var extendRegionField = searchClass.getDeclaredField("extendRegion");
        var regionExtensibleField = searchClass.getDeclaredField("regionExtensible");
        propagateStock.setAccessible(true);
        sharedRegion.setAccessible(true);
        sharedRegionLength.setAccessible(true);
        availableStockField.setAccessible(true);
        indexField.setAccessible(true);
        regionField.setAccessible(true);
        regionClosedLengthField.setAccessible(true);
        extendRegionField.setAccessible(true);
        regionExtensibleField.setAccessible(true);

        var random = new Random(2026112902L);
        for (int seed = 0; seed < 48; seed++) {
            var builder = CraftGraph.<String>builder()
                    .stock("raw0", 1_000).stock("raw1", 1_000).stock("raw2", 1_000).stock("tool", 1);
            // Incumbent uses T <- mid0 <- raw0 (costly so alternatives are relevant).
            var pT = new CraftPattern<>("T", 1, List.of(CraftInput.of("mid0", 2)), null);
            var pMid0 = new CraftPattern<>("mid0", 1, List.of(CraftInput.of("raw0", 2)), null);
            builder.pattern(pT).pattern(pMid0);
            // Add 14..22 alternatives for T with deliberate cost ties across slot 8, including
            // stateful, unfired, and filled-input routes so both Loop 1 and Loop 2 are stressed.
            int tAlts = 14 + random.nextInt(9);
            for (int i = 0; i < tAlts; i++) {
                int execCost = 1 + random.nextInt(3);
                int outAmt = 1 + random.nextInt(2);
                if (i % 6 == 5) {
                    builder.pattern(CraftPattern.weighted("T", outAmt,
                            List.of(CraftInput.of("raw0", 1), CraftInput.returned("tool", 1)),
                            List.of(), null, execCost));
                } else if (i % 5 == 4) {
                    builder.pattern(CraftPattern.weighted("T", outAmt,
                            List.of(CraftInput.of("unfunded", 1)), List.of(), null, execCost));
                } else if (i % 3 == 0) {
                    builder.pattern(CraftPattern.weighted("T", outAmt,
                            List.of(CraftInput.of("fillA", 1)), List.of(), null, execCost));
                } else {
                    builder.pattern(CraftPattern.weighted("T", outAmt,
                            List.of(CraftInput.of("raw" + (i % 3), 1 + random.nextInt(2))),
                            List.of(), null, execCost));
                }
            }
            // Add 14..20 alternatives for fillA (a filled key) with ties across slot 8 and some
            // needing unavailable inputs to exercise Loop 2's filter + Top-8 boundary.
            int fAlts = 14 + random.nextInt(7);
            for (int i = 0; i < fAlts; i++) {
                int execCost = 1 + random.nextInt(3);
                int outAmt = 1 + random.nextInt(2);
                if (i % 4 == 3) {
                    builder.pattern(CraftPattern.weighted("fillA", outAmt,
                            List.of(CraftInput.of("unproduced", 1)), List.of(), null, execCost));
                } else {
                    builder.pattern(CraftPattern.weighted("fillA", outAmt,
                            List.of(CraftInput.of("raw" + (i % 3), 1 + random.nextInt(2))),
                            List.of(), null, execCost));
                }
            }
            var graph = builder.build();
            var initial = new CraftPlan<String>(true, true,
                    Map.of(pT, 1L, pMid0, 2L), Map.of("raw0", 4L),
                    Map.of(), Map.of(), Map.of(), 0, false);

            var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
            var state = ctor.newInstance(graph, "T", 1L, initial, 32,
                    (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                    cache, (java.util.function.IntPredicate) w -> true, null);
            indexField.set(state, cache.get(graph, "T"));
            availableStockField.setBoolean(state, false);
            propagateStock.invoke(state);
            regionField.set(state, null);
            extendRegionField.setBoolean(state, false);
            int[] closedBacking = (int[]) sharedRegion.invoke(state);
            int closedLen = (int) sharedRegionLength.invoke(state);
            boolean actualExtensible = regionExtensibleField.getBoolean(state);

            var expectedClosed = referenceSharedRegion(state, false);
            assertArrayEquals(expectedClosed.region(), java.util.Arrays.copyOf(closedBacking, closedLen),
                    "seed=" + seed + " extend=false");
            assertEquals(expectedClosed.extensible(), actualExtensible, "extensible seed=" + seed);

            // Widening on the same regionVersion reuses the already-built tail without rebuilding.
            extendRegionField.setBoolean(state, true);
            int[] widenedBacking = (int[]) sharedRegion.invoke(state);
            int widenedLen = (int) sharedRegionLength.invoke(state);
            assertSame(closedBacking, widenedBacking, "widening should reuse backing array seed=" + seed);
            assertEquals(widenedBacking.length, widenedLen, "widened length seed=" + seed);
            var expectedExtended = referenceSharedRegion(state, true);
            assertArrayEquals(expectedExtended.region(), widenedBacking, "seed=" + seed + " extend=true");
            assertEquals(expectedExtended.extensible(), actualExtensible, "extensible extended seed=" + seed);
        }

        // Remaining-quota boundary test near MAX_REGION_PATTERNS (2048): leave only 3 slots (< 8)
        // for the final key's alternatives, with equal-cost ties across slot 3.
        int baseKeys = 256; // 256 incumbent patterns + 255*7 = 2041, leaving partial cap < 8
        var quotaBuilder = CraftGraph.<String>builder().stock("raw", 10_000);
        var quotaFirings = new LinkedHashMap<CraftPattern<String>, Long>();
        var targetInputs = new ArrayList<CraftInput<String>>();
        for (int k = 0; k < baseKeys; k++) {
            String item = "K" + k;
            targetInputs.add(CraftInput.of(item, 1));
            var basePattern = new CraftPattern<>(item, 1, List.of(CraftInput.of("raw", 1)), null);
            quotaBuilder.pattern(basePattern);
            quotaFirings.put(basePattern, 1L);
            int alts = (k == baseKeys - 1) ? 16 : 7;
            for (int a = 0; a < alts; a++) {
                // Equal-cost ties (cost 2) interspersed with slightly cheaper (cost 1) and costlier (cost 3).
                int execCost = (a % 5 == 4) ? 1 : (a % 2 == 0 ? 2 : 3);
                quotaBuilder.pattern(CraftPattern.weighted(item, 1, List.of(CraftInput.of("raw", 1)),
                        List.of(), null, execCost));
            }
        }
        var rootPattern = new CraftPattern<>("T", 1, targetInputs, null);
        quotaBuilder.pattern(rootPattern);
        quotaFirings.put(rootPattern, 1L);
        for (int a = 0; a < 16; a++) {
            int execCost = (a % 4 == 3) ? 1 : 2;
            quotaBuilder.pattern(CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 1)),
                    List.of(), null, execCost));
        }
        var quotaGraph = quotaBuilder.build();
        var quotaInitial = new CraftPlan<String>(true, true, quotaFirings, Map.of("raw", (long) baseKeys),
                Map.of(), Map.of(), Map.of(), 0, false);
        var quotaCache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var quotaState = ctor.newInstance(quotaGraph, "T", 1L, quotaInitial, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                quotaCache, (java.util.function.IntPredicate) w -> true, null);
        indexField.set(quotaState, quotaCache.get(quotaGraph, "T"));
        availableStockField.setBoolean(quotaState, false);
        propagateStock.invoke(quotaState);
        int[] actualQuota = (int[]) sharedRegion.invoke(quotaState);
        int actualQuotaLen = (int) sharedRegionLength.invoke(quotaState);
        var expectedQuota = referenceSharedRegion(quotaState, false);
        assertEquals(FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS, actualQuotaLen);
        assertArrayEquals(expectedQuota.region(), java.util.Arrays.copyOf(actualQuota, actualQuotaLen));
    }

    @Test
    void searchCachesIncumbentExecutionAndStockCountsByPlanIdentityAndInvalidatesOnReplacement()
            throws ReflectiveOperationException {
        var pCost1 = CraftPattern.weighted("T", 1, List.of(CraftInput.of("a", 2)), List.of(), null, 1);
        var pCost5 = CraftPattern.weighted("T", 1, List.of(CraftInput.of("b", 3)), List.of(), null, 5);
        var pZero = CraftPattern.tagConversion("raw", "a", null);
        var graph = CraftGraph.<String>builder()
                .stock("a", 100).stock("b", 100).stock("raw", 100)
                .pattern(pCost1).pattern(pCost5).pattern(pZero).build();

        var plan1 = new CraftPlan<String>(true, true,
                Map.of(pCost1, 4L, pCost5, 3L, pZero, 10L),
                Map.of("a", 8L, "b", 9L), Map.of(), Map.of(), Map.of(), 0, false);
        var plan2 = new CraftPlan<String>(true, true,
                Map.of(pCost1, 2L, pZero, 7L),
                Map.of("a", 4L), Map.of(), Map.of(), Map.of(), 0, false);
        var plan3 = new CraftPlan<String>(true, true,
                Map.of(pCost5, Sat.SAT),
                Map.of("a", Sat.SAT, "b", 5L), Map.of(), Map.of(), Map.of(), 0, false);

        var searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var bestField = searchClass.getDeclaredField("best");
        var bestExecPlanField = searchClass.getDeclaredField("bestExecPlan");
        var bestStockPlanField = searchClass.getDeclaredField("bestStockPlan");
        var bestExecutionCount = searchClass.getDeclaredMethod("bestExecutionCount");
        var bestStockCount = searchClass.getDeclaredMethod("bestStockCount");
        bestField.setAccessible(true);
        bestExecPlanField.setAccessible(true);
        bestStockPlanField.setAccessible(true);
        bestExecutionCount.setAccessible(true);
        bestStockCount.setAccessible(true);

        var state = ctor.newInstance(graph, "T", 1L, plan1, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                new FeasibleConsumptionOptimizer.IndexCache<String>(),
                (java.util.function.IntPredicate) w -> true, null);

        // Lazy: neither cache populated yet.
        assertNull(bestExecPlanField.get(state));
        assertNull(bestStockPlanField.get(state));

        assertEquals(4L * 1L + 3L * 5L, (long) bestExecutionCount.invoke(state));
        assertSame(plan1, bestExecPlanField.get(state));
        assertNull(bestStockPlanField.get(state));
        assertEquals(8L + 9L, (long) bestStockCount.invoke(state));
        assertSame(plan1, bestStockPlanField.get(state));

        // Replacing best (e.g., via probe / mixSmallBatches / normalizeStock / mixTerminalBatches)
        // must immediately invalidate both caches by object identity.
        bestField.set(state, plan2);
        assertEquals(2L, (long) bestExecutionCount.invoke(state));
        assertSame(plan2, bestExecPlanField.get(state));
        assertSame(plan1, bestStockPlanField.get(state));
        assertEquals(4L, (long) bestStockCount.invoke(state));
        assertSame(plan2, bestStockPlanField.get(state));

        // Saturated weighted cost and stock still saturate identically.
        bestField.set(state, plan3);
        assertEquals(Sat.SAT, (long) bestExecutionCount.invoke(state));
        assertEquals(Sat.SAT, (long) bestStockCount.invoke(state));
    }

    @Test
    void limitedStockGraphIsCachedPerIncumbentEquivalentToWithPatternsThenWithStockLimitsAndInvalidatesOnNewBest()
            throws ReflectiveOperationException {
        var host = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource(new Object(), new Object());
        var pA = new CraftPattern<>("T", 1, List.of(CraftInput.of("a", 2)),
                List.of(CraftOutput.of("side", 1)), null);
        var pB = CraftPattern.tagConversion("b", "T", null);
        var pHost = new CraftPattern<>("T", 1,
                List.of(CraftInput.of("a", 1), CraftInput.returnedFrom("tool", 1, host)), List.of(), null);
        var graph = CraftGraph.<String>builder()
                .stock("a", 50).stock("b", 40).stock("c", 30)
                .reusableStock(host.storageScope(), "tool", 2)
                .pattern(pA).pattern(pB).pattern(pHost).build();

        var plan1 = new CraftPlan<String>(true, true,
                Map.of(pA, 5L), Map.of("a", 10L, "b", 6L), Map.of(), Map.of(), Map.of(), 0, false);
        var plan2 = new CraftPlan<String>(true, true,
                Map.of(pB, 2L), Map.of("b", 2L), Map.of(), Map.of(), Map.of(), 0, false);

        var searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var bestField = searchClass.getDeclaredField("best");
        var availableStockField = searchClass.getDeclaredField("availableStock");
        var limitedStockGraphField = searchClass.getDeclaredField("limitedStockGraph");
        var candidateGraph = searchClass.getDeclaredMethod("candidateGraph", Map.class);
        bestField.setAccessible(true);
        availableStockField.setAccessible(true);
        limitedStockGraphField.setAccessible(true);
        candidateGraph.setAccessible(true);

        var state = ctor.newInstance(graph, "T", 1L, plan1, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                new FeasibleConsumptionOptimizer.IndexCache<String>(),
                (java.util.function.IntPredicate) w -> true, null);

        Map<String, List<CraftPattern<String>>> sel1 = Map.of("T", List.of(pA));
        Map<String, List<CraftPattern<String>>> sel2 = Map.of("T", List.of(pB));
        Map<String, List<CraftPattern<String>>> sel3 = Map.of("T", List.of(pHost));

        // Full-inventory phase must keep original graph stock and not build limitedStockGraph.
        availableStockField.setBoolean(state, true);
        @SuppressWarnings("unchecked")
        var fullCand = (CraftGraph<String>) candidateGraph.invoke(state, sel1);
        assertNull(limitedStockGraphField.get(state));
        assertCraftGraphEquivalent(graph.withPatterns(sel1), fullCand, List.of("T", "a", "b", "c", "side"), host);

        // Limited-stock phase caches one frozen stock-limited graph across distinct pattern subsets.
        availableStockField.setBoolean(state, false);
        @SuppressWarnings("unchecked")
        var limCand1 = (CraftGraph<String>) candidateGraph.invoke(state, sel1);
        var cached1 = limitedStockGraphField.get(state);
        assertNotNull(cached1);
        assertCraftGraphEquivalent(graph.withPatterns(sel1).withStockLimits(plan1.usedStock()),
                limCand1, List.of("T", "a", "b", "c", "side"), host);

        @SuppressWarnings("unchecked")
        var limCand2 = (CraftGraph<String>) candidateGraph.invoke(state, sel2);
        assertSame(cached1, limitedStockGraphField.get(state));
        assertCraftGraphEquivalent(graph.withPatterns(sel2).withStockLimits(plan1.usedStock()),
                limCand2, List.of("T", "a", "b", "c", "side"), host);

        @SuppressWarnings("unchecked")
        var limCand3 = (CraftGraph<String>) candidateGraph.invoke(state, sel3);
        assertSame(cached1, limitedStockGraphField.get(state));
        assertCraftGraphEquivalent(graph.withPatterns(sel3).withStockLimits(plan1.usedStock()),
                limCand3, List.of("T", "a", "b", "c", "side"), host);

        // Accepting a new best invalidates and rebuilds the limited-stock snapshot.
        bestField.set(state, plan2);
        @SuppressWarnings("unchecked")
        var limCand4 = (CraftGraph<String>) candidateGraph.invoke(state, sel2);
        assertNotSame(cached1, limitedStockGraphField.get(state));
        assertCraftGraphEquivalent(graph.withPatterns(sel2).withStockLimits(plan2.usedStock()),
                limCand4, List.of("T", "a", "b", "c", "side"), host);
    }

    private static void assertCraftGraphEquivalent(
            CraftGraph<String> expected, CraftGraph<String> actual, List<String> keys,
            com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource host) {
        assertEquals(expected.hasByproducts(), actual.hasByproducts());
        assertEquals(expected.hasHostFeedbackSeeds(), actual.hasHostFeedbackSeeds());
        assertEquals(expected.hasTagConversions(), actual.hasTagConversions());
        assertEquals(expected.reusableStock(host.storageScope(), "tool"),
                actual.reusableStock(host.storageScope(), "tool"));
        for (String key : keys) {
            assertEquals(expected.stock(key), actual.stock(key), "stock " + key);
            assertEquals(expected.exactStock(key), actual.exactStock(key), "exactStock " + key);
            assertEquals(expected.patternsFor(key), actual.patternsFor(key), "patterns " + key);
        }
    }

    private static int referenceNextWithdraw(CraftPlan<String> best,
            Map<CraftPattern<String>, Integer> patternIds, boolean[] stateful,
            java.util.HashSet<Integer> tried) {
        int busiest = -1;
        long most = 0;
        for (var entry : best.firings().entrySet()) {
            Integer id = patternIds.get(entry.getKey());
            if (id == null || stateful[id] || tried.contains(id)) continue;
            if (entry.getValue() > most || entry.getValue() == most && id < busiest) {
                busiest = id;
                most = entry.getValue();
            }
        }
        return busiest;
    }

    private record ReferenceRegion(int[] region, boolean extensible) {}

    @SuppressWarnings("unchecked")
    private static ReferenceRegion referenceSharedRegion(Object searchState, boolean extendRegion)
            throws ReflectiveOperationException {
        var searchClass = searchState.getClass();
        var index = searchField(searchState, "index");
        var best = (CraftPlan<?>) searchField(searchState, "best");
        var target = searchField(searchState, "target");
        var global = searchField(searchState, "global");
        var globalArgmin = (int[]) searchField(searchState, "globalArgmin");
        var limits = (long[]) searchField(searchState, "limits");
        var patternCost = searchClass.getDeclaredMethod("patternCost", int.class);
        patternCost.setAccessible(true);

        var keys = (List<?>) indexField(index, "keys");
        var idsMap = (Map<Object, Integer>) indexField(index, "ids");
        var patterns = (List<?>) indexField(index, "patterns");
        var patternIds = checkedPatternIds(index);
        var out = (int[]) indexField(index, "out");
        var stateful = (boolean[]) indexField(index, "stateful");
        var needStart = (int[]) indexField(index, "needStart");
        var needKey = (int[]) indexField(index, "needKey");
        var producerStart = (int[]) indexField(index, "producerStart");
        var producer = (int[]) indexField(index, "producer");
        var fired = (boolean[]) indexField(global, "fired");
        var first = (int[]) indexField(global, "first");

        int n = keys.size();
        boolean[] in = new boolean[patterns.size()];
        boolean[] produced = new boolean[n];
        boolean[] incumbent = new boolean[patterns.size()];
        var list = new ArrayList<Integer>();
        var touched = new LinkedHashSet<Integer>();
        var bestIds = new ArrayList<Integer>();
        for (var p : best.firings().keySet()) {
            Integer id = patternIds.get(p);
            if (id != null) bestIds.add(id);
        }
        bestIds.sort(Integer::compareTo);
        for (int p : bestIds) {
            incumbent[p] = true;
            in[p] = true;
            produced[out[p]] = true;
            list.add(p);
            touched.add(out[p]);
            for (int j = needStart[p]; j < needStart[p + 1]; j++) touched.add(needKey[j]);
        }
        touched.add(idsMap.get(target));
        java.util.Comparator<Integer> byCost = (a, b) -> {
            try {
                return Double.compare((double) patternCost.invoke(searchState, a),
                        (double) patternCost.invoke(searchState, b));
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        };
        for (int key : touched) {
            var alternatives = new ArrayList<Integer>();
            for (int j = producerStart[key]; j < producerStart[key + 1]; j++) {
                int p = producer[j];
                if (!in[p] && fired[p] && !stateful[p]) alternatives.add(p);
            }
            alternatives.sort(byCost);
            for (int i = 0; i < alternatives.size() && i < FeasibleConsumptionOptimizer.REGION_ALTERNATIVES
                    && list.size() < FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS; i++) {
                int p = alternatives.get(i);
                in[p] = true;
                produced[key] = true;
                list.add(p);
            }
        }
        var filled = new ArrayList<Integer>();
        for (int i = 0; i < list.size() && list.size() < FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS; i++) {
            int p = list.get(i);
            for (int j = needStart[p]; j < needStart[p + 1]; j++) {
                int key = needKey[j];
                if (produced[key] || limits[key] > 0) continue;
                produced[key] = true;
                filled.add(key);
                for (int extra : new int[] {globalArgmin[key], first[key]}) {
                    if (extra >= 0 && !in[extra] && (!stateful[extra] || incumbent[extra])
                            && list.size() < FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS) {
                        in[extra] = true;
                        list.add(extra);
                    }
                }
            }
        }
        int closed = list.size();
        for (int f = 0; f < filled.size() && list.size() < FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS; f++) {
            int key = filled.get(f);
            var alternatives = new ArrayList<Integer>();
            outer:
            for (int k = producerStart[key]; k < producerStart[key + 1]; k++) {
                int q = producer[k];
                if (in[q] || !fired[q] || stateful[q]) continue;
                for (int j = needStart[q]; j < needStart[q + 1]; j++)
                    if (!produced[needKey[j]] && limits[needKey[j]] == 0) continue outer;
                alternatives.add(q);
            }
            alternatives.sort(byCost);
            for (int i = 0; i < alternatives.size() && i < FeasibleConsumptionOptimizer.REGION_ALTERNATIVES
                    && list.size() < FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS; i++) {
                in[alternatives.get(i)] = true;
                list.add(alternatives.get(i));
            }
        }
        boolean extensible = list.size() > closed;
        int len = extendRegion ? list.size() : closed;
        int[] result = new int[len];
        for (int i = 0; i < len; i++) result[i] = list.get(i);
        return new ReferenceRegion(result, extensible);
    }

    private static Object searchField(Object state, String name) throws ReflectiveOperationException {
        var field = state.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(state);
    }

    private static CraftGraph<String> batchGraph(long scale) {
        return CraftGraph.<String>builder().stock("raw", 100 * scale)
                .pattern("T", 10 * scale, List.of(CraftInput.of("raw", 10 * scale)))
                .pattern("T", scale, List.of(CraftInput.of("raw", 2 * scale))).build();
    }

    private static <K> CraftPlan<K> baseline(CraftGraph<K> graph, K target, long amount) {
        var session = new CraftPlannerV2.PlanningSession<K>();
        session.optimizeFeasible = false;
        return CraftPlannerV2.planDetailed(graph, target, amount, session).plan();
    }

    private static CraftPlan<String> plan(CraftPattern<String> p, Map<String, Long> stock) {
        return new CraftPlan<>(true, true, Map.of(p, 1L), stock, Map.of(), Map.of(), Map.of(), 0, false);
    }

    private static long executions(CraftPlan<?> plan) { return plan.firings().values().stream().mapToLong(n -> n).sum(); }

    private static <K> void assertBalance(CraftGraph<K> graph, CraftPlan<K> plan, K target, long amount) {
        var balance = new HashMap<K, BigInteger>();
        plan.usedStock().forEach((key, value) -> {
            assertTrue(value <= graph.stock(key));
            balance.put(key, BigInteger.valueOf(value));
        });
        plan.firings().forEach((p, count) -> {
            var n = BigInteger.valueOf(count);
            p.inputs().forEach(i -> balance.merge(i.key(), i.exactAmount().multiply(n).negate(), BigInteger::add));
            balance.merge(p.output(), p.exactOutputAmount().multiply(n), BigInteger::add);
            p.byproducts().forEach(o -> balance.merge(o.key(), o.exactAmount().multiply(n), BigInteger::add));
        });
        assertTrue(balance.values().stream().allMatch(n -> n.signum() >= 0));
        assertTrue(balance.getOrDefault(target, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0);
    }

    @Test
    void cachedSortedRegionGraphAndIncumbentGroupingPreserveOrderAndInvalidateOnNewBest()
            throws ReflectiveOperationException {
        var pAlt0 = CraftPattern.weighted("T", 1, List.of(CraftInput.of("mid", 1)), List.of(), null, 2);
        var pIncT = CraftPattern.weighted("T", 1, List.of(CraftInput.of("mid", 1)), List.of(), null, 5);
        var pAlt1 = CraftPattern.weighted("T", 1, List.of(CraftInput.of("raw", 2)), List.of(), null, 3);
        var pMidAlt = CraftPattern.weighted("mid", 1, List.of(CraftInput.of("raw", 1)), List.of(), null, 1);
        var pMidInc = CraftPattern.weighted("mid", 1, List.of(CraftInput.of("raw", 2)), List.of(), null, 4);
        var pFill = CraftPattern.weighted("fill", 1, List.of(CraftInput.of("raw", 1)), List.of(), null, 2);
        var pFillAlt = CraftPattern.weighted("fill", 1, List.of(CraftInput.of("raw", 2)), List.of(), null, 3);
        var pTWithFill = CraftPattern.weighted("T", 1, List.of(CraftInput.of("fill", 1)), List.of(), null, 2);
        var graph = CraftGraph.<String>builder()
                .stock("raw", 100)
                .pattern(pAlt0).pattern(pIncT).pattern(pAlt1).pattern(pTWithFill)
                .pattern(pMidAlt).pattern(pMidInc)
                .pattern(pFill).pattern(pFillAlt)
                .build();

        var plan1 = new CraftPlan<String>(true, true,
                Map.of(pIncT, 1L, pMidInc, 1L), Map.of("raw", 2L),
                Map.of(), Map.of(), Map.of(), 0, false);
        var plan2 = new CraftPlan<String>(true, true,
                Map.of(pAlt0, 1L, pMidAlt, 1L), Map.of("raw", 1L),
                Map.of(), Map.of(), Map.of(), 0, false);

        Class<?> searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructor(
                CraftGraph.class, Object.class, long.class, CraftPlan.class, int.class,
                java.util.function.Function.class, FeasibleConsumptionOptimizer.IndexCache.class,
                java.util.function.IntPredicate.class, FeasibleOptimizationBudget.class);
        ctor.setAccessible(true);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var state = ctor.newInstance(graph, "T", 1L, plan1, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                cache, (java.util.function.IntPredicate) w -> true, null);

        var indexField = searchClass.getDeclaredField("index");
        var availableStockField = searchClass.getDeclaredField("availableStock");
        var extendRegionField = searchClass.getDeclaredField("extendRegion");
        var bestField = searchClass.getDeclaredField("best");
        var regionField = searchClass.getDeclaredField("region");
        var regionVersionField = searchClass.getDeclaredField("regionVersion");
        var propagateStock = searchClass.getDeclaredMethod("propagateStock");
        var sharedRegion = searchClass.getDeclaredMethod("sharedRegion");
        var sharedRegionLength = searchClass.getDeclaredMethod("sharedRegionLength");
        var sortedRegionIds = searchClass.getDeclaredMethod("sortedRegionIds");
        var regionGraphExcluding = searchClass.getDeclaredMethod("regionGraphExcluding", int[].class);
        var bestIncumbentByOutput = searchClass.getDeclaredMethod("bestIncumbentByOutput");
        for (var f : new java.lang.reflect.Field[] {
                indexField, availableStockField, extendRegionField, bestField, regionField, regionVersionField}) {
            f.setAccessible(true);
        }
        for (var m : new java.lang.reflect.Method[] {
                propagateStock, sharedRegion, sharedRegionLength, sortedRegionIds,
                regionGraphExcluding, bestIncumbentByOutput}) {
            m.setAccessible(true);
        }

        Object index = cache.get(graph, "T");
        indexField.set(state, index);
        availableStockField.setBoolean(state, false);
        propagateStock.invoke(state);

        int[] rawRegion = (int[]) sharedRegion.invoke(state);
        int closedLen = (int) sharedRegionLength.invoke(state);
        int[] closedSorted1 = (int[]) sortedRegionIds.invoke(state);
        int[] closedSorted2 = (int[]) sortedRegionIds.invoke(state);
        assertSame(closedSorted1, closedSorted2, "closed sorted region must be cached within same regionVersion");

        // Compare regionGraphExcluding for single and multi withdrawals against reference 2-pass sort.
        var patternsField = index.getClass().getDeclaredField("patterns");
        var keysField = index.getClass().getDeclaredField("keys");
        var outField = index.getClass().getDeclaredField("out");
        patternsField.setAccessible(true);
        keysField.setAccessible(true);
        outField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<CraftPattern<String>> allPatterns = (List<CraftPattern<String>>) patternsField.get(index);
        @SuppressWarnings("unchecked")
        List<String> allKeys = (List<String>) keysField.get(index);
        int[] outArr = (int[]) outField.get(index);

        for (boolean extend : new boolean[] {false, true}) {
            extendRegionField.setBoolean(state, extend);
            int len = (int) sharedRegionLength.invoke(state);
            int[] slice = java.util.Arrays.copyOf(rawRegion, len);
            int[][] withdrawals = len >= 2
                    ? new int[][] {new int[] {slice[0]}, new int[] {slice[0], slice[len - 1]}}
                    : new int[][] {new int[] {slice[0]}};
            for (int[] withdrawn : withdrawals) {
                @SuppressWarnings("unchecked")
                CraftGraph<String> actual = (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) withdrawn);
                // Reference construction: filter, sort ascending, incumbent first then non-incumbent.
                var filtered = new ArrayList<Integer>();
                outer:
                for (int p : slice) {
                    for (int w : withdrawn) if (p == w) continue outer;
                    filtered.add(p);
                }
                filtered.sort(Integer::compareTo);
                var expected = new HashMap<String, List<CraftPattern<String>>>();
                for (int pass = 0; pass < 2; pass++) {
                    for (int p : filtered) {
                        var pat = allPatterns.get(p);
                        if (plan1.firings().containsKey(pat) == (pass == 0)) {
                            expected.computeIfAbsent(allKeys.get(outArr[p]), k -> new ArrayList<>()).add(pat);
                        }
                    }
                }
                for (String key : allKeys) {
                    assertEquals(expected.getOrDefault(key, List.of()), actual.patternsFor(key),
                            "extend=" + extend + " key=" + key);
                }
            }
        }

        // Best incumbent grouping is cached per best identity and refreshed when best changes.
        Object grouped1 = bestIncumbentByOutput.invoke(state);
        assertSame(grouped1, bestIncumbentByOutput.invoke(state));
        @SuppressWarnings("unchecked")
        Map<String, List<CraftPattern<String>>> g1 = (Map<String, List<CraftPattern<String>>>) grouped1;
        assertEquals(List.of(pIncT), g1.get("T"));
        assertEquals(List.of(pMidInc), g1.get("mid"));

        bestField.set(state, plan2);
        regionField.set(state, null);
        extendRegionField.setBoolean(state, false);
        regionVersionField.setInt(state, regionVersionField.getInt(state) + 1);
        sharedRegion.invoke(state);
        int[] afterSorted = (int[]) sortedRegionIds.invoke(state);
        assertNotSame(closedSorted1, afterSorted, "sorted region cache must invalidate on regionVersion bump");
        @SuppressWarnings("unchecked")
        Map<String, List<CraftPattern<String>>> g2 =
                (Map<String, List<CraftPattern<String>>>) bestIncumbentByOutput.invoke(state);
        assertNotSame(grouped1, g2);
        assertEquals(List.of(pAlt0), g2.get("T"));
        assertEquals(List.of(pMidAlt), g2.get("mid"));
    }

    @Test
    void regionPatternsCacheReusesUntouchedListsHandlesMultiSameOutputWithdrawAndUpdatesGraphFlags()
            throws ReflectiveOperationException {
        var hostSource = new com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource("host", "seed-pool");
        var pIncT = new CraftPattern<>("T", 1, List.of(CraftInput.of("mid", 1), CraftInput.of("tag", 1)), "incT");
        var pByprodT = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 2)),
                List.of(CraftOutput.of("slag", 1)), "byprodT");
        var pPlainT = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 3)), "plainT");
        var pMidHost = new CraftPattern<>("mid", 1, List.of(
                CraftInput.of("raw", 1), CraftInput.returnedFrom("mold", 1, hostSource)), "midHost");
        var pMidAlt = new CraftPattern<>("mid", 1, List.of(CraftInput.of("altLeaf", 1)), "midAlt");
        var pAltLeaf0 = new CraftPattern<>("altLeaf", 1, List.of(CraftInput.of("raw", 1)), "altLeaf0");
        var pAltLeaf1 = new CraftPattern<>("altLeaf", 1, List.of(CraftInput.of("raw", 2)), "altLeaf1");
        var pTag = CraftPattern.tagConversion("raw", "tag", "tagConv");
        var pExtra = new CraftPattern<>("other", 1, List.of(CraftInput.of("raw", 1)), "other");

        var graph = CraftGraph.<String>builder()
                .stock("raw", 20)
                .reusableStock("host", "mold", 1)
                .pattern(pIncT)
                .pattern(pByprodT)
                .pattern(pPlainT)
                .pattern(pMidHost)
                .pattern(pMidAlt)
                .pattern(pAltLeaf0)
                .pattern(pAltLeaf1)
                .pattern(pTag)
                .pattern(pExtra)
                .build();

        var firings1 = new java.util.IdentityHashMap<CraftPattern<String>, Long>();
        firings1.put(pIncT, 2L);
        firings1.put(pMidHost, 2L);
        firings1.put(pTag, 2L);
        var plan1 = new CraftPlan<>(true, true, firings1, Map.of("raw", 4L),
                Map.of(), Map.of(), Map.of(), 0, false);

        var firings2 = new java.util.IdentityHashMap<CraftPattern<String>, Long>();
        firings2.put(pPlainT, 1L);
        firings2.put(pMidHost, 2L);
        var plan2 = new CraftPlan<>(true, true, firings2, Map.of("raw", 3L),
                Map.of(), Map.of(), Map.of(), 0, false);

        Class<?> searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructor(
                CraftGraph.class, Object.class, long.class, CraftPlan.class, int.class,
                java.util.function.Function.class, FeasibleConsumptionOptimizer.IndexCache.class,
                java.util.function.IntPredicate.class, FeasibleOptimizationBudget.class);
        ctor.setAccessible(true);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var acceptedNext = new java.util.concurrent.atomic.AtomicReference<CraftPlan<String>>(plan2);
        Object state;
        try (var budget = new FeasibleOptimizationBudget(60_000_000_000L, 0L)) {
            state = ctor.newInstance(graph, "T", 1L, plan1, 32,
                    (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> acceptedNext.get(),
                    cache, (java.util.function.IntPredicate) w -> true, budget);
        }

        var indexField = searchClass.getDeclaredField("index");
        var availableStockField = searchClass.getDeclaredField("availableStock");
        var extendRegionField = searchClass.getDeclaredField("extendRegion");
        var propagateStock = searchClass.getDeclaredMethod("propagateStock");
        var sharedRegion = searchClass.getDeclaredMethod("sharedRegion");
        var regionPatternsByOutput = searchClass.getDeclaredMethod("regionPatternsByOutput");
        var regionGraphExcluding = searchClass.getDeclaredMethod("regionGraphExcluding", int[].class);
        var probe = searchClass.getDeclaredMethod("probe", CraftGraph.class);
        var hasByproducts = CraftGraph.class.getDeclaredMethod("hasByproducts");
        var hasHostFeedbackSeeds = CraftGraph.class.getDeclaredMethod("hasHostFeedbackSeeds");
        var hasTagConversions = CraftGraph.class.getDeclaredMethod("hasTagConversions");
        for (var f : new java.lang.reflect.Field[] {indexField, availableStockField, extendRegionField}) {
            f.setAccessible(true);
        }
        for (var m : new java.lang.reflect.Method[] {
                propagateStock, sharedRegion, regionPatternsByOutput, regionGraphExcluding, probe,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions}) {
            m.setAccessible(true);
        }

        Object index = cache.get(graph, "T");
        indexField.set(state, index);
        availableStockField.setBoolean(state, false);
        propagateStock.invoke(state);
        sharedRegion.invoke(state);

        var idsByPattern = checkedPatternIds(index);

        int idIncT = idsByPattern.get(pIncT);
        int idByprodT = idsByPattern.get(pByprodT);
        int idPlainT = idsByPattern.get(pPlainT);
        int idMidHost = idsByPattern.get(pMidHost);
        int idTag = idsByPattern.get(pTag);

        // Cached closed grouping reused across calls; untouched output lists share exact identity.
        @SuppressWarnings("unchecked")
        Map<String, List<CraftPattern<String>>> closedMap1 =
                (Map<String, List<CraftPattern<String>>>) regionPatternsByOutput.invoke(state);
        assertSame(closedMap1, regionPatternsByOutput.invoke(state));

        @SuppressWarnings("unchecked")
        CraftGraph<String> dropTwoOfT =
                (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) new int[] {idIncT, idByprodT});
        assertEquals(1, dropTwoOfT.patternsFor("T").size());
        assertSame(pPlainT, dropTwoOfT.patternsFor("T").get(0));
        assertSame(closedMap1.get("mid"), dropTwoOfT.patternsFor("mid"),
                "untouched output list must be zero-copy reused");
        assertSame(closedMap1.get("tag"), dropTwoOfT.patternsFor("tag"),
                "untouched output list must be zero-copy reused");
        // Removing the sole byproduct route must clear hasByproducts while keeping the other two flags.
        assertFalse((boolean) hasByproducts.invoke(dropTwoOfT));
        assertTrue((boolean) hasHostFeedbackSeeds.invoke(dropTwoOfT));
        assertTrue((boolean) hasTagConversions.invoke(dropTwoOfT));

        // Removing all routes of output T removes the key cleanly.
        @SuppressWarnings("unchecked")
        CraftGraph<String> dropAllOfT =
                (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) new int[] {idIncT, idByprodT, idPlainT});
        assertTrue(dropAllOfT.patternsFor("T").isEmpty());

        // Removing the sole host-feedback-seed route clears hasHostFeedbackSeeds only.
        @SuppressWarnings("unchecked")
        CraftGraph<String> dropHost =
                (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) new int[] {idMidHost});
        assertTrue((boolean) hasByproducts.invoke(dropHost));
        assertFalse((boolean) hasHostFeedbackSeeds.invoke(dropHost));
        assertTrue((boolean) hasTagConversions.invoke(dropHost));
        assertEquals(List.of(pIncT, pByprodT, pPlainT), dropHost.patternsFor("T"));
        for (int i = 0; i < 3; i++) {
            assertSame(closedMap1.get("T").get(i), dropHost.patternsFor("T").get(i));
        }

        // Removing the sole tag conversion clears hasTagConversions only.
        @SuppressWarnings("unchecked")
        CraftGraph<String> dropTag =
                (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) new int[] {idTag});
        assertTrue((boolean) hasByproducts.invoke(dropTag));
        assertTrue((boolean) hasHostFeedbackSeeds.invoke(dropTag));
        assertFalse((boolean) hasTagConversions.invoke(dropTag));

        // Removing all three special routes together clears all three flags.
        @SuppressWarnings("unchecked")
        CraftGraph<String> dropAllSpecial =
                (CraftGraph<String>) regionGraphExcluding.invoke(state, (Object) new int[] {idByprodT, idMidHost, idTag});
        assertFalse((boolean) hasByproducts.invoke(dropAllSpecial));
        assertFalse((boolean) hasHostFeedbackSeeds.invoke(dropAllSpecial));
        assertFalse((boolean) hasTagConversions.invoke(dropAllSpecial));

        // Switching extendRegion selects a distinct cached map with extended alternatives.
        extendRegionField.setBoolean(state, true);
        @SuppressWarnings("unchecked")
        Map<String, List<CraftPattern<String>>> fullMap =
                (Map<String, List<CraftPattern<String>>>) regionPatternsByOutput.invoke(state);
        assertNotSame(closedMap1, fullMap);
        assertSame(fullMap, regionPatternsByOutput.invoke(state));
        assertTrue(fullMap.get("altLeaf").size() >= closedMap1.get("altLeaf").size());

        // Accepting a better plan via probe() invalidates cached groupings and reorders incumbent first.
        boolean improved = (boolean) probe.invoke(state, dropAllSpecial);
        assertTrue(improved);
        extendRegionField.setBoolean(state, false);
        sharedRegion.invoke(state);
        @SuppressWarnings("unchecked")
        Map<String, List<CraftPattern<String>>> afterAccept =
                (Map<String, List<CraftPattern<String>>>) regionPatternsByOutput.invoke(state);
        assertNotSame(closedMap1, afterAccept);
        assertNotSame(fullMap, afterAccept);
        assertSame(pPlainT, afterAccept.get("T").get(0), "new incumbent must lead output T routes");
    }

    @Test
    void localWorthwhileReusedTopologyMatchesFreshFilteredScanAndBlocksDisabledByproductsAndSeeds()
            throws ReflectiveOperationException {
        // Explicit scenario: withdrawing a route that supplies a zero-cost byproduct or tag seed must
        // prevent that route from supplying free byproducts or zero-cost seeds in localWorthwhile.
        var pIncT = new CraftPattern<>("T", 1, List.of(CraftInput.of("M", 1)), "incT");
        var pByprod = new CraftPattern<>("B", 1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("freeMid", 1)), "byprod");
        var pUseFree = new CraftPattern<>("T", 2, List.of(CraftInput.of("freeMid", 1)), "useFree");
        var pTagSeed = CraftPattern.tagConversion("raw", "M", "tagSeed");
        var pExpensiveM = new CraftPattern<>("M", 1, List.of(CraftInput.of("raw", 5)), "expM");
        var pZeroNeed = new CraftPattern<>("T", 1, List.of(), "zeroNeed");

        var graph = CraftGraph.<String>builder()
                .stock("raw", 10)
                .pattern(pIncT)
                .pattern(pByprod)
                .pattern(pUseFree)
                .pattern(pTagSeed)
                .pattern(pExpensiveM)
                .pattern(pZeroNeed)
                .build();

        var firings = new java.util.IdentityHashMap<CraftPattern<String>, Long>();
        firings.put(pIncT, 2L);
        firings.put(pExpensiveM, 2L);
        var incumbent = new CraftPlan<>(true, true, firings, Map.of("raw", 10L),
                Map.of(), Map.of(), Map.of(), 0, false);

        Class<?> searchClass = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
        var ctor = searchClass.getDeclaredConstructor(
                CraftGraph.class, Object.class, long.class, CraftPlan.class, int.class,
                java.util.function.Function.class, FeasibleConsumptionOptimizer.IndexCache.class,
                java.util.function.IntPredicate.class, FeasibleOptimizationBudget.class);
        ctor.setAccessible(true);
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var state = ctor.newInstance(graph, "T", 2L, incumbent, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                cache, (java.util.function.IntPredicate) w -> true, null);

        var indexField = searchClass.getDeclaredField("index");
        var availableStockField = searchClass.getDeclaredField("availableStock");
        var extendRegionField = searchClass.getDeclaredField("extendRegion");
        var propagateStock = searchClass.getDeclaredMethod("propagateStock");
        var sharedRegion = searchClass.getDeclaredMethod("sharedRegion");
        var sharedRegionLength = searchClass.getDeclaredMethod("sharedRegionLength");
        var regionTopology = searchClass.getDeclaredMethod("regionTopology");
        var localWorthwhileExcluding = searchClass.getDeclaredMethod("localWorthwhileExcluding", int[].class);
        var localWorthwhileFresh = searchClass.getDeclaredMethod("localWorthwhile", int[].class, int.class);
        for (var f : new java.lang.reflect.Field[] {indexField, availableStockField, extendRegionField}) {
            f.setAccessible(true);
        }
        for (var m : new java.lang.reflect.Method[] {
                propagateStock, sharedRegion, sharedRegionLength, regionTopology,
                localWorthwhileExcluding, localWorthwhileFresh}) {
            m.setAccessible(true);
        }

        Object index = cache.get(graph, "T");
        indexField.set(state, index);
        availableStockField.setBoolean(state, false);
        propagateStock.invoke(state);
        int[] reg = (int[]) sharedRegion.invoke(state);
        int rLen = (int) sharedRegionLength.invoke(state);
        Object topo1 = regionTopology.invoke(state);
        assertSame(topo1, regionTopology.invoke(state), "region topology must be cached in same regionVersion");

        // A wide chain has one forced prefix, a stocked intermediate and a
        // second producer of the leaf through a side output. Compare every cut
        // to a fresh topology, including after changing the inventory caps.
        int depth = FeasibleConsumptionOptimizer.MAX_PROBES + 8;
        var chain = CraftGraph.<String>builder().stock("raw", 2).stock("k3", 1);
        var counts = new LinkedHashMap<CraftPattern<String>, Long>();
        var root = new CraftPattern<>("T", 1, List.of(CraftInput.of("k1", 1), CraftInput.of("B", 1)), "root");
        var sibling = new CraftPattern<>("B", 1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("k" + (depth - 1), 1)), "sibling");
        chain.pattern(root).pattern(sibling);
        counts.put(root, 1L);
        counts.put(sibling, 1L);
        for (int i = 1; i < depth; i++) {
            var recipe = new CraftPattern<>("k" + i, 1,
                    List.of(CraftInput.of(i + 1 == depth ? "raw" : "k" + (i + 1), 1)), "step" + i);
            chain.pattern(recipe);
            counts.put(recipe, 1L);
        }
        var large = chain.build();
        var seed = new CraftPlan<>(true, true, counts, Map.of("raw", 2L),
                Map.of(), Map.of(), Map.of(), 0, false);
        var largeCache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var search = ctor.newInstance(large, "T", 1L, seed, 32,
                (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) g -> null,
                largeCache, (java.util.function.IntPredicate) w -> true, null);
        indexField.set(search, largeCache.get(large, "T"));
        for (boolean full : new boolean[] {false, true, false}) {
            availableStockField.setBoolean(search, full);
            propagateStock.invoke(search);
            int[] routes = (int[]) sharedRegion.invoke(search);
            int length = (int) sharedRegionLength.invoke(search);
            assertTrue(length > FeasibleConsumptionOptimizer.MAX_PROBES);
            for (int i = 0; i < length; i++) {
                int[] removed = {routes[i]};
                int[] kept = filterOut(routes, length, removed);
                assertEquals(localWorthwhileFresh.invoke(search, kept, kept.length),
                        localWorthwhileExcluding.invoke(search, (Object) removed), "stock=" + full + " route=" + i);
            }
        }

        // Test all single and pair withdrawals on this graph (covering byproduct, zero-need, tag-seed routes).
        for (int i = 0; i < rLen; i++) {
            int[] w1 = new int[] {reg[i]};
            int[] f1 = filterOut(reg, rLen, w1);
            assertEquals(localWorthwhileFresh.invoke(state, f1, f1.length),
                    localWorthwhileExcluding.invoke(state, (Object) w1), "single withdraw pos=" + i);
            for (int j = i + 1; j < rLen; j++) {
                int[] w2 = new int[] {reg[i], reg[j]};
                int[] f2 = filterOut(reg, rLen, w2);
                assertEquals(localWorthwhileFresh.invoke(state, f2, f2.length),
                        localWorthwhileExcluding.invoke(state, (Object) w2), "pair withdraw " + i + "," + j);
            }
        }

        // Randomized multi-route cyclic/byproduct/tag graphs: verify 1..4 withdrawals match fresh scan.
        var rng = new java.util.Random(20261201L);
        for (int trial = 0; trial < 40; trial++) {
            var gb = CraftGraph.<String>builder();
            int nItems = 8 + rng.nextInt(8);
            for (int k = 0; k < nItems; k++) {
                if (rng.nextInt(3) == 0) gb.stock("K" + k, 1 + rng.nextInt(20));
            }
            gb.stock("RAW", 100);
            // Always provide a valid incumbent chain to T.
            var incP = new CraftPattern<>("T", 1, List.of(CraftInput.of("RAW", 4)), "inc-" + trial);
            gb.pattern(incP);
            for (int r = 0; r < 24; r++) {
                String out = r < 4 ? "T" : "K" + rng.nextInt(nItems);
                int inCnt = rng.nextInt(3);
                var ins = new ArrayList<CraftInput<String>>();
                for (int s = 0; s < inCnt; s++) {
                    String inKey = rng.nextInt(4) == 0 ? "RAW" : "K" + rng.nextInt(nItems);
                    ins.add(CraftInput.of(inKey, 1 + rng.nextInt(3)));
                }
                var sides = new ArrayList<CraftOutput<String>>();
                if (rng.nextInt(4) == 0) {
                    sides.add(CraftOutput.of("K" + rng.nextInt(nItems), 1));
                }
                if (inCnt == 1 && sides.isEmpty() && rng.nextInt(5) == 0) {
                    gb.pattern(CraftPattern.tagConversion(ins.get(0).key(), out, "tag-" + trial + "-" + r));
                } else {
                    gb.pattern(new CraftPattern<>(out, 1 + rng.nextInt(3), ins, sides, "p-" + trial + "-" + r));
                }
            }
            var g = gb.build();
            var incMap = new java.util.IdentityHashMap<CraftPattern<String>, Long>();
            incMap.put(incP, 5L);
            var incPlan = new CraftPlan<>(true, true, incMap, Map.of("RAW", 20L),
                    Map.of(), Map.of(), Map.of(), 0, false);
            var trialCache = new FeasibleConsumptionOptimizer.IndexCache<String>();
            var st = ctor.newInstance(g, "T", 5L, incPlan, 32,
                    (java.util.function.Function<CraftGraph<String>, CraftPlan<String>>) cand -> null,
                    trialCache, (java.util.function.IntPredicate) w -> true, null);
            Object idx = trialCache.get(g, "T");
            indexField.set(st, idx);
            availableStockField.setBoolean(st, false);
            propagateStock.invoke(st);
            int[] shared = (int[]) sharedRegion.invoke(st);
            for (boolean ext : new boolean[] {false, true}) {
                extendRegionField.setBoolean(st, ext);
                int len = (int) sharedRegionLength.invoke(st);
                if (len == 0) continue;
                for (int sample = 0; sample < 8; sample++) {
                    int wLen = 1 + rng.nextInt(Math.min(4, len));
                    int[] w = new int[wLen];
                    for (int k = 0; k < wLen; k++) w[k] = shared[rng.nextInt(len)];
                    int[] f = filterOut(shared, len, w);
                    assertEquals(localWorthwhileFresh.invoke(st, f, f.length),
                            localWorthwhileExcluding.invoke(st, (Object) w),
                            "trial=" + trial + " ext=" + ext + " sample=" + sample);
                }
            }
        }
    }

    private static int[] filterOut(int[] shared, int len, int[] withdrawn) {
        int[] buf = new int[len];
        int out = 0;
        outer:
        for (int i = 0; i < len; i++) {
            int p = shared[i];
            for (int w : withdrawn) if (p == w) continue outer;
            buf[out++] = p;
        }
        return java.util.Arrays.copyOf(buf, out);
    }
}
