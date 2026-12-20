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
    void rejectsStatefulOrUnboundedProducersAndCannotProveFromARouteOverride() {
        var graph = CraftGraph.<String>builder().pattern("target", 1, List.of(of("leaf", 1))).build();
        assertFalse(shortOf(graph.withSinglePatternOverride("target", graph.patternsFor("target"), true, false, false), 2));
        assertFalse(shortOf(CraftGraph.<String>builder().pattern("target", 1,
                List.of(CraftInput.returned("mold", 1))).stock("mold", 1).build(), 2));
        assertFalse(shortOf(CraftGraph.<String>builder().pattern("target", Long.MAX_VALUE,
                List.of(of("leaf", 1))).build(), 2));
    }
}
