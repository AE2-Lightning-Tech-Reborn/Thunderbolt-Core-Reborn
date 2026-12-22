package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3JoinedSupplyTest {
    private static CraftGraph<String> repeated(int n) {
        return CraftGraph.<String>builder().stock("raw", 1)
                .pattern("X", 1, Collections.nCopies(n, of("raw", 1)), Collections.nCopies(n, CraftOutput.of("side", 1)))
                .pattern("raw", 1, List.of(of("X", 1))).build();
    }

    @Test
    void oversizedFeedbackSkipsSlotsAndReportsTheFailedAttempt() {
        var graph = repeated(15_000);
        var budget = new CraftPlannerV3.Budget(3);
        assertNull(V3JoinedSupply.solve(graph, "X", 10, budget));
        assertFalse(budget.refused);
        var result = assertTimeout(Duration.ofSeconds(2), () -> CraftPlannerV3.solve(graph, "X", 10));
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.JOINED_SUPPLY));
        assertTrue(result.searchWork() <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
        assertFalse(result.planning().plan().feasible());
    }

    @Test
    void repeatedSlotsAtTheProofBoundaryAreChargedLinearly() {
        for (int n : List.of(2, 64, 255)) {
            // One product slot, n inputs and n + 1 refunds reach exactly 512 at n = 255.
            var graph = CraftGraph.<String>builder()
                    .pattern("X", 1, Collections.nCopies(n, of("raw", 1)),
                            Collections.nCopies(n + 1, CraftOutput.of("side", 1))).build();
            var budget = new CraftPlannerV3.Budget(8 * n + 8);
            assertNull(V3JoinedSupply.solve(graph, "X", 10, budget));
            assertFalse(budget.refused);
            assertTrue(budget.used >= 4 * n, "both candidate scans must pay for every slot");
            var shortBudget = new CraftPlannerV3.Budget(budget.used - 1);
            assertNull(V3JoinedSupply.solve(graph, "X", 10, shortBudget));
            assertTrue(shortBudget.refused);
        }
    }

    @Test
    void cancellationAfterEnteringJoinedSearchDoesNotWaitForTheSlotProduct() {
        var graph = repeated(15_000);
        // Arm the interrupt at the first candidate, after admission and pricing.
        var cancellation = new PlanningAttemptContext() {
            long interrupted;
            long observed;
            final StackWalker walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

            public void checkpoint() {
                if (Thread.currentThread().isInterrupted()) {
                    observed = System.nanoTime();
                    throw new CancellationException();
                }
                if (walker.walk(frames -> frames.anyMatch(f -> f.getDeclaringClass() == V3JoinedSupply.class
                        && f.getMethodName().equals("find")))) {
                    interrupted = System.nanoTime();
                    Thread.currentThread().interrupt();
                }
            }

            public long deadlineNanos() { return Long.MAX_VALUE; }
            public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try (var ignored = PlanningCancellation.bind(cancellation)) {
            assertThrows(CancellationException.class, () -> CraftPlannerV3.solve(graph, "X", 10));
        } finally {
            Thread.interrupted();
        }
        assertNotEquals(0, cancellation.interrupted);
        assertTrue(cancellation.observed - cancellation.interrupted < Duration.ofMillis(100).toNanos());
    }

    @Test
    void aSharedRawLeafCannotCloseAPrimaryCycle() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part", 1), of("raw", 1)))
                .pattern("part", 1, List.of(of("raw", 1)), List.of(CraftOutput.of("other", 1)));
        var index = PrimaryInputIndex.build(builder.build(), "X");
        var budget = new CraftPlannerV3.Budget(index.keys.size() + index.inputCount);
        assertFalse(V3ProducibilityOrientationSearch.mayContainCycle(index, budget));
        assertFalse(budget.refused);
        assertEquals(0, budget.remaining());
        var cycle = builder.pattern("raw", 1, List.of(of("part", 1))).build();
        assertTrue(V3ProducibilityOrientationSearch.mayContainCycle(PrimaryInputIndex.build(cycle, "X")));
    }

    @Test
    void noBindingSearchForAProvenShortageOrAnUnrelatedReturn() {
        var builder = CraftGraph.<String>builder().pattern(CraftPattern.tagConversion("red", "ink", null))
                .pattern("part", 1, List.of(of("ink", 1)), List.of(CraftOutput.of("red", 1)))
                .pattern("X", 1, List.of(of("part", 1)));
        var shortOrder = CraftPlannerV3.solve(builder.build(), "part", 10);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortOrder.status());
        assertFalse(shortOrder.attempts().contains(CraftPlannerV3.Path.RETURNED_MEMBER));
        var other = CraftPlannerV3.solve(builder.stock("red", 10).build(), "X", 10);
        assertFalse(other.attempts().contains(CraftPlannerV3.Path.RETURNED_MEMBER));
    }

    @Test
    void failedMemberBindingIsVisibleInDiagnostics() {
        var graph = CraftGraph.<String>builder().stock("red", 1)
                .pattern(CraftPattern.tagConversion("red", 2, "ink", null))
                .pattern("X", 1, List.of(of("ink", 1)), List.of(CraftOutput.of("red", 2))).build();
        var result = CraftPlannerV3.solve(graph, "X", 1_000);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.RETURNED_MEMBER));
        assertFalse(result.planning().plan().feasible());
    }

    private static CraftGraph<String> joined(long feed, long starter, boolean withAssembly) {
        return joined(feed, starter, withAssembly, 1, 0);
    }

    private static CraftGraph<String> joined(long feed, long starter, boolean withAssembly, int lot, int links) {
        return joinedBuilder(feed, starter, withAssembly, lot, links, null).build();
    }

    private static CraftGraph.Builder<String> joinedBuilder(long feed, long starter, boolean withAssembly,
            int lot, int links, Object origin) {
        var graph = CraftGraph.<String>builder().stock("feed", feed).stock("starter", starter)
                .pattern(new CraftPattern<>("product", 3, List.of(of("mix", 1)),
                        List.of(CraftOutput.of("dust", 3)), origin))
                .pattern("feed", 3, List.of(of("product", 1)))
                .pattern("mix", 1, List.of(of("feed", 4), of("starter", 1)))
                .pattern("starter", 1, List.of(of("product", 2)));
        if (withAssembly) {
            var source = new Object();
            String key = "dust";
            for (int i = 0; i < links; i++) {
                var next = "packed" + i;
                graph.pattern(next, 1, List.of(of(key, 1)));
                key = next;
            }
            graph.pattern("X", 1, List.of(of("feed", 4), of("part", 1)))
                    .pattern("part", 1, List.of(of("fluid", 1)))
                    .pattern("block", lot, List.of(of(key, 2L * lot)))
                    .pattern(new CraftPattern<>("fluid", 2, List.of(of("block", 4)),
                            List.of(CraftOutput.of("dust", 4)), source))
                    .pattern(new CraftPattern<>("dust", 4, List.of(of("block", 4)),
                            List.of(CraftOutput.of("fluid", 2)), source));
        }
        return graph;
    }

    @Test
    void aSplitFinishCanShareAStockPurchaseAndUseTheRegisteredRefund() {
        var origin = new Object();
        var builder = joinedBuilder(0, 2_000, true, 1, 0, origin)
                .stock("raw", 750).stock("spare", 100)
                .pattern("feed", 1, List.of(of("raw", 1)))
                .pattern("X", 1, List.of(of("alt", 1)))
                .pattern("alt", 1, List.of(of("spare", 1)));
        var first = builder.build();
        var finish = first.patternsFor("X").getFirst();
        var direct = first.patternsFor("X").getLast();
        var support = List.of(finish, direct, first.patternsFor("alt").getFirst(), first.patternsFor("feed").getLast());
        var mix = new V3ReturnMix<>(finish, "feed", 1_000, support);
        assertNull(V3JoinedSupply.mixed(first, "X", 1_100, mix, new CraftPlannerV3.Budget(8_192)));

        var refund = new CraftPattern<>("dust", 3, List.of(of("mix", 1)),
                List.of(CraftOutput.of("product", 3)), origin);
        var graph = builder.pattern(refund).build();
        var plan = V3JoinedSupply.mixed(graph, "X", 1_100, mix, new CraftPlannerV3.Budget(8_192));
        assertNotNull(plan);
        assertEquals(1_000, plan.firings().get(finish));
        assertEquals(100, plan.firings().get(direct));
        assertEquals(750, plan.usedStock().get("raw"));
        assertEquals(100, plan.usedStock().get("spare"));
        assertTrue(plan.firings().containsKey(refund));
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 1_100,
                new CraftPlannerV3.Budget(8_192)));
        assertNull(V3JoinedSupply.mixed(graph, "X", 1_100, mix, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void aReturnNeedsAnUnstockedSiblingOutsideTheFeedbackComponent() {
        for (int stock : List.of(0, 1)) {
            var graph = CraftGraph.<String>builder().stock("sibling", 1)
                    .pattern("X", 1, List.of(of("feed", 1), of("sibling", 1), of("sibling", 1)));
            if (stock != 0) graph.stock("feed", stock);
            // A stocked sibling is a boundary of the return projection even
            // when it cannot pay for the whole order. Do not expand feed.
            for (int i = 0; i < 80; i++)
                graph.pattern("feed", 1, List.of(of("branch" + i, 1)));
            var budget = new CraftPlannerV3.Budget(32);
            assertNull(V3JoinedSupply.solve(graph.build(), "X", 100, budget));
            assertFalse(budget.refused);
        }
    }

    @Test
    void aRepeatedInputIsNotItsOwnReturnConsumer() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("feed", 1), of("feed", 2)));
        for (int i = 0; i < 80; i++)
            graph.pattern("feed", 1, List.of(of("branch" + i, 1)));
        var budget = new CraftPlannerV3.Budget(32);
        assertNull(V3JoinedSupply.solve(graph.build(), "X", 100, budget));
        assertFalse(budget.refused);
    }

    @Test
    void twoMaterialReturnNeedsRealStartupAndACompleteNonGrowingComponent() {
        var graph = joined(6, 20_000, false);
        var plan = V3JoinedSupply.solve(graph, "product", 10_000, new CraftPlannerV3.Budget(4_096));
        assertNotNull(plan);
        assertEquals(6, plan.usedStock().get("feed"));
        assertTrue(plan.usedStock().get("starter") > 0);
        assertTrue(plan.firings().containsKey(graph.patternsFor("starter").getFirst()));
        assertNull(V3JoinedSupply.solve(joined(3, 20_000, false), "product", 10_000,
                new CraftPlannerV3.Budget(4_096)));
        assertNull(V3JoinedSupply.solve(graph, "product", 10_000, new CraftPlannerV3.Budget(2)));
    }

    @Test
    void reservesTheCostOfTheLastPackBeforeItsRefund() {
        var graph = joined(1_000, 2_000, true);
        var plan = V3JoinedSupply.solve(graph, "X", 1_000, new CraftPlannerV3.Budget(8_192));
        assertNotNull(plan);
        var counts = plan.firings();
        var pack = graph.patternsFor("block").getFirst();
        var process = graph.patternsFor("fluid").getFirst();
        assertEquals(500L, counts.get(process));
        assertEquals(2_000L, counts.get(pack));
        assertFalse(counts.containsKey(graph.patternsFor("dust").getFirst()));
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, counts, "X", 1_000,
                new CraftPlannerV3.Budget(8_192)));
    }

    private static CraftGraph<String> split(long ore, int noise, boolean reversed, boolean extra, long consumption) {
        return split(ore, noise, reversed, extra, consumption, 1, 0, 0);
    }

    private static CraftGraph<String> split(long ore, int noise, boolean reversed, boolean extra, long consumption,
            long denomination, long held, int depth) {
        var split = new Object();
        var graph = CraftGraph.<String>builder().stock("ore", ore).stock("pool", held)
                .pattern("target", 1, depth == 0 ? List.of(of("pool", consumption))
                        : List.of(of("pool", consumption), of(reversed ? "L" : "R", 1)))
                .pattern("pool", denomination, List.of(of("ore", denomination)))
                .pattern("pool", 8 * denomination, List.of(of("ore", 8 * denomination)))
                .pattern("stem", 2_048, List.of(of("pool", 1_024)))
                .pattern("stem", 2, List.of(of("pool", 1)))
                .pattern(new CraftPattern<>("left", 5, List.of(of("stem", 1)),
                        extra ? List.of(CraftOutput.of("right", 6), CraftOutput.of("third", 5))
                                : List.of(CraftOutput.of("right", 6)), split))
                .pattern(new CraftPattern<>("right", 6, List.of(of("stem", 1)),
                        extra ? List.of(CraftOutput.of("left", 5), CraftOutput.of("third", 5))
                                : List.of(CraftOutput.of("left", 5)), split))
                .pattern("L", 1, List.of(of("left", 1)))
                .pattern("R", 1, List.of(of("right", 1)))
                .pattern("join", 1, extra ? List.of(of("L", 1), of("R", 1), of("third", 1))
                        : reversed ? List.of(of("R", 1), of("L", 1)) : List.of(of("L", 1), of("R", 1)))
                .pattern("D", 1, List.of())
                .pattern("D", 1, List.of(of("pool", 1)))
                .pattern("E", 1, List.of(of("join", 1), of("D", 1)))
                .pattern("pool", 2, List.of(of("E", 4)));
        if (extra) graph.pattern(new CraftPattern<>("third", 5, List.of(of("stem", 1)),
                List.of(CraftOutput.of("left", 5), CraftOutput.of("right", 6)), split));
        if (depth > 0) {
            String key = reversed ? "L" : "R";
            for (int i = 0; i < depth; i++) {
                String next = "external" + i;
                graph.pattern(key, 1, List.of(of(next, 1)));
                key = next;
            }
            graph.stock(key, 1_000_000);
        }
        for (int i = 0; i < noise; i++) {
            graph.pattern("unused" + i, 1, List.of(of("pool", 1)));
            graph.pattern("pool", 1, List.of(of("unused" + i, 1)));
        }
        return graph.build();
    }

    private static CraftPlan<String> allocate(CraftGraph<String> graph, int work) {
        var budget = new CraftPlannerV3.Budget(32_768);
        var model = new V3SupplyColumns<>(graph, PrimaryInputIndex.build(graph, "target"), budget);
        if (!model.collect()) return null;
        return V3SupplyExchange.tryPlan(model, 1_000_000, budget.slice(work));
    }

    @Test
    void splitsAndRejoinsTheSameInletWithoutBorrowingFromTheTarget() {
        var graph = split(500, 0, false, false, 8);
        var plan = allocate(graph, 30_000);
        assertNotNull(plan);
        assertTrue(plan.usedStock().get("ore") <= 500);
        assertEquals(1_000_000L, plan.firings().get(graph.patternsFor("target").getFirst()));
        assertTrue(plan.firings().containsKey(graph.patternsFor("D").getLast()));
        assertFalse(plan.firings().keySet().stream().anyMatch(p -> p.output().startsWith("unused")));
        assertNull(allocate(graph, 2));
        assertNull(allocate(split(0, 0, false, false, 8), 30_000));
    }

    @Test
    void walksAllBranchesAndChoosesAStartableBatchUnderPermutation() {
        for (int noise : new int[]{0, 7, 70}) {
            for (boolean extra : new boolean[]{false, true}) {
                var graph = split(500, noise, true, extra, 16);
                var plan = allocate(graph, 30_000);
                assertNotNull(plan, "alternatives " + noise + " third " + extra);
                assertFalse(plan.firings().containsKey(graph.patternsFor("stem").getFirst()));
                assertTrue(plan.firings().containsKey(graph.patternsFor("stem").getLast()));
                assertTrue(plan.usedStock().get("ore") <= 500);
            }
        }
    }

    @Test
    void stockedAssemblyInputDoesNotOpenItsOwnFeedbackSearch() {
        var graph = CraftGraph.<String>builder().stock("X", 1_000_000).stock("feed", 5)
                .pattern("X", 1, List.of(of("feed", 1), of("raw", 1)))
                .pattern("raw", 1, List.of(of("ore", 1)));
        for (int i = 0; i < 80; i++)
            graph.pattern("feed", 1, List.of(of("branch" + i, 1)));
        var budget = new CraftPlannerV3.Budget(32);
        assertNull(V3JoinedSupply.solve(graph.build(), "X", 1_000_005, budget));
        assertFalse(budget.refused);
    }

    @Test
    void independentSupplyCanComeFromMoreThanTwoLayersAway() {
        var graph = CraftGraph.<String>builder().stock("feed", 6).stock("raw", 20_000)
                .pattern("product", 3, List.of(of("mix", 1)), List.of(CraftOutput.of("dust", 3)))
                .pattern("feed", 3, List.of(of("product", 1)))
                .pattern("mix", 1, List.of(of("feed", 4), of("starter", 1)))
                .pattern("starter", 1, List.of(of("product", 2)))
                .pattern("starter", 1, List.of(of("c", 1)))
                .pattern("c", 1, List.of(of("b", 1)))
                .pattern("b", 1, List.of(of("a", 1)))
                .pattern("a", 1, List.of(of("raw", 1))).build();
        var plan = V3JoinedSupply.solve(graph, "product", 10_000, new CraftPlannerV3.Budget(8_192));
        assertNotNull(plan);
        assertTrue(plan.usedStock().get("raw") > 0);
    }

    @Test
    void aSeedCanBeOnHandOrPurchasedInNonUnitLots() {
        var held = allocate(split(0, 0, false, false, 8, 3, 500, 0), 30_000);
        assertNotNull(held);
        assertTrue(held.usedStock().get("pool") <= 500);
        assertFalse(held.usedStock().containsKey("ore"));
        for (int size : new int[]{2, 3, 5, 7}) {
            var plan = allocate(split(500, 0, false, false, 8, size, 0, 0), 30_000);
            assertNotNull(plan, "lot " + size);
            assertTrue(plan.usedStock().get("ore") <= 500);
            assertEquals(0, plan.usedStock().get("ore") % size);
        }
    }

    @Test
    void siblingDemandCanBeFundedOutsideTheComponentAtDifferentDepths() {
        for (int depth : new int[]{1, 3, 6}) {
            var graph = split(500, 0, false, false, 8, 1, 0, depth);
            var plan = allocate(graph, 30_000);
            assertNotNull(plan, "depth " + depth);
            assertEquals(1_000_000, plan.usedStock().get("external" + (depth - 1)));
            // Spending the limiting branch L instead of surplus R can strand
            // the pool. Funding the same gross amounts does not prove safety.
            assertNull(allocate(split(500, 0, true, false, 8, 1, 0, depth), 30_000));
        }
    }

    @Test
    void paymentCanSpanMultiplePackSizesAndConversionLayers() {
        for (int links : new int[]{0, 2, 4}) {
            for (int lot : new int[]{1, 3, 5}) {
                var graph = joined(1_000, 2_000, true, lot, links);
                var budget = new CraftPlannerV3.Budget(32_768);
                var plan = V3JoinedSupply.solve(graph, "X", 1_020, budget);
                assertNotNull(plan, "lot " + lot + " links " + links + " work " + budget.used);
                assertEquals(510, plan.firings().get(graph.patternsFor("fluid").getFirst()));
                assertEquals(2_040 / lot, plan.firings().get(graph.patternsFor("block").getFirst()));
                assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 1_020,
                        new CraftPlannerV3.Budget(16_384)));
            }
        }
    }

    @Test
    void aStockedIntermediateCanBeReopenedForTheUnpaidPartOfTheLot() {
        var sale = new Object();
        var graph = CraftGraph.<String>builder().stock("feed", 1_000).stock("starter", 2_000)
                .stock("stage", 2)
                .pattern("product", 3, List.of(of("mix", 1)), List.of(CraftOutput.of("dust", 3)))
                .pattern("feed", 3, List.of(of("product", 1)))
                .pattern("mix", 1, List.of(of("feed", 4), of("starter", 1)))
                .pattern("starter", 1, List.of(of("product", 2)))
                .pattern("X", 1, List.of(of("feed", 4), of("part", 1)))
                .pattern("part", 1, List.of(of("stage", 1)))
                .pattern("stage", 1, List.of(of("fluid", 1)))
                .pattern("block", 1, List.of(of("dust", 2)))
                .pattern(new CraftPattern<>("fluid", 2, List.of(of("block", 4)),
                        List.of(CraftOutput.of("dust", 4)), sale))
                .pattern(new CraftPattern<>("dust", 4, List.of(of("block", 4)),
                        List.of(CraftOutput.of("fluid", 2)), sale)).build();
        var product = graph.patternsFor("X").getFirst();
        var plan = V3JoinedSupply.repair(graph, "X", 1_000, "feed", product, new CraftPlannerV3.Budget(32_768));
        assertNotNull(plan);
        assertTrue(plan.firings().get(graph.patternsFor("stage").getFirst()) >= 998);
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 1_000,
                new CraftPlannerV3.Budget(16_384)));
        var shortGraph = graph.withStockLimits(java.util.Map.of("starter", 2_000L, "stage", 2L));
        assertNull(V3JoinedSupply.repair(shortGraph, "X", 1_000, "feed", product,
                new CraftPlannerV3.Budget(32_768)));
    }

    @Test
    void equallyPricedReturnUsesTheFinerLotInBothRegistrationOrders() {
        var small = new CraftPattern<>("blend", 1, List.of(of("source", 1)), new Object());
        var bulk = new CraftPattern<>("blend", 1_024, List.of(of("source", 1_024)), new Object());
        for (var first : List.of(small, bulk)) {
            var graph = CraftGraph.<String>builder().pattern(first).pattern(first == small ? bulk : small)
                    .pattern("part", 1, List.of(of("blend", 1))).build();
            var quotes = new V3ReturnQuotes<>(graph, java.util.Set.of(), "feed", "source", "part", 11,
                    V3ReturnDemand.Pricing.LOT, false);
            assertTrue(quotes.advance(new CraftPlannerV3.Budget(512)));
            assertSame(small, quotes.deliveries().getFirst().path().getLast());
        }
    }

    @Test
    void expandedQuotesPreferAnIndependentPurchaseOverAnotherDrawFromTheLoop() {
        var shared = new CraftPattern<>("blend", 1, List.of(of("source", 1), of("feed", 2)), new Object());
        var independent = new CraftPattern<>("blend", 1, List.of(of("source", 1), of("raw", 2)), new Object());
        for (var first : List.of(shared, independent)) {
            var graph = CraftGraph.<String>builder().stock("raw", 24)
                    .pattern(first).pattern(first == shared ? independent : shared)
                    .pattern("part", 1, List.of(of("blend", 1))).build();
            var quotes = new V3ReturnQuotes<>(graph, java.util.Set.of("feed"), "feed", "source", "part", 11,
                    V3ReturnDemand.Pricing.LOT, true);
            assertTrue(quotes.advance(new CraftPlannerV3.Budget(512)));
            var delivery = quotes.deliveries().getFirst();
            assertEquals(0, delivery.feedRate());
            assertSame(independent, delivery.path().getLast());
        }
    }

    @Test
    void reopeningReusesOnlyCompletedScansAndRepricesTheBlockedInputs() {
        var graph = CraftGraph.<String>builder().stock("reserve", 2)
                .pattern("part", 1, List.of(of("component", 1)))
                .pattern("component", 1, List.of(of("source", 1), of("feed", 1)))
                .pattern("component", 1, List.of(of("source", 1), of("absent", 1)))
                .pattern("component", 1, List.of(of("reserve", 1)))
                .pattern("reserve", 1, List.of(of("source", 2))).build();
        var skip = java.util.Set.of("feed", "absent");
        var initial = new V3ReturnQuotes<>(graph, skip, "feed", "source", "part", 10,
                V3ReturnDemand.Pricing.LOT, false);
        assertFalse(initial.advance(new CraftPlannerV3.Budget(512)));
        var cached = initial.reopen();
        var fresh = new V3ReturnQuotes<>(graph, skip, "feed", "source", "part", 10,
                V3ReturnDemand.Pricing.LOT, true);
        var retry = new CraftPlannerV3.Budget(512);
        var full = new CraftPlannerV3.Budget(512);
        assertTrue(fresh.advance(full));
        assertTrue(cached.advance(retry));
        assertEquals(fresh.deliveries(), cached.deliveries());
        assertTrue(retry.used < full.used);
        assertTrue(initial.deliveries().isEmpty());
        var interrupted = new V3ReturnQuotes<>(graph, skip, "feed", "source", "part", 10,
                V3ReturnDemand.Pricing.LOT, false);
        assertFalse(interrupted.advance(new CraftPlannerV3.Budget(8)));
        var resumed = interrupted.reopen();
        assertTrue(resumed.advance(new CraftPlannerV3.Budget(512)));
        assertEquals(fresh.deliveries(), resumed.deliveries());
    }

    @Test
    void aDependencyFilterCollisionCannotSuppressAnUnrelatedReturnRoute() {
        // Enqueue 63 unrelated keys between the target and a real input.
        // A modulo-64 filter hit requires checking the actual path.
        var builder = CraftGraph.<String>builder();
        for (int i = 1; i < Long.SIZE; i++)
            builder.pattern("part", 1, List.of(of("unused" + i, 1)));
        var graph = builder.pattern("part", 1, List.of(of("stage", 1)))
                .pattern("stage", 1, List.of(of("delivery", 1)))
                .pattern("delivery", 1, List.of(of("source", 1))).build();
        var quotes = new V3ReturnQuotes<>(graph, java.util.Set.of(), "feed", "source", "part", 10,
                V3ReturnDemand.Pricing.LOT, false);
        assertTrue(quotes.advance(new CraftPlannerV3.Budget(4_096)));
        assertEquals(3, quotes.deliveries().getFirst().path().size());
    }

    @Test
    void wholeLotRepricingCanPreferALongerPathAndSpendIntermediateStock() {
        var graph = CraftGraph.<String>builder().stock("ore", 100).stock("ingot", 2)
                .pattern("X", 1, List.of(of("ore", 1)))
                .pattern("X", 4, List.of(of("ingot", 1)))
                .pattern("ingot", 2, List.of(of("ore", 2)))
                .pattern("ore", 1, List.of(of("ingot", 1))).build();
        var paid = V3StockPurchase.find(graph, "X", 100, java.util.Set.of(), graph::ordinaryStock,
                100, new CraftPlannerV3.Budget(512));
        assertNotNull(paid);
        assertEquals(37, paid.cost());
        assertEquals(12, paid.batches());
        assertEquals(25, paid.parent().batches());
        assertNull(V3StockPurchase.find(graph, "X", 100, java.util.Set.of("ingot"), graph::ordinaryStock,
                100, new CraftPlannerV3.Budget(512)));
    }

    @Test
    void assemblySkipsBranchesWhoseOnlySideProductCannotFundAnotherInput() {
        var graph = CraftGraph.<String>builder().stock("X", 1_000_000)
                .pattern("X", 1, List.of(of("feed", 1), of("part", 1)))
                .pattern("feed", 1, List.of(of("m0", 1)), List.of(CraftOutput.of("dust", 1)))
                .pattern("dust", 1, List.of(of("powder", 1)));
        for (int i = 0; i < 80; i++)
            graph.pattern("m" + i, 1, List.of(of("m" + (i + 1), 1)));
        var budget = new CraftPlannerV3.Budget(32);
        assertNull(V3JoinedSupply.solve(graph.build(), "X", 1_000_005, budget));
        assertFalse(budget.refused);
    }
}
