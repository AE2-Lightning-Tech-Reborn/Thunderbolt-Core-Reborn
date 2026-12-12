package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.flow.RawResourcePotential;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Independent exact arithmetic; never uses Sat or CraftInput.unitsFor for the oracle. */
class ReplenishmentContractTest {
    @Test
    void rawShortfallRetainsTheCycleCutThatCausedIt() {
        for (boolean reverse : List.of(false, true)) {
            var graph = CraftGraph.<String>builder().stock("A", 1).stock("B", 2)
                    .pattern("B", 2, List.of(CraftInput.of("A", 1), CraftInput.of("E", 1)))
                    .pattern("E", 2, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                    .pattern("E", 1, List.of(CraftInput.of("D", 1)))
                    .pattern("T", 1, reverse
                            ? List.of(CraftInput.of("E", 1), CraftInput.of("B", 1))
                            : List.of(CraftInput.of("B", 1), CraftInput.of("E", 1))).build();
            var plan = CraftPlannerV2.plan(graph, "T", 1);
            assertTrue(plan.feasible(), () -> plan.toString());
            assertExactBalance(graph, "T", 1, plan);
        }
    }

    @Test
    void boundedMissingIsSufficientForTheReportedRecipeCountsAndAReplan() {
        var random = new Random(20260917L);
        for (int sample = 0; sample < 500; sample++) {
            var graph = ordinaryDag(random);
            var plan = CraftPlannerV2.plan(graph, "M0", 4, 1, 1);
            assertExactBalance(graph, "M0", 4, plan);
            var replenished = graph.withAdditionalStock(plan.missing());
            var next = CraftPlannerV2.plan(replenished, "M0", 4, 1, 1);
            assertTrue(next.feasible(), "sample=" + sample + " first=" + plan + " next=" + next);
        }
    }

    @Test
    void aSessionRecomputesReplenishmentForEachAmountAfterAnOversizedProbe() {
        var random = new Random(20260917L);
        CraftGraph<String> graph = null;
        // This graph previously changed routes after replenishment and reported new missing items.
        for (int sample = 0; sample <= 68; sample++) graph = ordinaryDag(random);
        var session = new CraftPlannerV2.PlanningSession<String>();
        CraftPlannerV2.planDetailed(graph, "M0", Sat.SAT, session);
        for (long amount : new long[] {4, 1, 6, 2}) {
            var plan = CraftPlannerV2.planDetailed(graph, "M0", amount, session).plan();
            assertExactBalance(graph, "M0", amount, plan);
            var next = CraftPlannerV2.plan(graph.withAdditionalStock(plan.missing()), "M0", amount, 1, 1);
            assertTrue(next.feasible(), "amount=" + amount + " first=" + plan + " next=" + next);
        }
    }

    private static CraftGraph<String> ordinaryDag(Random random) {
        var b = CraftGraph.<String>builder();
        for (int i = 0; i < 8; i++) {
            b.stock("M" + i, random.nextInt(4));
            if (i >= 6) continue;
            for (int choice = 0; choice < 2; choice++) {
                var in = new ArrayList<CraftInput<String>>();
                in.add(CraftInput.of("M" + (i + 1 + random.nextInt(7 - i)), 1 + random.nextInt(3)));
                in.add(CraftInput.of("M" + (i + 1 + random.nextInt(7 - i)), 1 + random.nextInt(3)));
                b.pattern("M" + i, 1 + random.nextInt(2), in);
            }
        }
        return b.build();
    }

    @Test
    void cyclicOrdinaryGraphsCanExecuteTheirSupplementedPlanAndReplan() {
        var random = new Random(1230917L);
        for (int sample = 0; sample < 500; sample++) {
            var b = CraftGraph.<String>builder();
            for (int i = 0; i < 5; i++) b.stock("M" + i, random.nextInt(3));
            for (int r = 0; r < 8; r++) {
                int output = random.nextInt(5);
                int total = 1 + random.nextInt(3);
                var consumed = new LinkedHashMap<String, Long>();
                for (int j = 0; j < total; j++) {
                    int input;
                    do { input = random.nextInt(5); } while (input == output);
                    consumed.merge("M" + input, 1L, Long::sum);
                }
                b.pattern("M" + output, 1 + random.nextInt(total), consumed.entrySet().stream()
                        .map(e -> CraftInput.of(e.getKey(), e.getValue())).toList());
            }
            b.pattern("T", 1, List.of(CraftInput.of("M" + random.nextInt(5), 1),
                    CraftInput.of("M" + random.nextInt(5), 1)));
            var graph = b.build();
            var plan = CraftPlannerV2.plan(graph, "T", 1);
            assertExactBalance(graph, "T", 1, plan);
            var next = CraftPlannerV2.plan(graph.withAdditionalStock(plan.missing()), "T", 1);
            assertTrue(next.feasible(), "sample=" + sample + " first=" + plan + " next=" + next);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void singlePassCompileMatchesTwoPassAcrossStrictByproductAndHardRejectCases() {
        // 1. Clean DAG: strict policy compiles with ignoresByproducts=false and proves minimum missing.
        CraftPattern<String> makeMid = new CraftPattern<>("MID", 1, List.of(CraftInput.of("RAW", 2)), List.of(), "m");
        CraftPattern<String> makeTop = new CraftPattern<>("TOP", 1, List.of(CraftInput.of("MID", 3)), List.of(), "t");
        CraftGraph<String> cleanGraph = CraftGraph.<String>builder()
                .pattern(makeMid).pattern(makeTop).stock("RAW", 1L).build();
        List<String> cleanOrder = List.of("TOP", "MID", "RAW");
        Map<String, List<CraftPattern<String>>> cleanPatterns = Map.of(
                "TOP", List.of(makeTop), "MID", List.of(makeMid), "RAW", List.of());
        Map<String, Integer> cleanIds = Map.of("TOP", 0, "MID", 1, "RAW", 2);
        List<CraftPattern<String>>[] cleanById = new List[] {List.of(makeTop), List.of(makeMid), List.of()};

        ConservativeReplenishment<String> strictPolicy = ConservativeReplenishment.compileOrIgnoreByproducts(
                cleanGraph, cleanOrder, cleanPatterns, cleanIds, cleanById);
        assertNotNull(strictPolicy);
        assertFalse(strictPolicy.ignoresByproducts());
        CraftPlan<String> strictPlan = strictPolicy.plan("TOP", 2L, Map.of());
        assertNotNull(strictPlan);
        assertEquals(Map.of("RAW", 11L), strictPlan.missing());
        assertTrue(strictPolicy.provesMinimumMissing("TOP", 2L, strictPlan.missing()));

        // 2. Unselected byproduct alternative MUST still trigger ignoresByproducts=true and omit RawResourcePotential.
        CraftPattern<String> cheapClean = new CraftPattern<>(
                "TOP", 1, List.of(CraftInput.of("RAW", 1)), List.of(), "cheap");
        CraftPattern<String> expensiveByproduct = new CraftPattern<>(
                "TOP", 1, List.of(CraftInput.of("RAW", 5)), List.of(CraftOutput.of("SIDE", 1)), "expBp");
        CraftGraph<String> bpGraph = CraftGraph.<String>builder()
                .pattern(cheapClean).pattern(expensiveByproduct).build();
        List<String> bpOrder = List.of("TOP", "RAW", "SIDE");
        Map<String, List<CraftPattern<String>>> bpPatterns = Map.of(
                "TOP", List.of(cheapClean, expensiveByproduct), "RAW", List.of(), "SIDE", List.of());
        Map<String, Integer> bpIds = Map.of("TOP", 0, "RAW", 1, "SIDE", 2);
        List<CraftPattern<String>>[] bpById = new List[] {
                List.of(cheapClean, expensiveByproduct), List.of(), List.of()};

        ConservativeReplenishment<String> bpPolicy = ConservativeReplenishment.compileOrIgnoreByproducts(
                bpGraph, bpOrder, bpPatterns, bpIds, bpById);
        assertNotNull(bpPolicy);
        assertTrue(bpPolicy.ignoresByproducts(), "unselected byproduct alternative must mark ignoresByproducts=true");
        CraftPlan<String> bpPlan = bpPolicy.plan("TOP", 3L, Map.of());
        assertNotNull(bpPlan);
        assertEquals(Map.of("RAW", 3L), bpPlan.missing());
        assertEquals(3L, bpPlan.firings().getOrDefault(cheapClean, 0L));
        assertFalse(bpPolicy.provesMinimumMissing("TOP", 3L, bpPlan.missing()),
                "ignoresByproducts policy must not build RawResourcePotential");

        // 3. Hard rejection (returned input / topological violation) still returns null even with sawByproduct=true.
        CraftPattern<String> withReturned = new CraftPattern<>(
                "TOP", 1, List.of(CraftInput.returned("RAW", 1)), List.of(), "ret");
        List<CraftPattern<String>>[] rejectById = new List[] {
                List.of(expensiveByproduct, withReturned), List.of(), List.of()};
        assertNull(ConservativeReplenishment.compileOrIgnoreByproducts(
                bpGraph, bpOrder, Map.of("TOP", List.of(expensiveByproduct, withReturned), "RAW", List.of(), "SIDE", List.of()),
                bpIds, rejectById));

        CraftPattern<String> backwardEdge = new CraftPattern<>(
                "RAW", 1, List.of(CraftInput.of("TOP", 1)), List.of(), "back");
        List<CraftPattern<String>>[] backById = new List[] {
                List.of(expensiveByproduct), List.of(backwardEdge), List.of()};
        assertNull(ConservativeReplenishment.compileOrIgnoreByproducts(
                bpGraph, bpOrder, Map.of("TOP", List.of(expensiveByproduct), "RAW", List.of(backwardEdge), "SIDE", List.of()),
                bpIds, backById));

        // 4. Randomized equivalence against two-pass compile -> compileIgnoringByproducts.
        var random = new Random(2026120203L);
        for (int trial = 0; trial < 256; trial++) {
            int n = 4 + random.nextInt(8);
            List<String> order = new ArrayList<>(n);
            Map<String, Integer> ids = new HashMap<>();
            for (int i = 0; i < n; i++) {
                String k = "K" + i;
                order.add(k);
                ids.put(k, i);
            }
            var gb = CraftGraph.<String>builder();
            for (int i = 0; i < n; i++) gb.stock("K" + i, random.nextInt(4));
            Map<String, List<CraftPattern<String>>> pats = new HashMap<>();
            List<CraftPattern<String>>[] byId = new List[n];
            for (int i = 0; i < n; i++) {
                if (i >= n - 2) {
                    pats.put("K" + i, List.of());
                    byId[i] = List.of();
                    continue;
                }
                int altCount = 1 + random.nextInt(3);
                List<CraftPattern<String>> alts = new ArrayList<>();
                for (int a = 0; a < altCount; a++) {
                    List<CraftInput<String>> ins = new ArrayList<>();
                    int inCount = 1 + random.nextInt(2);
                    for (int s = 0; s < inCount; s++) {
                        int inIdx = (random.nextInt(25) == 0) ? i : (i + 1 + random.nextInt(n - i - 1));
                        ins.add(random.nextInt(30) == 0
                                ? CraftInput.returned("K" + inIdx, 1)
                                : CraftInput.of("K" + inIdx, 1 + random.nextInt(3)));
                    }
                    List<CraftOutput<String>> bps = random.nextInt(5) == 0
                            ? List.of(CraftOutput.of("K" + (n - 1), 1))
                            : List.of();
                    CraftPattern<String> p = new CraftPattern<>("K" + i, 1 + random.nextInt(2), ins, bps, "p-" + i + "-" + a);
                    alts.add(p);
                    gb.pattern(p);
                }
                pats.put("K" + i, List.copyOf(alts));
                byId[i] = List.copyOf(alts);
            }
            CraftGraph<String> g = gb.build();
            ConservativeReplenishment<String> expected = ConservativeReplenishment.compile(g, order, pats);
            if (expected == null) {
                expected = ConservativeReplenishment.compileIgnoringByproducts(g, order, pats);
            }
            ConservativeReplenishment<String> actual = ConservativeReplenishment.compileOrIgnoreByproducts(
                    g, order, pats, ids, byId);
            if (expected == null) {
                assertNull(actual, "trial=" + trial);
            } else {
                assertNotNull(actual, "trial=" + trial);
                assertEquals(expected.ignoresByproducts(), actual.ignoresByproducts(), "trial=" + trial);
                CraftPlan<String> ep = expected.plan("K0", 5L, Map.of());
                CraftPlan<String> ap = actual.plan("K0", 5L, Map.of());
                assertEquals(ep == null, ap == null, "trial=" + trial);
                if (ep != null) {
                    assertEquals(ep.missing(), ap.missing(), "trial=" + trial);
                    assertEquals(ep.usedStock(), ap.usedStock(), "trial=" + trial);
                    assertEquals(ep.firings(), ap.firings(), "trial=" + trial);
                    assertEquals(expected.provesMinimumMissing("K0", 5L, ep.missing()),
                            actual.provesMinimumMissing("K0", 5L, ap.missing()), "trial=" + trial);
                }
            }
        }
    }

    @Test
    void byproductSurplusAndOrientationShiftRemainReplenishable() {
        // Byproduct treated as harmless surplus: supplementing reported missing makes replan feasible.
        CraftPattern<String> withSide = new CraftPattern<>(
                "MID", 1, List.of(CraftInput.of("ORE", 2)), List.of(CraftOutput.of("SLAG", 1)), "side");
        CraftPattern<String> finish = new CraftPattern<>(
                "TARGET", 1, List.of(CraftInput.of("MID", 3)), List.of(), "fin");
        CraftGraph<String> g1 = CraftGraph.<String>builder()
                .pattern(withSide).pattern(finish).stock("ORE", 1L).build();
        CraftPlan<String> p1 = CraftPlannerV2.plan(g1, "TARGET", 2L);
        assertFalse(p1.feasible());
        assertExactBalance(g1, "TARGET", 2L, p1);
        CraftPlan<String> r1 = CraftPlannerV2.plan(g1.withAdditionalStock(p1.missing()), "TARGET", 2L);
        assertTrue(r1.feasible());
        assertExactBalance(g1.withAdditionalStock(p1.missing()), "TARGET", 2L, r1);

        // Orientation shift after supplementing stock on a 2-cycle: initial shortfall replans cleanly.
        CraftGraph<String> g2 = CraftGraph.<String>builder()
                .pattern("A", 1, List.of(CraftInput.of("B", 1), CraftInput.of("R1", 1)))
                .pattern("B", 1, List.of(CraftInput.of("A", 1), CraftInput.of("R2", 1)))
                .pattern("B", 1, List.of(CraftInput.of("RAW_B", 2)))
                .pattern("A", 1, List.of(CraftInput.of("RAW_A", 2)))
                .pattern("T", 1, List.of(CraftInput.of("A", 1), CraftInput.of("B", 1)))
                .stock("R1", 1L)
                .build();
        CraftPlan<String> p2 = CraftPlannerV2.plan(g2, "T", 2L);
        assertFalse(p2.feasible());
        assertExactBalance(g2, "T", 2L, p2);
        CraftPlan<String> r2 = CraftPlannerV2.plan(g2.withAdditionalStock(p2.missing()), "T", 2L);
        assertTrue(r2.feasible());
        assertExactBalance(g2.withAdditionalStock(p2.missing()), "T", 2L, r2);
    }

    static void assertExactBalance(CraftGraph<String> graph, String target, long amount, CraftPlan<String> plan) {
        Map<String, BigInteger> balance = new HashMap<>();
        plan.usedStock().forEach((key, used) -> {
            assertTrue(used >= 0 && used <= graph.stock(key), () -> key + " overdrawn");
            balance.merge(key, BigInteger.valueOf(used), BigInteger::add);
        });
        plan.missing().forEach((key, missing) -> balance.merge(key, BigInteger.valueOf(missing), BigInteger::add));
        plan.firings().forEach((pattern, count) -> {
            var times = BigInteger.valueOf(count);
            balance.merge(pattern.output(), times.multiply(BigInteger.valueOf(pattern.outputAmount())), BigInteger::add);
            for (var in : pattern.inputs()) {
                assertFalse(in.returned(), "ordinary-material oracle only");
                balance.merge(in.key(), times.multiply(BigInteger.valueOf(in.amount())).negate(), BigInteger::add);
            }
            for (var out : pattern.byproducts()) {
                balance.merge(out.key(), times.multiply(BigInteger.valueOf(out.amount())), BigInteger::add);
            }
        });
        balance.merge(target, BigInteger.valueOf(amount).negate(), BigInteger::add);
        balance.forEach((key, value) -> assertTrue(value.signum() >= 0,
                () -> "unsupplied " + key + ": " + value + " in " + plan));
        assertExecutable(target, amount, plan);
    }

    /** Execute only the reported counts with the exact extracted stock plus the advertised supply. */
    private static void assertExecutable(String target, long amount, CraftPlan<String> plan) {
        var inventory = new HashMap<String, BigInteger>();
        plan.usedStock().forEach((key, used) -> inventory.put(key, BigInteger.valueOf(used)));
        plan.missing().forEach((key, missing) -> inventory.merge(key, BigInteger.valueOf(missing), BigInteger::add));
        var remaining = new LinkedHashMap<>(plan.firings());
        while (!remaining.isEmpty()) {
            boolean progressed = false;
            var iterator = remaining.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                var times = BigInteger.valueOf(entry.getValue());
                var required = new HashMap<String, BigInteger>();
                for (var input : entry.getKey().inputs()) {
                    required.merge(input.key(), times.multiply(BigInteger.valueOf(input.amount())), BigInteger::add);
                }
                if (required.entrySet().stream().anyMatch(e ->
                        inventory.getOrDefault(e.getKey(), BigInteger.ZERO).compareTo(e.getValue()) < 0)) continue;
                required.forEach((key, count) -> inventory.merge(key, count.negate(), BigInteger::add));
                inventory.merge(entry.getKey().output(), times.multiply(BigInteger.valueOf(entry.getKey().outputAmount())), BigInteger::add);
                for (var out : entry.getKey().byproducts()) {
                    inventory.merge(out.key(), times.multiply(BigInteger.valueOf(out.amount())), BigInteger::add);
                }
                iterator.remove();
                progressed = true;
            }
            assertTrue(progressed, () -> "reported replenishment cannot execute " + plan);
        }
        assertTrue(inventory.getOrDefault(target, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0);
    }
}
