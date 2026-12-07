package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Exercises PreparedGraph compact integer indexing, lazy static feature caches,
 * sparse paged linearPassState across page boundaries, and primitive diagnostic unit costs.
 */
class PreparedGraphIndexAndPagedLinearTest {

    @Test
    void preparedGraphCachesStaticFeaturesLazilyAndMatchesFreshSession() throws Exception {
        // Two equivalent routes for M (same raw footprint) and two distinct routes for T.
        var graph = CraftGraph.<String>builder()
                .pattern("M", 1, List.of(CraftInput.of("rawA", 1)))
                .pattern("M", 1, List.of(CraftInput.of("rawA", 1)))
                .pattern("T", 1, List.of(CraftInput.of("M", 1), CraftInput.of("rawB", 2)))
                .pattern("T", 1, List.of(CraftInput.of("M", 1), CraftInput.of("rawC", 1)))
                .stock("rawA", 5L)
                .stock("rawB", 4L)
                .stock("rawC", 3L)
                .build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.optimizeFeasible = false;

        // Linear success must not eagerly compute material footprints or static feature caches.
        var linearRes = CraftPlannerV2.planDetailed(graph, "T", 2, session);
        assertTrue(linearRes.plan().feasible());
        Object prepared = onlyPrepared(session);
        assertNull(field(prepared, "materialFootprintByPattern"));
        assertNull(field(prepared, "contendedById"));
        assertNull(field(prepared, "distinctBranchesById"));
        assertNotNull(field(prepared, "itemToId"));
        assertNotNull(field(prepared, "patternsById"));
        assertNotNull(field(prepared, "capacityById"));

        // Demand requiring route split / fallback triggers lazy caches and matches fresh sessions.
        for (long amount : new long[] {4, 6, 3, 6}) {
            var freshSession = new CraftPlannerV2.PlanningSession<String>();
            freshSession.optimizeFeasible = false;
            var fresh = CraftPlannerV2.planDetailed(graph, "T", amount, freshSession);
            var reused = CraftPlannerV2.planDetailed(graph, "T", amount, session);
            assertEquals(fresh.plan(), reused.plan(), "amount=" + amount);
            assertEquals(fresh.diagnostics().equivalentRoutesPruned(),
                    reused.diagnostics().equivalentRoutesPruned(), "pruned amount=" + amount);
        }
        assertSame(prepared, onlyPrepared(session));
        assertNotNull(field(prepared, "contendedById"));
    }

    @Test
    void pagedLinearPassHandlesMultiPageDemandsByproductsCatalystsAndShortages() {
        // > 160 items (> 2 pages of 64) with sparse active cone, byproduct reuse, surplus, and shared catalyst.
        var builder = CraftGraph.<String>builder();
        int totalNodes = 160;
        for (int i = 0; i < totalNodes; i++) {
            builder.pattern("unused_" + i, 1, List.of(CraftInput.of("unused_raw_" + i, 1)));
        }
        List<CraftInput<String>> topInputs = new ArrayList<>();
        // Include a chain across page boundaries with shared unchanged catalyst and byproduct reuse.
        for (int i = 0; i < 80; i++) {
            String item = "active_" + i;
            String raw = "raw_" + i;
            if (i == 0) {
                // Produces 2 of active_0 plus 1 reusable byproduct "shared_bp".
                builder.pattern(item, 2,
                        List.of(CraftInput.of(raw, 1), CraftInput.returned("cat", 1)),
                        List.of(CraftOutput.of("shared_bp", 1)));
            } else if (i == 75) {
                // Consumes the reusable byproduct produced on page 0.
                builder.pattern(item, 1,
                        List.of(CraftInput.of("shared_bp", 1), CraftInput.returned("cat", 1)));
            } else {
                builder.pattern(item, 1, List.of(CraftInput.of(raw, 1)));
            }
            builder.stock(raw, 10L);
            topInputs.add(CraftInput.of(item, 1));
        }
        builder.pattern("target", 1, topInputs);
        builder.stock("cat", 1L);
        CraftGraph<String> graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.optimizeFeasible = false;
        CraftPlan<String> feasible = CraftPlannerV2.planDetailed(graph, "target", 1, session).plan();
        assertTrue(feasible.feasible());
        assertEquals(1L, feasible.usedStock().get("cat"));
        assertFalse(feasible.usedStock().containsKey("shared_bp"));

        // Shortage probe exercises multi-route diagnostic unit costs on the indexed PreparedGraph path.
        var shortageBuilder = CraftGraph.<String>builder();
        for (int i = 0; i < 140; i++) {
            shortageBuilder.pattern("pad_" + i, 1, List.of(CraftInput.of("pad_raw_" + i, 1)));
        }
        shortageBuilder.pattern("T", 1, List.of(CraftInput.of("X", 1)));
        shortageBuilder.pattern("X", 1, List.of(CraftInput.of("raw_heavy", 9)));
        shortageBuilder.pattern("X", 1, List.of(CraftInput.of("raw_light", 2)));
        CraftGraph<String> shortageGraph = shortageBuilder.build();
        CraftPlan<String> missing = CraftPlannerV2.planDetailed(shortageGraph, "T", 3).plan();
        assertFalse(missing.feasible());
        assertEquals(Map.of("raw_light", 6L), missing.missing());
    }

    @Test
    void lazyDiagnosticUnitCostsMaterializedMapMatchesIndexedSweep() throws Exception {
        var graph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("A", 2), CraftInput.of("B", 1)))
                .pattern("A", 1, List.of(CraftInput.of("raw1", 3)))
                .pattern("A", 1, List.of(CraftInput.of("raw2", 5)))
                .pattern("B", 2, List.of(CraftInput.of("raw1", 4)))
                .build();
        var session = new CraftPlannerV2.PlanningSession<String>();
        session.optimizeFeasible = false;
        CraftPlannerV2.planDetailed(graph, "T", 1, session);
        Object prepared = onlyPrepared(session);

        Class<?> diagnosticsType = Class.forName(CraftPlannerV2.class.getName() + "$DiagnosticsCollector");
        Class<?> searchBudgetType = Class.forName(CraftPlannerV2.class.getName() + "$SearchBudget");
        var diagCtor = diagnosticsType.getDeclaredConstructor(
                int.class, int.class, CraftPlannerV2.PlanningSession.class);
        diagCtor.setAccessible(true);
        var plannerCtor = CraftPlannerV2.class.getDeclaredConstructor(prepared.getClass(), int.class,
                searchBudgetType, BoundedIntegerLinearSolver.WorkBudget.class, diagnosticsType);
        plannerCtor.setAccessible(true);
        Object planner = plannerCtor.newInstance(prepared, 1, null, null,
                diagCtor.newInstance(1, 1, session));

        @SuppressWarnings("unchecked")
        List<String> order = field(prepared, "order");
        Class<?> lazyClass = Class.forName(CraftPlannerV2.class.getName() + "$LazyDiagnosticUnitCosts");
        var lazyCtor = lazyClass.getDeclaredConstructor(CraftPlannerV2.class, List.class);
        lazyCtor.setAccessible(true);
        @SuppressWarnings("unchecked")
        Supplier<Map<String, Long>> lazy = (Supplier<Map<String, Long>>) lazyCtor.newInstance(planner, order);

        Map<String, Long> costs = lazy.get();
        assertSame(costs, lazy.get());
        assertEquals(1L, costs.get("raw1"));
        assertEquals(1L, costs.get("raw2"));
        assertEquals(3L, costs.get("A"));
        assertEquals(4L, costs.get("B"));
        assertEquals(10L, costs.get("T"));

        Method rawCost = lazyClass.getDeclaredMethod("rawCost", CraftPattern.class, long.class);
        rawCost.setAccessible(true);
        CraftPattern<String> top = graph.patternsFor("T").get(0);
        assertEquals(20L, (long) rawCost.invoke(lazy, top, 2L));
    }

    @Test
    void allocationRepairReusesReplayIndexAcrossPagesAndHandlesReorderedByproducts() {
        // Build a sparse graph (> 160 items across 3 pages) where byproduct scheduling reorders
        // the topological order and contended routes require allocationRepair route splitting.
        var repairBuilder = CraftGraph.<String>builder();
        for (int i = 0; i < 140; i++) {
            repairBuilder.pattern("pad_" + i, 1, List.of(CraftInput.of("pad_raw_" + i, 1)));
        }
        repairBuilder.pattern("T", 1, List.of(
                CraftInput.of("bp_user", 1),
                CraftInput.of("P", 1),
                CraftInput.of("M1", 3),
                CraftInput.of("M2", 3)));
        repairBuilder.pattern("bp_user", 1, List.of(CraftInput.of("bp", 1)));
        repairBuilder.pattern("bp", 1, List.of(CraftInput.of("raw_bp_fallback", 5)));
        repairBuilder.pattern("P", 1,
                List.of(CraftInput.of("raw_p", 1)),
                List.of(CraftOutput.of("bp", 1)));
        // M1 has two routes: cheap shared_raw (capacity 4) and alt_raw (capacity 4).
        // M2 only uses shared_raw (needs 3). Naive pass gives M1 all 3 from shared_raw, starving M2.
        // allocationRepair must split M1 so M2 gets 3 shared_raw and M1 uses alt_raw (or 1+2).
        repairBuilder.pattern("M1", 1, List.of(CraftInput.of("shared_raw", 1)));
        repairBuilder.pattern("M1", 1, List.of(CraftInput.of("alt_raw", 1)));
        repairBuilder.pattern("M2", 1, List.of(CraftInput.of("shared_raw", 1)));
        repairBuilder.stock("raw_p", 1L);
        repairBuilder.stock("shared_raw", 4L);
        repairBuilder.stock("alt_raw", 2L);
        CraftGraph<String> graph = repairBuilder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.optimizeFeasible = false;
        CraftPlan<String> plan = CraftPlannerV2.planDetailed(graph, "T", 1, session).plan();
        assertTrue(plan.feasible());
        assertEquals(1L, plan.usedStock().get("raw_p"));
        assertEquals(4L, plan.usedStock().get("shared_raw"));
        assertEquals(2L, plan.usedStock().get("alt_raw"));
        assertFalse(plan.usedStock().containsKey("raw_bp_fallback"));
        assertEquals(1L, plan.grossDemand().get("T"));
        assertEquals(3L, plan.grossDemand().get("M1"));
        assertEquals(3L, plan.grossDemand().get("M2"));
        assertEquals(4L, plan.grossDemand().get("shared_raw"));
        assertEquals(2L, plan.grossDemand().get("alt_raw"));
        assertTrue(plan.missing().isEmpty());

        // Insufficient stock on the same graph must report accurate shortage without crashing.
        var shortageGraph = graph.withStockLimits(Map.of(
                "raw_p", 1L, "shared_raw", 3L, "alt_raw", 1L));
        CraftPlan<String> shortage = CraftPlannerV2.planDetailed(shortageGraph, "T", 1).plan();
        assertFalse(shortage.feasible());
        assertFalse(shortage.missing().isEmpty());
    }

    @Test
    void allocationRepairHandlesDuplicatePatternObjectRegistration() {
        // Register the exact same CraftPattern object twice for "M1" and verify firing,
        // grossDemand, and shortage accounting remain exact.
        CraftPattern<String> dupShared = new CraftPattern<>(
                "M1", 1, List.of(CraftInput.of("shared_raw", 1)), List.of());
        CraftPattern<String> alt = new CraftPattern<>(
                "M1", 1, List.of(CraftInput.of("alt_raw", 1)), List.of());
        CraftPattern<String> m2 = new CraftPattern<>(
                "M2", 1, List.of(CraftInput.of("shared_raw", 1)), List.of());
        CraftPattern<String> top = new CraftPattern<>(
                "T", 1, List.of(CraftInput.of("M1", 3), CraftInput.of("M2", 3)), List.of());

        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(top)
                .pattern(dupShared)
                .pattern(dupShared)
                .pattern(alt)
                .pattern(m2)
                .stock("shared_raw", 4L)
                .stock("alt_raw", 2L)
                .build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        session.optimizeFeasible = false;
        CraftPlan<String> plan = CraftPlannerV2.planDetailed(graph, "T", 1, session).plan();
        assertTrue(plan.feasible());
        assertEquals(1L, plan.firings().get(top));
        assertEquals(3L, plan.firings().get(m2));
        long m1Total = plan.firings().getOrDefault(dupShared, 0L)
                + plan.firings().getOrDefault(alt, 0L);
        assertEquals(3L, m1Total);
        assertEquals(1L, plan.firings().get(dupShared));
        assertEquals(2L, plan.firings().get(alt));
        assertEquals(4L, plan.usedStock().get("shared_raw"));
        assertEquals(2L, plan.usedStock().get("alt_raw"));
        assertEquals(4L, plan.grossDemand().get("shared_raw"));
        assertEquals(2L, plan.grossDemand().get("alt_raw"));
        assertTrue(plan.missing().isEmpty());
    }

    @Test
    void diagnosticRouteSharedInputCacheMatchesReferenceAndHandlesDuplicatesAndReturnedInputs() throws Exception {
        // Test 1: Two-route fast path: repeated consumed slots in one recipe do not count as shared,
        // returned catalysts do not count as shared, and a true shared input picks the cheaper route.
        CraftGraph<String> twoRouteGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(
                        CraftInput.of("dup_only", 1), CraftInput.of("dup_only", 1),
                        CraftInput.of("shared", 5), CraftInput.returned("cat", 1)))
                .pattern("T", 1, List.of(
                        CraftInput.of("shared", 2), CraftInput.of("other", 1), CraftInput.returned("cat", 1)))
                .stock("cat", 1L)
                .build();
        var session1 = new CraftPlannerV2.PlanningSession<String>();
        session1.optimizeFeasible = false;
        CraftPlan<String> plan1 = CraftPlannerV2.planDetailed(twoRouteGraph, "T", 3, session1).plan();
        assertFalse(plan1.feasible());
        assertEquals(6L, plan1.missing().get("shared"));
        assertEquals(3L, plan1.missing().get("other"));
        assertNull(plan1.missing().get("dup_only"));

        Object prepared1 = onlyPrepared(session1);
        assertNull(field(prepared1, "sharedDiagnosticInputsByPatternId"),
                "one-shot linear pass should not eagerly allocate full-graph diagnostic cache array");

        // Test 2: Three routes where two share one input and third has disjoint inputs.
        CraftGraph<String> threeRouteGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("s1", 4), CraftInput.of("u1", 1)))
                .pattern("T", 1, List.of(CraftInput.of("s1", 2), CraftInput.of("u2", 1)))
                .pattern("T", 1, List.of(CraftInput.of("u3", 1)))
                .build();
        var session2 = new CraftPlannerV2.PlanningSession<String>();
        session2.optimizeFeasible = false;
        CraftPlan<String> plan2 = CraftPlannerV2.planDetailed(threeRouteGraph, "T", 2, session2).plan();
        assertFalse(plan2.feasible());
        // r3 uses 0 of shared s1 while r1 uses 8 and r2 uses 4, so r3 strictly dominates on shared inputs.
        assertEquals(2L, plan2.missing().get("u3"));
        assertEquals(1, plan2.missing().size());

        // Test 3: Recursive fallback / commitBestEffort populates and reuses sharedDiagnosticInputsByDistinctId
        // across repeated probes on the same session while keeping results identical to a fresh session.
        CraftGraph<String> fallbackGraph = CraftGraph.<String>builder()
                .pattern("T", 1, List.of(CraftInput.of("M", 1), CraftInput.of("M", 1)))
                .pattern("M", 1, List.of(CraftInput.of("s", 5), CraftInput.of("a", 1), CraftInput.returned("tool", 1)))
                .pattern("M", 1, List.of(CraftInput.of("s", 2), CraftInput.of("b", 1), CraftInput.returned("tool", 1)))
                .stock("tool", 1L)
                .stock("s", 10L)
                .stock("a", 2L)
                .stock("b", 2L)
                .build();
        var sharedSession = new CraftPlannerV2.PlanningSession<String>();
        sharedSession.optimizeFeasible = false;
        CraftPlan<String> firstFallback = CraftPlannerV2.planDetailed(fallbackGraph, "T", 3, sharedSession).plan();
        Object preparedFallback = onlyPrepared(sharedSession);
        Object[][] distinctCache = field(preparedFallback, "sharedDiagnosticInputsByDistinctId");
        assertNotNull(distinctCache, "commitBestEffort path must populate distinct shared-input cache");
        Object[] cachedEntry = null;
        for (Object[] e : distinctCache) {
            if (e != null) {
                cachedEntry = e;
                break;
            }
        }
        assertNotNull(cachedEntry);
        var freshFallbackSession = new CraftPlannerV2.PlanningSession<String>();
        freshFallbackSession.optimizeFeasible = false;
        assertEquals(
                CraftPlannerV2.planDetailed(fallbackGraph, "T", 5, freshFallbackSession).plan(),
                CraftPlannerV2.planDetailed(fallbackGraph, "T", 5, sharedSession).plan());
        assertEquals(firstFallback, CraftPlannerV2.planDetailed(fallbackGraph, "T", 3,
                new CraftPlannerV2.PlanningSession<>()).plan());
    }

    private static Object onlyPrepared(CraftPlannerV2.PlanningSession<?> session) throws Exception {
        Map<?, ?> map = field(session, "preparedByOrientation");
        assertEquals(1, map.size());
        return map.values().iterator().next();
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(owner);
    }
}
