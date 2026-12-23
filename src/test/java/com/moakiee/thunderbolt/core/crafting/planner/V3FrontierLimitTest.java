package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

class V3FrontierLimitTest {
    private static long dispatch(CraftGraph<String> graph) {
        return V3FrontierLimit.dispatchUpper(graph, "X", 1_000, new CraftPlannerV3.Budget(128));
    }

    @Test
    void forcingWholeLotsFirstAllowsWithdrawingLessThanAllStock() {
        var builder = CraftGraph.<String>builder().stock("R", 10).stock("X", 1)
                .pattern("X", 1, List.of(of("R", 4)))
                .pattern("R", 4, List.of(of("X", 1)))
                .pattern("R", 8, List.of(of("R", 1), of("fuel", 3)));
        var graph = builder.build();
        // Drawing seven R leaves three seeds worth two lots each.
        // Drawing ten R leaves only two. Unpacking a lot makes no gain.
        assertEquals(8, dispatch(graph));
        assertEquals(1_000, V3FrontierLimit.dispatchUpper(graph, "X", 1_000, new CraftPlannerV3.Budget(1)));
        assertEquals(1_000, dispatch(graph.withSinglePatternOverride("X", graph.patternsFor("X"), true, false, false)));
        assertEquals(1_000, dispatch(builder.pattern("other", 1, List.of(of("ore", 1)),
                List.of(CraftOutput.of("R", 1))).build()));
    }

    @Test
    void arbitraryDispatchBoundNeverExcludesAnExhaustivelySafeVector() {
        int checked = 0;
        for (int lot = 2; lot <= 4; lot++) for (int made = 1; made <= 2; made++)
            for (int seed = 1; seed <= lot; seed++) for (int refill = 1; refill <= 2 * lot; refill++)
                for (int stock = 0; stock <= 2 * lot; stock++) {
                    var graph = CraftGraph.<String>builder().stock("R", stock)
                            .pattern("X", made, List.of(of("R", lot)))
                            .pattern("R", lot, List.of(of("X", made)))
                            .pattern("R", refill, List.of(of("R", seed))).build();
                    long bound = dispatch(graph);
                    if (bound == 1_000) continue;
                    for (int packed = 1; packed <= 5; packed++) for (int reverse = 0; reverse <= 1; reverse++)
                        for (int grow = 0; grow <= 3; grow++) {
                            if ((packed - reverse) * made <= bound) continue;
                            checked++;
                            for (int draw = 0; draw <= stock; draw++)
                                assertFalse(allOrders(draw, 0, packed, reverse, grow, lot, seed, refill));
                        }
                }
        assertTrue(checked > 1_000);
    }

    // Count target inventory in whole lots. Every enabled next firing
    // must admit completion, including firings that undo prior packing.
    private static boolean allOrders(int input, int output, int pack, int undo, int grow,
            int lot, int seed, int refill) {
        if (pack + undo + grow == 0) return true;
        boolean enabled = false;
        if (pack > 0 && input >= lot) {
            enabled = true;
            if (!allOrders(input - lot, output + 1, pack - 1, undo, grow, lot, seed, refill)) return false;
        }
        if (undo > 0 && output > 0) {
            enabled = true;
            if (!allOrders(input + lot, output - 1, pack, undo - 1, grow, lot, seed, refill)) return false;
        }
        if (grow > 0 && input >= seed) {
            enabled = true;
            if (!allOrders(input - seed + refill, output, pack, undo, grow - 1, lot, seed, refill)) return false;
        }
        return enabled;
    }

    @Test
    void roundsTheAchievableIncreaseOnlyForASingleProducer() {
        var builder = CraftGraph.<String>builder().stock("R", 10)
                .pattern("X", 3, List.of(of("R", 3)));
        var graph = builder.build();
        assertEquals(9, V3FrontierLimit.upper(graph, "X", 100, new CraftPlannerV3.Budget(256)));
        assertEquals(8, V3FrontierLimit.upper(graph, "X", 8, new CraftPlannerV3.Budget(256)));
        var stocked = builder.stock("X", 2).build();
        assertEquals(11, V3FrontierLimit.upper(stocked, "X", 100, new CraftPlannerV3.Budget(256)));
        var mixed = builder.pattern("X", 1, List.of(of("R", 1))).build();
        assertEquals(12, V3FrontierLimit.upper(mixed, "X", 100, new CraftPlannerV3.Budget(256)));
    }

    @Test
    void capsOnlyOnACommonMandatoryLeafAndPreservesTheSideOutputIndex() {
        var route = new CraftPattern<>("X", 3, List.of(of("R", 6)), "x-from-r");
        var graph = CraftGraph.<String>builder().stock("R", 30).stock("X", 1).pattern(route).build();
        var budget = new CraftPlannerV3.Budget(256);
        assertEquals(16, V3FrontierLimit.upper(graph, "X", 1_000, budget));
        assertNotNull(CraftPlannerV3.replay(graph, Map.of(route, 5L), "X", 16));

        var supplemented = graph.withAdditionalStock(Map.of("R", 30L));
        assertEquals(31, V3FrontierLimit.upper(supplemented, "X", 1_000, new CraftPlannerV3.Budget(256)));
        var reduced = graph.withPatterns(Map.of("X", List.of(route)));
        assertEquals(16, V3FrontierLimit.upper(reduced, "X", 1_000, new CraftPlannerV3.Budget(256)));

        var byproduct = new CraftPattern<>("Y", 1, List.of(of("S", 1)), List.of(CraftOutput.of("R", 1)), "side-r");
        var alternate = CraftGraph.<String>builder().stock("R", 30).stock("S", 100)
                .pattern(route).pattern(byproduct).build();
        assertEquals(1_000, V3FrontierLimit.upper(alternate, "X", 1_000,
                new CraftPlannerV3.Budget(256)));
        var targetSide = CraftGraph.<String>builder().stock("R", 30)
                .pattern(route).pattern(new CraftPattern<>("Y", 1, List.of(of("S", 1)),
                        List.of(CraftOutput.of("X", 5)), "side-x")).build();
        assertEquals(1_000, V3FrontierLimit.upper(targetSide, "X", 1_000,
                new CraftPlannerV3.Budget(256)));
    }

    @Test
    void alternativesNeedTheSameLeafAndAllProducerInputsRemainCounted() {
        var heavy = new CraftPattern<>("X", 2, List.of(of("R", 5), of("R", 1)), "heavy");
        var light = new CraftPattern<>("X", 3, List.of(of("R", 7), of("Q", 2)), "light");
        var graph = CraftGraph.<String>builder().stock("R", 100).stock("Q", 100)
                .pattern(heavy).pattern(light).build();
        // Common R use is min(6/2, 7/3) = 2 per output. Q is not required by
        // the first route, so it cannot constrain every possible target recipe.
        assertEquals(50, V3FrontierLimit.upper(graph, "X", 1_000,
                new CraftPlannerV3.Budget(1_024)));

        var noCommonLeaf = CraftGraph.<String>builder().stock("R", 9).stock("Q", 15)
                .pattern(new CraftPattern<>("X", 1, List.of(of("R", 1)), "r"))
                .pattern(new CraftPattern<>("X", 1, List.of(of("Q", 1)), "q")).build();
        assertEquals(1_000, V3FrontierLimit.upper(noCommonLeaf, "X", 1_000,
                new CraftPlannerV3.Budget(1_024)));
    }

    @Test
    void rejectsUnboundedStockAndNeverExcludesRandomlyConstructedPhysicalWitnesses() {
        var unbounded = CraftGraph.<String>builder().stock("R", Sat.SAT)
                .pattern("X", 1, List.of(of("R", 1))).build();
        assertEquals(10_000, V3FrontierLimit.upper(unbounded, "X", 10_000,
                new CraftPlannerV3.Budget(128)));

        var random = new Random(31_415_927L);
        for (int sample = 0; sample < 1_000; sample++) {
            var builder = CraftGraph.<Integer>builder();
            int[] inventory = new int[7];
            for (int key = 0; key < inventory.length; key++) {
                inventory[key] = key < 3 ? random.nextInt(6, 70) : random.nextInt(4);
                builder.stock(key, inventory[key]);
            }
            var routes = new ArrayList<CraftPattern<Integer>>();
            for (int key = 3; key < inventory.length; key++) {
                int count = 1 + random.nextInt(3);
                for (int route = 0; route < count; route++) {
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    if (random.nextInt(7) != 0) inputs.add(of(0, 1 + random.nextInt(3)));
                    for (int slot = random.nextInt(1, 4); slot > 0; slot--)
                        inputs.add(of(random.nextBoolean() ? random.nextInt(key) : random.nextInt(3),
                                1 + random.nextInt(3)));
                    var sides = new ArrayList<CraftOutput<Integer>>();
                    if (random.nextInt(5) == 0)
                        sides.add(CraftOutput.of(random.nextInt(inventory.length), 1 + random.nextInt(3)));
                    var pattern = new CraftPattern<>(key, 1 + random.nextInt(2), inputs, sides, null);
                    routes.add(pattern);
                    builder.pattern(pattern);
                }
            }
            // Construct a real firing schedule, applying input withdrawals before
            // the primary and side outputs of each executed recipe.
            for (int firing = 0; firing < 80; firing++) {
                var pattern = routes.get(random.nextInt(routes.size()));
                int[] next = inventory.clone();
                boolean feasible = true;
                for (var input : pattern.inputs()) {
                    next[input.key()] -= (int) input.amount();
                    feasible &= next[input.key()] >= 0;
                }
                if (!feasible) continue;
                next[pattern.output()] += (int) pattern.outputAmount();
                for (var side : pattern.byproducts()) next[side.key()] += (int) side.amount();
                inventory = next;
            }
            var graph = builder.build();
            var closures = new HashMap<Integer, List<CraftPattern<Integer>>>();
            closures.put(6, List.of(new CraftPattern<>(6, 1,
                    java.util.stream.IntStream.range(0, 6).mapToObj(key -> of(key, 1)).toList(), "closure")));
            // The closure pattern is only used by the index and does not affect the
            // concrete firing witness in keys 3..6.
            graph = graph.withPatterns(closuresWith(routes, closures));
            for (int work : new int[]{8, 32, 128, 16_384}) {
                long upper = V3FrontierLimit.upper(graph, 6, 1_000, new CraftPlannerV3.Budget(work));
                assertTrue(upper >= inventory[6], "sample=" + sample + " work=" + work
                        + " upper=" + upper + " witness=" + inventory[6]);
            }
        }
    }

    private static Map<Integer, List<CraftPattern<Integer>>> closuresWith(List<CraftPattern<Integer>> routes,
            Map<Integer, List<CraftPattern<Integer>>> closure) {
        var selected = new HashMap<Integer, List<CraftPattern<Integer>>>();
        for (var route : routes) selected.computeIfAbsent(route.output(), ignored -> new ArrayList<>()).add(route);
        for (var entry : closure.entrySet()) {
            var merged = new ArrayList<>(selected.getOrDefault(entry.getKey(), List.of()));
            merged.addAll(entry.getValue());
            selected.put(entry.getKey(), merged);
        }
        return selected;
    }
}
