package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Lists;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3SupplyContinuationTest {
    @Test
    void stockPressureIsIndependentOfUnitsAndRepeatedBillsIncreaseThePremium() {
        double initial = V3SupplyPrices.raise(3, 3, 9, 4, 0);
        assertTrue(initial > 3);
        assertEquals(initial, V3SupplyPrices.raise(3, 3, 9_000_000, 4_000_000, 0));
        assertEquals(initial, V3SupplyPrices.raise(3, initial, 3, 4, 9));
        double next = V3SupplyPrices.raise(3, initial, 9, 4, 9);
        assertEquals(initial * initial / 3, next);
        assertTrue(V3SupplyPrices.raise(3, next, 9, 4, 9)
                > V3SupplyPrices.raise(3, next, 9, 4, 8));
        double capped = V3SupplyPrices.raise(1, next, Sat.SAT, 1, 9);
        assertEquals(capped, V3SupplyPrices.raise(1, capped, Sat.SAT, 1, Sat.SAT));
        assertTrue(Double.isFinite(V3SupplyPrices.raise(Double.MAX_VALUE, Double.MAX_VALUE, Sat.SAT, 1, 0)));
    }

    @Test
    void compactSearchNeverBorrowsFromTheNextProbeOnAPlateau() {
        var graph = CraftGraph.<String>builder().stock("input", 15)
                .pattern("X", 1, List.of(of("input", 1))).build();
        var compact = V3CompactProjection.compile(graph, "X", new CraftPlannerV3.Budget(1_024));
        assertNotNull(compact);
        int previous = 0;
        for (int remaining = 0; remaining <= 16_384; remaining++) {
            int share = compact.searchLimit(7, remaining, false, true, false);
            assertTrue(share >= previous && share <= remaining);
            assertEquals(remaining, compact.searchLimit(7, remaining, false, true, true));
            previous = share;
        }
    }

    private static CraftGraph<String> growth(long stock, long raw) {
        return CraftGraph.<String>builder().stock("X", stock).stock("ore", raw)
                .pattern("X", 3, List.of(of("X", 1), of("feed", 1), of("feed", 2)))
                .pattern("feed", 1, List.of(of("X", 1)))
                .pattern("feed", 1, List.of(of("ore", 1))).build();
    }

    private static CraftPlan<String> exchange(CraftGraph<String> graph, int work) {
        return V3SeedExchange.tryPlan(graph, "X", 1_000, new FeasibleConsumptionOptimizer.IndexCache<>(),
                PrimaryInputIndex.build(graph, "X"), new CraftPlannerV3.Budget(work));
    }

    @Test
    void growingASeedNeedsAnActualPaymentAndAUsableStartup() {
        var graph = growth(12, 2_000);
        var plan = exchange(graph, 8_192);
        assertNotNull(plan);
        var bridge = graph.patternsFor("feed").get(0);
        assertTrue(plan.firings().get(bridge) > 0);
        assertTrue(plan.usedStock().get("ore") > 0);
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 1_000,
                new CraftPlannerV3.Budget(8_192)));
        assertNull(exchange(growth(0, 2_000), 8_192));
        assertNull(exchange(growth(12, 1), 8_192));
        assertNull(exchange(graph, 1));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> exchange(graph, 8_192));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void independentRecyclingCanPayForTheBulkOfASeedExchange() {
        var source = new Object();
        var inputs = List.of(of("charged", 1), of("ore", 2));
        var builder = CraftGraph.<String>builder().stock("X", 12).stock("charged", 1)
                .pattern("X", 3, List.of(of("X", 1), of("feed", 3)))
                .pattern("feed", 1, List.of(of("X", 1)))
                .pattern("feed", 1, List.of(of("unit", 1)))
                .pattern(new CraftPattern<>("unit", 3, inputs, List.of(CraftOutput.of("empty", 2)), source))
                .pattern(new CraftPattern<>("empty", 2, inputs, List.of(CraftOutput.of("unit", 3)), source))
                .pattern("charged", 1, List.of(of("empty", 2)))
                .pattern("ore", 1, List.of());
        var graph = builder.build();
        var plan = exchange(graph, 32_768);
        assertNotNull(plan);
        assertTrue(plan.firings().containsKey(graph.patternsFor("feed").get(0)));
        assertTrue(plan.firings().containsKey(graph.patternsFor("charged").get(0)));
        assertEquals(1L, plan.usedStock().get("charged"));
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 1_000,
                new CraftPlannerV3.Budget(32_768)));
        assertNull(exchange(graph.withStockLimits(Map.of("X", 12L)), 32_768));
    }

    @Test
    void extendingAnOrderUsesRoundedSurplusBeforeChargingFreshStock() {
        var graph = CraftGraph.<String>builder().stock("ore", 6).stock("X", 2)
                .pattern("wire", 4, List.of(of("ore", 3)))
                .pattern("X", 2, List.of(of("wire", 1), of("wire", 1))).build();
        var draw = graph.patternsFor("wire").get(0);
        var assemble = graph.patternsFor("X").get(0);
        var plan = CraftPlannerV3.replay(graph, Map.of(draw, 1L, assemble, 1L), "X", 4);
        assertNotNull(plan);
        var shortLot = V3LotExtension.extend(graph, "X", 6, 4, plan, new CraftPlannerV3.Budget(64));
        assertNotNull(shortLot);
        assertEquals(Map.of(draw, 1L, assemble, 2L), shortLot.firings());
        var full = V3LotExtension.extend(graph, "X", 10, 4, plan, new CraftPlannerV3.Budget(64));
        assertNotNull(full);
        assertEquals(Map.of(draw, 2L, assemble, 4L), full.firings());
        assertEquals(Map.of("ore", 6L, "X", 2L), full.usedStock());
        assertNull(V3LotExtension.extend(graph, "X", 11, 4, plan, new CraftPlannerV3.Budget(64)));
        assertNull(V3LotExtension.extend(graph, "X", 10, 4, plan, new CraftPlannerV3.Budget(1)));
        assertEquals(Map.of(draw, 1L, assemble, 1L), plan.firings());
    }

    @Test
    void continuationKeepsThePaidSplitWhenOnlyOneSourceCanSupplyMore() {
        var graph = CraftGraph.<String>builder().stock("red", 3).stock("blue", 8)
                .pattern("X", 1, List.of(of("red", 1)))
                .pattern("X", 1, List.of(of("blue", 1))).build();
        var red = graph.patternsFor("X").get(0);
        var blue = Java17Compat.last(graph.patternsFor("X"));
        var plan = CraftPlannerV3.replay(graph, Map.of(red, 3L, blue, 2L), "X", 5);
        assertNotNull(plan);
        var full = V3LotExtension.extend(graph, "X", 11, 5, plan, new CraftPlannerV3.Budget(64));
        assertNotNull(full);
        assertEquals(Map.of(red, 3L, blue, 8L), full.firings());
    }

    @Test
    void aRefundedJointSupplyExtendsButNeverDiscardsTheStockedPrefix() {
        var joint = new Object();
        var sale = new Object();
        var source = new CraftPattern<>("dust", 2, List.of(of("A", 1)), List.of(CraftOutput.of("B", 1)), joint);
        var side = new CraftPattern<>("B", 1, List.of(of("A", 1)), List.of(CraftOutput.of("dust", 2)), joint);
        var refund = new CraftPattern<>("dust", 1, List.of(of("pack", 1)), List.of(CraftOutput.of("Y", 1)), sale);
        var product = new CraftPattern<>("Y", 1, List.of(of("pack", 1)), List.of(CraftOutput.of("dust", 1)), sale);
        var finish = new CraftPattern<>("X", 1, List.of(of("A", 1), of("Y", 1)), "finish");
        var raw = new CraftPattern<>("A", 1, List.of(of("ore", 1)), "raw");
        var back = new CraftPattern<>("A", 1, List.of(of("B", 1)), "back");
        var direct = new CraftPattern<>("Y", 1, List.of(of("paid", 1)), "paid");
        var support = List.of(finish, raw, back, direct, source, side);
        for (var ordered : List.of(support, Lists.reverse(support))) {
            var builder = CraftGraph.<String>builder().stock("ore", 8).stock("paid", 1).pattern(refund)
                    .pattern("pack", 1, List.of(of("dust", 2)));
            ordered.forEach(builder::pattern);
            // A side output by itself does not register a primary producer.
            var prefix = V3StockSupport.partial(builder.build(), "X", 12, ordered, new CraftPlannerV3.Budget(8_192));
            assertNotNull(prefix);
            assertEquals(1, prefix.amount());
            var graph = builder.pattern(product).build();
            var limited = V3StockSupport.partial(graph, "X", 12, ordered,
                    new CraftPlannerV3.Budget(8_192), new CraftPlannerV3.Budget(1));
            assertNotNull(limited);
            assertEquals(prefix.amount(), limited.amount());
            var batch = V3StockSupport.partial(graph, "X", 12, ordered, new CraftPlannerV3.Budget(8_192));
            assertNotNull(batch);
            assertEquals(8, batch.amount());
            assertEquals(8L, batch.plan().firings().get(product));
            assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, batch.plan().firings(), "X",
                    batch.amount(), new CraftPlannerV3.Budget(8_192)));
        }
    }

    @Test
    void aPausedConflictResumesOnceWithoutPayingTwiceForTheSameAllocation() {
        var builder = CraftGraph.<String>builder().stock("shared", 1).stock("t", 1).stock("u", 1).stock("raw", 2)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("second", 1, List.of(of("mid", 1)))
                .pattern("reserve", 1, List.of(of("raw", 1)))
                .pattern("reserve", 1, List.of(of("empty", 1)));
        for (String key : List.of("A", "B")) {
            builder.pattern(key, 1, List.of(of("shared", 1)))
                    .pattern(key, 1, List.of(of("second", 1)))
                    .pattern(key, 1, List.of(of("reserve", 1)));
        }
        // Avoiding the first shared input opens a wide list and two new
        // conflicts. The remaining narrow repair can still pay from raw.
        for (int i = 0; i < 128; i++) builder.pattern("mid", 1, List.of(of("t", 1), of("u", 1)));
        var graph = builder.build();
        var work = new CraftPlannerV3.Budget(16_384);
        var paused = V3DeepFrontier.shortlist(graph, "X", 1, work);
        assertTrue(paused.truncated());
        assertTrue(paused.canResume());
        assertNull(paused.plan());
        int before = work.used;
        var plan = paused.resume();
        assertNotNull(plan);
        assertEquals(Map.of("raw", 2L), plan.usedStock());
        assertTrue(work.used > before);
        assertFalse(paused.canResume());
        assertNull(paused.resume());
        var full = new CraftPlannerV3.Budget(16_384);
        var continuous = V3DeepFrontier.shortlist(graph, "X", 1, full, V3DeepFrontier.Alternative.NONE);
        assertEquals(continuous.plan().firings(), plan.firings());
        assertEquals(full.used, work.used);
        var spent = new CraftPlannerV3.Budget(before);
        var exhausted = V3DeepFrontier.shortlist(graph, "X", 1, spent);
        assertNull(exhausted.resume());
        assertEquals(before, spent.used);
    }

    @Test
    void wideningSplitsWholeFiringsAfterSiblingStockReservations() {
        for (boolean reverse : List.of(false, true)) {
            var a = new CraftPattern<>("part", 2, List.of(of("a", 2)), "fromA");
            var b = new CraftPattern<>("part", 2, List.of(of("b", 3)), "fromB");
            var c = new CraftPattern<>("part", 2, List.of(of("c", 1)), "fromC");
            var builder = CraftGraph.<String>builder().stock("a", 12).stock("b", 10).stock("c", 2)
                    .pattern("X", 1, List.of(of("part", 1), of("a", 1)));
            var routes = List.of(a, b, c);
            (reverse ? Lists.reverse(routes) : routes).forEach(builder::pattern);
            var graph = builder.build();
            var plan = V3DeepFrontier.widen(graph, "X", 10, new CraftPlannerV3.Budget(16_384));
            assertNotNull(plan);
            assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 10));
            assertEquals(5, plan.firings().getOrDefault(a, 0L) + plan.firings().getOrDefault(b, 0L)
                    + plan.firings().getOrDefault(c, 0L));
            assertTrue(plan.usedStock().get("a") >= 10);
            assertTrue(plan.usedStock().get("b") <= 9);
            assertTrue(plan.usedStock().get("c") <= 2);
            // Odd scraps on two different inputs cannot buy another batch.
            var shortStock = graph.withoutStock(Map.of("a", 1L, "b", 2L));
            assertNull(V3DeepFrontier.widen(shortStock, "X", 10, new CraftPlannerV3.Budget(16_384)));
            assertNull(V3DeepFrontier.widen(graph, "X", 10, new CraftPlannerV3.Budget(1)));
        }
    }

    @Test
    void twoProductsCannotSpendTheSameSpareBatch() {
        var base = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("p", 1), of("q", 1)))
                .pattern("p", 1, List.of(of("left", 1)))
                .pattern("p", 1, List.of(of("shared", 1)))
                .pattern("q", 1, List.of(of("right", 1)))
                .pattern("q", 1, List.of(of("shared", 1)))
                .stock("left", 7).stock("right", 7).stock("shared", 6).build();
        var plan = V3DeepFrontier.widen(base, "X", 10, new CraftPlannerV3.Budget(16_384));
        assertNotNull(plan);
        assertEquals(Map.of("left", 7L, "right", 7L, "shared", 6L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(base, plan.firings(), "X", 10));
        assertNull(V3DeepFrontier.widen(base.withoutStock(Map.of("shared", 1L)), "X", 10,
                new CraftPlannerV3.Budget(16_384)));
    }

    @Test
    void aDiscardedWideAlternativeCanBeTheOnlyPayableWholeOrder() {
        var builder = CraftGraph.<String>builder().stock("raw", 1_000);
        for (int i = 0; i < 128; i++) {
            builder.pattern("X", 1, List.of(of("a" + i, 1), of("b" + i, 1)))
                    .pattern("a" + i, 1, List.of(of("none", 1)))
                    .pattern("b" + i, 1, List.of(of("none", 1)));
        }
        var graph = builder.pattern("X", 1, List.of(of("raw", 1), of("part", 1)))
                .pattern("part", 1, List.of(of("empty", 1)))
                .pattern("part", 1, List.of(of("missing", 1)))
                .pattern("part", 1, List.of()).build();
        var work = new CraftPlannerV3.Budget(16_384);
        var first = V3DeepFrontier.shortlist(graph, "X", 1_000, work);
        assertTrue(first.truncated());
        assertNull(first.plan());
        int previous = work.used;
        var plan = first.widen(work);
        assertNotNull(plan);
        assertEquals(Map.of("raw", 1_000L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1_000));
        assertFalse(work.refused);
        var fresh = new CraftPlannerV3.Budget(16_384);
        var standalone = V3DeepFrontier.widen(graph, "X", 1_000, fresh);
        assertNotNull(standalone);
        assertEquals(standalone.firings(), plan.firings());
        assertTrue(work.used - previous < fresh.used);
    }

    @Test
    void aCycleHintCanCrossAnOrdinaryFinishingStepButCannotSpendTheTargetReserve() {
        var builder = CraftGraph.<String>builder().stock("feed", 15_000).stock("starter", 20_000)
                .pattern("product", 3, List.of(of("mix", 1)), List.of(CraftOutput.of("dust", 3)))
                .pattern("feed", 3, List.of(of("product", 1)))
                .pattern("mix", 1, List.of(of("feed", 4), of("starter", 1)))
                .pattern("starter", 1, List.of(of("product", 2)))
                .pattern("X", 2, List.of(of("part", 1)))
                .pattern("part", 1, List.of(of("product", 1), of("trim", 1)))
                .pattern("trim", 1, List.of(of("X", 1)))
                .stock("X", 10_000);
        var graph = builder.build();
        var finish = graph.patternsFor("X").get(0);
        var conflict = new V3SparseSupply.Conflict<>(finish, Set.of("product", "mix", "feed"), false, null);
        assertNull(V3NestedSupply.repair(graph, "X", 30_000, conflict, new CraftPlannerV3.Budget(32_768)));
        var funded = builder.pattern("trim", 4, List.of(of("foil", 1))).stock("foil", 2_500).build();
        // Buying the sibling changes the dispatch proof: it can consume
        // the first product before that product funds the next loop.
        var shortStart = funded.withoutStock(Map.of("feed", 14_994L));
        assertNotNull(V3JoinedSupply.solve(shortStart, "product", 10_000, new CraftPlannerV3.Budget(8_192)));
        assertNull(V3NestedSupply.repair(shortStart, "X", 30_000, conflict, new CraftPlannerV3.Budget(32_768)));
        var order = V3NestedSupply.repair(funded, "X", 30_000, conflict, new CraftPlannerV3.Budget(32_768));
        assertNotNull(order);
        assertEquals(10_000L, order.firings().get(finish));
        assertEquals(2_500L, order.usedStock().get("foil"));
        assertEquals(10_000L, order.usedStock().get("X"));
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(funded, order.firings(), "X", 30_000,
                new CraftPlannerV3.Budget(32_768)));
        assertNull(V3NestedSupply.repair(funded, "X", 30_000, conflict, new CraftPlannerV3.Budget(2)));
    }

    @Test
    void productRecyclingHasToPayForTheReturnedProductAndRealStartup() {
        // 4A + B -> X, X -> 3C (+ dust), C -> 3A. A second paid
        // route from C to B closes the non-growing feedback component.
        var graph = CraftGraph.<String>builder().stock("A", 8).stock("ore", 180).stock("fuel", 100)
                .pattern("X", 1, List.of(of("A", 4), of("B", 1)))
                .pattern("C", 3, List.of(of("X", 1)), List.of(CraftOutput.of("dust", 3)))
                .pattern("A", 3, List.of(of("C", 1)))
                .pattern("B", 1, List.of(of("C", 2), of("fuel", 1)))
                .pattern("B", 1, List.of(of("ore", 1))).build();
        var index = PrimaryInputIndex.build(graph, "X");
        var plan = V3SparseSupply.returnTarget(graph, index, 100, new CraftPlannerV3.Budget(8_192));
        assertNotNull(plan);
        long recycled = plan.firings().get(graph.patternsFor("C").get(0));
        assertTrue(recycled > 0);
        assertEquals(100 + recycled, plan.firings().get(graph.patternsFor("X").get(0)));
        assertTrue(plan.usedStock().get("ore") > 0);
        assertTrue(plan.usedStock().get("fuel") > 0);
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", 100,
                new CraftPlannerV3.Budget(8_192)));
        assertNull(V3SparseSupply.returnTarget(graph.withoutStock(Map.of("A", 8L)), index, 100,
                new CraftPlannerV3.Budget(8_192)));
        assertNull(V3SparseSupply.returnTarget(graph, index, 100, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void mixedQuotesPoolIndependentLotsAndNeverCountOneRawStockTwice() {
        var graph = CraftGraph.<String>builder().stock("red", 5).stock("blue", 6)
                .pattern("part", 1, List.of(of("fluid", 1), of("ink", 1)))
                .pattern("ink", 1, List.of(of("red", 2)))
                .pattern("ink", 2, List.of(of("red", 2)))
                .pattern("ink", 1, List.of(of("blue", 1))).build();
        var partial = new V3ReturnQuotes<>(graph, Set.of(), "feed", "fluid", "part", 10,
                V3ReturnDemand.Pricing.LOT, true);
        assertFalse(partial.advance(new CraftPlannerV3.Budget(512)));
        var pooled = new V3ReturnQuotes<>(graph, Set.of(), "feed", "fluid", "part", 10,
                V3ReturnDemand.Pricing.MIXED, true);
        assertTrue(pooled.advance(new CraftPlannerV3.Budget(512)));
        assertEquals(10, pooled.stock("ink").capacity());
        assertEquals(graph.patternsFor("ink").subList(1, 3), pooled.stock("ink").path());
        var shortfall = new V3ReturnQuotes<>(graph, Set.of(), "feed", "fluid", "part", 11,
                V3ReturnDemand.Pricing.MIXED, true);
        assertFalse(shortfall.advance(new CraftPlannerV3.Budget(512)));
        var cutoff = new V3ReturnQuotes<>(graph, Set.of(), "feed", "fluid", "part", 10,
                V3ReturnDemand.Pricing.MIXED, true);
        assertFalse(cutoff.advance(new CraftPlannerV3.Budget(3)));
        assertTrue(cutoff.deliveries().isEmpty());
    }

    @Test
    void anExtendedLotMustUseTheSameRegisteredRoutes() {
        var graph = CraftGraph.<String>builder().stock("red", 10)
                .pattern("X", 1, List.of(of("red", 1))).build();
        var route = graph.patternsFor("X").get(0);
        var plan = CraftPlannerV3.replay(graph, Map.of(route, 2L), "X", 2);
        assertNotNull(plan);
        var replacement = CraftGraph.<String>builder().stock("red", 10)
                .pattern("X", 1, List.of(of("red", 1))).build();
        assertNull(V3LotExtension.extend(replacement, "X", 8, 2, plan, new CraftPlannerV3.Budget(64)));
    }

    @Test
    void partialProjectionReopensAnAlternativeWithASharedIngredient() {
        var builder = CraftGraph.<String>builder().stock("ore", 3).stock("fluid", 20).stock("chip", 7)
                .pattern("X", 1, List.of(of("chip", 1), of("bar", 1)))
                .pattern("bar", 1, List.of(of("ore", 1)))
                .pattern("chip", 1, List.of(of("dust", 1)))
                .pattern("X", 1, List.of(of("chip", 1), of("liquid", 1)))
                .pattern("liquid", 1, List.of(of("fluid", 2)));
        var graph = builder.build();
        var support = List.of(graph.patternsFor("X").get(0), graph.patternsFor("bar").get(0),
                graph.patternsFor("chip").get(0));
        var budget = new CraftPlannerV3.Budget(8_192);
        var partial = V3StockSupport.partial(graph, "X", 20, support, budget);
        assertNotNull(partial);
        assertEquals(7, partial.amount());
        assertEquals(7L, partial.plan().usedStock().get("chip"));
        assertTrue(partial.plan().firings().containsKey(graph.patternsFor("liquid").get(0)));
        assertNotNull(CraftPlannerV3.replay(graph, partial.plan().firings(), "X", partial.amount()));
        assertNull(V3StockSupport.partial(graph, "X", 20, support, new CraftPlannerV3.Budget(1)));
        assertNull(V3StockSupport.partial(graph, "X", 20, List.of(), budget));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> V3StockSupport.partial(graph, "X", 20, support, budget));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void continuationSharesStockAcrossSeveralMultiInputRoutesAndDuplicateSlots() {
        var builder = CraftGraph.<String>builder().stock("a", 6).stock("b", 8).stock("c", 10)
                .stock("flux", 12);
        for (String metal : List.of("a", "b", "c")) {
            builder.pattern("X", 1, List.of(of(metal, 1), of("flux", 1), of(metal, 1)));
        }
        var graph = builder.build();
        var routes = graph.patternsFor("X");
        var counts = Map.of(routes.get(0), 1L, routes.get(1), 1L, routes.get(2), 1L);
        var plan = CraftPlannerV3.replay(graph, counts, "X", 3);
        assertNotNull(plan);
        var full = V3LotExtension.extend(graph, "X", 12, 3, plan, new CraftPlannerV3.Budget(256));
        assertNotNull(full);
        assertEquals(Map.of("a", 6L, "b", 8L, "c", 10L, "flux", 12L), full.usedStock());
        assertEquals(Map.of(routes.get(0), 3L, routes.get(1), 4L, routes.get(2), 5L), full.firings());
        assertNull(V3LotExtension.extend(graph, "X", 13, 3, plan, new CraftPlannerV3.Budget(256)));
        assertEquals(counts, plan.firings());
    }

    @Test
    void aNestedCycleCanPayManySiblingsFromTheSameStockSnapshot() {
        for (boolean reverse : List.of(false, true)) {
            var inputs = List.of(of("product", 1), of("left", 1), of("right", 1), of("left", 1), of("pin", 1));
            var builder = CraftGraph.<String>builder().stock("feed", 15_000).stock("starter", 20_000)
                    .pattern("product", 3, List.of(of("mix", 1)), List.of(CraftOutput.of("dust", 3)))
                    .pattern("feed", 3, List.of(of("product", 1)))
                    .pattern("mix", 1, List.of(of("feed", 4), of("starter", 1)))
                    .pattern("starter", 1, List.of(of("product", 2)))
                    .pattern("left", 4, List.of(of("foil", 1)))
                    .pattern("right", 2, List.of(of("foil", 1)))
                    .pattern("X", 2, reverse ? Lists.reverse(inputs) : inputs)
                    .stock("pin", 10_000).stock("foil", 10_000);
            var graph = builder.build();
            var finish = graph.patternsFor("X").get(0);
            var conflict = new V3SparseSupply.Conflict<>(finish, Set.of("product", "mix", "feed"), false, null);
            var order = V3NestedSupply.repair(graph, "X", 20_000, conflict, new CraftPlannerV3.Budget(32_768));
            assertNotNull(order);
            assertEquals(10_000L, order.firings().get(finish));
            assertEquals(10_000L, order.usedStock().get("foil"));
            assertEquals(10_000L, order.usedStock().get("pin"));
            assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, order.firings(), "X", 20_000,
                    new CraftPlannerV3.Budget(32_768)));
            var shortOne = graph.withoutStock(Map.of("foil", 1L));
            assertNull(V3NestedSupply.repair(shortOne, "X", 20_000, conflict, new CraftPlannerV3.Budget(32_768)));
        }
    }
}
