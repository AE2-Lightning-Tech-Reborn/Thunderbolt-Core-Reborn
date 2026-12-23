package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.PositiveFeedbackIndex;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class V3FixedFeedbackTest {
    private static CraftPlannerV2.PlanningSession<String> prepare(CraftGraph<String> graph) {
        var session = new CraftPlannerV2.PlanningSession<String>();
        session.refineMissing = session.optimizeFeasible = false;
        session.reachableWork(graph, "X");
        session.bind(graph, "X", 8192, 8192, 8192);
        CraftPlannerV2.allocateFixed(session, 2, 4096, CraftPlannerV2.AllocationOrder.DEFAULT);
        return session;
    }

    @Test
    void checksEveryRefillButSkipsConsumersReachableOnlyThroughAByproduct() {
        var target = new CraftPattern<>("X", 1, List.of(of("A", 1)),
                List.of(new CraftOutput<>("C", 1), new CraftOutput<>("side", 1)), null);
        var side = new CraftPattern<>("side", 1, List.of(of("D", 1)),
                List.of(new CraftOutput<>("E", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(target).pattern(side)
                .pattern(new CraftPattern<>("A", 1, List.of(of("C", 1)), null))
                .pattern(new CraftPattern<>("A", 2, List.of(of("C", 1)), null))
                .pattern(new CraftPattern<>("D", 2, List.of(of("E", 1)), null))
                .stock("A", 1).build();
        var full = new IdentityHashMap<CraftPattern<String>, Set<String>>();
        PositiveFeedbackIndex.scan(graph, "X", full);
        assertEquals(Set.of("E"), full.remove(side));
        assertEquals(Set.of("C"), full.get(target));
        var source = prepare(graph);
        var ready = source.defaultPreparation();
        assertEquals(1, ready.uncutPositiveFeedbackOutputs.size());
        assertEquals(full.get(target), ready.uncutPositiveFeedbackOutputs.get(target));
        assertEquals(Set.of("C"), ready.suppressedPositiveFeedbackOutputs.get(target));

        var added = Map.of("A", 1L);
        var overlay = graph.withAdditionalOrdinaryStock(added);
        var local = new CraftPlannerV2.PlanningSession<String>();
        local.prepareSupplyProbe(source, overlay, added);
        local.refineMissing = local.optimizeFeasible = false;
        local.bind(overlay, "X", 8192, 8192, 8192);
        var result = CraftPlannerV2.allocateFixed(local, 2, 4096, CraftPlannerV2.AllocationOrder.DEFAULT);
        assertTrue(result.plan().feasible());
        assertSame(ready.uncutPositiveFeedbackOutputs, local.defaultPreparation().uncutPositiveFeedbackOutputs);
        assertEquals(1L, graph.stock("A"));
    }

    @Test
    void aCutRefillCannotKeepAByproductSuppressed() {
        var target = new CraftPattern<>("X", 1, List.of(of("A", 1)),
                List.of(new CraftOutput<>("C", 1)), null);
        var graph = CraftGraph.<String>builder().pattern(target)
                .pattern(new CraftPattern<>("A", 2, List.of(of("C", 1), of("X", 1)), null))
                .pattern(new CraftPattern<>("A", 1, List.of(of("C", 1)), null))
                .stock("A", 1).build();
        var ready = prepare(graph).defaultPreparation();
        assertEquals(Set.of("C"), ready.uncutPositiveFeedbackOutputs.get(target));
        assertFalse(ready.suppressedPositiveFeedbackOutputs.containsKey(target));
    }
}
