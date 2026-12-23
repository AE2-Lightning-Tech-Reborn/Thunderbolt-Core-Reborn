package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3LargeFrontierTest {
    private static CraftPlan<String> solve(CraftGraph<String> graph, long amount) {
        return V3LargeFrontier.tryPlan(graph, "X", amount, new CraftPlannerV3.Budget(5_000));
    }

    private static List<CraftInput<String>> oversizedInputs(String key) {
        int limit = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
        assumeTrue(limit <= 1_000_000);
        return Collections.nCopies(limit, of(key, 1));
    }

    @Test
    void mixedBatchesOnAnOversizedGraphStillShareTheFixedInput() {
        var recipes = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 2), of("B", 1)))
                .pattern("B", 1, List.of(of("m0", 1)))
                .pattern("X", 1, List.of(of("huge", 1)))
                .pattern("huge", 1, oversizedInputs("dust"))
                .stock("m0", 7).stock("m1", 2);
        for (int i = 0; i < 40; i++) {
            recipes.pattern("A", i == 0 ? 1 : 2, List.of(of("p" + i, 1)))
                    .pattern("p" + i, 1, List.of(of("m" + i, 1)));
        }
        var graph = recipes.build();
        var result = CraftPlannerV3.solve(graph, "X", 3);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.SUPPLY));
        var plan = result.planning().plan();
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        assertTrue(plan.usedStock().get("m0") <= 7);
        assertTrue(plan.usedStock().get("m1") > 0);

        // If the first probe misses the exact request, all later probes are smaller.
        var exact = new CraftPlannerV3.Session<String>();
        exact.preparePartial(3);
        var full = CraftPlannerV3.solve(graph, "X", 3, exact);
        assertEquals(result.status(), full.status());
        assertEquals(result.searchWork(), full.searchWork());
        assertNotNull(CraftPlannerV3.replay(graph, full.planning().plan().firings(), "X", 3));
        var gameExact = new CraftPlannerV3.Session<String>();
        gameExact.preparePartial(3);
        var gameFull = gameExact.gamePlan(graph, "X", 3);
        assertTrue(gameFull.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, gameFull.firings(), "X", 3));

        var direct = CraftPlannerV3.solve(graph, "X", 4);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, direct.status());
        var partial = new CraftPlannerV3.Session<String>();
        partial.preparePartial(4);
        var probe = CraftPlannerV3.solve(graph, "X", 4, partial);
        assertEquals(direct.status(), probe.status());
        assertEquals(direct.searchWork(), probe.searchWork());

        var first = CraftPlannerV3.solve(graph, "X", 3, partial);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, first.status());
        assertNotNull(CraftPlannerV3.replay(graph, first.planning().plan().firings(), "X", 3));
        assertEquals(3L, partial.certifiedAmountBelow(4));

        var gameSession = new CraftPlannerV3.Session<String>();
        gameSession.preparePartial(4);
        assertFalse(gameSession.gamePlan(graph, "X", 4).feasible());
        var gamePartial = gameSession.gamePlan(graph, "X", 3);
        assertTrue(gamePartial.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, gamePartial.firings(), "X", 3));
        assertEquals(3L, gameSession.certifiedAmountBelow(4));
    }

    @Test
    void aNearbyMandatoryLimitMustBeReplayedBeforeSkippingQuantityBits() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 32_768);
        // The cell is mandatory. Plate has an alternate route, so its ore is not
        // included in the limit even when that alternate cannot start.
        for (int request : new int[]{4_096, 66_518}) {
            for (boolean tight : new boolean[]{true, false}) {
                int cells = request - 1;
                int ore = tight ? request : request - 1_000;
                // At 4,096 a full rescan per bit exhausts the budget before 4,095.
                int slots = request == 4_096 ? 768 : 1;
                var graph = CraftGraph.<String>builder()
                        .pattern("X", 1, List.of(of("plate", 1), of("cell", 1)))
                        .pattern("plate", 1, Collections.nCopies(slots, of("ore", 1)))
                        .pattern("plate", 1, List.of(of("huge", 1)))
                        .pattern("huge", 1, oversizedInputs("dust"))
                        .stock("cell", cells).stock("ore", (long) ore * slots).build();
                var session = new CraftPlannerV3.Session<String>(32_768);
                session.preparePartial(request);
                var full = CraftPlannerV3.solve(graph, "X", request, session);
                assertFalse(full.planning().plan().feasible());
                assertEquals(tight ? cells : 0, session.maximumBelow(request));
                int expected = Math.min(cells, ore);
                var reduced = CraftPlannerV3.solve(graph, "X", expected, session);
                assertEquals(CraftPlannerV3.Status.FEASIBLE, reduced.status());
                if (tight) assertEquals(0, reduced.searchWork());
                var plan = reduced.planning().plan();
                assertEquals(Map.of("cell", (long) expected, "ore", (long) expected * slots), plan.usedStock());
                assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", expected));
            }
        }
    }

    @Test
    void expensiveHighBitsLeaveWorkForStockedIntermediatesOnLowerBits() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var recipes = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("huge", 1)))
                .pattern("huge", 1, oversizedInputs("dust"))
                .stock("plate", 353);
        for (int i = 0; i < 512; i++) recipes.pattern("plate", 1, List.of(of("m" + i, 1)));
        var graph = recipes.build();
        var session = new CraftPlannerV3.Session<String>(16_384);
        session.preparePartial(4_096);
        var full = CraftPlannerV3.solve(graph, "X", 4_096, session);
        assertFalse(full.planning().plan().feasible());
        int work = full.searchWork();
        long crafted = 0;
        for (int bit = 2_048; bit > 0; bit /= 2) {
            long amount = crafted + bit;
            var result = CraftPlannerV3.solve(graph, "X", amount, session);
            work += result.searchWork();
            assertTrue(work <= 16_384);
            if (!result.planning().plan().feasible()) continue;
            var plan = result.planning().plan();
            assertEquals(Map.of("plate", amount), plan.usedStock());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", amount));
            crafted = amount;
        }
        assertEquals(353L, crafted);
        assertEquals(crafted, session.certifiedAmountBelow(4_096));
    }

    @Test
    void aPinnedSelfOrTwoStepCycleExitsEarlyAndLeavesTheShoppingListIntact() {
        for (boolean self : new boolean[]{false, true}) {
            var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 1)))
                    .pattern("A", 1, List.of(of(self ? "A" : "B", 1)))
                    .pattern("B", 1, List.of(of("A", 1))).build();
            var retry = new CraftPlannerV3.Budget(64);
            assertNull(V3LargeFrontier.retry(graph, "X", 12, retry, Map.of()));
            assertFalse(retry.refused);
            var preview = V3LargeFrontier.planOrPreview(graph, "X", 12,
                    new CraftPlannerV3.Budget(4_096), ignored -> null);
            assertNotNull(preview);
            assertFalse(preview.feasible());
            assertEquals(Map.of("A", 12L), preview.missing());
            assertEquals(Map.of(graph.patternsFor("X").getFirst(), 12L), preview.firings());
        }
    }

    @Test
    void aSourceOnlyFrontierPolicyCompetesWithStockOnTheFullRequest() {
        for (boolean expensive : new boolean[]{true, false}) {
            var graph = CraftGraph.<String>builder()
                    .pattern("X", 1, List.of(of("A", 1), of("B", 1)), List.of(CraftOutput.of("slag", 1)))
                    .pattern("B", 1, List.of())
                    .pattern("B", 1, List.of(of("huge", 1)))
                    .pattern("huge", 1, oversizedInputs("dust"))
                    .stock("ore", 8)
                    .pattern(CraftPattern.weighted("source", 1, List.of(), List.of(), "source", 40))
                    .pattern(CraftPattern.weighted("A", 1, expensive ? List.of(of("source", 1)) : List.of(),
                            List.of(), "synthesize", 1))
                    .pattern(CraftPattern.weighted("A", 1, List.of(of("plate", 1)), List.of(), "ingot", 2))
                    .pattern("plate", 1, List.of(of("ore", 1))).build();
            var direct = CraftPlannerV3.solve(graph, "X", 8);
            var session = new CraftPlannerV3.Session<String>();
            session.preparePartial(8);
            var first = CraftPlannerV3.solve(graph, "X", 8, session);
            assertEquals(direct.searchWork(), first.searchWork());
            for (var answer : List.of(direct, first)) {
                assertEquals(CraftPlannerV3.Status.FEASIBLE, answer.status());
                var plan = answer.planning().plan();
                assertEquals(BigInteger.valueOf(expensive ? 40 : 24), plan.executionCount());
                assertEquals(expensive ? Map.of("ore", 8L) : Map.of(), plan.usedStock());
                assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 8));
                assertTrue(answer.attempts().contains(CraftPlannerV3.Path.SUPPLY));
                assertEquals(expensive ? CraftPlannerV3.Path.SUPPLY : CraftPlannerV3.Path.FRONTIER, answer.path());
            }
            var game = new CraftPlannerV3.Session<String>();
            game.preparePartial(8);
            assertEquals(direct.planning().plan().firings(), game.gamePlan(graph, "X", 8).firings());

            // If no comparison fits, keep the valid source policy.
            var small = CraftPlannerV3.solve(graph, "X", 8, new CraftPlannerV3.Session<>(4_096));
            assertTrue(small.searchWork() <= 4_096);
            assertEquals(CraftPlannerV3.Status.FEASIBLE, small.status());
            assertEquals(BigInteger.valueOf(expensive ? 344 : 24), small.planning().plan().executionCount());
            assertNotNull(CraftPlannerV3.replay(graph, small.planning().plan().firings(), "X", 8));
        }
    }

    @Test
    void directStockCanHideACheaperBulkRouteEvenWithoutATag() {
        var direct = new CraftPattern<>("X", 1, List.of(of("ingot", 1)), "direct");
        var batch = new CraftPattern<>("X", 7, List.of(of("plate", 1)), "batch");
        var plate = new CraftPattern<>("plate", 1, List.of(of("ore", 1)), "plate");
        var graph = CraftGraph.<String>builder().pattern(direct).pattern(batch).pattern(plate)
                .stock("ingot", 7).stock("ore", 1).stock("X", 1).build();
        var initial = CraftPlannerV3.replay(graph, Map.of(direct, 7L), "X", 8);
        assertNotNull(initial);
        var improved = V3LargePrices.cheaperStockedBatch(graph, "X", 8, initial,
                new CraftPlannerV3.Budget(8192), reduced -> solve(reduced, 8));
        assertNotNull(improved);
        assertEquals(Map.of(plate, 1L, batch, 1L), improved.firings());
        assertEquals(Map.of("ore", 1L, "X", 1L), improved.usedStock());
        assertEquals(BigInteger.TWO, improved.executionCount());
        assertNotNull(CraftPlannerV3.replay(graph, improved.firings(), "X", 8));
        assertEquals(Map.of(direct, 7L), initial.firings());
    }

    @Test
    void repricesDirectTagDrawWhenTwoPaidStepsCanReplaceSeven() {
        var direct = new CraftPattern<>("X", 1, List.of(of("metal", 1)), "direct");
        var member = CraftPattern.tagConversion("ingot", 2, "metal", "bind");
        var batch = new CraftPattern<>("X", 7, List.of(of("plate", 1)), "batch");
        var plate = new CraftPattern<>("plate", 1, List.of(of("ore", 1)), "plate");
        var graph = CraftGraph.<String>builder().pattern(direct).pattern(member).pattern(batch).pattern(plate)
                .stock("ingot", 14).stock("ore", 1).build();
        var seed = CraftPlannerV3.replay(graph, Map.of(direct, 7L, member, 7L), "X", 7);
        assertNotNull(seed);
        var tiny = new CraftPlannerV3.Budget(1);
        assertNull(V3LargePrices.cheaperStockedBatch(graph, "X", 7, seed, tiny, ignored -> fail()));
        assertTrue(tiny.refused);
        var plan = V3LargePrices.cheaperStockedBatch(graph, "X", 7, seed, new CraftPlannerV3.Budget(8192),
                reduced -> solve(reduced, 7));
        assertNotNull(plan);
        assertEquals(Map.of(plate, 1L, batch, 1L), plan.firings());
        assertEquals(BigInteger.TWO, plan.executionCount());
        assertEquals(Map.of("ore", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 7));
        assertEquals(Map.of("ingot", 14L), seed.usedStock());
        assertEquals(BigInteger.valueOf(7), seed.executionCount());
    }

    @Test
    void smallerTagBatchCanUseStockBeforeAnyIntermediateWasVisited() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 6, List.of(of("A", 3)))
                .pattern("X", 2, List.of(of("metal", 1)))
                .pattern("A", 1, List.of(of("X", 2)))
                .pattern(CraftPattern.tagConversion("A", "metal", "a"))
                .stock("A", 2).build();
        var plan = solve(graph, 3);
        assertNotNull(plan);
        assertEquals(Map.of("A", 2L), plan.usedStock());
        assertEquals(2L, plan.firings().get(graph.patternsFor("X").getLast()));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        assertNull(solve(graph.withStockLimits(Map.of("A", 1L)), 3));
    }

    @Test
    void firstStockedTagDoesNotHideACheaperBatch() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("small", 1)))
                .pattern("X", 2, List.of(of("large", 1)))
                .pattern(CraftPattern.tagConversion("A", "small", "a"))
                .pattern(CraftPattern.tagConversion("B", "large", "b"))
                .stock("A", 1_000_000).stock("B", 500_000).build();
        var plan = solve(graph, 1_000_000);
        assertNotNull(plan);
        assertEquals(Map.of("B", 500_000L), plan.usedStock());
        assertEquals(500_000L, plan.executionCount().longValueExact());
    }

    @Test
    void sideOutputMakesThePaidSiblingConversionRedundant() {
        // The supplier fires once for both boxes. Keep a wide unused branch behind
        // the stocked ore so this exercises the same route with either graph guard.
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("box", 1)))
                .pattern("box", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("B", 3, List.of(of("ore", 1)), List.of(CraftOutput.of("A", 3)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("ore", 1, Collections.nCopies(65_536, of("dust", 1)))
                .stock("ore", 10).build();
        var result = CraftPlannerV3.solve(graph, "X", 2);
        var plan = result.planning().plan();
        assertTrue(plan.feasible());
        assertEquals(BigInteger.valueOf(5), plan.executionCount());
        assertEquals(Map.of("ore", 1L), plan.usedStock());
        assertFalse(plan.firings().containsKey(graph.patternsFor("A").getFirst()));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 2));
        assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
    }

    @Test
    void compactPolicyCanAvoidAnOversizedAlternativeWithoutRemovingTheCutoff() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .pattern("plate", 1, List.of(of("branch", 1)))
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("ore", 3).build();
        var result = CraftPlannerV3.solve(graph, "X", 3);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(Map.of("ore", 3L), result.planning().plan().usedStock());
        assertTrue(result.searchWork() > 0 && result.searchWork() < 100);
        assertFalse(result.planning().plan().budgetExhausted());

        var tiny = CraftPlannerV3.solve(graph, "X", 3, new CraftPlannerV3.Session<>(1));
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, tiny.status());
        assertEquals(CraftPlannerV3.Path.CUTOFF, tiny.path());
        assertTrue(tiny.searchWork() <= 1);
        assertTrue(tiny.planning().plan().budgetExhausted());
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, CraftPlannerV3.solve(graph, "X", 4).status());
    }

    @Test
    void wholeOrderCanProveACommonRawDeficitBeyondTheScanLimit() {
        var recipes = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("plate", 1), of("cell", 4)))
                .pattern("X", 1, List.of(of("plate", 1), of("cell", 3)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .pattern("plate", 1, List.of(of("branch", 1)))
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("X", 1).stock("ore", 10).stock("cell", 7);
        var graph = recipes.build();
        var result = CraftPlannerV3.solve(graph, "X", 5);
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
        assertEquals(CraftPlannerV3.Path.CAPACITY, result.path());
        assertEquals(Map.of("cell", 1L), plan.missing());
        assertNotNull(CraftPlannerV3.replay(graph.withAdditionalStock(plan.missing()), plan.firings(), "X", 5));
        assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
        var partial = new CraftPlannerV3.Session<String>();
        partial.preparePartial(5);
        var first = CraftPlannerV3.solve(graph, "X", 5, partial);
        assertEquals(result.status(), first.status());
        assertEquals(result.searchWork(), first.searchWork());
        assertEquals(CraftPlannerV3.Status.FEASIBLE, CraftPlannerV3.solve(graph, "X", 3, partial).status());

        var side = recipes.pattern("plate", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("cell", 2))).build();
        assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, CraftPlannerV3.solve(side, "X", 5).status());
        var bypass = recipes.pattern("X", 1, List.of(of("ore", 1))).build();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, CraftPlannerV3.solve(bypass, "X", 5).status());
        assertEquals(5, V3FrontierLimit.upper(graph, "X", 5, new CraftPlannerV3.Budget(4)));
    }

    @Test
    void oversizedRootUsesOnlyOrdinaryTargetStockUnderATinyBudget() {
        var wide = new CraftPattern<>("X", 1, oversizedInputs("dust"), "wide");
        var graph = CraftGraph.<String>builder().pattern(wide).stock("X", 2).build();
        var session = new CraftPlannerV3.Session<String>(1);
        var partial = CraftPlannerV3.solve(graph, "X", 3, session);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, partial.status());
        assertEquals(Map.of("X", 2L), partial.planning().plan().usedStock());
        assertEquals(Map.of("X", 1L), partial.planning().plan().missing());
        assertEquals(Map.of("X", 3L), partial.planning().plan().grossDemand());

        var enough = CraftPlannerV3.solve(graph, "X", 2, session);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, enough.status());
        assertEquals(Map.of("X", 2L), enough.planning().plan().usedStock());
        assertTrue(enough.planning().plan().firings().isEmpty());
        assertTrue(enough.planning().plan().missing().isEmpty());
        assertTrue(partial.searchWork() + enough.searchWork() <= 1);

        var seeded = CraftGraph.<String>builder().pattern(wide).stock("X", 1).selfSeedStock("X", 2).build();
        var unavailable = CraftPlannerV3.solve(seeded, "X", 2);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, unavailable.status());
        assertEquals(Map.of("X", 1L), unavailable.planning().plan().usedStock());
        assertEquals(Map.of("X", 1L), unavailable.planning().plan().missing());
    }

    @Test
    void intermediatePreviewBindsWholeTagBundlesAndReplaysInANewSession() {
        var first = CraftPattern.tagConversion("plank", 3, "wood", "same source");
        var second = CraftPattern.tagConversion("plank", 3, "wood", "same source");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("wood", 2), of("plate", 1)))
                .pattern(first).pattern(first).pattern(second)
                .pattern("plank", 1, List.of(of("log", 1)))
                .pattern("log", 1, List.of(of("plank", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .stock("plank", 4).stock("plate", 1).build();
        var preview = V3LargeFrontier.planOrPreview(graph, "X", 3, new CraftPlannerV3.Budget(5_000), g -> null);
        assertNotNull(preview);
        assertFalse(preview.feasible());
        assertEquals(Map.of("plank", 8L, "plate", 1L), preview.missing());
        assertEquals(4L, preview.firings().get(first));
        assertFalse(preview.firings().containsKey(second));
        assertEquals(Map.of("plank", 4L, "plate", 1L), preview.usedStock());
        var supplied = graph.withAdditionalStock(preview.missing());
        assertNotNull(CraftPlannerV3.replay(supplied, preview.firings(), "X", 3));
        assertTrue(solve(supplied, 3).feasible());
    }

    @Test
    void aRepeatedMultiHopOrderKeepsItsPreviewAndLeavesWorkForAnotherPolicy() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("X", 1))).build();
        var budget = new CraftPlannerV3.Budget(128);
        var preview = V3LargeFrontier.previewOnly(graph, "X", 3, budget);
        assertNotNull(preview);
        assertFalse(preview.feasible());
        assertEquals(Map.of("A", 3L), preview.missing());
        assertFalse(budget.refused);
        assertTrue(budget.remaining() > 0);
        assertNotNull(CraftPlannerV3.replay(graph.withAdditionalStock(preview.missing()), preview.firings(), "X", 3));
    }

    @Test
    void virtualItemsAreNeverListedEvenWhenAnOrdinaryProducerComesFirst() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("tag", 1)))
                .pattern("tag", 1, List.of(of("X", 1)))
                .pattern(CraftPattern.tagConversion("X", "tag", "virtual")).build();
        assertNull(V3LargeFrontier.planOrPreview(graph, "X", 1, new CraftPlannerV3.Budget(5_000), g -> null));
    }

    @Test
    void exactLeafDemandSupersedesAnEarlierIntermediatePreview() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 3)))
                .pattern("plate", 2, List.of(of("ingot", 1)))
                .pattern("ingot", 1, List.of(of("ore", 3)))
                .stock("ore", 2).build();
        var preview = V3LargeFrontier.planOrPreview(graph, "X", 1, new CraftPlannerV3.Budget(5_000), g -> null);
        assertNotNull(preview);
        assertFalse(preview.feasible());
        assertEquals(Map.of("ore", 4L), preview.missing());
        var supplied = graph.withAdditionalStock(preview.missing());
        assertTrue(solve(supplied, 1).feasible());
        assertNotNull(CraftPlannerV3.replay(supplied, preview.firings(), "X", 1));
    }

    @Test
    void sharedCraftLessRecountsEveryBatchAndRejectsGraphOrTargetChanges() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1), of("cell", 1)))
                .pattern("plate", 1, List.of(of("ore", 1)))
                .pattern("plate", 1, List.of(of("branch", 1)))
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("cell", 997).stock("ore", 2_000).build();
        var session = assertCraftLess(graph, Map.of("cell", 34L));
        var changed = graph.withAdditionalStock(Map.of("cell", 1L));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(changed, "X", 997, session));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(graph, "plate", 997, session));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> CraftPlannerV3.solve(graph, "X", 996, session));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void sharedCraftLessKeepsTheSelectedRoutesWhenTwoRawMaterialsRunShort() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1), of("cell", 1)))
                .pattern("X", 1, oversizedInputs("dust"))
                .stock("cell", 997).stock("ore", 1_015);
        // The full order lacks both inputs. At 1,000 only cells are short. Reopening
        // every plate alternative for each bit would exhaust the shared budget.
        for (int cost = 1; cost <= 16; cost++)
            builder.pattern("plate", 1, List.of(of("ore", cost)));
        assertCraftLess(builder.build(), Map.of("cell", 34L, "ore", 16L));
    }

    private static CraftPlannerV3.Session<String> assertCraftLess(CraftGraph<String> graph,
            Map<String, Long> shortage) {
        var session = new CraftPlannerV3.Session<String>(1_000);
        session.preparePartial(1_031);
        var first = CraftPlannerV3.solve(graph, "X", 1_031, session);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, first.status());
        assertEquals(shortage, first.planning().plan().missing());
        long crafted = 0;
        int used = first.searchWork();
        for (long bit = Long.highestOneBit(1_031); bit > 0; bit /= 2) {
            long amount = crafted + bit;
            if (amount >= 1_031) continue;
            var result = CraftPlannerV3.solve(graph, "X", amount, session);
            used += result.searchWork();
            assertTrue(used <= 1_000);
            if (!result.planning().plan().feasible()) continue;
            var plan = result.planning().plan();
            assertEquals(Map.of("cell", amount, "ore", amount), plan.usedStock());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", amount));
            crafted = amount;
        }
        assertEquals(997L, crafted);
        assertEquals(crafted, session.certifiedAmountBelow(1_031));
        return session;
    }

    @Test
    void aLargeUnusedBranchStillAllowsCompetingTagsToReassignStock() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var blocked = new CraftPattern<>("X", 1, List.of(of("branch", 1)), "expansion");
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("left", 2), of("right", 1), of("A", 1)))
                .pattern(CraftPattern.tagConversion("C", "left", "C"))
                .pattern(CraftPattern.tagConversion("A", "left", "A"))
                .pattern(CraftPattern.tagConversion("B", 2, "right", "B"))
                .pattern(CraftPattern.tagConversion("A", 2, "right", "A"))
                .pattern(CraftPattern.tagConversion("C", "right", "C"))
                .pattern("branch", 1, List.of(of("huge", 1)))
                .pattern("huge", 1, oversizedInputs("ore"))
                .stock("X", 1).stock("A", 5).stock("C", 3);
        for (int i = 0; i < 500; i++) builder.pattern(blocked);
        var graph = builder.build();
        // Reserve two A directly. Use three A and one C for the left tag, two C for the right.
        var result = CraftPlannerV3.solve(graph, "X", 3);
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(Map.of("X", 1L, "A", 5L, "C", 3L), plan.usedStock());
        assertFalse(plan.firings().containsKey(blocked));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        var shortOrder = CraftPlannerV3.solve(graph, "X", 4);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, shortOrder.status());
        assertFalse(shortOrder.planning().plan().missing().isEmpty());
    }

    @Test
    void competingTagsCanUseASideOutputWithoutAPrimaryRecipeOnAWideGraph() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var batch = new CraftPattern<>("A", 2, List.of(of("ore", 1)), List.of(CraftOutput.of("B", 1)), "batch");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("left", 2), of("right", 2), of("A", 1)))
                .pattern(CraftPattern.tagConversion("B", "left", "B"))
                .pattern(CraftPattern.tagConversion("A", "left", "A"))
                .pattern(CraftPattern.tagConversion("A", "right", "A"))
                .pattern(CraftPattern.tagConversion("B", "right", "B"))
                .pattern(batch)
                .pattern("X", 1, oversizedInputs("dust"))
                .stock("ore", 3).stock("B", 1).stock("left", 1).build();
        // Three batches supply six A and three B. Reserve two A and bind the remaining
        // four A plus four B to the two tags. Using the stored left is also valid.
        var result = CraftPlannerV3.solve(graph, "X", 2, new CraftPlannerV3.Session<>(16_384));
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(3L, plan.usedStock().get("ore"));
        assertEquals(3L, plan.firings().get(batch));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 2));
    }

    @Test
    void smallSupplyTableReassignsOverlappingTagsAcrossTheLastTwoQuantityBits() {
        var supplier = new CraftPattern<>("A", 3, List.of(of("ore", 1)), List.of(CraftOutput.of("B", 3)), "mix");
        var bindB = CraftPattern.tagConversion("B", "T", "B as T");
        var bindA = CraftPattern.tagConversion("A", "T", "A as T");
        var onlyB = CraftPattern.tagConversion("B", "U", "B as U");
        var blocked = new CraftPattern<>("X", 1, List.of(of("branch", 1)), "blocked");
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("T", 1), of("U", 1)))
                .pattern(bindB).pattern(bindA).pattern(onlyB)
                .pattern(supplier).pattern(supplier)
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("ore", 1).stock("A", 2).stock("B", 1);
        // Reopening all alternatives on the last bit leaves too little work to build a
        // new table. The first probe has already enumerated the two supplier choices.
        for (int i = 0; i < 224; i++) builder.pattern(blocked);
        var graph = builder.build();
        var session = new CraftPlannerV3.Session<String>(5_400);
        session.preparePartial(4);
        var full = CraftPlannerV3.solve(graph, "X", 4, session);
        var two = CraftPlannerV3.solve(graph, "X", 2, session);
        var three = CraftPlannerV3.solve(graph, "X", 3, session);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, full.status());
        assertTrue(two.planning().plan().feasible());
        assertNotNull(CraftPlannerV3.replay(graph, two.planning().plan().firings(), "X", 2));
        // Five A and four B cover nine physical slots. Reserve three A and three B
        // for the direct and U slots, leaving exactly two A and one B for T.
        var plan = three.planning().plan();
        assertTrue(plan.feasible());
        assertEquals(Map.of("ore", 1L, "A", 2L, "B", 1L), plan.usedStock());
        assertEquals(1L, plan.firings().get(supplier));
        assertEquals(2L, plan.firings().get(bindA));
        assertEquals(1L, plan.firings().get(bindB));
        assertEquals(3L, plan.firings().get(onlyB));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
        assertTrue(full.searchWork() + two.searchWork() + three.searchWork() <= 5_400);
        assertEquals(3L, session.certifiedAmountBelow(4));
        assertEquals(0, CraftPlannerV3.solve(graph, "X", 3, session).searchWork());
        var supplied = graph.withAdditionalStock(Map.of("ore", 1L));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(supplied, "X", 2, session));
        assertThrows(IllegalArgumentException.class, () -> CraftPlannerV3.solve(graph, "A", 2, session));
    }

    @Test
    void aSupplierMixCannotSpendAnUnsupportedSecondBatchForItsSideOutput() {
        var supplier = new CraftPattern<>("A", 2, List.of(of("ore", 1)), List.of(CraftOutput.of("B", 2)), "mix");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 2), of("T", 3)))
                .pattern(CraftPattern.tagConversion("B", "T", "B as T"))
                .pattern(supplier).stock("ore", 2).build();
        var projection = V3CompactBatches.compile(graph, PrimaryInputIndex.build(graph, "X"));
        assertNotNull(projection);
        // The second batch supplies enough B, but needs at least three A in gross demand.
        var invalid = projection.select(1, new CraftPlannerV3.Budget(1_000), 0);
        assertTrue(invalid.counts().isEmpty());
        var funded = graph.withAdditionalStock(Map.of("B", 1L));
        var repaired = V3CompactBatches.compile(funded, PrimaryInputIndex.build(funded, "X"));
        assertNotNull(repaired);
        var valid = repaired.select(1, new CraftPlannerV3.Budget(1_000), 0);
        assertEquals(1L, valid.counts().get(supplier));
        assertNotNull(CraftPlannerV3.replay(funded, valid.counts(), "X", 1));
    }

    @Test
    void firstJointProbeCanMixBundlesAndCoProductsOnAWideGraph() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("T", 2), of("U", 1), of("B", 2)))
                .pattern(CraftPattern.tagConversion("B", 3, "T", "B"))
                .pattern(CraftPattern.tagConversion("A", "T", "A"))
                .pattern(CraftPattern.tagConversion("B", 3, "U", "B"))
                .pattern(CraftPattern.tagConversion("A", 2, "U", "A"))
                .pattern(CraftPattern.tagConversion("C", 3, "U", "C"))
                .pattern("A", 2, List.of(of("ore", 1)), List.of(CraftOutput.of("C", 2)))
                .pattern("B", 2, List.of(of("ore", 2)))
                .pattern("B", 3, List.of(of("ore", 2)))
                .pattern("C", 3, List.of(of("ore", 2)), List.of(CraftOutput.of("A", 1)))
                .pattern("C", 1, List.of(of("ore", 1)))
                .pattern("X", 1, oversizedInputs("dust"))
                .stock("T", 1).stock("A", 2).stock("B", 3).stock("C", 2).stock("ore", 4).build();
        // Two A batches also supply four C. The other two ore complete the B demand.
        // Spend three A on T and bind U using one pair of A and one triple of C.
        var result = CraftPlannerV3.solve(graph, "X", 2, new CraftPlannerV3.Session<>(16_384));
        var plan = result.planning().plan();
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertEquals(4L, plan.usedStock().get("ore"));
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 2));
    }

    @Test
    void exactRefillStillWorksWhenTheNewStockChangesThePreferredCoProduct() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 2, List.of(of("P", 2), of("T", 2), of("U", 1), of("V", 2), of("B", 1)))
                .pattern("P", 2, List.of(of("V", 1), of("A", 1)))
                .pattern("P", 2, List.of(of("D", 2)))
                .pattern(CraftPattern.tagConversion("A", 3, "T", "A"))
                .pattern(CraftPattern.tagConversion("B", 2, "T", "B"))
                .pattern(CraftPattern.tagConversion("D", "T", "D"))
                .pattern(CraftPattern.tagConversion("A", "U", "A"))
                .pattern(CraftPattern.tagConversion("B", 3, "U", "B"))
                .pattern(CraftPattern.tagConversion("D", "V", "D"))
                .pattern(CraftPattern.tagConversion("C", 2, "V", "C"))
                .pattern("A", 3, List.of(of("R", 2)), List.of(CraftOutput.of("D", 1)))
                .pattern("B", 2, List.of(of("S", 2)), List.of(CraftOutput.of("C", 2)))
                .pattern("B", 2, List.of(of("R", 2)), List.of(CraftOutput.of("D", 2)))
                .pattern("C", 2, List.of(of("S", 2)), List.of(CraftOutput.of("D", 1)))
                .pattern("D", 3, List.of(of("R", 1)), List.of(CraftOutput.of("A", 1)))
                .pattern("X", 1, oversizedInputs("dust"))
                .stock("V", 1).stock("B", 1).stock("S", 2).build();
        var preview = CraftPlannerV3.solve(graph, "X", 3, new CraftPlannerV3.Session<>(16_384));
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, preview.status());
        var shortage = preview.planning().plan().missing();
        assertEquals(1, shortage.size());
        long raw = shortage.getOrDefault("R", 0L);
        assertTrue(raw > 0 && raw <= 5);
        var supplied = graph.withAdditionalStock(shortage);
        assertNotNull(CraftPlannerV3.replay(supplied, preview.planning().plan().firings(), "X", 3));
        // Five R suffice. Spend two on A and three on D. Their co-products let D
        // supply both T and V, while two S supply all the B without competing for R.
        var result = CraftPlannerV3.solve(supplied, "X", 3, new CraftPlannerV3.Session<>(16_384));
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertNotNull(CraftPlannerV3.replay(supplied, result.planning().plan().firings(), "X", 3));
        assertTrue(result.searchWork() <= 16_384);
    }

    @Test
    void firstBlockedProbeSharesTheStandaloneProofAndPreservesExistingStock() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("branch", 1)))
                .pattern("X", 1, List.of(of("B", 1)))
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("X", 1).build();
        var direct = CraftPlannerV3.solve(graph, "X", 4);
        var session = new CraftPlannerV3.Session<String>();
        session.preparePartial(4);
        var first = CraftPlannerV3.solve(graph, "X", 4, session);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, first.status());
        assertEquals(direct.searchWork(), first.searchWork());
        assertEquals(direct.planning().plan().missing(), first.planning().plan().missing());
        var two = CraftPlannerV3.solve(graph, "X", 2, session);
        assertFalse(two.planning().plan().feasible());
        assertEquals(0, two.searchWork());
        var one = CraftPlannerV3.solve(graph, "X", 1, session);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, one.status());
        assertEquals(Map.of("X", 1L), one.planning().plan().usedStock());
    }

    @Test
    void lastQuantityBitCanSpendTheRemainingJointSearchAllowance() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("P", 1), of("T", 1), of("U", 1), of("V", 1), of("C", 1)))
                .pattern("P", 2, List.of(of("T", 1), of("A", 1)))
                .pattern("P", 3, List.of(of("A", 2)))
                .pattern(CraftPattern.tagConversion("B", 2, "T", "B"))
                .pattern(CraftPattern.tagConversion("A", 3, "U", "A"))
                .pattern(CraftPattern.tagConversion("C", "U", "C"))
                .pattern(CraftPattern.tagConversion("D", 2, "U", "D"))
                .pattern(CraftPattern.tagConversion("A", 3, "V", "A"))
                .pattern(CraftPattern.tagConversion("C", 2, "V", "C"))
                .pattern(CraftPattern.tagConversion("D", 3, "V", "D"))
                .pattern("B", 2, List.of(of("R", 1)), List.of(CraftOutput.of("A", 2)))
                .pattern("B", 1, List.of(of("R", 1)), List.of(CraftOutput.of("A", 1)))
                .pattern("C", 3, List.of(of("R", 2)), List.of(CraftOutput.of("D", 1)))
                .pattern("X", 1, oversizedInputs("dust"))
                .stock("A", 1).stock("C", 2).stock("R", 2).build();
        var session = new CraftPlannerV3.Session<String>(16_384);
        session.preparePartial(2);
        var full = CraftPlannerV3.solve(graph, "X", 2, session);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, full.status());
        // Two R yield four B and four A. Bind two T, one for P and one for X.
        // The remaining three A supply V. Reserve one C for X and the other for U.
        var one = CraftPlannerV3.solve(graph, "X", 1, session);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, one.status());
        assertEquals(1L, session.certifiedAmountBelow(2));
        assertNotNull(CraftPlannerV3.replay(graph, one.planning().plan().firings(), "X", 1));
        assertTrue(full.searchWork() + one.searchWork() <= 16_384);
    }

    @Test
    void partialProbeCanChangeBindingsAfterTwoLargerOrdersRunShort() {
        assumeTrue(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        var blocked = new CraftPattern<>("X", 1, List.of(of("branch", 1)), "blocked");
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("P", 2), of("T", 1), of("U", 2), of("B", 1)))
                .pattern("P", 2, List.of(of("T", 1), of("A", 1)))
                .pattern("P", 2, List.of(of("A", 2)))
                .pattern(CraftPattern.tagConversion("C", "T", "C"))
                .pattern(CraftPattern.tagConversion("B", 3, "T", "B"))
                .pattern(CraftPattern.tagConversion("A", 2, "U", "A"))
                .pattern(CraftPattern.tagConversion("C", 3, "U", "C"))
                .pattern(CraftPattern.tagConversion("B", "U", "B"))
                .pattern("branch", 1, oversizedInputs("dust"))
                .stock("P", 1).stock("T", 1).stock("A", 2).stock("B", 5).stock("C", 5);
        for (int i = 0; i < 570; i++) builder.pattern(blocked);
        var graph = builder.build();
        var session = new CraftPlannerV3.Session<String>(16_384);
        session.preparePartial(3);
        var full = CraftPlannerV3.solve(graph, "X", 3, session);
        var two = CraftPlannerV3.solve(graph, "X", 2, session);
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, full.status());
        assertEquals(CraftPlannerV3.Status.UNRESOLVED, two.status());
        // One X can use the stored T, both A for P and two B for U.
        var one = CraftPlannerV3.solve(graph, "X", 1, session);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, one.status());
        assertEquals(1L, session.certifiedAmountBelow(3));
        assertNotNull(CraftPlannerV3.replay(graph, one.planning().plan().firings(), "X", 1));
        assertTrue(full.searchWork() + two.searchWork() + one.searchWork() <= 16_384);
    }

    @Test
    void priceSearchSkipsColumnsThatCannotFitBeforeVisitingTheirSlots() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, oversizedInputs("ore"))
                .pattern("X", 1, List.of(of("ore", 1)))
                .stock("ore", 1).build();
        var budget = new CraftPlannerV3.Budget(256);
        var plan = new V3LargePrices<>(graph, 1, budget).tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 1L), plan.usedStock());
        assertFalse(budget.refused);
    }

    @Test
    void mandatoryRawDemandCanStillBePaidByADeeperSideOutput() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("cell", 1), of("plate", 1)))
                .pattern("plate", 1, List.of(of("wire", 1)))
                .pattern("wire", 1, List.of(of("dust", 1)))
                .pattern("dust", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("cell", 1)))
                .stock("ore", 97).build();
        var plan = solve(graph, 97);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 97L), plan.usedStock());
        assertEquals(97L, plan.grossDemand().get("cell"));
    }

    @Test
    void repeatedRegistrationCannotDisplaceADifferentExpansionFromTheSameSource() {
        var source = new Object();
        var closed = new CraftPattern<>("X", 1, List.of(of("loop", 1)), source);
        var valid = new CraftPattern<>("X", 1, List.of(of("ore", 2)), source);
        var builder = CraftGraph.<String>builder().pattern("loop", 1, List.of(of("X", 1))).stock("ore", 6);
        for (int i = 0; i < 2 * V3LargePrices.MAX_CHOICES; i++) builder.pattern(closed);
        var graph = builder.pattern(valid).build();
        var plan = new V3LargePrices<>(graph, 3, new CraftPlannerV3.Budget(1_000)).tryPlan("X", g -> null);
        assertNotNull(plan);
        assertEquals(Map.of(valid, 3L), plan.firings());
        assertEquals(Map.of("ore", 6L), plan.usedStock());
    }

    @Test
    void repeatedUnstockedRouteLeavesRoomForAnIndirectSupplier() {
        var source = new Object();
        var loop = new CraftPattern<>("X", 1, List.of(of("loop", 1)), source);
        var indirect = new CraftPattern<>("X", 1, List.of(of("part", 2)), source);
        var part = new CraftPattern<>("part", 1, List.of(of("ore", 1)), null);
        var builder = CraftGraph.<String>builder().pattern("loop", 1, List.of(of("X", 1)))
                .pattern(part).stock("ore", 6);
        for (int i = 0; i < 2 * V3LargePrices.MAX_CHOICES; i++) builder.pattern(loop);
        var graph = builder.pattern(indirect).build();
        var plan = new V3LargePrices<>(graph, 3, new CraftPlannerV3.Budget(1_000)).tryPlan("X", g -> null);
        assertNotNull(plan);
        assertEquals(Map.of(indirect, 3L, part, 6L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
    }

    @Test
    void repeatedReadyShortcutCannotCrowdOutAnotherStockedRoute() {
        var builder = CraftGraph.<String>builder().stock("shared", 1).stock("raw", 3);
        for (int i = 0; i < V3LargePrices.MAX_CHOICES; i++) {
            builder.pattern("X", 1, List.of(of("blocked" + i, 1)))
                    .pattern("blocked" + i, 1, List.of(of("missing", 1)));
        }
        // Each slot fits individually, but the two slots cannot share the same unit.
        var overdrawn = new CraftPattern<>("X", 1, List.of(of("shared", 1), of("shared", 1)), null);
        for (int i = 0; i < 8; i++) builder.pattern(overdrawn);
        var valid = CraftPattern.weighted("X", 1, List.of(of("raw", 3)), List.of(), null, 2);
        var graph = builder.pattern(valid).build();
        var plan = new V3LargePrices<>(graph, 1, new CraftPlannerV3.Budget(8_192)).tryPlan("X", g -> null);
        assertNotNull(plan);
        assertEquals(Map.of(valid, 1L), plan.firings());
    }

    @Test
    void aFundedPairCanSupplyItsSmallerOutputBeyondTheShortlist() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < V3LargePrices.MAX_CHOICES; i++) {
            builder.pattern("X", 1, List.of(of("blocked" + i, 1)))
                    .pattern("blocked" + i, 1, List.of(of("missing", 1)));
        }
        // A fluid input and co-product can use much larger units than X.
        var pair = CraftPattern.weighted("X", 1, List.of(of("feed", 1_000)),
                List.of(CraftOutput.of("residue", 900)), "pair", 1);
        var graph = builder.pattern(pair).stock("feed", 3_000).build();
        var plan = new V3LargePrices<>(graph, 3, new CraftPlannerV3.Budget(8_192)).tryPlan("X", g -> null);
        assertNotNull(plan);
        assertEquals(Map.of(pair, 3L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
    }

    @Test
    void convertsWholeBundlesOnlyAfterReservingDirectDemand() {
        var a = CraftPattern.tagConversion("A", 2, "tag", "a");
        var b = CraftPattern.tagConversion("B", 3, "tag", "b");
        var graph = CraftGraph.<String>builder().pattern(a).pattern(b)
                .pattern("X", 1, List.of(of("tag", 3), of("A", 2)))
                .stock("A", 6).stock("B", 2).build();
        assertNull(solve(graph, 1));
        var plan = solve(graph.withAdditionalStock(Map.of("B", 1L)), 1);
        assertNotNull(plan);
        assertEquals(Map.of("A", 6L, "B", 3L), plan.usedStock());
        assertEquals(2L, plan.firings().get(a));
        assertEquals(1L, plan.firings().get(b));
        assertEquals(BigInteger.ONE, plan.executionCount());
    }

    @Test
    void overlappingTagsCanShareOnePhysicalBatch() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("left", 1), of("right", 1)))
                .pattern(CraftPattern.tagConversion("A", "left", "first"))
                .pattern(CraftPattern.tagConversion("B", "left", "second"))
                .pattern(CraftPattern.tagConversion("C", "right", "third"))
                .pattern(CraftPattern.tagConversion("B", "right", "fourth"))
                .pattern("A", 1, List.of(of("ore", 1)))
                .pattern("B", 2, List.of(of("ore", 1)))
                .pattern("C", 1, List.of(of("ore", 1)))
                .stock("ore", 1).build();
        var plan = solve(graph, 1);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 1L), plan.usedStock());
        assertEquals(2L, plan.grossDemand().get("B"));
        assertEquals(BigInteger.TWO, plan.executionCount());
    }

    @Test
    void repeatedTagReusesTheProducerChosenByAnEarlierPhysicalDemand() {
        var shared = CraftPattern.tagConversion("B", "tag", "shared");
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("tag", 1), of("B", 1), of("plate", 1)))
                .pattern("plate", 1, List.of(of("tag", 1)))
                .pattern(CraftPattern.tagConversion("A", "tag", "first"))
                .pattern(shared)
                .pattern("A", 1, List.of(of("missing", 1)))
                .pattern("B", 1, List.of(of("ore", 1)))
                .stock("ore", 3).build();
        var plan = V3LargeFrontier.tryPlan(graph, "X", 1, new CraftPlannerV3.Budget(50));
        assertNotNull(plan);
        assertEquals(Map.of("ore", 3L), plan.usedStock());
        assertEquals(2L, plan.firings().get(shared));
        assertEquals(3L, plan.grossDemand().get("B"));
    }

    @Test
    void laterSiblingRepricesAConsumedLeaf() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("plate", 1), of("wire", 1)))
                .pattern("plate", 1, List.of(of("copper", 1)))
                .pattern("wire", 1, List.of(of("copper", 1)))
                .pattern("wire", 1, List.of(of("gold", 1)))
                .stock("copper", 1).stock("gold", 1).build();
        var plan = solve(graph, 1);
        assertNotNull(plan);
        assertEquals(Map.of("copper", 1L, "gold", 1L), plan.usedStock());
    }

    @Test
    void largerBatchesAndExactRemainderPreserveEveryInputRatio() {
        var unit = CraftPattern.weighted("X", 1, List.of(of("fuel", 1), of("plate", 1)), List.of(), "unit", 9);
        var bulk = CraftPattern.weighted("X", 7, List.of(of("fuel", 7), of("plate", 7)), List.of(), "bulk", 4);
        var other = CraftPattern.weighted("X", 7, List.of(of("fuel", 6), of("plate", 8)), List.of(), "other", 1);
        var graph = CraftGraph.<String>builder().pattern(unit).pattern(bulk).pattern(other)
                .pattern("plate", 1, List.of(of("ore", 1)))
                .stock("ore", 10).stock("fuel", 10).build();
        var plan = solve(graph, 10);
        assertNotNull(plan);
        assertEquals(3L, plan.firings().get(unit));
        assertEquals(1L, plan.firings().get(bulk));
        assertFalse(plan.firings().containsKey(other));
        assertEquals(Map.of("ore", 10L, "fuel", 10L), plan.usedStock());
        assertEquals(BigInteger.valueOf(41), plan.executionCount());
    }

    @Test
    void aReturnedStateCannotBootstrapItself() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("seed", 1), of("ore", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("seed", 1, List.of(of("spent", 1)))
                .stock("ore", 5).build();
        assertNull(solve(graph, 5));
        var plan = solve(graph.withAdditionalStock(Map.of("seed", 1L)), 5);
        assertNotNull(plan);
        assertEquals(Map.of("seed", 1L, "ore", 5L), plan.usedStock());
        assertEquals(5L, plan.grossDemand().get("seed"));
        assertEquals(4L, plan.grossDemand().get("spent"));
        assertEquals(BigInteger.valueOf(9), plan.executionCount());
    }

    @Test
    void privateToolsAndSaturatingProductsDoNotEnterOrdinaryReplay() {
        var source = new ReusableStockSource("machine", "tool");
        var tools = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.returnedFrom("tool", 1, source)))
                .reusableStock("machine", "tool", 1).build();
        assertNull(solve(tools, 3));
        var overflow = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ore", Sat.SAT - 1)))
                .stock("ore", Long.MAX_VALUE).build();
        assertNull(solve(overflow, 2));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> solve(overflow, 2));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aCheaperWeightedBatchSurvivesAFullShortlistOfExpensiveRoutes() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < V3LargePrices.MAX_CHOICES; i++)
            builder.pattern(CraftPattern.weighted("X", 8, List.of(of("ore", 1)), List.of(), i, 1024));
        var cheap = CraftPattern.weighted("X", 4, List.of(of("ore", 1)), List.of(), "cheap", 1);
        var graph = builder.pattern(cheap).stock("ore", 2).build();
        var plan = new V3LargePrices<>(graph, 8, new CraftPlannerV3.Budget(5_000)).tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertEquals(Map.of(cheap, 2L), plan.firings());
        assertEquals(BigInteger.TWO, plan.executionCount());
    }

    @Test
    void projectionKeepsIndependentListsAndDeduplicatesEqualKeysDespiteHashCollisions() {
        assertEquals("Aa".hashCode(), "BB".hashCode());
        var root = new CraftPattern<>("X", 1, List.of(of("Aa", 1), of("BB", 1)), "root");
        var left = new CraftPattern<>("Aa", 1, List.of(of(new String("ore"), 1)), "left");
        var right = new CraftPattern<>("BB", 1, List.of(of(new String("ore"), 1)), "right");
        var other = CraftPattern.weighted("BB", 1, List.of(of("ore", 1)), List.of(), "other", 3);
        var ore = new CraftPattern<>("ore", 2, List.of(of("dust", 1)), "share");
        var graph = CraftGraph.<String>builder().pattern(root).pattern(left).pattern(other).pattern(right)
                .pattern(ore).stock("dust", 1).build();
        var prices = new V3LargePrices<>(graph, 1, new CraftPlannerV3.Budget(5_000));
        var plan = prices.tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertEquals(Map.of(root, 1L, left, 1L, right, 1L, ore, 1L), plan.firings());
        assertEquals(Map.of("dust", 1L), plan.usedStock());
        assertEquals(List.of(other, right), graph.patternsFor("BB"));
    }

    @Test
    void projectedPriceRestoresOriginalIdentityAndAllSideProducts() {
        var recipe = CraftPattern.weighted("X", 2, List.of(of("ore", 1)),
                List.of(CraftOutput.of("slag", 1)), "alloy", 3);
        var graph = CraftGraph.<String>builder().pattern(recipe).stock("ore", 3).build();
        var prices = new V3LargePrices<>(graph, 5, new CraftPlannerV3.Budget(5_000));
        var plan = prices.tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertEquals(Map.of(recipe, 3L), plan.firings());
        assertEquals(Map.of("ore", 3L), plan.usedStock());
        assertEquals(BigInteger.valueOf(9), plan.executionCount());
    }

    @Test
    void originalByproductCycleInvalidatesAnOtherwiseAcyclicProjection() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("wire", 1)), List.of(CraftOutput.of("ore", 1)))
                .pattern("wire", 1, List.of(of("ore", 1)))
                .stock("ore", 1).build();
        var prices = new V3LargePrices<>(graph, 1, new CraftPlannerV3.Budget(5_000));
        assertNull(prices.tryPlan("X", ignored -> null));
    }

    @Test
    void aSingleRepriceCanSkipSeveralDirectReturnsWithoutAssumingTheirSeeds() {
        for (boolean hasSafeRoute : new boolean[]{true, false}) {
            var recipes = CraftGraph.<String>builder().pattern("X", 1, List.of(of("A", 1)));
            for (int i = 1; i <= 4; i++) {
                String seed = "seed" + i;
                recipes.pattern(CraftPattern.weighted("A", 1, List.of(of("feed", 1), of(seed, 1)),
                        List.of(CraftOutput.of("residue", 1), CraftOutput.of(seed, 1)), i, i))
                        .stock(seed, 4);
            }
            var safe = CraftPattern.weighted("A", 1, List.of(of("feed", 1)), List.of(), "safe", 5);
            if (hasSafeRoute) recipes.pattern(safe);
            var graph = recipes.stock("feed", 4).build();
            var prices = new V3LargePrices<>(graph, 4, new CraftPlannerV3.Budget(5_000));
            var plan = prices.tryPlan("X", ignored -> null);
            if (!hasSafeRoute) {
                assertNull(plan);
                continue;
            }
            assertNotNull(plan);
            assertEquals(Map.of(graph.patternsFor("X").getFirst(), 4L, safe, 4L), plan.firings());
            assertEquals(Map.of("feed", 4L), plan.usedStock());
            assertEquals(BigInteger.valueOf(24), plan.executionCount());
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 4));
        }
    }

    @Test
    void failedReplayRepricesOnlyTheUpstreamReturnAndPreservesSiblingCoProducts() {
        var cheap = CraftPattern.weighted("A", 1, List.of(of("wire", 1)),
                List.of(CraftOutput.of("ore", 1)), "cycle", 1);
        var safe = CraftPattern.weighted("A", 1, List.of(of("ore", 1)), List.of(), "safe", 20);
        var shared = CraftPattern.weighted("B", 1, List.of(),
                List.of(CraftOutput.of("ore", 1)), "co-product", 1);
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("wire", 1, List.of(of("ore", 1)))
                .pattern(cheap).pattern(safe).pattern(shared).stock("ore", 1).build();
        var prices = new V3LargePrices<>(graph, 1, new CraftPlannerV3.Budget(5_000));
        var plan = prices.tryPlan("X", ignored -> null);
        assertNotNull(plan);
        assertFalse(plan.firings().containsKey(cheap));
        assertEquals(1L, plan.firings().get(safe));
        assertEquals(1L, plan.firings().get(shared));
        assertTrue(plan.usedStock().isEmpty());
        assertEquals(BigInteger.valueOf(22), plan.executionCount());
    }

    @Test
    void priceProjectionRejectsHostFeedbackAndSkipsStatefulAlternatives() {
        var source = new ReusableStockSource("machine", "tool");
        var ordinary = CraftPattern.weighted("X", 1, List.of(of("ore", 1)), List.of(), "normal", 7);
        var feedback = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.returnedFrom("tool", 1, source)))
                .pattern(ordinary).stock("ore", 5).reusableStock("machine", "tool", 1).build();
        assertFalse(V3LargeFrontier.admits(feedback, "X", 5));
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(CraftInput.returned("tool", 1)))
                .pattern(ordinary).stock("tool", 5).stock("ore", 5).build();
        var prices = new V3LargePrices<>(graph, 5, new CraftPlannerV3.Budget(5_000));
        var result = prices.tryPlan("X", ignored -> null);
        assertNotNull(result);
        assertEquals(Map.of(ordinary, 5L), result.firings());
        var tiny = new CraftPlannerV3.Budget(2);
        assertNull(new V3LargePrices<>(graph, 5, tiny).tryPlan("X", ignored -> null));
        assertTrue(tiny.refused);
        assertTrue(tiny.used <= 2);
    }
}
