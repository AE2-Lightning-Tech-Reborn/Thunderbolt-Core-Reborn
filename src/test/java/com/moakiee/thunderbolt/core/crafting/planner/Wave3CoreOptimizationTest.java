package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class Wave3CoreOptimizationTest {

    @Test
    void largeAcyclicMultiRouteDagUpgradesToPrimitivePrimaryInputIndexMatchingFreshBuild() {
        var builder = CraftGraph.<String>builder();
        // Build an acyclic multi-route DAG with > 256 work and no back-edges.
        var rootInputs = new ArrayList<CraftInput<String>>();
        for (int i = 0; i < 80; i++) {
            String mid = "M" + i;
            String rawA = "RA" + i;
            String rawB = "RB" + i;
            builder.pattern(mid, 1, List.of(CraftInput.of(rawA, 1)));
            builder.pattern(mid, 1, List.of(CraftInput.of(rawB, 1)));
            builder.stock(rawA, 10).stock(rawB, 20);
            rootInputs.add(CraftInput.of(mid, 1));
        }
        builder.pattern("ROOT", 1, rootInputs);
        var graph = builder.build();

        var scan = PrimaryInputIndex.scanReachable(graph, "ROOT", 100_000);
        assertNull(scan.deterministicOrdinaryDag());
        assertNotNull(scan.index(), "large acyclic multi-route DAG should retain PrimaryInputIndex");
        assertTrue(scan.index().primitiveKeyIds, "large non-deterministic DAG should upgrade keyIds");

        var fresh = PrimaryInputIndex.build(graph, "ROOT", scan.index().keys.size());
        assertEquals(fresh.keys, scan.index().keys);
        assertEquals(fresh.keyIds, scan.index().keyIds);
        assertEquals(fresh.distancesMap(), scan.distances());
        assertEquals(fresh.patternCount, scan.index().patternCount);
        assertEquals(fresh.inputCount, scan.index().inputCount);
        assertArrayEquals(
                java.util.Arrays.copyOf(fresh.patternStarts, fresh.keys.size() + 1),
                java.util.Arrays.copyOf(scan.index().patternStarts, scan.index().keys.size() + 1));
        assertArrayEquals(
                java.util.Arrays.copyOf(fresh.inputStarts, fresh.patternCount + 1),
                java.util.Arrays.copyOf(scan.index().inputStarts, scan.index().patternCount + 1));
        assertArrayEquals(
                java.util.Arrays.copyOf(fresh.inputKeys, fresh.inputCount),
                java.util.Arrays.copyOf(scan.index().inputKeys, scan.index().inputCount));

        var plan = CraftPlannerV2.plan(graph, "ROOT", 5);
        assertTrue(plan.feasible());
        assertEquals(5L, plan.grossDemand().get("ROOT"));
    }

    @Test
    void conservativeReplenishmentDefersResourceWeightsAndMatchesEagerCompileAcrossThreshold() {
        for (int width : new int[] {8, 96}) {
            var builder = CraftGraph.<String>builder();
            var order = new ArrayList<String>();
            order.add("T");
            var rootInputs = new ArrayList<CraftInput<String>>();
            for (int i = 0; i < width; i++) {
                String mid = "M" + i;
                String raw = "R" + i;
                order.add(mid);
                order.add(raw);
                builder.pattern(mid, 1, List.of(CraftInput.of(raw, 2)));
                builder.stock(raw, 1);
                rootInputs.add(CraftInput.of(mid, 1));
            }
            builder.pattern("T", 1, rootInputs);
            var graph = builder.build();

            Map<String, List<CraftPattern<String>>> byOut = new java.util.HashMap<>();
            Map<String, Integer> ids = width > 64 ? PrimitiveMapOps.newKeyIdMap(order.size()) : new java.util.HashMap<>();
            @SuppressWarnings("unchecked")
            List<CraftPattern<String>>[] byId = (List<CraftPattern<String>>[]) new List<?>[order.size()];
            for (int i = 0; i < order.size(); i++) {
                String k = order.get(i);
                if (width > 64) PrimitiveMapOps.putKeyId(ids, k, i);
                else ids.put(k, i);
                List<CraftPattern<String>> ps = graph.patternsFor(k);
                byOut.put(k, ps);
                byId[i] = ps;
            }

            var lazy = ConservativeReplenishment.compileOrIgnoreByproducts(graph, order, byOut, ids, byId);
            var eager = ConservativeReplenishment.compile(graph, order, byOut);
            assertNotNull(lazy);
            assertNotNull(eager);

            var lazyPlan = lazy.plan("T", 2, Map.of());
            var eagerPlan = eager.plan("T", 2, Map.of());
            assertEquals(eagerPlan, lazyPlan);
            assertFalse(lazyPlan.feasible());
            assertEquals(eager.provesMinimumMissing("T", 2, lazyPlan.missing()),
                    lazy.provesMinimumMissing("T", 2, lazyPlan.missing()));
            assertTrue(lazy.provesMinimumMissing("T", 2, lazyPlan.missing()));
            assertEquals(eager.minimumSupply("T", 2, lazyPlan.missing(), "R0"),
                    lazy.minimumSupply("T", 2, lazyPlan.missing(), "R0"));
            assertEquals(3L, lazy.minimumSupply("T", 2, lazyPlan.missing(), "R0"));
        }
    }

    @Test
    void craftGraphSinglePatternOverridePreservesRoutesAndExactFlags() {
        var bpPattern = new CraftPattern<>("A", 1,
                List.of(CraftInput.of("R", 1)),
                List.of(CraftOutput.of("BP", 1)), "bp");
        var plainPattern = new CraftPattern<>("A", 1, List.of(CraftInput.of("R", 2)), "plain");
        var tagPattern = CraftPattern.tagConversion("R", "TAG", "tag");
        var base = CraftGraph.<String>builder()
                .pattern(bpPattern)
                .pattern(plainPattern)
                .pattern(tagPattern)
                .stock("R", 10)
                .build();
        assertTrue(base.hasByproducts());
        assertTrue(base.hasTagConversions());
        assertFalse(base.hasHostFeedbackSeeds());

        var noByprod = base.withSinglePatternOverride("A", List.of(plainPattern), false, false, true);
        assertEquals(List.of(plainPattern), noByprod.patternsFor("A"));
        assertEquals(List.of(tagPattern), noByprod.patternsFor("TAG"));
        assertFalse(noByprod.hasByproducts());
        assertTrue(noByprod.hasTagConversions());
        var noByprodRoutes = new java.util.HashSet<List<CraftPattern<String>>>();
        noByprod.outputRoutes().forEach(noByprodRoutes::add);
        assertEquals(Set.of(List.of(plainPattern), List.of(tagPattern)), noByprodRoutes);

        var removedA = base.withSinglePatternOverride("A", List.of(), false, false, true);
        assertEquals(List.of(), removedA.patternsFor("A"));
        var removedARoutes = new java.util.HashSet<List<CraftPattern<String>>>();
        removedA.outputRoutes().forEach(removedARoutes::add);
        assertEquals(Set.of(List.of(tagPattern)), removedARoutes);
        assertFalse(removedA.hasByproducts());
        assertTrue(removedA.hasTagConversions());
    }

    @Test
    void lazyCapacityOrderAndIndexedLongMapMatchAcrossLargeMultiRouteGraph() {
        var builder = CraftGraph.<String>builder();
        var rootInputs = new ArrayList<CraftInput<String>>();
        // 80 multi-route outputs (> LARGE_THRESHOLD = 64) so PrimitiveMapOps + LazyCapacityOrderMap run.
        for (int i = 0; i < 80; i++) {
            String mid = "N" + i;
            String low = "L" + i;
            String high = "H" + i;
            builder.pattern(mid, 1, List.of(CraftInput.of(low, 1)));
            builder.pattern(mid, 1, List.of(CraftInput.of(high, 1)));
            builder.stock(low, 2).stock(high, 50);
            if (i < 5) rootInputs.add(CraftInput.of(mid, 1));
        }
        builder.pattern("TOP", 1, rootInputs);
        var graph = builder.build();

        var session = new CraftPlannerV2.PlanningSession<String>();
        var first = CraftPlannerV2.planDetailed(graph, "TOP", 10, session);
        var second = CraftPlannerV2.planDetailed(graph, "TOP", 20, session);
        assertTrue(first.plan().feasible());
        assertTrue(second.plan().feasible());
        // Must pick high-stock routes H0..H4 for both probes.
        for (int i = 0; i < 5; i++) {
            assertEquals(10L, first.plan().usedStock().getOrDefault("H" + i, 0L));
            assertEquals(20L, second.plan().usedStock().getOrDefault("H" + i, 0L));
        }
    }
}
