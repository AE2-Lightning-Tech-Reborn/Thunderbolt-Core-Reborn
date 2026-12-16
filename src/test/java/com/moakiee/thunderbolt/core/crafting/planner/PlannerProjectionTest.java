package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PlannerProjectionTest {
    @Test
    void policyOrderCountsEachDependencyOncePerParentAndKeepsTheFirstSlotOrder() {
        var routes = new LinkedHashMap<String, List<CraftPattern<String>>>();
        var a = CraftInput.of("a", 1);
        var b = CraftInput.of("b", 1);
        var c = CraftInput.of("c", 1);
        routes.put("root", List.of(
                new CraftPattern<>("root", 1, List.of(b, a, b), null),
                new CraftPattern<>("root", 2, List.of(c, a), null)));
        routes.put("other", List.of(new CraftPattern<>("other", 1, List.of(c, c), null)));
        routes.put("a", List.of());
        routes.put("b", List.of());
        routes.put("c", List.of());
        assertEquals(List.of("root", "other", "b", "a", "c"), FeasibleConsumptionOptimizer.dagOrder(routes));
        routes.put("c", List.of(new CraftPattern<>("c", 1, List.of(CraftInput.of("root", 1)), null)));
        assertTrue(FeasibleConsumptionOptimizer.dagOrder(routes).isEmpty());
    }

    @Test
    void subsetUsesLocalPositionsAndNeverOverwritesWholeGraphConsumers() {
        var first = new CraftPattern<>("X", 1, List.of(CraftInput.of("a", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(first).pattern(first)
                .pattern("X", 1, List.of(CraftInput.of("b", 1)))
                .pattern("X", 1, List.of(CraftInput.of("a", 1), CraftInput.of("b", 1))).build();
        var index = ConsumptionIndex.build(graph, "X");
        assertEquals(1, index.choiceCount);
        var full = index.fullTopology();
        assertArrayEquals(new int[]{0, 2, 1, 2}, full.consumer());
        var subset = index.topologyFor(new int[]{2, 0});
        assertArrayEquals(new int[]{0, 1, 0}, subset.consumer());
        assertFalse(index.isFull(subset));
        assertSame(full, index.topologyFor(full.patterns()));
        assertArrayEquals(new int[]{0, 2, 1, 2}, full.consumer());
    }

    @Test
    @SuppressWarnings("unchecked")
    void denseAndSparseScoresAgreeForFiniteToolsAndSelfSeedsAcrossRebinds() {
        var seed = new CraftPattern<>("T", 1, List.of(CraftInput.of("raw", 2)), null);
        var reuse = new CraftPattern<>("T", 3, List.of(
                CraftInput.returned("T", 1), CraftInput.finiteUse("tool", 1, 4)), null);
        var graph = CraftGraph.<String>builder().pattern(seed).pattern(reuse).stock("tool", 2).build();
        var keys = List.of("T", "tool", "raw");
        var patterns = Map.of("T", List.of(seed, reuse));
        var sparse = new RouteCapacity<>(graph, keys, patterns, null, null, false, null, Map.of());
        var rows = (List<CraftPattern<String>>[]) new List<?>[]{patterns.get("T"), List.of(), List.of()};
        var dense = new RouteCapacity<>(graph, keys, patterns, keys.toArray(),
                Map.of("T", 0, "tool", 1, "raw", 2), false, rows, Map.of());
        var stocked = graph.withAdditionalStock(Map.of("raw", 2L));
        for (var scores : List.of(sparse, dense)) {
            assertEquals(0L, scores.score(reuse, null));
            var rebound = scores.rebind(stocked, keys);
            assertEquals(24L, rebound.score(reuse, null));
            assertEquals(24L, rebound.capacity.get("T"));
            assertEquals(0L, scores.capacity.get("T"));
            assertThrows(UnsupportedOperationException.class, () -> rebound.capacity.put("raw", 0L));
        }
    }

    @Test
    void weightedCostsStayExactAcrossRepeatedComparisonsBeyondLongRange() {
        var inputs = List.of(CraftInput.of("raw", 1));
        var oldRoute = CraftPattern.weighted("T", 1, inputs, List.of(), null, 8);
        var newRoute = CraftPattern.weighted("T", 1, inputs, List.of(), null, 7);
        long quantity = Sat.SAT - 1;
        var stock = Map.of("raw", quantity);
        var oldPlan = new CraftPlan<>(true, true, Map.of(oldRoute, quantity), stock,
                Map.of(), Map.of(), Map.of(), 0, false);
        var candidate = new CraftPlan<>(true, true, Map.of(newRoute, quantity), stock,
                Map.of(), Map.of(), Map.of(), 0, false);
        var comparison = new PlanImprovement<>(oldPlan);
        assertNull(comparison.improvedCost(oldPlan));
        assertEquals(BigInteger.valueOf(quantity).multiply(BigInteger.valueOf(7)), comparison.improvedCost(candidate));
        assertNull(comparison.improvedCost(oldPlan));
        assertFalse(FeasibleConsumptionOptimizer.improves(candidate, oldPlan));
    }
}
