package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3StockPruningTest {
    private static <K> V3StockPruning.Projection<K> prune(CraftGraph<K> graph, K target) {
        return V3StockPruning.compile(graph, target, PrimaryInputIndex.build(graph, target),
                new CraftPlannerV3.Budget(65_536));
    }

    @Test
    void removesAnUnseededCycleAndPreservesTheOriginalPatternAndStock() {
        var live = new CraftPattern<>("X", 1, List.of(of("ore", 1)), "live");
        var graph = CraftGraph.<String>builder().pattern(live)
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("B", 1)))
                .pattern("B", 1, List.of(of("A", 1))).stock("ore", 7).build();
        var p = prune(graph, "X");
        assertNotNull(p);
        assertSame(live, p.graph().patternsFor("X").getFirst());
        assertEquals(7, p.graph().ordinaryStock("ore"));
        assertEquals(2, graph.patternsFor("X").size());
        assertEquals(1, p.retainedPatterns());
        assertFalse(p.targetUnreachable());
        assertNotNull(p.scan().deterministicOrdinaryDag());
    }

    @Test
    void aggregatesDuplicateInputSlotsBeforeTestingTheFirstBatch() {
        for (int stock : new int[]{1, 2}) {
            var graph = CraftGraph.<String>builder().stock("seed", stock)
                    .pattern("X", 1, List.of(of("A", 1)))
                    .pattern("X", 1, List.of(of("dead", 1)))
                    .pattern("A", 1, List.of(of("seed", 1), of("seed", 1))).build();
            var p = prune(graph, "X");
            assertNotNull(p);
            assertEquals(stock == 1, p.targetUnreachable());
            assertEquals(stock == 1 ? 0 : 1, p.graph().patternsFor("A").size());
        }
    }

    @Test
    void doesNotSpendSharedStockWhilePropagatingTagSupport() {
        var graph = CraftGraph.<String>builder().stock("member", 1)
                .pattern("X", 1, List.of(of("a", 1), of("b", 1)))
                .pattern("X", 1, List.of(of("dead", 1)))
                .pattern(CraftPattern.tagConversion("member", "a", "a"))
                .pattern(CraftPattern.tagConversion("member", "b", "b")).build();
        var p = prune(graph, "X");
        assertNotNull(p);
        assertFalse(p.targetUnreachable());
        assertEquals(3, p.retainedPatterns());
        assertFalse(CraftPlannerV3.plan(graph, "X", 1).feasible());
    }

    @Test
    void aByproductCanStartAnOtherwiseUnseededRoute() {
        var graph = CraftGraph.<String>builder().stock("ore", 1)
                .pattern("X", 1, List.of(of("A", 1), of("B", 1)))
                .pattern("X", 1, List.of(of("dead", 1)))
                .pattern("A", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("B", 1)))
                .pattern("B", 1, List.of(of("B", 1))).build();
        var p = prune(graph, "X");
        assertNotNull(p);
        assertFalse(p.targetUnreachable());
        assertEquals(1, p.graph().patternsFor("B").size());
        assertTrue(CraftPlannerV3.plan(graph, "X", 1).feasible());
    }

    @Test
    void zeroInputProductionStartsWithoutInventory() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 5)))
                .pattern("X", 1, List.of(of("dead", 1)))
                .pattern("A", 1, List.of()).build();
        var p = prune(graph, "X");
        assertNotNull(p);
        assertFalse(p.targetUnreachable());
        assertEquals(2, p.retainedPatterns());
    }

    @Test
    void hostPrivateInventoryRemainsInvisibleToOrdinaryInputs() {
        Object scope = new Object();
        var graph = CraftGraph.<String>builder().reusableStock(scope, "ore", 100)
                .pattern("X", 1, List.of(of("ore", 1))).build();
        var p = prune(graph, "X");
        assertNotNull(p);
        assertTrue(p.targetUnreachable());
        assertEquals(100, p.graph().reusableStock(scope, "ore"));
        assertEquals(0, p.graph().ordinaryStock("ore"));
    }

    @Test
    void declinesUnsupportedSemanticsAndOversizedInputAmounts() {
        for (var input : List.of(CraftInput.returned("ore", 1), of("ore", Sat.SAT))) {
            var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(input)).build();
            assertNull(prune(graph, "X"));
        }
        var seed = CraftGraph.<String>builder().pattern("X", 1, List.of(of("ore", 1)))
                .stock("ore", 1).selfSeedStock("ore", 1).build();
        assertNull(prune(seed, "X"));
        var slots = new CraftPattern<>("X", BigInteger.ONE, List.of(of("ore", 1)), List.of(), null,
                List.of(List.of(of("ore", 1))));
        assertNull(prune(CraftGraph.<String>builder().pattern(slots).build(), "X"));
    }

    @Test
    void respectsBudgetAndCooperativeCancellation() {
        var graph = CraftGraph.<String>builder().pattern("X", 1, List.of(of("ore", 1))).build();
        var budget = new CraftPlannerV3.Budget(1);
        assertNull(V3StockPruning.compile(graph, "X", PrimaryInputIndex.build(graph, "X"), budget));
        assertTrue(budget.used <= 1);
        assertTrue(budget.refused);
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> prune(graph, "X"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void neverRemovesARecipeSeenInAnIndependentExecutionSearch() {
        var random = new Random(20261218);
        for (int sample = 0; sample < 128; sample++) {
            var builder = CraftGraph.<Integer>builder();
            var patterns = new ArrayList<CraftPattern<Integer>>();
            long[] initial = new long[4];
            for (int key = 0; key < initial.length; key++) builder.stock(key, initial[key] = random.nextInt(3));
            // Include every key in the primary closure, even if this anchor cannot fire.
            builder.pattern(0, 1, List.of(of(1, 4), of(2, 4), of(3, 4)));
            for (int i = 0; i < 6; i++) {
                var inputs = new ArrayList<CraftInput<Integer>>();
                for (int s = random.nextInt(3); s > 0; s--)
                    inputs.add(of(random.nextInt(4), 1 + random.nextInt(2)));
                var sides = random.nextBoolean() ? List.of(CraftOutput.of(random.nextInt(4), 1))
                        : List.<CraftOutput<Integer>>of();
                var p = new CraftPattern<>(random.nextInt(4), 1 + random.nextInt(2), inputs, sides, null);
                patterns.add(p);
                builder.pattern(p);
            }
            var graph = builder.build();
            var projection = prune(graph, 0);
            if (projection == null) continue;
            var queue = new ArrayDeque<long[]>();
            var seen = new HashSet<String>();
            queue.add(initial);
            seen.add(Arrays.toString(initial));
            for (int depth = 0; depth < 6 && !queue.isEmpty(); depth++) {
                int states = queue.size();
                while (states-- > 0) {
                    var stock = queue.removeFirst();
                    for (var p : patterns) {
                        long[] next = stock.clone();
                        for (var input : p.inputs()) next[input.key()] -= input.amount();
                        if (Arrays.stream(next).anyMatch(x -> x < 0)) continue;
                        assertTrue(projection.graph().patternsFor(p.output()).contains(p), "sample " + sample);
                        next[p.output()] += p.outputAmount();
                        for (var side : p.byproducts()) next[side.key()] += side.amount();
                        if (seen.add(Arrays.toString(next))) queue.addLast(next);
                    }
                }
            }
        }
    }
}
