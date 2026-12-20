package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3SupplyPotentialTest {
    private static boolean shortOf(CraftGraph<String> graph, long amount) {
        return V3SupplyPotential.provesShortage(graph, "target", amount, new CraftPlannerV3.Budget(256));
    }

    @Test
    void exchangeCycleIncludesAllMembersAndExistingTargetStock() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 4, List.of(of("tag", 4), of("dye", 1)))
                .pattern(CraftPattern.tagConversion("target", "tag", null))
                .pattern(CraftPattern.tagConversion("other", "tag", null))
                .stock("dye", 100).stock("target", 2).stock("other", 4).build();
        assertTrue(shortOf(graph, 7));
        assertFalse(shortOf(graph, 6));
        assertFalse(shortOf(graph.withAdditionalStock(Map.of("other", 4L)), 7));
        assertFalse(V3SupplyPotential.provesShortage(graph, "target", 7, new CraftPlannerV3.Budget(2)));
    }

    @Test
    void checksSideSupplyAndRevisitsRoutesWhenAnotherOutputGetsWeight() {
        var builder = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(of("a", 1)))
                .pattern("a", 1, List.of(of("b", 1)))
                .pattern("b", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("a", 1)))
                .stock("ore", 1);
        assertFalse(shortOf(builder.build(), 2));
        assertTrue(shortOf(builder.build(), 3));
        assertFalse(shortOf(builder.pattern("waste", 1, List.of(), List.of(CraftOutput.of("a", 1))).build(), 3));
    }

    @Test
    void jointAssemblyCountsTheSharedInputOnceAndReplaysTheMinimumRefill() {
        var graph = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(of("left", 1), of("right", 1)))
                .pattern("left", 1, List.of(of("ore", 2)), List.of(CraftOutput.of("right", 1)))
                .pattern("right", 1, List.of(of("ore", 1)))
                .stock("ore", 3).stock("target", 1).build();
        var bound = V3SupplyPotential.assemblyBound(graph, "target", 3, new CraftPlannerV3.Budget(128));
        assertEquals(new InfeasibilityCertificate.AssemblyBound<>("ore", 1), bound);
        var result = CraftPlannerV3.solve(graph, "target", 3);
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, result.status());
        var preview = result.planning().plan();
        assertEquals(Map.of("ore", 1L), preview.missing());
        var funded = graph.withAdditionalStock(preview.missing());
        assertNotNull(CraftPlannerV3.replay(funded, preview.firings(), "target", 3));
        assertTrue(CraftPlannerV3.plan(funded, "target", 3).feasible());
        assertNull(V3SupplyPotential.assemblyBound(funded, "target", 3, new CraftPlannerV3.Budget(128)));
    }

    @Test
    void duplicateSlotsChargeStockOnceAndAnOutsideSideProducerCanCloseTheGap() {
        var builder = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(of("part", 1), of("part", 1)))
                .pattern("part", 1, List.of(of("raw", 1)))
                .stock("part", 2).stock("raw", 1);
        var graph = builder.build();
        assertNull(V3SupplyPotential.assemblyBound(graph, "target", 2, new CraftPlannerV3.Budget(7)));
        var bound = V3SupplyPotential.assemblyBound(graph, "target", 2, new CraftPlannerV3.Budget(128));
        assertEquals(new InfeasibilityCertificate.AssemblyBound<>("raw", 1), bound);
        var free = builder.pattern("other", 1, List.of(), List.of(CraftOutput.of("part", 1))).build();
        assertNull(V3SupplyPotential.assemblyBound(free, "target", 2, new CraftPlannerV3.Budget(128)));
    }

    @Test
    void rejectsStatefulOrUnboundedProducersAndCannotProveFromARouteOverride() {
        var graph = CraftGraph.<String>builder().pattern("target", 1, List.of(of("leaf", 1))).build();
        assertFalse(shortOf(graph.withSinglePatternOverride("target", graph.patternsFor("target"), true, false, false), 2));
        assertFalse(shortOf(CraftGraph.<String>builder().pattern("target", 1,
                List.of(CraftInput.returned("mold", 1))).stock("mold", 1).build(), 2));
        assertFalse(shortOf(CraftGraph.<String>builder().pattern("target", Long.MAX_VALUE,
                List.of(of("leaf", 1))).build(), 2));
    }
}
