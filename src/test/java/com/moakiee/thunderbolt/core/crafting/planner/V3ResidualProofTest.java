package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3ResidualProofTest {
    @SafeVarargs
    private static CraftPattern<String> recipe(String output, long n, CraftInput<String>... inputs) {
        return new CraftPattern<>(output, n, List.of(inputs), output);
    }

    // The external material D can also be paid for from the pool. Spending the
    // entire pool at startup or at any later batch boundary would strand the inlet.
    private static final CraftPattern<String> INLET = recipe("B", 5, of("pool", 1));
    private static final CraftPattern<String> STEP = recipe("E", 1, of("B", 1), of("D", 1));
    private static final CraftPattern<String> RETURN = recipe("pool", 2, of("E", 2));
    private static final CraftPattern<String> PAY = recipe("D", 1, of("pool", 1));
    private static final CraftPattern<String> SOURCE = recipe("D", 1);
    private static final CraftPattern<String> SINK = recipe("X", 1, of("pool", 8));

    private static Map<CraftPattern<String>, Long> turns(long n, long paid) {
        var counts = new LinkedHashMap<CraftPattern<String>, Long>();
        counts.put(INLET, n);
        counts.put(STEP, 5 * n);
        counts.put(RETURN, 5 * n / 2);
        if (paid != 0) counts.put(PAY, paid);
        counts.put(SOURCE, 5 * n - paid);
        counts.put(SINK, n / 2);
        return counts;
    }

    private static CraftPlan<String> verify(Map<CraftPattern<String>, Long> counts, long stock, int work) {
        var graph = CraftGraph.<String>builder().stock("pool", stock);
        counts.keySet().forEach(graph::pattern);
        return MaterialDagReplay.tryFeedbackPlan(graph.build(), counts, "X", counts.get(SINK),
                new CraftPlannerV3.Budget(work));
    }

    @Test
    void coversEveryRemainderWithoutExpandingMillionsOfFirings() {
        var counts = turns(2_000_000, 1);
        var plan = verify(counts, 3, 2_000);
        assertNotNull(plan);
        assertEquals(Map.of("pool", 3L), plan.usedStock());
        assertEquals(counts, plan.firings());
        assertNull(verify(counts, 3, 1));
        // PAY may run first, leaving zero inventory to start INLET.
        assertNull(verify(counts, 1, 2_000));
        // A missing feedback branch leaves an inadmissible growth cycle.
        assertNull(verify(turns(2_000_000, 0), 3, 2_000));
    }

    @Test
    void certificatesAgreeWithEnumerationOfAllSmallDispatchOrders() {
        int certified = 0;
        int blocked = 0;
        for (int initial = 1; initial <= 10; initial++) {
            for (int paid = 1; paid <= 4; paid++) {
                var counts = turns(2, paid);
                var plan = verify(counts, initial, 8_192);
                var remaining = new ArrayList<>(counts.values());
                boolean safe = allOrders(new ArrayList<>(counts.keySet()), remaining,
                        new HashMap<>(Map.of("pool", (long) initial)), new HashSet<>());
                if (!safe) {
                    blocked++;
                    assertNull(plan);
                }
                if (plan != null) {
                    certified++;
                    assertTrue(safe);
                }
            }
        }
        assertTrue(certified > 0);
        assertTrue(blocked > 0);
    }

    // Stock follows uniquely from the remaining vector. Never choose a preferred
    // firing: a single reachable unfinished dead end refutes all-order safety.
    private static boolean allOrders(List<CraftPattern<String>> patterns, List<Long> counts,
            Map<String, Long> stock, Set<List<Long>> visited) {
        if (!visited.add(List.copyOf(counts))) return true;
        boolean complete = true;
        boolean enabled = false;
        for (int i = 0; i < patterns.size(); i++) {
            long n = counts.get(i);
            if (n == 0) continue;
            complete = false;
            var p = patterns.get(i);
            var next = new HashMap<>(stock);
            for (var input : p.inputs()) next.merge(input.key(), -input.amount(), Long::sum);
            if (next.values().stream().anyMatch(v -> v < 0)) continue;
            enabled = true;
            next.merge(p.output(), p.outputAmount(), Long::sum);
            for (var output : p.byproducts()) next.merge(output.key(), output.amount(), Long::sum);
            counts.set(i, n - 1);
            if (!allOrders(patterns, counts, next, visited)) return false;
            counts.set(i, n);
        }
        return complete || enabled;
    }

    @Test
    void rejectsAnUnconnectedCycleEvenWithASeedAndEnoughSideOutput() {
        var side = new CraftPattern<>("A", 1, List.of(of("B", 1)), List.of(CraftOutput.of("X", 1)), "side");
        var back = recipe("B", 1, of("A", 1));
        var graph = CraftGraph.<String>builder().pattern(side).pattern(back).stock("A", 1).build();
        assertNull(MaterialDagReplay.tryFeedbackPlan(graph, Map.of(side, 10L, back, 10L), "X", 10,
                new CraftPlannerV3.Budget(2_000)));
    }

    @Test
    void combinesRepeatedSlotsAndDeclinesSaturatedTotalsAndCancellation() {
        var two = recipe("pool", 2, of("E", 1), of("E", 1));
        var counts = turns(2_000, 1);
        counts.put(two, counts.remove(RETURN));
        assertNotNull(verify(counts, 3, 2_000));
        assertNull(verify(counts, 1, 2_000));
        counts.put(two, Sat.SAT / 2 + 1);
        assertNull(verify(counts, 3, 2_000));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> verify(turns(2, 1), 3, 2_000));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void derivesDifferentResiduePeriodsFromTheBatchSize() {
        for (long d : new long[]{3, 5, 7, 11}) {
            var inlet = recipe("B", d + 1, of("pool", 1));
            var returns = recipe("pool", d, of("E", d));
            var target = recipe("X", 1, of("pool", d * d));
            long x = 1_000_000;
            long lots = x * d;
            var counts = new LinkedHashMap<CraftPattern<String>, Long>();
            counts.put(inlet, lots);
            counts.put(STEP, lots * (d + 1));
            counts.put(returns, x * (d + 1));
            counts.put(PAY, 1L);
            counts.put(SOURCE, lots * (d + 1) - 1);
            counts.put(target, x);
            var graph = CraftGraph.<String>builder();
            counts.keySet().forEach(graph::pattern);
            assertNull(MaterialDagReplay.tryFeedbackPlan(graph.stock("pool", 1).build(), counts,
                    "X", x, new CraftPlannerV3.Budget(4_096)));
            var plan = MaterialDagReplay.tryFeedbackPlan(graph.stock("pool", d).build(), counts,
                    "X", x, new CraftPlannerV3.Budget(4_096));
            assertNotNull(plan, "batch " + d);
            assertEquals(counts, plan.firings());
        }
    }

    @Test
    void aBalancedRefundCanStillLeaveTheLastFiringWithoutItsInput() {
        var pack = recipe("pack", 1, of("dust", 2));
        var process = new CraftPattern<>("X", 1, List.of(of("pack", 1)),
                List.of(CraftOutput.of("dust", 1)), "refund");
        var graph = CraftGraph.<String>builder().pattern(pack).pattern(process).stock("dust", 3);
        var counts = Map.of(pack, 3L, process, 3L);
        // Three original dust and three refunds cover six withdrawals in total.
        // The third refund is unavailable until the third pack has been made.
        assertNull(MaterialDagReplay.tryFeedbackPlan(graph.build(), counts, "X", 3, new CraftPlannerV3.Budget(1_024)));
        var funded = graph.stock("dust", 1).build();
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(funded, counts, "X", 3, new CraftPlannerV3.Budget(1_024)));
        var fake = recipe("pack", 1, of("dust", 2));
        assertNull(MaterialDagReplay.tryFeedbackPlan(funded, Map.of(fake, 3L, process, 3L),
                "X", 3, new CraftPlannerV3.Budget(1_024)));
    }

    @Test
    void lastRefundFromDifferentBatchSizesMustPrecedeTheFinalSeedDraw() {
        var source = new CraftPattern<>("dust", 2, List.of(of("seed", 1)),
                List.of(CraftOutput.of("spent", 1)), "source");
        var recycle = recipe("seed", 1, of("spent", 1));
        var pack = recipe("pack", 1, of("dust", 2));
        var single = new CraftPattern<>("Y", 1, List.of(of("pack", 1)),
                List.of(CraftOutput.of("dust", 1)), "single");
        var pair = new CraftPattern<>("Y", 2, List.of(of("pack", 2)),
                List.of(CraftOutput.of("dust", 2)), "pair");
        var finish = recipe("X", 1, of("Y", 4), of("seed", 1));
        var patterns = List.of(source, recycle, pack, single, pair, finish);
        var builder = CraftGraph.<String>builder().stock("seed", 1);
        patterns.forEach(builder::pattern);
        var graph = builder.build();

        // Two supply batches cannot fund the last refund. With four,
        // finish can consume the seed before the last supply batch.
        // Three fund either refund and force all supplies before finish.
        for (long n = 2; n <= 4; n++) {
            var counts = new LinkedHashMap<CraftPattern<String>, Long>();
            var times = List.of(n, n, 4L, 2L, 1L, 1L);
            for (int i = 0; i < patterns.size(); i++) counts.put(patterns.get(i), times.get(i));
            boolean safe = allOrders(patterns, new ArrayList<>(times), Map.of("seed", 1L), new HashSet<>());
            assertEquals(n == 3, safe);
            var plan = MaterialDagReplay.tryFeedbackPlan(graph, counts, "X", 1, new CraftPlannerV3.Budget(2_048));
            assertEquals(safe, plan != null);
            if (safe) {
                assertNull(MaterialDagReplay.tryFeedbackPlan(graph, counts, "X", 1, new CraftPlannerV3.Budget(128)));
                Thread.currentThread().interrupt();
                try {
                    assertThrows(CancellationException.class, () -> MaterialDagReplay.tryFeedbackPlan(
                            graph, counts, "X", 1, new CraftPlannerV3.Budget(2_048)));
                } finally {
                    Thread.interrupted();
                }
            }
        }
    }

    @Test
    void unequalRefundYieldsNeverCertifyABlockedDispatch() {
        var source = new CraftPattern<>("dust", 2, List.of(of("seed", 1)),
                List.of(CraftOutput.of("spent", 1)), "source");
        var recycle = recipe("seed", 1, of("spent", 1));
        var pack = recipe("pack", 1, of("dust", 2));
        var fine = new CraftPattern<>("Y", 1, List.of(of("pack", 1)), List.of(CraftOutput.of("dust", 1)), "fine");
        var finish = recipe("X", 1, of("Y", 1), of("seed", 1));
        int certified = 0, blocked = 0;
        for (int yield = 1; yield <= 4; yield++) {
            var bulk = new CraftPattern<>("Y", yield, List.of(of("pack", 2)),
                    List.of(CraftOutput.of("dust", 2)), "bulk");
            var patterns = List.of(source, recycle, pack, fine, bulk, finish);
            for (long lots = 1; lots <= 3; lots++) {
                long goal = lots + yield;
                for (long n = 2; n <= 5; n++) for (long seed = goal; seed <= goal + 2; seed++) {
                    var builder = CraftGraph.<String>builder().stock("seed", seed);
                    var counts = new LinkedHashMap<CraftPattern<String>, Long>();
                    var times = List.of(n, n, lots + 2, lots, 1L, goal);
                    for (int i = 0; i < patterns.size(); i++) {
                        counts.put(patterns.get(i), times.get(i));
                        builder.pattern(patterns.get(i));
                    }
                    var plan = MaterialDagReplay.tryFeedbackPlan(builder.build(), counts, "X", goal,
                            new CraftPlannerV3.Budget(8_192));
                    boolean safe = allOrders(patterns, new ArrayList<>(times), Map.of("seed", seed), new HashSet<>());
                    if (plan != null) {
                        assertTrue(safe, "unsafe refund mix " + times + " at stock " + seed);
                        certified++;
                    }
                    if (!safe) blocked++;
                }
            }
        }
        assertTrue(certified > 0 && blocked > 0);
    }

    @Test
    void generatedBillsNeverCertifyAnUnsafeDispatch() {
        var random = new java.util.Random(914_753L);
        var keys = List.of("A", "B", "C");
        int admitted = 0, blocked = 0;
        for (int example = 0; example < 512; example++) {
            var graph = CraftGraph.<String>builder();
            var counts = new LinkedHashMap<CraftPattern<String>, Long>();
            var due = new HashMap<String, Long>();
            for (String key : List.of("X", "A", "B", "C")) {
                var inputs = new ArrayList<CraftInput<String>>();
                var outputs = new ArrayList<CraftOutput<String>>();
                if (key.equals("X")) {
                    for (var k : keys) inputs.add(of(k, random.nextInt(1, 4)));
                } else {
                    int slots = random.nextInt(3);
                    for (int i = 0; i < slots; i++) inputs.add(of(keys.get(random.nextInt(3)), random.nextInt(1, 4)));
                }
                if (random.nextBoolean()) outputs.add(CraftOutput.of(keys.get(random.nextInt(3)), random.nextInt(1, 3)));
                long n = random.nextLong(1, 4);
                var p = new CraftPattern<>(key, key.equals("X") ? 1 : random.nextInt(1, 4), inputs, outputs, key);
                graph.pattern(p);
                counts.put(p, n);
                for (var in : inputs) due.merge(in.key(), n * in.amount(), Long::sum);
                due.merge(key, -n * p.outputAmount(), Long::sum);
                for (var side : outputs) due.merge(side.key(), -n * side.amount(), Long::sum);
            }
            var stock = new HashMap<String, Long>();
            for (String key : keys) {
                long units = Math.max(0, due.get(key)) + random.nextInt(3);
                if (units == 0) continue;
                graph.stock(key, units);
                stock.put(key, units);
            }
            var plan = MaterialDagReplay.tryFeedbackPlan(graph.build(), counts, "X", -due.get("X"),
                    new CraftPlannerV3.Budget(4_096));
            var start = plan == null ? stock : plan.usedStock();
            boolean safe = allOrders(new ArrayList<>(counts.keySet()), new ArrayList<>(counts.values()),
                    start, new HashSet<>());
            if (plan != null) {
                admitted++;
                assertTrue(safe, "unsafe certificate on generated bill " + example);
            }
            if (!safe) blocked++;
        }
        assertTrue(admitted > 0 && blocked > 0);
    }
}
