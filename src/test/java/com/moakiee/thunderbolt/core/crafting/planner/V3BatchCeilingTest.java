package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3BatchCeilingTest {
    private static final int LIMIT = 65_536;

    private static V3QuantitySearch.Batch<Integer> ceiling(CraftGraph<Integer> graph, long requested) {
        var index = PrimaryInputIndex.build(graph, 0);
        return V3BatchCeiling.largest(graph, 0, requested, index, new CraftPlannerV3.Budget(LIMIT));
    }

    @Test
    void adjacentYieldsRespectTheLastWholeBatchEvenAtMillionScale() {
        for (int width : new int[]{1, 4, 8, 16, 32, 128, 240}) {
            for (long q : new long[]{4, 16, 64, 512, 1_024, 32_768, 1_000_000}) {
                for (long raw : new long[]{q, 4 * q, 1_000 * q}) {
                    var builder = CraftGraph.<Integer>builder();
                    var inputs = new ArrayList<CraftInput<Integer>>();
                    for (int i = 1; i <= 3 * width; i += 3) {
                        builder.stock(i + 2, raw).pattern(i, q, List.of(of(i + 2, 1)),
                                List.of(CraftOutput.of(i + 1, q - 1)));
                        inputs.add(of(i, 1));
                        inputs.add(of(i + 1, 1));
                    }
                    // (k-1)*q < n <= k*(q-1) permits precisely k < q.
                    long expected = (q - 1) * (q - 1);
                    var graph = builder.pattern(0, 1, inputs).build();
                    var batch = ceiling(graph, q * raw);
                    assertNotNull(batch);
                    assertEquals(expected, batch.amount());
                    assertTrue(batch.maximum());
                    var plan = batch.plan();
                    assertEquals(width, plan.usedStock().size());
                    assertEquals(width + 1, plan.firings().size());
                    assertEquals(expected, plan.firings().get(graph.patternsFor(0).get(0)));
                    for (int i = 1; i <= 3 * width; i += 3) {
                        assertEquals(q - 1, plan.usedStock().get(i + 2));
                        assertEquals(q - 1, plan.firings().get(graph.patternsFor(i).get(0)));
                    }
                }
            }
        }
    }

    @Test
    void oneAssemblyCanCrossSeveralDifferentLastBatchBoundaries() {
        // Each producer alone accepts larger quantities. Their feasible intervals
        // have to overlap at the same number of assembly firings.
        var random = new Random(261215);
        for (int trial = 0; trial < 300; trial++) {
            int width = random.nextInt(1, 18), yield = random.nextInt(1, 5);
            int requested = random.nextInt(1, 301), shared = random.nextInt(1, width * 60);
            var builder = CraftGraph.<Integer>builder().stock(-1, shared);
            var slots = new ArrayList<CraftInput<Integer>>();
            slots.add(of(-1, 1));
            int[] needed = new int[requested + 1];
            for (int n = 1; n <= requested; n++) needed[n] = com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(n, yield);
            for (int i = 1; i <= width * 3; i += 3) {
                int q = random.nextInt(2, 30), y = random.nextInt(1, q + 2);
                int a = random.nextInt(1, 6), b = random.nextInt(1, a + 2);
                int primary = random.nextInt(2 * q), side = random.nextInt(2 * y);
                int raw = random.nextInt(1, 16), cost = random.nextInt(1, 4);
                builder.stock(i, primary).stock(i + 1, side).stock(i + 2, raw)
                        .pattern(i, q, List.of(of(i + 2, 1), of(-1, cost)), List.of(CraftOutput.of(i + 1, y)));
                slots.add(of(i, a));
                slots.add(of(i + 1, b));
                for (int n = 1; n <= requested; n++) {
                    int m = com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.ceilDiv(n, yield);
                    // Enumerate every physically available batch count independently
                    // of the ceiling formula, keeping the cheapest shared draw.
                    int charge = shared + 1;
                    for (int k = 0; k <= raw; k++) {
                        if ((k - 1) * q < a * m && primary + k * q >= a * m && side + k * y >= b * m) {
                            charge = k * cost;
                            break;
                        }
                    }
                    needed[n] += charge;
                }
            }
            var graph = builder.pattern(0, yield, slots).build();
            int expected = requested;
            while (needed[expected] > shared) expected--;
            var result = ceiling(graph, requested);
            assertEquals(expected, result == null ? 0 : result.amount(), "trial " + trial);
            if (expected > 0) assertEquals(needed[expected], result.plan().usedStock().get(-1));
        }
    }

    @Test
    void mixedRatiosIntersectWholeBatchIntervalsWithoutRetryingEachQuantity() {
        // Enumerate the disjoint intervals of each supplier independently. A
        // bit survives only if every supplier can cover that assembly count.
        var random = new Random(2323 + 77 * 2 + 240);
        long scale = random.nextLong(500, 5000);
        int request = Math.toIntExact(2 * scale * scale);
        var possible = new BitSet(request + 1);
        var one = new BitSet(request + 1);
        possible.set(1, request + 1);
        var builder = CraftGraph.<Integer>builder();
        var slots = new ArrayList<CraftInput<Integer>>();
        for (int id = 1; id < 720; id += 3) {
            long main = random.nextLong(1, 10), side = random.nextLong(1, main + 1);
            long yield = random.nextLong(scale, scale * 2) * main;
            long joint = yield * side / main - 1;
            long initial = random.nextLong(0, 1);
            builder.stock(id + 2, yield).stock(id + 1, initial)
                    .pattern(id, yield, List.of(of(id + 2, 1)), List.of(CraftOutput.of(id + 1, joint)));
            slots.add(of(id, main));
            slots.add(of(id + 1, side));
            one.clear();
            int end = possible.length() - 1;
            for (long k = 1; k <= yield; k++) {
                long low = (k - 1) * yield / main + 1;
                if (low > end) break;
                long high = Math.min(end, Math.min(k * yield / main, (initial + k * joint) / side));
                if (high >= low) one.set((int) low, (int) high + 1);
            }
            possible.and(one);
        }
        var graph = builder.pattern(0, 1, slots).build();
        int expected = possible.length() - 1;
        assertEquals(1_554_021, expected);
        var session = new CraftPlannerV3.Session<Integer>();
        session.preparePartial(request);
        var first = CraftPlannerV3.solve(graph, 0, request, session);
        assertFalse(first.planning().plan().feasible());
        assertEquals(expected, session.maximumBelow(request));
        var selected = CraftPlannerV3.solve(graph, 0, expected, session);
        assertEquals(0, selected.searchWork());
        assertTrue(selected.planning().plan().feasible());
        assertTrue(CraftPlannerV3.plan(graph, 0, expected).feasible());
    }

    @Test
    void growthFromASmallerFrontierPlanCanRecoverAnAmountAboveAFailedBit() {
        int limit = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
        assumeTrue(limit <= 1_000_000 && CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET >= 16_384);
        for (int blocked : new int[]{0, 1}) {
            var graph = CraftGraph.<Integer>builder()
                    .pattern(blocked, 1, Collections.nCopies(limit, of(8, 1)))
                    .pattern(0, 1, List.of(of(1, 1), of(2, 1)))
                    .pattern(1, 4, List.of(of(3, 1)), List.of(CraftOutput.of(2, 3)))
                    .stock(3, 2).build();
            var session = new CraftPlannerV3.Session<Integer>(16_384);
            session.preparePartial(8);
            int work = 0;
            for (int n : new int[]{8, 4, 2, 3}) {
                var result = CraftPlannerV3.solve(graph, 0, n, session);
                assertEquals(n < 4, result.planning().plan().feasible());
                assertNotEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
                work += result.searchWork();
            }
            assertTrue(work <= 16_384);
            assertEquals(6, session.certifiedAmountBelow(8));
            assertEquals(0, session.maximumBelow(8), "a subset of routes cannot certify a maximum");
            var chosen = CraftPlannerV3.solve(graph, 0, 6, session);
            assertEquals(0, chosen.searchWork());
            assertEquals(Map.of(3, 2L), chosen.planning().plan().usedStock());
            assertTrue(CraftPlannerV3.plan(graph, 0, 6).feasible());
        }
    }

    @Test
    void aFailedProjectionCannotProveInfeasibilityOrChangeInventory() {
        var graph = CraftGraph.<Integer>builder().stock(3, 2)
                .pattern(0, 1, List.of(of(1, 1), of(2, 1)))
                .pattern(1, 4, List.of(of(3, 1)), List.of(CraftOutput.of(2, 3))).build();
        var index = PrimaryInputIndex.build(graph, 0);
        var budget = new CraftPlannerV3.Budget(1);
        assertNull(V3BatchCeiling.largest(graph, 0, 8, index, budget));
        assertNull(ceiling(graph, Sat.SAT));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () ->
                    V3BatchCeiling.largest(graph, 0, 8, index, new CraftPlannerV3.Budget(LIMIT)));
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, graph.stock(3));
        assertEquals(6, ceiling(graph, 8).amount());
    }
}
