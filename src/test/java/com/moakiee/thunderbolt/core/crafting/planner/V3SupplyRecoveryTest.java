package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class V3SupplyRecoveryTest {
    private static CraftPlan<String> returned(CraftGraph<String> graph, long amount) {
        return V3TokenLoop.returnedMember(graph, "X", amount, new CraftPlannerV3.Budget(1_024));
    }

    @Test
    void aPaidConversionMustReturnAnIntegralBundleAndKeepItsExecutionCost() {
        var refill = CraftPattern.weighted("ink", 2, List.of(of("shell", 3)), List.of(), "refill", 7);
        var print = new CraftPattern<>("X", 1, List.of(of("ink", 1), of("ink", 3)),
                List.of(CraftOutput.of("shell", 6)), "print");
        var builder = CraftGraph.<String>builder().pattern(refill).pattern(print).stock("shell", 5);
        assertNull(returned(builder.build(), 1_000_000));
        var plan = returned(builder.stock("shell", 1).build(), 1_000_000);
        assertNotNull(plan);
        assertEquals(Map.of(print, 1_000_000L, refill, 2_000_000L), plan.firings());
        assertEquals(Map.of("shell", 6L), plan.usedStock());
        assertEquals(BigInteger.valueOf(15_000_000), plan.executionCount());
        var broken = CraftGraph.<String>builder().pattern(refill).stock("shell", 6)
                .pattern("X", 1, List.of(of("ink", 3)), List.of(CraftOutput.of("shell", 6))).build();
        assertNull(returned(broken, 1_000_000));
    }

    @Test
    void returnedTagBundleMustExactlyFundTheNextBinding() {
        var bind = CraftPattern.tagConversion("red", 2, "ink", null);
        var dye = new CraftPattern<>("X", 3, List.of(of("ink", 1)),
                List.of(CraftOutput.of("red", 2), CraftOutput.of("scrap", 1)), "dye");
        var builder = CraftGraph.<String>builder().pattern(bind).pattern(dye).stock("X", 7);
        assertNull(returned(builder.build(), 3_000_007));
        assertNull(returned(builder.stock("red", 1).build(), 3_000_007));
        var supplied = builder.stock("red", 1).build();
        var plan = returned(supplied, 3_000_007);
        assertNotNull(plan);
        assertEquals(Map.of(dye, 1_000_000L, bind, 1_000_000L), plan.firings());
        assertEquals(Map.of("red", 2L, "X", 7L), plan.usedStock());
        assertEquals(Map.of("X", 3_000_007L, "ink", 1_000_000L, "red", 2_000_000L), plan.grossDemand());
        assertEquals(BigInteger.valueOf(1_000_000), plan.executionCount());
    }

    @Test
    void aTagCannotGrowBorrowAnUnrelatedSeedOrConsumeTheTargetStockTwice() {
        for (long n : new long[]{1, 3}) {
            var graph = CraftGraph.<String>builder().pattern(CraftPattern.tagConversion("red", 2, "ink", null))
                    .pattern("X", 1, List.of(of("ink", 1)), List.of(CraftOutput.of("red", n)))
                    .stock("red", 2).build();
            assertNull(returned(graph, 1_000));
        }
        var tag = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("ink", 1)), List.of(CraftOutput.of("red", 1)))
                .pattern(CraftPattern.tagConversion("X", "ink", null))
                .stock("X", 10).stock("blue", 10);
        assertNull(returned(tag.build(), 1_000));
        tag.pattern(CraftPattern.tagConversion("red", "ink", null));
        assertNull(returned(tag.build(), 1_000));
        assertNull(returned(tag.selfSeedStock("red", 1).build(), 1_000));
    }

    @Test
    void theSamePhysicalBackEdgeCanBeSurplusOnlyWhenUpstreamSupplyIsIndependent() {
        var wire = new CraftPattern<>("wire", 1, List.of(of("ore", 1)), "draw");
        var product = new CraftPattern<>("X", 1, List.of(of("wire", 1)),
                List.of(CraftOutput.of("ore", 4)), "assemble");
        var graph = CraftGraph.<String>builder().pattern(wire).pattern(product).stock("ore", 1);
        var counts = Map.of(wire, 200L, product, 200L);
        assertNull(MaterialDagReplay.tryPrimaryPlan(graph.build(), counts, "X", 200));
        var supplied = graph.stock("ore", 199).build();
        assertNull(CraftPlannerV3.replay(supplied, counts, "X", 200));
        var plan = MaterialDagReplay.tryPrimaryPlan(supplied, counts, "X", 200);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 200L), plan.usedStock());
        assertEquals(counts, plan.firings());
        assertNull(MaterialDagReplay.tryPrimaryPlan(supplied, counts, "X", 199));
    }

    @Test
    void theRetryKeepsRealProductsAndRespectsItsOwnBudget() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("wire", 1)), List.of(CraftOutput.of("ore", 1)))
                .pattern("wire", 1, List.of(of("ore", 1))).stock("ore", 100).build();
        var cache = new V3LargePrices.Recovery<String>(null);
        var prices = new V3LargePrices<>(graph, 100, new CraftPlannerV3.Budget(5_000));
        assertNull(prices.tryPlan("X", ignored -> null, cache));
        assertNull(cache.retry(graph, "X", 100, new CraftPlannerV3.Budget(1)));
        var plan = cache.retry(graph, "X", 100, new CraftPlannerV3.Budget(5_000));
        assertNotNull(plan);
        assertEquals(Map.of("ore", 100L), plan.usedStock());
        assertEquals(100L, plan.firings().get(graph.patternsFor("X").getFirst()));
    }

    @Test
    void buysAWholeReturnedBundleAndPaysTheIndependentBillForEveryFiring() {
        var member = CraftPattern.tagConversion("red", 2, "ink", null);
        var dye = new CraftPattern<>("X", 3, List.of(of("ink", 1), of("paper", 2), of("ink", 2)),
                List.of(CraftOutput.of("red", 4), CraftOutput.of("red", 2)), "print");
        var builder = CraftGraph.<String>builder().pattern(dye).pattern(member)
                .stock("red", 5).stock("paper", 1_999);
        assertNull(returned(builder.build(), 3_000));
        assertNull(returned(builder.stock("red", 1).build(), 3_000));
        var graph = builder.stock("paper", 1).build();
        var plan = returned(graph, 3_000);
        assertNotNull(plan);
        assertEquals(Map.of(member, 3_000L, dye, 1_000L), plan.firings());
        assertEquals(Map.of("red", 6L, "paper", 2_000L), plan.usedStock());
        assertEquals(6_000L, plan.grossDemand().get("red"));
        assertNull(V3TokenLoop.returnedMember(graph, "X", 3_000, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void smallFinalSplitFitsEvenWithThousandsOfIrrelevantProducers() {
        var left = new CraftPattern<>("X", 1, List.of(of("A", 1)), null);
        var right = new CraftPattern<>("X", 1, List.of(of("B", 1)), null);
        var builder = CraftGraph.<String>builder().pattern(left).pattern(right).stock("A", 1).stock("B", 1);
        for (int i = 0; i < 4_096; i++) builder.pattern("A", 1, List.of(of("missing", i + 1)));
        var graph = builder.build();
        var index = ConsumptionIndex.build(graph, "X");
        assertTrue(index.patterns.size() > 4_096);
        var budget = new CraftPlannerV3.Budget(1_024);
        var plan = V3SupplyPrices.recoverIndexed(graph, index, "X", 2, null, budget);
        assertNotNull(plan);
        assertEquals(Map.of(left, 1L, right, 1L), plan.firings());
        assertEquals(Map.of("A", 1L, "B", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 2));
    }

    @Test
    void largeProjectionCanStillConnectANearbyUnindexedSource() {
        var press = new CraftPattern<>("X", 1, List.of(of("ore", 2)), null);
        var source = new CraftPattern<String>("ore", 3, List.of(), null);
        var builder = CraftGraph.<String>builder().pattern(press).pattern("X", 1, List.of(of("A", 1)));
        for (int i = 0; i < 4_096; i++) builder.pattern("A", 1, List.of(of("missing", i + 1)));
        var projection = builder.build();
        var index = ConsumptionIndex.build(projection, "X");
        var budget = new CraftPlannerV3.Budget(1_024);
        assertNull(V3SupplyPrices.recoverIndexed(projection, index, "X", 3, null, budget));
        assertTrue(budget.remaining() > 512);
        var graph = builder.pattern(source).build();
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 3, null, null, null,
                new CraftPlannerV3.Budget(1_024));
        assertNotNull(plan);
        assertEquals(Map.of(press, 3L, source, 2L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 3));
    }

    @Test
    void oversizedResidualStopsAtTheQuantityModelLimit() {
        var builder = CraftGraph.<String>builder().stock("ore", 100);
        for (int i = 1; i <= 4_096; i++) builder.pattern("X", 1, List.of(of("ore", i)));
        var budget = new CraftPlannerV3.Budget(8_192);
        assertNull(V3PriceClosure.distribute(builder.build(), "X", 2, k -> false, budget));
        assertTrue(budget.remaining() >= 8_192 - 2 * (V3BulkMix.MAX_PATTERNS + 1));
    }

    @Test
    void repeatedPriceIncreasesPreserveMandatoryStockAndRedirectBulkDemand() {
        var root = new CraftPattern<>("X", 1, List.of(of("A", 1), of("part", 1)), null);
        var cheap = new CraftPattern<>("part", 1, List.of(of("A", 10)), null);
        var alternate = CraftPattern.weighted("part", 1, List.of(of("B", 1)), List.of(), null, 2_000);
        var builder = CraftGraph.<String>builder().pattern(root).pattern(cheap).pattern(alternate)
                .stock("A", 10).stock("B", 1);
        // Hard exclusion prevents X. Rebuilding the whole supply closure exceeds this budget.
        for (int i = 0; i < 160; i++) builder.pattern("part", 1, List.of(of("absent", i + 1)));
        var graph = builder.build();
        var index = ConsumptionIndex.build(graph, "X");
        assertNull(V3SupplyPrices.recoverIndexed(graph, index, "X", 1, null, new CraftPlannerV3.Budget(64)));
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 1, null, null, null,
                new CraftPlannerV3.Budget(160));
        assertNotNull(plan);
        assertEquals(Map.of(root, 1L, alternate, 1L), plan.firings());
        assertEquals(Map.of("A", 1L, "B", 1L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
    }

    @Test
    void anIndexedFrontierCanRepriceAPaidBillWithoutLosingTheOriginalByproducts() {
        var root = new CraftPattern<>("X", 1, List.of(of("part", 1)), "finish");
        var slow = new CraftPattern<>("part", 1, List.of(of("ore", 1)), "slow");
        var bulk = new CraftPattern<>("part", 100, List.of(of("ore", 2)),
                List.of(CraftOutput.of("scrap", 1)), "bulk");
        var builder = CraftGraph.<String>builder().stock("ore", 100).pattern(root).pattern(slow).pattern(bulk);
        for (int i = 1; i <= V3LargePrices.MAX_CHOICES; i++)
            builder.pattern("part", 1, List.of(of("ore", i + 2)));
        var graph = builder.build();
        var paid = CraftPlannerV3.replay(graph, Map.of(root, 100L, slow, 100L), "X", 100);
        assertNotNull(paid);
        var recovery = new V3LargePrices.Recovery<String>(null);
        var budget = new CraftPlannerV3.Budget(8_192);
        assertFalse(recovery.canReprice());
        new V3LargePrices<>(graph, 100, budget).tryPlan("X", ignored -> null, recovery);
        assertTrue(recovery.canReprice());
        assertSame(paid, recovery.improve(graph, "X", 100, paid, budget.slice(1)));
        var cheaper = recovery.improve(graph, "X", 100, paid, budget);
        assertEquals(Map.of(root, 100L, bulk, 1L), cheaper.firings());
        assertEquals(BigInteger.valueOf(101), cheaper.executionCount());
        assertEquals(Map.of("ore", 2L), cheaper.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, cheaper.firings(), "X", 100));
        assertSame(cheaper, recovery.improve(graph, "X", 100, cheaper, budget));
        assertFalse(budget.refused);
    }

    @Test
    void lateBulkOfferCanImproveAnAlreadyFundedVectorWithoutClosingACycle() {
        var simple = new CraftPattern<>("part", 1, List.of(), "slow");
        var source = new CraftPattern<>("raw", 1, List.of(), "independent");
        var bulk = new CraftPattern<>("part", 100, List.of(of("raw", 2)), "bulk");
        var back = new CraftPattern<>("raw", 1_000, List.of(of("part", 1)), "loop");
        var root = new CraftPattern<>("X", 1, List.of(of("part", 1)), "finish");
        var graph = CraftGraph.<String>builder().pattern(root).pattern(simple).pattern(bulk)
                .pattern(back).pattern(source).build();
        var incumbent = MaterialDagReplay.tryPrimaryPlan(graph, Map.of(root, 100L, simple, 100L), "X", 100);
        assertNotNull(incumbent);
        var index = ConsumptionIndex.build(graph, "X");
        assertNotNull(index);
        var improved = V3SupplyPrices.recover(graph, index, Map.of(), "X", 100,
                incumbent, null, null, new CraftPlannerV3.Budget(4_096));
        assertEquals(Map.of(root, 100L, bulk, 1L, source, 2L), improved.firings());
        assertEquals(BigInteger.valueOf(103), improved.executionCount());
        assertSame(incumbent, V3SupplyPrices.recover(graph, index, Map.of(), "X", 100,
                incumbent, null, null, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void expandsOnlyMissingInputsWhenMultipleLeavesRunOutAfterCompression() {
        var root = new CraftPattern<>("X", 1, List.of(of("block", 9)), "compress");
        var block = new CraftPattern<>("block", 1, List.of(of("a", 9), of("b", 4)), "bill");
        var base = CraftGraph.<String>builder().pattern(root).pattern(block).stock("a", 100).stock("b", 10);
        var index = ConsumptionIndex.build(base.build(), "X");
        assertNotNull(index);
        var graph = base.pattern("a", 20, List.of(of("X", 1)))
                .pattern("b", 20, List.of(of("a", 1))).build();
        assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "X", 10,
                null, null, null, new CraftPlannerV3.Budget(5_000)));
        var full = base.pattern("a", 5, List.of(of("ore", 2))).pattern("ore", 2, List.of()).build();
        var plan = V3SupplyPrices.recover(full, index, Map.of(), "X", 10,
                null, null, null, new CraftPlannerV3.Budget(5_000));
        assertNotNull(plan);
        assertEquals(10L, plan.firings().get(root));
        assertEquals(90L, plan.firings().get(block));
        assertEquals(18L, plan.firings().get(full.patternsFor("b").getFirst()));
        assertEquals(146L, plan.firings().get(full.patternsFor("ore").getFirst()));
        // The final lots cover all 360 b and leave only 828 - 146 * 5 a to withdraw.
        assertEquals(Map.of("a", 98L), plan.usedStock());
    }

    @Test
    void simultaneousReturnsNeedDistinctFundedBundlesAndIndependentFeed() {
        var red = CraftPattern.tagConversion("red", 3, "ink", null);
        var water = CraftPattern.tagConversion("water", 2, "fluid", null);
        var product = new CraftPattern<>("X", 1, List.of(of("ink", 2), of("fluid", 1), of("dust", 1)),
                List.of(CraftOutput.of("red", 6), CraftOutput.of("water", 2)), "print");
        var graph = CraftGraph.<String>builder().pattern(product).pattern(red).pattern(water)
                .stock("red", 6).stock("water", 1).stock("dust", 1_000_000);
        assertNull(returned(graph.build(), 1_000_000));
        var plan = returned(graph.stock("water", 1).build(), 1_000_000);
        assertNotNull(plan);
        assertEquals(Map.of(product, 1_000_000L, red, 2_000_000L, water, 1_000_000L), plan.firings());
        assertEquals(Map.of("red", 6L, "water", 2L, "dust", 1_000_000L), plan.usedStock());
        assertNull(returned(graph.build(), 1_000_001));
    }

    @Test
    void competingTagsCanDisplaceAnEarlierBinding() {
        var common = CraftPattern.tagConversion("shared", "first", null);
        var spare = CraftPattern.tagConversion("spare", "first", null);
        var required = CraftPattern.tagConversion("shared", "second", null);
        var product = new CraftPattern<>("X", 1, List.of(of("first", 1), of("second", 1)),
                List.of(CraftOutput.of("shared", 1), CraftOutput.of("spare", 1)), "press");
        for (boolean alternateFirst : List.of(false, true)) {
            var graph = CraftGraph.<String>builder().pattern(product).pattern(required)
                    .pattern(alternateFirst ? spare : common).pattern(alternateFirst ? common : spare)
                    .stock("shared", 1);
            assertNull(returned(graph.build(), 1_000_000));
            var plan = returned(graph.stock("spare", 1).build(), 1_000_000);
            assertNotNull(plan);
            assertEquals(Map.of(product, 1_000_000L, spare, 1_000_000L, required, 1_000_000L), plan.firings());
        }
    }

    @Test
    void anUnstockedReturnNeedsOneRealStartupPurchaseAndAllOtherFeed() {
        var pigment = CraftPattern.tagConversion("pigment", 2, "ink", null);
        var source = new CraftPattern<>("pigment", 2, List.of(of("ore", 3)), "wash");
        var print = new CraftPattern<>("X", 1, List.of(of("ink", 2), of("ore", 1)),
                List.of(CraftOutput.of("pigment", 4), CraftOutput.of("waste", 1)), "print");
        var builder = CraftGraph.<String>builder().pattern(source).pattern(print).pattern(pigment)
                .stock("ore", 1_000_005);
        assertNull(returned(builder.build(), 1_000_000));
        var graph = builder.stock("ore", 1).build();
        var plan = returned(graph, 1_000_000);
        assertNotNull(plan);
        assertEquals(Map.of("ore", 1_000_006L), plan.usedStock());
        assertEquals(Map.of(source, 2L, pigment, 2_000_000L, print, 1_000_000L), plan.firings());
        assertEquals(BigInteger.valueOf(1_000_002), plan.executionCount());
        assertNull(V3TokenLoop.returnedMember(graph, "X", 1_000_000, new CraftPlannerV3.Budget(8)));
    }

    @Test
    void purchasedStartupMustBeIndependentAndSharedPurchasesAreChargedTogether() {
        var a = CraftPattern.tagConversion("a", "ink", null);
        var b = CraftPattern.tagConversion("b", "fluid", null);
        var product = new CraftPattern<>("X", 1, List.of(of("ink", 1), of("fluid", 1)),
                List.of(CraftOutput.of("a", 1), CraftOutput.of("b", 1)), "print");
        var graph = CraftGraph.<String>builder().pattern(product).pattern(a).pattern(b)
                .pattern("a", 1, List.of(of("ore", 1))).pattern("b", 1, List.of(of("ore", 1)))
                .stock("ore", 1);
        assertNull(returned(graph.build(), 1_000_000));
        var complete = returned(graph.stock("ore", 1).build(), 1_000_000);
        assertNotNull(complete);
        assertEquals(Map.of("ore", 2L), complete.usedStock());
        var loop = CraftGraph.<String>builder().pattern(product).pattern(a).pattern(b)
                .pattern("a", 1, List.of(of("X", 1))).stock("b", 1).build();
        assertNull(returned(loop, 1_000));
    }

    @Test
    void aCachedInventoryOnlyPaysForKeysSettledBeforeTheGoal() {
        var direct = new CraftPattern<>("X", 1, List.of(), "source");
        var builder = CraftGraph.<String>builder().pattern(direct);
        for (int i = 0; i < 100; i++) {
            builder.pattern("X", 1, List.of(of("ingredient" + i, 1)));
            builder.stock("ingredient" + i, 1);
        }
        var graph = builder.build();
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>(true);
        FeasibleConsumptionOptimizer.primaryPlan(graph, "X", 500, cache, n -> true);
        var index = cache.get(graph, "X");
        var stock = cache.ordinaryInventory(index);
        assertNotNull(stock);
        var before = stock.clone();
        var budget = new CraftPlannerV3.Budget(index.keys.size() - 1);
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 500, null, stock, null, budget);
        assertNotNull(plan);
        assertEquals(Map.of(direct, 500L), plan.firings());
        assertArrayEquals(before, stock);
        assertFalse(budget.refused);
        var uncompiled = ConsumptionIndex.build(graph, "X");
        assertNull(cache.ordinaryInventory(uncompiled));
        assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "X", 500,
                null, null, null, new CraftPlannerV3.Budget(index.keys.size() - 1)));
    }

    @Test
    void sharedFiniteLotsLimitDeliveryEvenWhenAnotherInputHasAnUnindexedSupplier() {
        var print = new CraftPattern<>("sheet", 2, List.of(of("ink", 7), of("paper", 3)), "print");
        var first = CraftPattern.tagConversion("red", 2, "ink", null);
        var second = CraftPattern.tagConversion("blue", 3, "ink", null);
        var paper = new CraftPattern<>("paper", 5, List.of(of("pulp", 3)), "roll");
        var pulp = new CraftPattern<>("pulp", 4, List.of(), "source");
        for (boolean reverse : List.of(false, true)) {
            var builder = CraftGraph.<String>builder().pattern(print)
                    .pattern(reverse ? second : first).pattern(reverse ? first : second)
                    .stock("red", 31).stock("blue", 41).stock("sheet", 3);
            var index = ConsumptionIndex.build(builder.build(), "sheet");
            assertNotNull(index);
            var graph = builder.pattern(paper).pattern(pulp).build();
            // floor(31/2) + floor(41/3) = 28 ink. Four complete batches
            // need 12 paper from three rolls using nine pulp.
            var session = new CraftPlannerV3.Session<String>();
            session.preparePartial(17);
            assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "sheet", 17,
                    null, null, session::remember, new CraftPlannerV3.Budget(50_000)));
            assertEquals(11L, session.certifiedAmountBelow(17));
            assertEquals(0L, session.maximumBelow(17));
            var full = V3SupplyPrices.recover(graph, index, Map.of(), "sheet", 11,
                    null, null, null, new CraftPlannerV3.Budget(50_000));
            assertNotNull(full);
            assertEquals(Map.of("red", 30L, "blue", 39L, "sheet", 3L), full.usedStock());
            assertEquals(Map.of(print, 4L, first, 15L, second, 13L, paper, 3L, pulp, 3L), full.firings());
        }
    }

    @Test
    void settledParentsDoNotOpenDeadAlternativesButALaterConsumerCanStillRequestThem() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("a", 1), of("b", 1)))
                .pattern("a", 1, List.of(of("unused", 1)))
                .pattern("a", 1, List.of(of("late", 1)))
                .pattern("a", 1, List.of())
                .pattern("b", 1, List.of(of("next", 1)))
                .pattern("next", 1, List.of(of("late", 1)))
                .pattern("late", 1, List.of());
        for (int i = 0; i < 500; i++) graph.pattern("unused", 1, List.of(of("unneeded" + i, 1)));
        var budget = new CraftPlannerV3.Budget(100);
        var closure = V3PriceClosure.connect(graph.build(), "X", key -> Double.POSITIVE_INFINITY, budget);
        assertNotNull(closure);
        assertTrue(closure.containsKey("X"));
        assertTrue(closure.containsKey("late"));
        assertFalse(closure.containsKey("unused"));
        assertFalse(budget.refused);
    }

    @Test
    void noPartialWitnessMayBorrowTheSameInputForTwoPurchases() {
        var root = new CraftPattern<>("X", 1, List.of(of("a", 2), of("b", 2), of("paper", 1)), "package");
        var red = CraftPattern.tagConversion("ore", 2, "a", null);
        var blue = CraftPattern.tagConversion("ore", 3, "b", null);
        var builder = CraftGraph.<String>builder().pattern(root).pattern(red).pattern(blue).stock("ore", 9);
        var index = ConsumptionIndex.build(builder.build(), "X");
        var graph = builder.pattern("paper", 1, List.of()).build();
        assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "X", 4, null, null,
                (amount, plan) -> fail("a first batch needs ten ore"), new CraftPlannerV3.Budget(50_000)));
    }

    @Test
    void stockEstimateCombinesDistinctOriginsAndDoesNotCountTwoViewsOfOneLot() {
        var graph = CraftGraph.<String>builder().pattern("X", 2, List.of(of("a", 1)))
                .pattern("X", 3, List.of(of("b", 1)))
                .pattern("X", 3, List.of(of("c", 1)))
                .pattern("a", 1, List.of(of("ore", 2))).pattern("b", 1, List.of(of("ore", 2)))
                .pattern("c", 1, List.of(of("other", 3)))
                .stock("ore", 5).stock("other", 7).stock("X", 1).build();
        var index = ConsumptionIndex.build(graph, "X");
        assertNotNull(index);
        var stock = index.keys.stream().mapToLong(graph::ordinaryStock).toArray();
        var supplied = new boolean[stock.length];
        var budget = new CraftPlannerV3.Budget(512);
        assertTrue(V3PriceClosure.covers(index, stock, "X", 13, supplied, budget));
        assertFalse(V3PriceClosure.covers(index, stock, "X", 14, supplied, budget));
        assertFalse(budget.refused);
        var tiny = new CraftPlannerV3.Budget(1);
        assertFalse(V3PriceClosure.covers(index, stock, "X", 13, supplied, tiny));
        assertTrue(tiny.refused);
    }

    @Test
    void stockEstimationCannotRefireAConversionUsingItsOwnOutput() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("b", 1)))
                .pattern("b", 2, List.of(of("a", 1))).pattern("a", 2, List.of(of("b", 1)))
                .stock("a", 2).build();
        var index = ConsumptionIndex.build(graph, "X");
        assertNotNull(index);
        var stock = index.keys.stream().mapToLong(graph::ordinaryStock).toArray();
        var supply = new boolean[stock.length];
        var budget = new CraftPlannerV3.Budget(512);
        assertFalse(V3PriceClosure.covers(index, stock, "X", 5, supply, budget));
        assertTrue(V3PriceClosure.covers(index, stock, "X", 4, supply, budget));
        assertFalse(budget.refused);
    }

    @Test
    void warmLotScanResetsThePriceQueueAndPaysForTheActualRoundedBatches() {
        var press = new CraftPattern<>("X", 2, List.of(of("dust", 3)), "press");
        var crush = new CraftPattern<>("dust", 4, List.of(of("ore", 2)), "crush");
        var graph = CraftGraph.<String>builder().pattern(press).pattern(crush)
                .pattern("dust", 1, List.of(of("unused", 1)))
                .stock("X", 1).stock("dust", 1).stock("ore", 4).stock("unused", 1).build();
        var index = ConsumptionIndex.build(graph, "X");
        assertNotNull(index);
        var stock = index.keys.stream().mapToLong(graph::ordinaryStock).toArray();
        var before = stock.clone();
        var budget = new CraftPlannerV3.Budget(512);
        var tiny = budget.slice(1);
        assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "X", 7, null, stock, null,
                tiny, null, V3SupplyPrices.Coverage.STOCK_ONLY));
        assertTrue(tiny.refused);
        assertFalse(budget.refused);
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 7, null, stock, null,
                budget, null, V3SupplyPrices.Coverage.STOCK_ONLY);
        assertNotNull(plan);
        assertEquals(Map.of(press, 3L, crush, 2L), plan.firings());
        assertEquals(Map.of("X", 1L, "dust", 1L, "ore", 4L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 7));
        assertArrayEquals(before, stock);
        assertFalse(budget.refused);
    }

    @Test
    void competingLotsCannotDoubleSpendAnUnseenSharedInputOrOpenANewSource() {
        // The two limiting piles each appear to cover half of the bill.
        // Both also require the same four units of binder.
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("a", 1), of("binder", 1)))
                .pattern("X", 1, List.of(of("b", 1), of("binder", 1)))
                .stock("a", 3).stock("b", 3).stock("binder", 4);
        var projection = builder.build();
        var index = ConsumptionIndex.build(projection, "X");
        assertNotNull(index);
        var stock = index.keys.stream().mapToLong(projection::ordinaryStock).toArray();
        var graph = builder.pattern("binder", 1, List.of()).build();
        var budget = new CraftPlannerV3.Budget(4_096);
        assertNull(V3SupplyPrices.recover(graph, index, Map.of(), "X", 6, null, stock, null,
                budget, null, V3SupplyPrices.Coverage.STOCK_ONLY));
        assertFalse(budget.refused);
    }

    @Test
    void failingTheFiniteStockEstimateCanStillOpenAnUnindexedSupplier() {
        var press = new CraftPattern<>("X", 1, List.of(of("ore", 2)), "press");
        var builder = CraftGraph.<String>builder().pattern(press).stock("ore", 4);
        var projection = builder.build();
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>(true);
        var reach = new java.util.ArrayList<boolean[]>();
        FeasibleConsumptionOptimizer.primaryPlan(projection, "X", 11, cache, n -> true, result -> {
            assertTrue(result.withStock());
            reach.add(result.restricted());
        });
        assertEquals(1, reach.size());
        var index = cache.get(projection, "X");
        var inventory = cache.ordinaryInventory(index);
        var budget = new CraftPlannerV3.Budget(4096);
        assertFalse(V3PriceClosure.covers(index, inventory, "X", 11, reach.getFirst(), budget));
        assertNull(V3SupplyPrices.recover(projection, index, Map.of(), "X", 11,
                null, inventory, null, budget, reach.getFirst()));
        var source = new CraftPattern<String>("ore", 3, List.of(), "mine");
        var graph = builder.pattern(source).build();
        var plan = V3SupplyPrices.recover(graph, index, Map.of(), "X", 11, null, inventory, null, budget, reach.getFirst());
        assertNotNull(plan);
        assertEquals(Map.of(source, 6L, press, 11L), plan.firings());
        assertEquals(Map.of("ore", 4L), plan.usedStock());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 11));
        assertFalse(budget.refused);
    }
}
