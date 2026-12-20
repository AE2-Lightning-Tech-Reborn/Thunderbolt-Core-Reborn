package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class V3MaterialExecutionOracleTest {
    @Test
    void intermediateBoundsAgreeWithIndependentPhysicalExecutionAcrossQuanta() {
        var random = new Random(0xCA9AC1720261218L);
        int feasible = 0, impossible = 0, intermediateWitnesses = 0;
        for (int sample = 0; sample < 256; sample++) {
            var routes = new ArrayList<Route>();
            routes.add(new Route(0, 1, new int[]{0, 1, 1, 0, 0}, 1));
            for (int key = 0; key < 3; key++) {
                for (int count = 1 + random.nextInt(2); count > 0; count--) {
                    var inputs = new int[5];
                    for (int slot = 1 + random.nextInt(3); slot > 0; slot--)
                        inputs[key + 1 + random.nextInt(4 - key)] += 1 + random.nextInt(2);
                    routes.add(new Route(key, 1 + random.nextInt(3), inputs, 1 + random.nextInt(4)));
                }
            }
            int[] stock = {0, random.nextInt(4), random.nextInt(4), 2 + random.nextInt(5), 2 + random.nextInt(5)};
            var builder = CraftGraph.<Integer>builder();
            for (int key = 0; key < stock.length; key++) builder.stock(key, stock[key]);
            for (var route : routes) {
                var inputs = new ArrayList<CraftInput<Integer>>();
                // Keep duplicate slots in the planner input. The independent executor
                // uses each key's total consumption when checking a physical batch.
                for (int key = 0; key < route.inputs.length; key++)
                    for (int count = 0; count < route.inputs[key]; count++) inputs.add(of(key, 1));
                builder.pattern(CraftPattern.weighted(route.output, route.amount, inputs, List.of(),
                        route, route.cost));
            }
            var graph = builder.build();
            var minimum = physicalMinimums(routes, stock, 8);
            for (int amount = 1; amount < minimum.length; amount++) {
                if (minimum[amount] == Integer.MAX_VALUE) impossible++;
                else feasible++;
            }
            for (int quantum : new int[]{0, 1, 7, 64, 1_024}) {
                try (var adaptive = property("adaptiveScheduling", Boolean.toString(quantum != 0));
                        var material = property("dictionaryPass", "MATERIAL");
                        var slice = property("searchQuantum", Integer.toString(Math.max(1, quantum)))) {
                    var search = V3MaterialSearch.compile(graph, 0);
                    assertNotNull(search);
                    for (int amount = 1; amount < minimum.length; amount++) {
                        var budget = new CraftPlannerV3.Budget(131_072);
                        var result = search.solve(amount, budget);
                        String context = "sample=" + sample + ", quantum=" + quantum + ", amount=" + amount;
                        if (minimum[amount] == Integer.MAX_VALUE) {
                            assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status(), context);
                        } else {
                            assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status(), context);
                            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), 0, amount), context);
                            if (quantum != 0)
                                assertEquals(BigInteger.valueOf(minimum[amount]),
                                        result.plan().executionCount(), context);
                            if (quantum == 0 && result.plan().firings().keySet().stream()
                                    .anyMatch(pattern -> pattern.output() > 0)) intermediateWitnesses++;
                        }
                        assertTrue(budget.used <= 131_072, context);
                    }
                }
            }
        }
        assertTrue(feasible >= 256, "feasible requests=" + feasible);
        assertTrue(impossible >= 256, "impossible requests=" + impossible);
        assertTrue(intermediateWitnesses >= 128, "manufactured witnesses=" + intermediateWitnesses);
    }

    @Test
    void tinyBudgetSlicesResumeWithLiveIntermediateBalances() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("part0", 1)))
                .pattern("X", 1, List.of(of("buffer", 1)))
                .stock("ore", 1).stock("buffer", 999_999);
        for (int i = 0; i < 32; i++)
            builder.pattern("part" + i, 1, List.of(of(i == 31 ? "ore" : "part" + (i + 1), 1)));
        var graph = builder.build();
        try (var adaptive = property("adaptiveScheduling", "true");
                var material = property("dictionaryPass", "MATERIAL")) {
            for (int quantum : new int[]{1, 7, 64, 1_024}) {
                try (var slice = property("searchQuantum", Integer.toString(quantum))) {
                    var search = V3MaterialSearch.compile(graph, "X");
                    var shared = new CraftPlannerV2.SharedCounterBudget(8_192);
                    V3MaterialSearch.Outcome<String> result = null;
                    for (int limit : new int[]{1, 8, 64, 1_024, 8_192}) {
                        var budget = new CraftPlannerV3.Budget(shared, Math.min(limit, shared.remaining));
                        result = search.solve(1_000_000, budget);
                        assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
                        assertTrue(budget.used <= limit);
                        if (result.plan() != null)
                            assertNotNull(CraftPlannerV3.replay(graph, result.plan().firings(), "X", 1_000_000));
                    }
                    assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status(), "quantum=" + quantum);
                    var complete = new CraftPlannerV3.Budget(shared, shared.remaining);
                    assertNotNull(search.solve(1_000_000, complete).plan());
                    assertEquals(0, complete.used);
                }
            }
        }
    }

    // Dijkstra over actual inventories uses no planner index, bounds, rollback or
    // replay. The target is never an input, so reaching the largest goal ends a path.
    private static int[] physicalMinimums(List<Route> routes, int[] initial, int goal) {
        var best = new int[goal + 1];
        Arrays.fill(best, Integer.MAX_VALUE);
        var distances = new HashMap<Long, Integer>();
        var queue = new PriorityQueue<State>(Comparator.comparingInt(State::cost));
        long start = pack(initial);
        distances.put(start, 0);
        queue.add(new State(start, 0));
        while (!queue.isEmpty()) {
            var state = queue.remove();
            if (state.cost != distances.get(state.stock)) continue;
            var stock = unpack(state.stock);
            for (int amount = 0; amount <= stock[0]; amount++)
                best[amount] = Math.min(best[amount], state.cost);
            if (best[goal] != Integer.MAX_VALUE) break;
            for (var route : routes) {
                boolean possible = true;
                for (int key = 0; key < stock.length; key++)
                    if (stock[key] < route.inputs[key]) { possible = false; break; }
                if (!possible) continue;
                var next = stock.clone();
                for (int key = 0; key < next.length; key++) next[key] -= route.inputs[key];
                next[route.output] += route.amount;
                next[0] = Math.min(goal, next[0]);
                long packed = pack(next);
                int cost = state.cost + route.cost;
                if (cost < distances.getOrDefault(packed, Integer.MAX_VALUE)) {
                    distances.put(packed, cost);
                    queue.add(new State(packed, cost));
                }
            }
        }
        return best;
    }

    private static long pack(int[] stock) {
        long result = 0;
        for (int key = 0; key < stock.length; key++) {
            assertTrue(stock[key] >= 0 && stock[key] < 256);
            result |= (long) stock[key] << (8 * key);
        }
        return result;
    }

    private static int[] unpack(long stock) {
        var result = new int[5];
        for (int key = 0; key < result.length; key++) result[key] = (int) (stock >>> (8 * key)) & 255;
        return result;
    }

    private record Route(int output, int amount, int[] inputs, int cost) {}
    private record State(long stock, int cost) {}

    private static PlanningCancellation.Scope property(String name, String value) {
        String key = "thunderbolt.plannerV3." + name, previous = System.getProperty(key);
        System.setProperty(key, value);
        return () -> { if (previous == null) System.clearProperty(key); else System.setProperty(key, previous); };
    }
}
