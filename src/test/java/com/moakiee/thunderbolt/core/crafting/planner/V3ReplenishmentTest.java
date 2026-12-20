package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3ReplenishmentTest {
    private static CraftPlan<String> preview(CraftGraph<String> graph, CraftPattern<String> route,
            Map<String, Long> missing) {
        var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(missing), Map.of(route, 1L), "X", 1);
        assertNotNull(ready);
        return MissingRefinement.suppliedPlan(graph, ready, missing, ready);
    }

    @Test
    void cheaperStablePolicyKeepsTheExactStockAndSupportsEveryMemberBundle() {
        var first = CraftPattern.tagConversion("A", 3, "tag", null);
        var last = CraftPattern.tagConversion("B", 2, "tag", null);
        var cut = CraftPattern.weighted("X", 1, List.of(of("a", 1), of("b", 1)), List.of(), "cut", 5);
        var stable = new CraftPattern<>("X", 1, List.of(of("tag", 2), of("fuel", 2)), "stable");
        var graph = CraftGraph.<String>builder().pattern(first).pattern(last).pattern(cut).pattern(stable)
                .stock("fuel", 2).build();
        var current = preview(graph, cut, Map.of("a", 1L, "b", 1L));
        var cheaper = preview(graph, stable, Map.of("tag", 2L));
        var result = V3Replenishment.preferStablePreview(graph, "X", 1, current, cheaper, new CraftPlannerV3.Budget(64));
        assertFalse(result.feasible());
        assertEquals(Map.of("tag", 2L), result.missing());
        assertEquals(Map.of("fuel", 2L), result.usedStock());
        assertEquals(Map.of(stable, 1L), result.firings());
        for (var member : List.of(first, last)) {
            var slot = member.inputs().getFirst();
            var funded = graph.withAdditionalOrdinaryStock(Map.of(slot.key(), 2 * slot.amount()));
            assertNotNull(CraftPlannerV3.replay(funded, Map.of(stable, 1L, member, 2L), "X", 1));
            assertTrue(CraftPlannerV3.plan(funded, "X", 1).feasible());
        }
        assertSame(current, V3Replenishment.preferStablePreview(
                graph, "X", 1, current, cheaper, new CraftPlannerV3.Budget(1)));
    }

    @Test
    void fewerMissingKeysAloneCannotJustifyAChangeOrAllowSelfFunding() {
        var cut = CraftPattern.weighted("X", 1, List.of(of("a", 1), of("b", 1)), List.of(), "cut", 5);
        var equal = CraftPattern.weighted("X", 1, List.of(of("ore", 1)), List.of(), "equal", 5);
        var self = new CraftPattern<>("X", 1, List.of(of("tag", 1)), "self");
        var graph = CraftGraph.<String>builder().pattern(cut).pattern(equal).pattern(self)
                .pattern(CraftPattern.tagConversion("X", "tag", null)).build();
        var current = preview(graph, cut, Map.of("a", 1L, "b", 1L));
        var unsafe = preview(graph, self, Map.of("tag", 1L));
        assertSame(current, V3Replenishment.preferStablePreview(graph, "X", 1, current, unsafe,
                new CraftPlannerV3.Budget(128)));
        assertSame(current, V3Replenishment.preferStablePreview(graph, "X", 1, current,
                preview(graph, equal, Map.of("ore", 1L)), new CraftPlannerV3.Budget(128)));
    }

    @Test
    void anUnderfundedAlternativeCannotReplaceTheOriginalPreview() {
        var cut = CraftPattern.weighted("X", 1, List.of(of("a", 1), of("b", 1)), List.of(), "cut", 5);
        var direct = new CraftPattern<>("X", 1, List.of(of("ore", 2)), "direct");
        var graph = CraftGraph.<String>builder().pattern(cut).pattern(direct).build();
        var current = preview(graph, cut, Map.of("a", 1L, "b", 1L));
        var unfunded = preview(graph.withAdditionalStock(Map.of("ore", 1L)), direct, Map.of("ore", 1L));
        assertSame(current, V3Replenishment.preferStablePreview(
                graph, "X", 1, current, unfunded, new CraftPlannerV3.Budget(128)));
    }
}
