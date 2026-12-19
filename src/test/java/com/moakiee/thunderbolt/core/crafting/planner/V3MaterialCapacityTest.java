package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

class V3MaterialCapacityTest {
    @Test
    void aLongIntermediateChainBoundsAMillionBatchChoice() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part0", 1)))
                .pattern("X", 1, List.of(of("buffer", 1)))
                .stock("ore", 1).stock("buffer", 999_999);
        for (int i = 0; i < 32; i++)
            builder.pattern("part" + i, 1, List.of(of(i == 31 ? "ore" : "part" + (i + 1), 1)));
        var graph = builder.build();
        var search = V3MaterialSearch.compile(graph, "X");
        assertNotNull(search);
        var budget = new CraftPlannerV3.Budget(1_024);
        var result = search.solve(1_000_000, budget);
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 1_000_000));
        assertTrue(budget.used < 256, "consumed " + budget.used);
    }

    @Test
    void duplicateIntermediateSlotsAndExistingDeficitsAreCountedTogether() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1), of("A", 2)))
                .pattern("A", 2, List.of(of("ore", 1))).build();
        var index = PrimaryInputIndex.build(graph, "X");
        var patterns = patterns(graph, index);
        var bounds = V3MaterialCapacity.compile(index, patterns, V3MaterialSearch.topologicalOrder(index));
        assertNotNull(bounds);
        var balance = new long[index.keys.size()];
        balance[index.keyId("A")] = -1;
        balance[index.keyId("ore")] = 4;
        var supply = new long[balance.length];
        bounds.update(balance, supply);
        assertEquals(7, supply[index.keyId("A")]);
        assertEquals(2, bounds.limit(0, supply, 100));
    }

    @Test
    void alternativesReceiveIndependentCopiesOfSharedInventory() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of(of("ore", 1)))
                .pattern("A", 2, List.of(of("ore", 1))).build();
        var index = PrimaryInputIndex.build(graph, "X");
        var bounds = V3MaterialCapacity.compile(index, patterns(graph, index),
                V3MaterialSearch.topologicalOrder(index));
        var balance = new long[index.keys.size()];
        balance[index.keyId("ore")] = 3;
        var supply = new long[balance.length];
        bounds.update(balance, supply);
        assertEquals(9, supply[index.keyId("A")]);
    }

    @Test
    void aFreeSourceAndSaturationKeepTheUpperBoundUnbounded() {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 1, List.of()).build();
        var index = PrimaryInputIndex.build(graph, "X");
        var bounds = V3MaterialCapacity.compile(index, patterns(graph, index),
                V3MaterialSearch.topologicalOrder(index));
        var balance = new long[index.keys.size()];
        balance[index.keyId("A")] = -Sat.SAT + 1;
        var supply = new long[balance.length];
        bounds.update(balance, supply);
        assertEquals(Sat.SAT, supply[index.keyId("A")]);
        assertEquals(10_000, bounds.limit(0, supply, 10_000));
    }

    @Test
    void neverCutsOutAnIntegerResidualBalanceOnGeneratedDags() {
        var random = new Random(20261218);
        for (int sample = 0; sample < 1_024; sample++) {
            var builder = CraftGraph.<Integer>builder();
            var routes = new ArrayList<CraftPattern<Integer>>();
            int keys = 4 + random.nextInt(8);
            var anchor = new ArrayList<CraftInput<Integer>>();
            for (int k = 1; k < keys; k++) anchor.add(of(k, 1));
            routes.add(new CraftPattern<>(0, 1, anchor, null));
            for (int key = 1; key < keys - 1; key++) {
                for (int p = 1 + random.nextInt(3); p > 0; p--) {
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    for (int s = random.nextInt(4); s > 0; s--)
                        inputs.add(of(key + 1 + random.nextInt(keys - key - 1), 1 + random.nextInt(4)));
                    routes.add(new CraftPattern<>(key, 1 + random.nextInt(4), inputs, null));
                }
            }
            routes.forEach(builder::pattern);
            var graph = builder.build();
            var index = PrimaryInputIndex.build(graph, 0);
            var patterns = patterns(graph, index);
            var bounds = V3MaterialCapacity.compile(index, patterns, V3MaterialSearch.topologicalOrder(index));
            assertNotNull(bounds);
            var balance = new long[keys];
            var times = new long[patterns.size()];
            for (int p = 0; p < patterns.size(); p++) {
                var route = patterns.get(p);
                times[p] = random.nextInt(8);
                balance[index.keyId(route.output())] -= times[p] * route.outputAmount();
                for (var input : route.inputs()) balance[index.keyId(input.key())] += times[p] * input.amount();
            }
            for (int k = 0; k < keys; k++) balance[k] += random.nextInt(4);
            var supply = new long[keys];
            bounds.update(balance, supply);
            for (int p = 0; p < patterns.size(); p++)
                assertTrue(bounds.limit(p, supply, Long.MAX_VALUE) >= times[p], "sample " + sample + " route " + p);
        }
    }

    private static <K> List<CraftPattern<K>> patterns(CraftGraph<K> graph, PrimaryInputIndex<K> index) {
        var result = new ArrayList<CraftPattern<K>>();
        for (K key : index.keys) result.addAll(graph.patternsFor(key));
        return result;
    }
}
