package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class V3CompatibilityRouteRecoveryTest {
    @Test
    void admitsOnlyStockBackedOrdinaryCyclesAndReplaysTheRecoveredPlan() {
        var graph = CraftGraph.<String>builder()
                .pattern(CraftPattern.weighted("target", 1,
                        List.of(CraftInput.of("B", 1)),
                        List.of(), "target", 1))
                .pattern(CraftPattern.weighted("B", 1,
                        List.of(CraftInput.of("A", 1)),
                        List.of(CraftOutput.of("C", 1)), "b", 1))
                .pattern(CraftPattern.weighted("A", 1,
                        List.of(CraftInput.of("B", 1)),
                        List.of(), "a", 1))
                .stock("A", 1)
                .build();
        var index = PrimaryInputIndex.build(graph, "target");

        assertTrue(V3CompatibilityRouteRecovery.admits(graph, index, 10, 1, 8_192));
        var plan = V3CompatibilityRouteRecovery.tryPlan(
                graph, "target", 1, 10,
                new CraftPlannerV3.Budget(V3CompatibilityRouteRecovery.RESERVE));
        assertNotNull(plan);
        assertTrue(plan.feasible());
        assertTrue(plan.missing().isEmpty());
    }
}
