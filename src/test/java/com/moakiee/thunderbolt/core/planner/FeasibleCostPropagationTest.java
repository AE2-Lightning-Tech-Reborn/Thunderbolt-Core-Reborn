package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;

/** Cost passes must remain independent after work-limited cycles and differently sized regions. */
class FeasibleCostPropagationTest {
    @Test
    void roundedPotentialsCannotHideAOneUnitDeficitBeyondDoublePrecision() throws Exception {
        long exactInput = (1L << 53) + 1;
        for (long input : new long[] {exactInput - 1, exactInput}) {
            var graph = CraftGraph.<String>builder().stock("raw", input)
                    .pattern("T", exactInput, List.of(CraftInput.of("raw", input))).build();
            var harness = new Harness(graph);
            Method bound = harness.search.getClass().getDeclaredMethod("exactPotentialBound", double[].class, int.class);
            bound.setAccessible(true);
            double[] proposed = new double[harness.keys.size()];
            proposed[harness.keys.indexOf("raw")] = 1;
            proposed[harness.keys.indexOf("T")] = 1;
            // Doubles equate the two amounts; the original one-unit deficit invalidates the
            // proposed stock bound. Equal original amounts do certify one stock unit per output.
            assertEquals(input == exactInput ? 100L : 0L, bound.invoke(harness.search, proposed, 0));
        }
    }

    @Test
    void partialCostCutoffPreservesFullArithmeticAtFloatingPointBoundaries() throws Exception {
        long[] amounts = {1, 7, (1L << 53) + 1, Sat.SAT - 1};
        double[] prices = {0, Double.MIN_VALUE, 1e-300, 1e-20, 1, 1e20, 1e300,
                Double.MAX_VALUE, Double.POSITIVE_INFINITY};
        for (long input : amounts) for (long output : amounts) for (boolean wide : List.of(false, true)) {
            var inputs = wide ? List.of(CraftInput.of("raw", input), CraftInput.of("zero", 1))
                    : List.of(CraftInput.of("raw", input));
            var graph = CraftGraph.<String>builder().stock("raw", 1).stock("zero", 1)
                    .pattern("T", output, inputs).build();
            var harness = new Harness(graph);
            Object prop = harness.propagate(harness.patterns(), true);
            Method relax = harness.search.getClass().getDeclaredMethod("relax", prop.getClass(),
                    double.class, double[].class, int[].class);
            relax.setAccessible(true);
            int target = harness.keys.indexOf("T"), raw = harness.keys.indexOf("raw");
            for (double work : new double[] {0, 1}) for (double price : prices) {
                double sum = work + price * (double) input;
                double candidate = sum / (double) output;
                for (double initial : new double[] {0, Math.nextDown(candidate), candidate,
                        Math.nextUp(candidate / (1 - 1e-12)), Double.MAX_VALUE, Double.POSITIVE_INFINITY}) {
                    if (initial < 0) continue;
                    boolean improves = !Double.isInfinite(sum) && candidate < initial * (1 - 1e-12);
                    double expected = improves ? candidate : initial;
                    double[] costs = new double[harness.keys.size()];
                    costs[raw] = price;
                    costs[target] = initial;
                    int[] choices = new int[costs.length];
                    Arrays.fill(choices, -1);
                    assertEquals(true, relax.invoke(harness.search, prop, work, costs, choices));
                    assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(costs[target]),
                            "input=" + input + ", output=" + output + ", price=" + price + ", initial=" + initial);
                    assertEquals(improves ? 0 : -1, choices[target]);
                }
            }
        }
    }

    @Test
    void cachedFullAdjacencyAndScratchPreserveLocalRegionsAndStockChanges() throws Exception {
        var repeated = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 1),
                CraftInput.of("A", 2)), "repeated");
        var graph = CraftGraph.<String>builder().stock("raw", 1000)
                .pattern(repeated).pattern(repeated)
                .pattern("T", 2, List.of(CraftInput.of("tag", 1)))
                .pattern(CraftPattern.tagConversion("raw", "tag", "tag"))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("A", 1, List.of()).build();
        var reused = new Harness(graph);
        int[] full = reused.fullPatterns();
        Object retained = reused.propagate(full, true);
        int[] consumers = ((int[]) field(retained, "consumer")).clone();
        double[] costs = ((double[]) field(retained, "cost")).clone();
        for (boolean available : List.of(false, true, false)) {
            set(reused.search, "availableStock", available);
            for (int[] region : List.of(new int[0], new int[] {0}, full, new int[] {1, 0}, full)) {
                var fresh = new Harness(graph);
                set(fresh.search, "availableStock", available);
                assertPropagationEquals(fresh.propagate(region.clone(), true), reused.propagate(region, true));
            }
        }
        assertArrayEquals(consumers, (int[]) field(retained, "consumer"));
        assertArrayEquals(costs, (double[]) field(retained, "cost"));
        assertSame(field(retained, "consumer"), field(reused.propagate(full, true), "consumer"));
        int raw = reused.keys.indexOf("raw");
        ((long[]) field(reused.search, "limits"))[raw] = 0;
        set(reused.search, "limited", new int[0]);
        var fresh = new Harness(graph);
        ((long[]) field(fresh.search, "limits"))[raw] = 0;
        set(fresh.search, "limited", new int[0]);
        assertPropagationEquals(fresh.propagate(full.clone(), true), reused.propagate(full, true));
    }

    @Test
    void canceledFullAdjacencyIsNotPublishedAndCanBeRebuilt() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1))).build();
        var harness = new Harness(graph);
        try {
            Thread.currentThread().interrupt();
            var error = assertThrows(java.lang.reflect.InvocationTargetException.class, harness::fullPatterns);
            assertInstanceOf(java.util.concurrent.CancellationException.class, error.getCause());
        } finally {
            Thread.interrupted();
        }
        assertNull(field(harness.index, "fullTopology"));
        assertArrayEquals(harness.patterns(), harness.fullPatterns());
        assertSame(harness.fullPatterns(), harness.fullPatterns());
    }

    @Test
    void cancellationDuringAdjacencyFillDiscardsPartialArrays() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("raw", 1))).build();
        var harness = new Harness(graph);
        var canceled = new java.util.concurrent.CancellationException("cancel adjacency fill");
        int[] checks = {0};
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot snapshot) {}
            @Override public void checkpoint() { if (++checks[0] == 3) throw canceled; }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            var error = assertThrows(java.lang.reflect.InvocationTargetException.class, harness::fullPatterns);
            assertSame(canceled, error.getCause());
        }
        assertNull(field(harness.index, "fullTopology"));
        int[] full = harness.fullPatterns();
        var fresh = new Harness(graph);
        assertPropagationEquals(fresh.propagate(full.clone(), true), harness.propagate(full, true));
    }

    @Test
    void repeatedCostPassesPreserveCostsChoicesAndBoundsAcrossRegionSizes() throws Exception {
        var builder = CraftGraph.<String>builder().stock("raw", 1000).stock("A", 1000)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("A", 1001, List.of(CraftInput.of("B", 1000)))
                .pattern("B", 1001, List.of(CraftInput.of("A", 1000)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 1)));
        for (int i = 0; i < 600; i++)
            builder.pattern("T", 1, List.of(CraftInput.of("absent" + i, 1)));
        var graph = builder.build();
        var reused = new Harness(graph);
        int[] all = reused.patterns();
        int[] small = Arrays.stream(all).filter(p -> !reused.output(p).equals("T")
                || p == 0).toArray();
        Object retained = reused.propagate(all, true);
        double[] retainedCosts = ((double[]) field(retained, "cost")).clone();
        int[] retainedChoices = ((int[]) field(retained, "argmin")).clone();

        for (boolean fullStock : List.of(false, true, false)) {
            set(reused.search, "availableStock", fullStock);
            for (int[] region : List.of(small, new int[0], all, small, all)) {
                var fresh = new Harness(graph);
                set(fresh.search, "availableStock", fullStock);
                assertPropagationEquals(fresh.propagate(region, true), reused.propagate(region, true));
                assertPropagationEquals(fresh.propagate(region, false), reused.propagate(region, false));
            }
        }
        assertArrayEquals(retainedCosts, (double[]) field(retained, "cost"));
        assertArrayEquals(retainedChoices, (int[]) field(retained, "argmin"));
    }

    @Test
    void cyclicCheapestPolicyFallsBackToTheOriginalDiscoveryOrder() throws Exception {
        var direct = CraftPattern.weighted("A", 1, List.of(CraftInput.of("raw", 1)),
                List.of(), "direct", 2);
        var target = new CraftPattern<>("T", 1, List.of(CraftInput.of("A", 1)), "target");
        var graph = CraftGraph.<String>builder().stock("raw", 1000)
                .pattern(target)
                .pattern("A", 1001, List.of(CraftInput.of("B", 1000)))
                .pattern("B", 1001, List.of(CraftInput.of("A", 1000)))
                .pattern(direct).build();
        var harness = new Harness(graph);
        Object prop = harness.propagate(harness.fullPatterns(), true);
        set(harness.search, "global", prop);
        Method policy = harness.search.getClass().getDeclaredMethod("policy", double[].class);
        policy.setAccessible(true);
        Object result = policy.invoke(harness.search, (Object) new double[harness.keys.size()]);
        assertNotNull(result);
        // The cheaper labels choose A <-> B. The fallback must instead reach A from raw first.
        assertNull(field(result, "order"));
        assertEquals(java.util.Map.of("T", List.of(target), "A", List.of(direct), "raw", List.of()),
                field(result, "selected"));
    }

    @Test
    void aWorkLimitedRelaxationDoesNotLeaveQueuedFlagsInTheNextPass() throws Exception {
        var graph = CraftGraph.<String>builder().stock("A", 1000)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("A", 1001, List.of(CraftInput.of("B", 1000)))
                .pattern("B", 1001, List.of(CraftInput.of("A", 1000))).build();
        var reused = new Harness(graph);
        Object prop = reused.propagate(reused.patterns(), true);
        Method relax = reused.search.getClass().getDeclaredMethod("relax", prop.getClass(),
                double.class, double[].class, int[].class);
        relax.setAccessible(true);
        double[] cost = new double[reused.keys.size()];
        Arrays.fill(cost, 1.0);
        assertEquals(false, relax.invoke(reused.search, prop, 0.0, cost, null),
                "a slowly growing cycle must leave work queued at the unchanged iteration cap");
        var fresh = new Harness(graph);
        assertPropagationEquals(fresh.propagate(fresh.patterns(), true),
                reused.propagate(reused.patterns(), true));
    }

    @Test
    void selfLoopAndGainCycleContractionWithZeroCostTagsProduceValidTightDualBound() throws Exception {
        // Mirrors ATM's 4-node gain cycle with a zero-cost tag edge plus a self-consuming replication loop.
        var graph = CraftGraph.<String>builder()
                .stock("raw", 1000)
                .pattern("S", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("S", 3, List.of(CraftInput.of("S", 1), CraftInput.of("raw", 1)))
                .pattern("S", 2, List.of(CraftInput.of("S", 2), CraftInput.of("raw", 1))) // non-gain self-loop
                .pattern("A", 8, List.of(CraftInput.of("B", 3)))
                .pattern("B", 2, List.of(CraftInput.of("C", 1)))
                .pattern("C", 1, List.of(CraftInput.of("S", 1), CraftInput.of("tagA", 4)))
                .pattern(CraftPattern.tagConversion("A", "tagA", "tagA"))
                .pattern(CraftPattern.weighted("A", 1, List.of(CraftInput.of("raw", 1)), List.of(), "boot", 100)) // bootstrap
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .build();
        var harness = new Harness(graph);
        Object prop = harness.propagate(harness.fullPatterns(), true);
        assertEquals(true, field(prop, "freeSettled"));
        double[] cost = (double[]) field(prop, "cost");
        int sId = harness.keys.indexOf("S");
        int aId = harness.keys.indexOf("A");
        int tagAId = harness.keys.indexOf("tagA");
        int tId = harness.keys.indexOf("T");
        // S: 1 S + 1 raw -> 3 S has netOut = 2, execCost = 1 => c(S) = 0.5
        assertEquals(0.5, cost[sId], 1e-9);
        // 4-cycle: c(A) = (1 + 3*(1 + 1 + 0.5 + 4*c(A))/2) / 8 = (1 + 3.75 + 6*c(A))/8 => 0.25*c(A) = 4.75/8 => c(A) = 2.375
        assertEquals(2.375, cost[aId], 1e-9);
        // Zero-cost tag edge must satisfy strict tag <= member with zero tolerance.
        assertTrue(cost[tagAId] <= cost[aId], "tag cost must not exceed member cost");
        assertEquals(3.375, cost[tId], 1e-9);
        long execBound = (Long) field(prop, "execBound");
        // amount=100, c(T)=3.375 => lower bound ceil(337.5) = 338
        assertEquals(338L, execBound);
    }

    @Test
    void incrementalPriceRaiseMatchesFullRelaxationAcrossRandomGraphs() throws Exception {
        var rng = new java.util.Random(20261127L);
        for (int trial = 0; trial < 40; trial++) {
            var builder = CraftGraph.<String>builder();
            int nItems = 12;
            for (int i = 0; i < nItems; i++) {
                if (i >= nItems - 4 || rng.nextInt(3) == 0) builder.stock("I" + i, 5 + rng.nextInt(50));
            }
            for (int i = 0; i < nItems - 2; i++) {
                int routes = 1 + rng.nextInt(3);
                for (int r = 0; r < routes; r++) {
                    int inCount = 1 + rng.nextInt(2);
                    var inputs = new java.util.ArrayList<CraftInput<String>>();
                    for (int k = 0; k < inCount; k++) {
                        int src = Math.min(nItems - 1, i + 1 + rng.nextInt(Math.max(1, nItems - 1 - i)));
                        inputs.add(CraftInput.of("I" + src, 1 + rng.nextInt(3)));
                    }
                    builder.pattern(CraftPattern.weighted("I" + i, 1 + rng.nextInt(4), inputs, List.of(),
                            "p-" + i + "-" + r, 1 + rng.nextInt(5)));
                }
            }
            // Add a tag edge and a self-consuming replication edge.
            builder.pattern(CraftPattern.tagConversion("I" + (nItems - 3), "tagX", "tagX"));
            builder.pattern("I0", 1, List.of(CraftInput.of("tagX", 1)));
            builder.pattern("I1", 3, List.of(CraftInput.of("I1", 1), CraftInput.of("I" + (nItems - 1), 1)));
            builder.pattern("T", 1, List.of(CraftInput.of("I0", 1)));
            var graph = builder.build();

            var harness = new Harness(graph);
            Object prop = harness.propagate(harness.fullPatterns(), true);
            set(harness.search, "global", prop);
            int n = harness.keys.size();
            Method newCache = harness.search.getClass().getDeclaredMethod("newPolicyCache");
            newCache.setAccessible(true);
            Object cache = newCache.invoke(harness.search);
            var intBufClass = ConsumptionIndex.IntBuf.class;
            var raised = new ConsumptionIndex.IntBuf();
            Method raise = harness.search.getClass().getDeclaredMethod("raise",
                    double[].class, java.util.Set.class, int.class, intBufClass);
            raise.setAccessible(true);
            Method policyInc = harness.search.getClass().getDeclaredMethod("policy",
                    double[].class, cache.getClass(), intBufClass, boolean.class);
            policyInc.setAccessible(true);
            Method policyFull = harness.search.getClass().getDeclaredMethod("policy", double[].class);
            policyFull.setAccessible(true);

            double[] price = new double[n];
            policyInc.invoke(harness.search, price, cache, null, true);
            for (int round = 0; round < FeasibleConsumptionOptimizer.POLICY_ROUNDS - 1; round++) {
                var overdrawn = new java.util.HashSet<String>();
                for (int k = 0; k < 2; k++) overdrawn.add("I" + rng.nextInt(nItems));
                boolean finite = (Boolean) raise.invoke(harness.search, price, overdrawn, round, raised);
                policyInc.invoke(harness.search, price, cache, raised, finite);
                double[] incCost = (double[]) field(cache, "cost");
                // Independent full relaxation from scratch with the same price vector.
                Method stockCost = harness.search.getClass().getDeclaredMethod("stockCost", double[].class);
                stockCost.setAccessible(true);
                double[] fullCost = (double[]) stockCost.invoke(harness.search, (Object) price);
                Method relax = harness.search.getClass().getDeclaredMethod("relax",
                        prop.getClass(), double.class, double[].class, int[].class);
                relax.setAccessible(true);
                relax.invoke(harness.search, prop, 1.0, fullCost, null);
                for (int i = 0; i < n; i++) {
                    if (Double.isInfinite(fullCost[i])) {
                        assertTrue(Double.isInfinite(incCost[i]), "trial=" + trial + " round=" + round + " key=" + i);
                    } else {
                        assertEquals(fullCost[i], incCost[i], Math.max(1e-9, fullCost[i] * 1e-9),
                                "trial=" + trial + " round=" + round + " key=" + i);
                    }
                }
            }
        }
    }

    @Test
    void primaryRestrictionsKeepTheSharedInventoryBoundToItsGraph() {
        var graph = CraftGraph.<String>builder().stock("raw", 1).stock("part", 1)
                .pattern("T", 1, List.of(CraftInput.of("part", 1)))
                .pattern("part", 1, List.of(CraftInput.of("raw", 2))).build();
        var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
        var refilled = graph.withAdditionalStock(Map.of("raw", 1L));
        assertNull(FeasibleConsumptionOptimizer.primaryPlan(graph, "T", 2, cache, work -> true));
        var smaller = FeasibleConsumptionOptimizer.primaryPlan(graph, "T", 1, cache, work -> true);
        assertEquals(Map.of("part", 1L), smaller.plan().usedStock());
        var larger = FeasibleConsumptionOptimizer.primaryPlan(refilled, "T", 2, cache, work -> true);
        assertEquals(Map.of("part", 1L, "raw", 2L), larger.plan().usedStock());
        assertNull(FeasibleConsumptionOptimizer.primaryPlan(graph, "T", 2, cache, work -> true));
    }

    @Test
    void restrictingInventoryClearsPreviousSideOutputsAndKeepsOriginalChoices() throws Exception {
        var direct = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 1)), "direct");
        var graph = CraftGraph.<String>builder().stock("raw", 40).stock("spare", 10)
                .pattern(direct)
                .pattern("T", 2, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                .pattern("A", 1, List.of(CraftInput.of("spare", 1)), List.of(CraftOutput.of("B", 1)))
                .build();
        var plan = CraftPlannerV3.replay(graph, Map.of(direct, 10L), "T", 10);
        assertNotNull(plan);
        var reused = new Harness(graph);
        var fresh = new Harness(graph);
        Method update = reused.search.getClass().getDeclaredMethod("propagateStock");
        update.setAccessible(true);
        set(reused.search, "best", plan);
        set(fresh.search, "best", plan);
        assertEquals(true, update.invoke(reused.search));
        Object full = field(reused.search, "global");
        int[] choices = (int[]) field(full, "freeArgmin");
        int[] original = choices.clone();
        assertTrue(((boolean[]) field(full, "side"))[reused.keys.indexOf("B")]);
        set(reused.search, "availableStock", false);
        set(fresh.search, "availableStock", false);
        assertEquals(true, update.invoke(reused.search));
        assertEquals(true, update.invoke(fresh.search));
        assertPropagationEquals(field(fresh.search, "global"), field(reused.search, "global"));
        assertArrayEquals((long[]) field(fresh.search, "limits"), (long[]) field(reused.search, "limits"));
        assertArrayEquals(original, choices);
        assertEquals(false, update.invoke(reused.search));
    }

    @Test
    void localWorthwhileMatchesFullPropagateWorthwhileAcrossRegions() throws Exception {
        var graph = CraftGraph.<String>builder()
                .stock("raw", 50).stock("mid", 5)
                .pattern("T", 1, List.of(CraftInput.of("A", 1)))
                .pattern("T", 2, List.of(CraftInput.of("B", 1)))
                .pattern("A", 1, List.of(CraftInput.of("mid", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw", 2)))
                .pattern("B", 1, List.of(CraftInput.of("raw", 3)))
                .pattern("mid", 1, List.of(CraftInput.of("raw", 2)))
                .pattern("T", 1, List.of(CraftInput.of("absent", 1)))
                .build();
        var initial = CraftPlannerV2.planDetailed(graph, "T", 10).plan();
        var harness = new Harness(graph);
        set(harness.search, "best", initial);
        set(harness.search, "availableStock", false);
        Method propagateStock = harness.search.getClass().getDeclaredMethod("propagateStock");
        propagateStock.setAccessible(true);
        propagateStock.invoke(harness.search);
        Method worthwhile = harness.search.getClass().getDeclaredMethod("worthwhile",
                Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Prop"));
        worthwhile.setAccessible(true);
        Method localWorthwhile = harness.search.getClass().getDeclaredMethod("localWorthwhile", int[].class);
        localWorthwhile.setAccessible(true);
        int[] all = harness.patterns();
        for (int mask = 0; mask < (1 << all.length); mask++) {
            int count = Integer.bitCount(mask);
            int[] sub = new int[count];
            for (int bit = 0, idx = 0; bit < all.length; bit++) if ((mask & (1 << bit)) != 0) sub[idx++] = all[bit];
            Object prop = harness.propagate(sub, false);
            boolean expected = (Boolean) field(prop, "targetAvailable") && (Boolean) worthwhile.invoke(harness.search, prop);
            boolean actual = (Boolean) localWorthwhile.invoke(harness.search, (Object) sub);
            assertEquals(expected, actual, "mask=" + mask);
        }
    }

    @Test
    void compactConsumerMetaRelaxationMatchesGenericAcrossAllPatternKindsAndTieBreaks() throws Exception {
        var builder = CraftGraph.<String>builder()
                .stock("raw", 1000)
                .stock("raw2", 500)
                .stock("cat", 1)
                // META_TAG + tie-break on identical cost
                .pattern(CraftPattern.tagConversion("raw", "tagRaw", "tag1"))
                .pattern(CraftPattern.tagConversion("raw", "tagRaw", "tag2"))
                // META_1IN_1OUT + tie-break
                .pattern("u1", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("u1", 1, List.of(CraftInput.of("raw", 1)))
                // META_1IN_AMT1 (yield > 1)
                .pattern("decomp", 9, List.of(CraftInput.of("u1", 1)))
                // META_MULTI_1OUT (1-in amt > 1, and multi-in out == 1)
                .pattern("comp", 1, List.of(CraftInput.of("decomp", 9)))
                .pattern("multi1", 1, List.of(CraftInput.of("u1", 1), CraftInput.of("raw2", 2)))
                .pattern("multi1", 1, List.of(CraftInput.of("decomp", 1), CraftInput.of("raw2", 1)))
                // META_ORDINARY (multi-in yield > 1, and stateful returned catalyst)
                .pattern("multi4", 4, List.of(CraftInput.of("u1", 2), CraftInput.of("raw2", 1)))
                .pattern("catOut", 1, List.of(CraftInput.of("u1", 1), CraftInput.returned("cat", 1)))
                // META_GENERAL (execCost > 1, self-use replication, 4-node gain cycle)
                .pattern(CraftPattern.weighted("weighted", 1, List.of(CraftInput.of("raw", 1)), List.of(), "w3", 3))
                .pattern("self", 1, List.of(CraftInput.of("raw", 1)))
                .pattern("self", 3, List.of(CraftInput.of("self", 1), CraftInput.of("raw", 1)))
                .pattern("A", 8, List.of(CraftInput.of("B", 3)))
                .pattern("B", 2, List.of(CraftInput.of("C", 1)))
                .pattern("C", 1, List.of(CraftInput.of("self", 1), CraftInput.of("tagA", 4)))
                .pattern(CraftPattern.tagConversion("A", "tagA", "tagA"))
                .pattern(CraftPattern.weighted("A", 1, List.of(CraftInput.of("raw", 1)), List.of(), "boot", 100))
                // Unfired pattern with missing input
                .pattern("multi1", 1, List.of(CraftInput.of("u1", 1), CraftInput.of("absent", 1)))
                .pattern("T", 1, List.of(
                        CraftInput.of("tagRaw", 1), CraftInput.of("comp", 1), CraftInput.of("multi1", 1),
                        CraftInput.of("multi4", 1), CraftInput.of("catOut", 1), CraftInput.of("weighted", 1),
                        CraftInput.of("A", 1)));
        // Pad consumer edge count above CONSUMER_META_MIN_EDGES (4,096) with mixed reachable patterns.
        for (int i = 0; i < 4_200; i++) {
            String k = "pad_" + i;
            builder.pattern(CraftPattern.tagConversion("raw", "padTag_" + i, "pt_" + i));
            builder.pattern(k, 1, List.of(CraftInput.of("padTag_" + i, 1)));
            builder.pattern("T", 1, List.of(CraftInput.of(k, 1), CraftInput.of("absent_pad", 1)));
        }
        var graph = builder.build();
        var compact = new Harness(graph);
        int[] full = compact.fullPatterns();
        Method fullTopo = compact.index.getClass().getDeclaredMethod("fullTopology");
        fullTopo.setAccessible(true);
        assertNotNull(field(fullTopo.invoke(compact.index), "consumerMeta"),
                "large non-primary index must build compact consumerMeta");

        Method stockBound = compact.search.getClass().getDeclaredMethod("stockBound",
                Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Prop"));
        stockBound.setAccessible(true);

        for (boolean available : List.of(true, false)) {
            var generic = new Harness(graph);
            set(compact.search, "availableStock", available);
            set(generic.search, "availableStock", available);
            Object compactProp = compact.propagate(full, true);
            assertNotNull(field(compactProp, "consumerMeta"));
            // Cloned array does not match topology.patterns(), forcing relaxLoopGeneric.
            Object genericProp = generic.propagate(full.clone(), true);
            assertNull(field(genericProp, "consumerMeta"));
            assertPropagationEquals(genericProp, compactProp);
            assertEquals(stockBound.invoke(generic.search, genericProp),
                    stockBound.invoke(compact.search, compactProp),
                    "stockBound available=" + available);
        }
    }

    @Test
    void cancellationInsideCompactRelaxLoopCleansQueuedFlagsForNextPass() throws Exception {
        var builder = CraftGraph.<String>builder().stock("raw", 1000);
        builder.pattern("chain_0", 1, List.of(CraftInput.of("raw", 1)));
        for (int i = 1; i < 5_000; i++) {
            builder.pattern("chain_" + i, 1, List.of(CraftInput.of("chain_" + (i - 1), 1)));
        }
        builder.pattern("T", 1, List.of(CraftInput.of("chain_4999", 1)));
        var graph = builder.build();

        var harness = new Harness(graph);
        int[] full = harness.fullPatterns();
        var canceled = new java.util.concurrent.CancellationException("cancel compact relax");
        int[] checks = {0};
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot snapshot) {}
            @Override public void checkpoint() {
                if (++checks[0] == 1) throw canceled;
            }
        };
        Object prop = harness.propagate(full, true);
        assertNotNull(field(prop, "consumerMeta"));
        Method relax = harness.search.getClass().getDeclaredMethod("relax", prop.getClass(),
                double.class, double[].class, int[].class);
        relax.setAccessible(true);
        double[] cost = new double[harness.keys.size()];
        Arrays.fill(cost, Double.POSITIVE_INFINITY);
        cost[harness.keys.indexOf("raw")] = 0.0;
        try (var ignored = PlanningCancellation.bind(context)) {
            var err = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> relax.invoke(harness.search, prop, 1.0, cost, null));
            assertSame(canceled, err.getCause());
        }
        boolean[] queued = (boolean[]) field(harness.search, "relaxationQueued");
        for (int i = 0; i < queued.length; i++) {
            assertFalse(queued[i], "stale queued flag at key " + i);
        }
        var fresh = new Harness(graph);
        assertPropagationEquals(fresh.propagate(full.clone(), true), harness.propagate(full, true));
    }

    @Test
    void smallGraphsAndPrimaryIndexSkipConsumerMetaAllocation() throws Exception {
        var smallGraph = CraftGraph.<String>builder().stock("raw", 10)
                .pattern("T", 1, List.of(CraftInput.of("raw", 1))).build();
        var smallHarness = new Harness(smallGraph);
        Method fullTopo = smallHarness.index.getClass().getDeclaredMethod("fullTopology");
        fullTopo.setAccessible(true);
        assertNull(field(fullTopo.invoke(smallHarness.index), "consumerMeta"));

        var largeBuilder = CraftGraph.<String>builder().stock("raw", 10);
        for (int i = 0; i < 4_200; i++) {
            largeBuilder.pattern("T", 1, List.of(CraftInput.of("raw", 1), CraftInput.of("m_" + i, 1)));
            largeBuilder.pattern("m_" + i, 1, List.of(CraftInput.of("raw", 1)));
        }
        var primaryCache = new FeasibleConsumptionOptimizer.IndexCache<String>(true);
        Object primaryIndex = primaryCache.get(largeBuilder.build(), "T");
        Method primaryFullTopo = primaryIndex.getClass().getDeclaredMethod("fullTopology");
        primaryFullTopo.setAccessible(true);
        assertNull(field(primaryFullTopo.invoke(primaryIndex), "consumerMeta"),
                "primaryOnly index must not allocate consumerMeta");
    }

    private static void assertPropagationEquals(Object expected, Object actual) throws Exception {
        for (String name : List.of("patterns", "consumerStart", "consumer", "order", "rank", "first", "argmin", "freeArgmin"))
            assertArrayEquals((int[]) field(expected, name), (int[]) field(actual, name), name);
        for (String name : List.of("fired", "avail", "side", "produced"))
            assertArrayEquals((boolean[]) field(expected, name), (boolean[]) field(actual, name), name);
        assertArrayEquals((double[]) field(expected, "cost"), (double[]) field(actual, "cost"));
        for (String name : List.of("firedCount", "targetAvailable", "execBound"))
            assertEquals(field(expected, name), field(actual, name), name);
    }

    private static Field member(Object value, String name) throws Exception {
        Field f = value.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object field(Object value, String name) throws Exception { return member(value, name).get(value); }
    private static void set(Object value, String name, Object field) throws Exception { member(value, name).set(value, field); }

    private static final class Harness {
        final Object search;
        final Object index;
        final List<?> keys;
        final Method propagate;

        Harness(CraftGraph<String> graph) throws Exception {
            var cache = new FeasibleConsumptionOptimizer.IndexCache<String>();
            index = cache.get(graph, "T");
            keys = (List<?>) field(index, "keys");
            var type = Class.forName(FeasibleConsumptionOptimizer.class.getName() + "$Search");
            var constructor = type.getDeclaredConstructor(CraftGraph.class, Object.class, long.class,
                    CraftPlan.class, int.class, Function.class, FeasibleConsumptionOptimizer.IndexCache.class,
                    IntPredicate.class, FeasibleOptimizationBudget.class);
            constructor.setAccessible(true);
            search = constructor.newInstance(graph, "T", 100L, null, 32,
                    (Function<CraftGraph<String>, CraftPlan<String>>) ignored -> null, cache,
                    (IntPredicate) work -> true, null); // This harness calls only propagation, not a timed search.
            set(search, "index", index);
            long[] limits = new long[keys.size()];
            var limited = new java.util.ArrayList<Integer>();
            for (int k = 0; k < keys.size(); k++) {
                limits[k] = graph.stock((String) keys.get(k));
                if (limits[k] > 0) limited.add(k);
            }
            set(search, "limits", limits);
            set(search, "limited", limited.stream().mapToInt(Integer::intValue).toArray());
            propagate = type.getDeclaredMethod("propagate", int[].class, boolean.class,
                    type.getDeclaredField("global").getType());
            propagate.setAccessible(true);
        }

        Object propagate(int[] patterns, boolean choices) throws Exception {
            return propagate.invoke(search, patterns, choices, null);
        }
        int[] fullPatterns() throws Exception {
            Method full = index.getClass().getDeclaredMethod("fullTopology");
            full.setAccessible(true);
            return (int[]) field(full.invoke(index), "patterns");
        }
        int[] patterns() throws Exception { return java.util.stream.IntStream.range(0, ((List<?>) field(index, "patterns")).size()).toArray(); }
        Object output(int p) { try { return keys.get(((int[]) field(index, "out"))[p]); } catch (Exception e) { throw new AssertionError(e); } }
    }
}
