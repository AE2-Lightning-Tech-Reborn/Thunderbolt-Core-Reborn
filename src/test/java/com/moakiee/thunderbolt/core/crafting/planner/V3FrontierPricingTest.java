package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class V3FrontierPricingTest {
    @Test
    void aTruncatedReplayChargesTheSameSliceInEitherOrder() {
        var small = new CraftPattern<>("A", 1, List.of(of("raw", 1)), null);
        var large = new CraftPattern<>("X", 1, List.of(of("A", 1), of("wire", 1), of("fuel", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(small).pattern(large)
                .stock("raw", 1).stock("wire", 1).stock("fuel", 1).build();
        for (var order : List.of(List.of(small, large), List.of(large, small))) {
            var firings = new java.util.LinkedHashMap<CraftPattern<String>, Long>();
            for (var pattern : order) firings.put(pattern, 1L);
            var shared = new CraftPlannerV3.Budget(11);
            var slice = shared.slice(5);
            assertNull(V3SupplyPrices.replay(graph, firings, "X", 1, slice));
            assertTrue(slice.refused);
            assertEquals(5, slice.used);
            assertFalse(shared.refused);
            assertEquals(6, shared.remaining());
            assertNotNull(V3SupplyPrices.replay(graph, firings, "X", 1, shared));
            assertEquals(0, shared.remaining());
        }
    }

    @Test
    void indexedOffersMatchLinearMinimumAfterDecreasesTiesAndAbandonedPasses() {
        var random = new Random(20261223);
        int n = 97;
        var dist = new double[n];
        var via = new int[n];
        var queue = new V3PriceQueue(dist, via);
        for (int pass = 0; pass < 50; pass++) {
            queue.reset();
            var expected = new double[n];
            var source = new int[n];
            var settled = new boolean[n];
            java.util.Arrays.fill(expected, Double.POSITIVE_INFINITY);
            for (int step = 0; step < n - pass; step++) {
                for (int i = 0; i < 20; i++) {
                    int key = random.nextInt(n);
                    if (settled[key]) continue;
                    double price = random.nextInt(8);
                    int route = random.nextInt();
                    if (price < expected[key]) {
                        expected[key] = price;
                        source[key] = route;
                    }
                    queue.offer(key, route, price);
                }
                int first = -1;
                for (int i = 0; i < n; i++) {
                    if (!settled[i] && Double.isFinite(expected[i])
                            && (first < 0 || expected[i] < expected[first])) first = i;
                }
                assertEquals(first == -1, queue.isEmpty());
                if (first == -1) break;
                assertEquals(first, queue.remove());
                assertEquals(expected[first], dist[first]);
                assertEquals(source[first], via[first]);
                settled[first] = true;
            }
        }
    }

    @Test
    void aStalledQuoteYieldsOnlyWhenACompleteRetryWouldNotFit() {
        var scarce = new CraftPattern<>("X", 1, List.of(of("ore", 2)), "overdraft");
        var paid = CraftPattern.weighted("X", 1, List.of(of("cash", 1)), List.of(), "paid", 100);
        var graph = CraftGraph.<String>builder().stock("ore", 1).stock("cash", 1)
                .pattern(scarce).pattern(paid).build();
        var model = model(graph, List.of("X", "ore", "cash"), List.of(scarce, paid));
        var tight = new V3FrontierPricing.Progress(64, 1);
        var budget = new CraftPlannerV3.Budget(128);
        tight.beforePricing(16, budget.remaining());
        assertNull(new V3FrontierPricing<>(model, 1).improve(graph, "X", null, true, budget, tight));
        assertTrue(tight.stalled());
        assertFalse(budget.refused);
        var ample = new V3FrontierPricing.Progress(64, 1);
        ample.beforePricing(16, 144);
        var plan = new V3FrontierPricing<>(model, 1).improve(graph, "X", null, true,
                new CraftPlannerV3.Budget(144), ample);
        assertFalse(ample.stalled());
        assertNotNull(plan);
        assertEquals(Map.of(paid, 1L), plan.firings());
    }

    @Test
    void reducingTheDeficitKeepsPricingAliveEvenIfALaterBillRepeats() {
        var first = new CraftPattern<>("X", 1, List.of(of("ore", 3)), "first");
        var second = CraftPattern.weighted("X", 1, List.of(of("dust", 2)), List.of(), "second", 10);
        var paid = CraftPattern.weighted("X", 1, List.of(of("cash", 1)), List.of(), "paid", 100);
        var graph = CraftGraph.<String>builder().stock("ore", 1).stock("dust", 1).stock("cash", 1)
                .pattern(first).pattern(second).pattern(paid).build();
        var model = model(graph, List.of("X", "ore", "dust", "cash"), List.of(first, second, paid));
        var progress = new V3FrontierPricing.Progress(64, 1);
        progress.beforePricing(16, 128);
        var plan = new V3FrontierPricing<>(model, 1).improve(graph, "X", null, true,
                new CraftPlannerV3.Budget(128), progress);
        assertNotNull(plan);
        assertFalse(progress.stalled());
        assertEquals(Map.of(paid, 1L), plan.firings());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "X", 1));
    }

    @Test
    void aChangedLeafReopensItsConsumersAndPreservesTheOtherBranch() {
        // X, A, B, ore, spare, flux, frame. The cheapest individual quotes
        // both use ore. Once combined, only A can keep its first quote.
        var x = new CraftPattern<>("X", 1, List.of(of("A", 1), of("B", 1), of("frame", 1)), "X");
        var a = new CraftPattern<>("A", 1, List.of(of("ore", 1)), "A");
        var b = new CraftPattern<>("B", 1, List.of(of("ore", 1)), "B");
        var c = new CraftPattern<>("B", 1, List.of(of("spare", 1), of("flux", 1)), "alternative");
        for (boolean crowded : List.of(false, true)) {
            var fallback = new CraftPattern<>("A", 1, List.of(of("flux", 100)), "too costly");
            var recipes = new ArrayList<>(List.of(x, a, b, c, fallback));
            var builder = CraftGraph.<String>builder().stock("ore", 1).stock("spare", 1)
                    .stock("flux", 1).stock("frame", 1);
            // More consumers than reusable edges trigger a full reprice.
            if (crowded) recipes.add(new CraftPattern<>("A", 1, List.of(of("ore", 3)), "extra"));
            recipes.forEach(builder::pattern);
            var graph = builder.build();
            var keys = List.of("X", "A", "B", "ore", "spare", "flux", "frame");
            var model = model(graph, keys, recipes);
            var tooSmall = new CraftPlannerV3.Budget(1);
            assertNull(new V3FrontierPricing<>(model, 1).improve(graph, "X", null, true, tooSmall));
            assertTrue(tooSmall.used <= 1);
            var budget = new CraftPlannerV3.Budget(256);
            var plan = new V3FrontierPricing<>(model, 1).improve(graph, "X", null, true, budget);
            assertNotNull(plan);
            assertEquals(Map.of(a, 1L, c, 1L, x, 1L), plan.firings());
            assertEquals(Map.of("ore", 1L, "frame", 1L, "spare", 1L, "flux", 1L), plan.usedStock());
            assertFalse(budget.refused);
        }
    }

    private static V3FrontierPricing.Graph<String> model(CraftGraph<String> graph, List<String> keys,
            List<CraftPattern<String>> recipes) {
        int[] starts = new int[recipes.size() + 1];
        int[] head = new int[keys.size() + 1];
        var inputs = new ArrayList<CraftInput<String>>();
        var consumers = new ArrayList<Integer>();
        for (int i = 0; i < recipes.size(); i++) {
            inputs.addAll(recipes.get(i).inputs());
            starts[i + 1] = inputs.size();
        }
        for (int k = 0; k < keys.size(); k++) {
            for (int p = 0; p < recipes.size(); p++)
                for (var item : recipes.get(p).inputs())
                    if (item.key().equals(keys.get(k))) consumers.add(p);
            head[k + 1] = consumers.size();
        }
        return new V3FrontierPricing.Graph<>(0, keys.stream().mapToLong(graph::ordinaryStock).toArray(),
                recipes, recipes.stream().mapToInt(p -> keys.indexOf(p.output())).toArray(), starts,
                inputs.stream().mapToInt(in -> keys.indexOf(in.key())).toArray(),
                inputs.stream().mapToLong(CraftInput::amount).toArray(), head,
                consumers.stream().mapToInt(Integer::intValue).toArray());
    }
}
