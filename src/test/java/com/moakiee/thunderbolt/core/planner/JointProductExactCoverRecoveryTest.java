package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JointProductExactCoverRecoveryTest {

    @Test void solvesS3ScaleMultiViewExactCoverAndDeduplicatesPhysicalExecutions() {
        CraftGraph<String> graph = buildExactCoverGraph(24, 384, 20261106L, 24, true);
        CraftPlan<String> plan = CraftPlannerV2.plan(graph, "target", 1);

        assertTrue(plan.feasible(), "S3 witness exact-cover must be feasible");
        assertTrue(plan.missing().isEmpty());
        assertEquals(24L, plan.usedStock().get("raw"));
        assertEquals(BigInteger.valueOf(25), plan.executionCount());

        // Each physical recipe must be emitted through at most one anchor view (never double-counted).
        var seenSources = new IdentityHashMap<Object, Long>();
        long supplierFirings = 0L;
        for (var entry : plan.firings().entrySet()) {
            assertTrue(entry.getValue() > 0);
            Object src = entry.getKey().source();
            assertNotNull(src);
            assertNull(seenSources.put(src, entry.getValue()),
                    "physical recipe emitted through multiple views: " + src);
            if (!"target".equals(entry.getKey().output())) {
                supplierFirings += entry.getValue();
            }
        }
        assertEquals(24L, supplierFirings);

        CraftPlan<String> replayed = MaterialDagReplay.tryPlan(graph, plan.firings(), "target", 1);
        assertNotNull(replayed);
        assertTrue(replayed.feasible());
        CraftPlan<String> safe = UnorderedByproductSafety.protect(graph, replayed, "target", 1);
        assertTrue(safe.feasible());
        assertTrue(safe.missing().isEmpty());
    }

    @Test void zeroFalsePositivesOnResourceCutAndUnsatisfiableCover() {
        // S3 resource-cut: raw = 23 < 24 required picks.
        CraftGraph<String> cut = buildExactCoverGraph(24, 384, 20261106L, 23, true);
        CraftPlan<String> cutPlan = CraftPlannerV2.plan(cut, "target", 1);
        assertFalse(cutPlan.feasible(), "resource-cut must remain infeasible");
        assertNull(JointProductExactCoverRecovery.tryPlan(cut, "target", 1, w -> true));

        // Combinatorially unsatisfiable even with raw = 3:
        // Need e0..e5 (6 elements), every recipe covers 2 elements, but all available recipes
        // share e0 so 3 firings can never cover all 6 distinct elements.
        var builder = CraftGraph.<String>builder().stock("raw", 3);
        int[][] impossibleSets = {{0, 1}, {0, 2}, {0, 3}, {0, 4}, {0, 5}};
        for (int i = 0; i < impossibleSets.length; i++) {
            Object src = new Object();
            addMultiViewRecipe(builder, List.of(CraftInput.of("raw", 1)),
                    List.of(CraftOutput.of("pick", 1),
                            CraftOutput.of("e" + impossibleSets[i][0], 1),
                            CraftOutput.of("e" + impossibleSets[i][1], 1)),
                    src, 1);
        }
        var targetInputs = new ArrayList<CraftInput<String>>();
        targetInputs.add(CraftInput.of("pick", 3));
        for (int e = 0; e < 6; e++) targetInputs.add(CraftInput.of("e" + e, 1));
        builder.pattern(new CraftPattern<>("target", 1, targetInputs, "root"));
        CraftGraph<String> unsat = builder.build();

        CraftPlan<String> unsatPlan = CraftPlannerV2.plan(unsat, "target", 1);
        assertFalse(unsatPlan.feasible(), "combinatorially unsatisfiable cover must remain infeasible");
    }

    @Test void solvesSingleAnchorAndPureElementCoverWithoutPickAnchor() {
        // Case 1: Single-anchor graph (only registered under "pick", patternsFor("element/i") is empty).
        CraftGraph<String> singleAnchor = buildExactCoverGraph(6, 24, 42L, 6, false);
        CraftPlan<String> plan1 = JointProductExactCoverRecovery.tryPlan(singleAnchor, "target", 1, w -> true);
        assertNotNull(plan1);
        assertTrue(plan1.feasible());
        assertEquals(6L, plan1.usedStock().get("raw"));
        assertEquals(BigInteger.valueOf(7), plan1.executionCount());

        // Case 2: Pure element cover without any shared "pick" item (each supplier must anchor on an element).
        var builder = CraftGraph.<String>builder().stock("raw", 3);
        // Decoys sharing e0
        addMultiViewRecipe(builder, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("e0", 1), CraftOutput.of("e3", 1)), new Object(), 1);
        addMultiViewRecipe(builder, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("e0", 1), CraftOutput.of("e5", 1)), new Object(), 1);
        // True disjoint cover: {e0,e1}, {e2,e3}, {e4,e5}
        for (int g = 0; g < 3; g++) {
            addMultiViewRecipe(builder, List.of(CraftInput.of("raw", 1)),
                    List.of(CraftOutput.of("e" + (2 * g), 1), CraftOutput.of("e" + (2 * g + 1), 1)),
                    new Object(), 1);
        }
        var targetInputs = new ArrayList<CraftInput<String>>();
        for (int e = 0; e < 6; e++) targetInputs.add(CraftInput.of("e" + e, 1));
        builder.pattern(new CraftPattern<>("target", 1, targetInputs, "root"));
        CraftGraph<String> pureCover = builder.build();

        CraftPlan<String> plan2 = CraftPlannerV2.plan(pureCover, "target", 1);
        assertTrue(plan2.feasible());
        assertEquals(3L, plan2.usedStock().get("raw"));
        assertEquals(BigInteger.valueOf(4), plan2.executionCount());
        assertNotNull(MaterialDagReplay.tryPlan(pureCover, plan2.firings(), "target", 1));
    }

    @Test void distinguishesFuzzyExpansionsSharingSourceWithDifferentInputs() {
        // Two fuzzy expansions of the same AE2 recipe source object consume different leaves (rawA vs rawB).
        Object sharedFuzzySource = new Object();
        var expA = CraftPattern.weighted("e0", 1, List.of(CraftInput.of("rawA", 1)),
                List.of(CraftOutput.of("e1", 1)), sharedFuzzySource, 1);
        var expB = CraftPattern.weighted("e2", 1, List.of(CraftInput.of("rawB", 1)),
                List.of(CraftOutput.of("e3", 1)), sharedFuzzySource, 1);
        // Also add a decoy consuming rawA to ensure both expansions are needed.
        var decoy = CraftPattern.weighted("e0", 1, List.of(CraftInput.of("rawA", 1)),
                List.of(CraftOutput.of("e2", 1)), new Object(), 1);
        var root = new CraftPattern<>("target", 1, List.of(
                CraftInput.of("e0", 1), CraftInput.of("e1", 1),
                CraftInput.of("e2", 1), CraftInput.of("e3", 1)), "root");
        CraftGraph<String> graph = CraftGraph.<String>builder()
                .stock("rawA", 1).stock("rawB", 1)
                .pattern(decoy).pattern(expA).pattern(expB).pattern(root)
                .build();

        CraftPlan<String> plan = JointProductExactCoverRecovery.tryPlan(graph, "target", 1, w -> true);
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertEquals(1L, plan.firings().get(expA));
        assertEquals(1L, plan.firings().get(expB));
        assertEquals(1L, plan.usedStock().get("rawA"));
        assertEquals(1L, plan.usedStock().get("rawB"));
    }

    @Test void respectsNodeLimitBudgetExhaustionAndExternalCancellation() {
        CraftGraph<String> graph = buildExactCoverGraph(12, 96, 20261106L, 12, true);

        // Node limit = 2 cannot reach depth 12: must return null safely.
        assertNull(JointProductExactCoverRecovery.tryPlan(graph, "target", 1, 2, w -> true));

        // Exhausted shared work budget: returns null safely.
        AtomicInteger rem = new AtomicInteger(5);
        assertNull(JointProductExactCoverRecovery.tryPlan(graph, "target", 1, w -> {
            if (w > rem.get()) return false;
            rem.addAndGet(-w);
            return true;
        }));

        // External cancellation must propagate.
        PlanningAttemptContext expired = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return System.nanoTime() - 1L; }
            @Override public void checkpoint() { throw new PlanningExitException("cancelled"); }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try (var ignored = PlanningCancellation.bind(expired)) {
            assertThrows(PlanningExitException.class,
                    () -> JointProductExactCoverRecovery.tryPlan(graph, "target", 1, w -> true));
        }
    }

    @Test void reassignsPrimaryViewsForThreeRecipeR1R2R3Regression() {
        // Exact three-recipe example from docs/planner-tbv2-optimization-review.zh-CN.md:
        // R1: raw -> A, B, D1 (views: A, B)
        // R2: raw -> A, C, D2 (views: A, C)
        // R3: raw -> A, C, D3 (views: A, C)
        // Greedy assigns R1->A, R2->C and gets stuck on R3; reassigning R1->B frees A for R3 (or B/A/C).
        var builder = CraftGraph.<String>builder().stock("raw", 3);
        Object src1 = new Object(), src2 = new Object(), src3 = new Object();
        addSelectedAnchorViews(builder, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("B", 1), CraftOutput.of("D1", 1)),
                List.of("A", "B"), src1, 1);
        addSelectedAnchorViews(builder, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("C", 1), CraftOutput.of("D2", 1)),
                List.of("A", "C"), src2, 1);
        addSelectedAnchorViews(builder, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("C", 1), CraftOutput.of("D3", 1)),
                List.of("A", "C"), src3, 1);
        var root = new CraftPattern<>("target", 1, List.of(
                CraftInput.of("A", 1), CraftInput.of("B", 1), CraftInput.of("C", 1),
                CraftInput.of("D1", 1), CraftInput.of("D2", 1), CraftInput.of("D3", 1)), "root");
        CraftGraph<String> graph = builder.pattern(root).build();

        CraftPlan<String> plan = JointProductExactCoverRecovery.tryPlan(graph, "target", 1, w -> true);
        assertNotNull(plan, "recovery must solve R1/R2/R3 via bounded view reassignment");
        assertTrue(plan.feasible());
        assertTrue(plan.missing().isEmpty());
        assertEquals(3L, plan.usedStock().get("raw"));
        assertEquals(BigInteger.valueOf(4), plan.executionCount());

        var seenSources = new IdentityHashMap<Object, Long>();
        for (var entry : plan.firings().entrySet()) {
            assertEquals(1L, entry.getValue());
            assertNull(seenSources.put(entry.getKey().source(), entry.getValue()),
                    "physical recipe emitted through multiple views");
        }
        assertEquals(4, seenSources.size());

        CraftPlan<String> replayed = MaterialDagReplay.tryPlan(graph, plan.firings(), "target", 1);
        assertNotNull(replayed);
        assertTrue(replayed.feasible());
        CraftPlan<String> safe = UnorderedByproductSafety.protect(graph, replayed, "target", 1);
        assertTrue(safe.feasible());
        assertTrue(safe.missing().isEmpty());
    }

    @Test void reassignsMultiFiringViewsUsingExactHeadroomAndMultiOccupierBacktracking() {
        // Case 1: Multi-occupier eviction under times > 1.
        // R1 (times=2, views A/B), R2 (times=2, views A/C), R3 (times=4, views A/X).
        // Headroom: A=4, B=2, C=2, X=1. Greedy puts R1->A and R2->A (leaving A=0);
        // placing R3 (req=4 on A, req=4 > 1 on X) requires evicting BOTH R1->B and R2->C.
        var b1 = CraftGraph.<String>builder().stock("raw", 8);
        Object s1 = new Object(), s2 = new Object(), s3 = new Object();
        addSelectedAnchorViews(b1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("B", 1), CraftOutput.of("D1", 1)),
                List.of("A", "B"), s1, 1);
        addSelectedAnchorViews(b1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("C", 1), CraftOutput.of("D2", 1)),
                List.of("A", "C"), s2, 1);
        addSelectedAnchorViews(b1, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("X", 1), CraftOutput.of("D3", 1)),
                List.of("A", "X"), s3, 1);
        b1.pattern(new CraftPattern<>("target", 1, List.of(
                CraftInput.of("A", 4), CraftInput.of("B", 2), CraftInput.of("C", 2),
                CraftInput.of("X", 1), CraftInput.of("D1", 2), CraftInput.of("D2", 2),
                CraftInput.of("D3", 4)), "root"));
        CraftGraph<String> multiEvictGraph = b1.build();

        CraftPlan<String> plan1 = JointProductExactCoverRecovery.tryPlan(multiEvictGraph, "target", 1, w -> true);
        assertNotNull(plan1, "must evict both R1 and R2 to satisfy R3 multi-firing headroom");
        assertTrue(plan1.feasible());
        assertEquals(8L, plan1.usedStock().get("raw"));
        assertEquals(BigInteger.valueOf(9), plan1.executionCount());
        var seen1 = new IdentityHashMap<Object, String>();
        for (var e : plan1.firings().entrySet()) {
            assertNull(seen1.put(e.getKey().source(), e.getKey().output()));
        }
        assertEquals("B", seen1.get(s1));
        assertEquals("C", seen1.get(s2));
        assertEquals("A", seen1.get(s3));
        assertNotNull(MaterialDagReplay.tryPlan(multiEvictGraph, plan1.firings(), "target", 1));

        // Case 2: Non-unit primaryAmount headroom (times - 1) * primaryAmount + 1.
        // R1: raw -> A(2), B(1), D1(1), views [A, B], times=2 => req(A)=3, req(B)=2.
        // R2: raw -> A(2), C(1), D2(1), views [A, C], times=2 => req(A)=3, req(C)=2.
        // R3: raw -> A(2), X(1), D3(1), views [A, X], times=2 => req(A)=3, req(X)=2.
        // With A=4, B=2, C=2, X=1: greedy picks R1->A (rem 1), R2->C (rem 0), stuck on R3;
        // reassigning R1->B frees 3 on A so R3->A fits (4-3=1).
        CraftGraph<String> nonUnitFeasible = buildNonUnitHeadroomGraph(4);
        CraftPlan<String> plan2 = JointProductExactCoverRecovery.tryPlan(nonUnitFeasible, "target", 1, w -> true);
        assertNotNull(plan2, "must reassign R1->B to fit R3->A with (2-1)*2+1=3 headroom");
        assertTrue(plan2.feasible());
        assertEquals(6L, plan2.usedStock().get("raw"));
        CraftPlan<String> replay2 = MaterialDagReplay.tryPlan(nonUnitFeasible, plan2.firings(), "target", 1);
        assertNotNull(replay2);
        assertTrue(UnorderedByproductSafety.protect(nonUnitFeasible, replay2, "target", 1).feasible());

        // Exact boundary: with A=2 (< req(A) = (2-1)*2+1 = 3) and X=1 (< req(X) = 2), R3 has NO legal view -> 0 false positive.
        CraftGraph<String> nonUnitTight = buildNonUnitHeadroomGraph(2);
        assertNull(JointProductExactCoverRecovery.tryPlan(nonUnitTight, "target", 1, w -> true),
                "headroom A=2 < (times-1)*primaryAmount+1 = 3 must return null (0 false positive)");
    }

    @Test void reassignmentRespectsBudgetExhaustionAndHasZeroFalsePositivesWhenInfeasible() {
        // 1. Pigeonhole infeasible views: 3 forced physical recipes all limited to views [A, B]
        //    with unit headroom A=1, B=1 -> 0 false positives.
        var bInfeas = CraftGraph.<String>builder().stock("raw", 3);
        for (int i = 1; i <= 3; i++) {
            addSelectedAnchorViews(bInfeas, List.of(CraftInput.of("raw", 1)),
                    List.of(CraftOutput.of("A", 1), CraftOutput.of("B", 1), CraftOutput.of("D" + i, 1)),
                    List.of("A", "B"), new Object(), 1);
        }
        bInfeas.pattern(new CraftPattern<>("target", 1, List.of(
                CraftInput.of("A", 1), CraftInput.of("B", 1),
                CraftInput.of("D1", 1), CraftInput.of("D2", 1), CraftInput.of("D3", 1)), "root"));
        CraftGraph<String> pigeonhole = bInfeas.build();
        assertNull(JointProductExactCoverRecovery.tryPlan(pigeonhole, "target", 1, w -> true),
                "3 recipes sharing only 2 unit-headroom views must return null");

        // 2. Budget exhaustion specifically when entering/running reassignment on R1/R2/R3:
        //    first count work consumed on an unconstrained run, then cut budget by 1 so
        //    DFS reaches verifySolution/reassignment and aborts cleanly with null.
        var bBudget = CraftGraph.<String>builder().stock("raw", 3);
        addSelectedAnchorViews(bBudget, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("B", 1), CraftOutput.of("D1", 1)),
                List.of("A", "B"), new Object(), 1);
        addSelectedAnchorViews(bBudget, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("C", 1), CraftOutput.of("D2", 1)),
                List.of("A", "C"), new Object(), 1);
        addSelectedAnchorViews(bBudget, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 1), CraftOutput.of("C", 1), CraftOutput.of("D3", 1)),
                List.of("A", "C"), new Object(), 1);
        bBudget.pattern(new CraftPattern<>("target", 1, List.of(
                CraftInput.of("A", 1), CraftInput.of("B", 1), CraftInput.of("C", 1),
                CraftInput.of("D1", 1), CraftInput.of("D2", 1), CraftInput.of("D3", 1)), "root"));
        CraftGraph<String> r123 = bBudget.build();

        AtomicInteger totalWork = new AtomicInteger();
        assertNotNull(JointProductExactCoverRecovery.tryPlan(r123, "target", 1, w -> {
            totalWork.addAndGet(w);
            return true;
        }));
        assertTrue(totalWork.get() >= 2);
        AtomicInteger tightRem = new AtomicInteger(totalWork.get() - 1);
        assertNull(JointProductExactCoverRecovery.tryPlan(r123, "target", 1, w -> {
            if (w > tightRem.get()) return false;
            tightRem.addAndGet(-w);
            return true;
        }), "budget exhaustion before/during reassignment must return null safely");
    }

    private static CraftGraph<String> buildNonUnitHeadroomGraph(long demandA) {
        var b = CraftGraph.<String>builder().stock("raw", 6);
        addSelectedAnchorViews(b, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 2), CraftOutput.of("B", 1), CraftOutput.of("D1", 1)),
                List.of("A", "B"), new Object(), 1);
        addSelectedAnchorViews(b, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 2), CraftOutput.of("C", 1), CraftOutput.of("D2", 1)),
                List.of("A", "C"), new Object(), 1);
        addSelectedAnchorViews(b, List.of(CraftInput.of("raw", 1)),
                List.of(CraftOutput.of("A", 2), CraftOutput.of("X", 1), CraftOutput.of("D3", 1)),
                List.of("A", "X"), new Object(), 1);
        b.pattern(new CraftPattern<>("target", 1, List.of(
                CraftInput.of("A", demandA), CraftInput.of("B", 2), CraftInput.of("C", 2),
                CraftInput.of("X", 1), CraftInput.of("D1", 2), CraftInput.of("D2", 2),
                CraftInput.of("D3", 2)), "root"));
        return b.build();
    }

    private static void addSelectedAnchorViews(CraftGraph.Builder<String> builder,
            List<CraftInput<String>> inputs, List<CraftOutput<String>> outputs,
            List<String> anchors, Object source, int cost) {
        for (String anchorKey : anchors) {
            CraftOutput<String> primary = null;
            var sides = new ArrayList<CraftOutput<String>>(outputs.size() - 1);
            for (CraftOutput<String> out : outputs) {
                if (primary == null && anchorKey.equals(out.key())) {
                    primary = out;
                } else {
                    sides.add(out);
                }
            }
            assertNotNull(primary, "anchor not found in outputs: " + anchorKey);
            builder.pattern(CraftPattern.weighted(primary.key(), primary.exactAmount(),
                    inputs, sides, source, cost));
        }
    }

    private static CraftGraph<String> buildExactCoverGraph(int groups, int decoys, long seed,
            long rawStock, boolean registerAllAnchorViews) {
        int count = 3 * groups;
        Random rng = new Random(seed);
        Set<List<Integer>> decoySets = new HashSet<>();
        while (decoySets.size() < decoys) {
            int a = 1 + rng.nextInt(count - 1);
            int b = 1 + rng.nextInt(count - 1);
            if (a == b) continue;
            int lo = Math.min(a, b), hi = Math.max(a, b);
            if (lo == 1 && hi == 2) continue;
            decoySets.add(List.of(0, lo, hi));
        }

        List<List<Integer>> allSubsets = new ArrayList<>(decoySets);
        for (int g = 0; g < groups; g++) {
            allSubsets.add(List.of(3 * g, 3 * g + 1, 3 * g + 2));
        }
        Collections.shuffle(allSubsets, new Random(seed ^ 0x5EEDL));

        var builder = CraftGraph.<String>builder().stock("raw", rawStock);
        for (List<Integer> subset : allSubsets) {
            Object source = new Object();
            var outs = new ArrayList<CraftOutput<String>>(4);
            outs.add(CraftOutput.of("pick", 1));
            for (int elem : subset) outs.add(CraftOutput.of("element/" + elem, 1));
            if (registerAllAnchorViews) {
                addMultiViewRecipe(builder, List.of(CraftInput.of("raw", 1)), outs, source, 1);
            } else {
                builder.pattern(CraftPattern.weighted("pick", 1, List.of(CraftInput.of("raw", 1)),
                        outs.subList(1, outs.size()), source, 1));
            }
        }
        var targetInputs = new ArrayList<CraftInput<String>>(count + 1);
        targetInputs.add(CraftInput.of("pick", groups));
        for (int i = 0; i < count; i++) targetInputs.add(CraftInput.of("element/" + i, 1));
        builder.pattern(CraftPattern.weighted("target", 1, targetInputs, List.of(), new Object(), 1));
        return builder.build();
    }

    private static void addMultiViewRecipe(CraftGraph.Builder<String> builder,
            List<CraftInput<String>> inputs, List<CraftOutput<String>> outputs, Object source, int cost) {
        for (int anchor = 0; anchor < outputs.size(); anchor++) {
            CraftOutput<String> primary = outputs.get(anchor);
            var sides = new ArrayList<CraftOutput<String>>(outputs.size() - 1);
            for (int i = 0; i < outputs.size(); i++) {
                if (i != anchor) sides.add(outputs.get(i));
            }
            builder.pattern(CraftPattern.weighted(primary.key(), primary.exactAmount(),
                    inputs, sides, source, cost));
        }
    }
}
