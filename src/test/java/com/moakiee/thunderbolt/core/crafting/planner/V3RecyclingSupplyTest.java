package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3RecyclingSupplyTest {
    private static final long ORDER = 1_000_000;

    private static CraftGraph.Builder<String> circuit(int depth) {
        var source = new Object();
        var inputs = List.of(of("charge", 1), of("fuel", 2));
        var product = new CraftPattern<>("unit", 3, inputs, List.of(CraftOutput.of("spent", 2)), source);
        var refund = new CraftPattern<>("spent", 2, inputs, List.of(CraftOutput.of("unit", 3)), source);
        var builder = CraftGraph.<String>builder().pattern(product).pattern(refund)
                .pattern("charge", 1, List.of(of("spent", 2), of("fuel", 1)))
                .pattern("fuel", 4, List.of());
        String input = "unit";
        for (int i = 0; i < depth; i++) {
            String output = "step" + i;
            builder.pattern(output, 1, List.of(of(input, 1)));
            input = output;
        }
        return builder.pattern("X", 1, List.of(of(input, 1)));
    }

    private static CraftPlan<String> recycle(CraftGraph<String> graph, int work) {
        var budget = new CraftPlannerV3.Budget(work);
        var columns = new V3SupplyColumns<>(graph, PrimaryInputIndex.build(graph, "X"), budget);
        return columns.collect() ? V3RecyclingSupply.tryPlan(columns, ORDER, budget) : null;
    }

    @Test
    void theStartingStateDeterminesExactlyWhichTransferCanBeOmitted() {
        for (boolean charged : List.of(true, false)) {
            var graph = circuit(2).stock(charged ? "charge" : "spent", charged ? 1 : 2).build();
            var plan = recycle(graph, 16_384);
            assertNotNull(plan);
            long batches = Java17Compat.ceilDiv(ORDER, 3L);
            long transfers = charged ? batches - 1 : batches;
            assertEquals(batches, plan.firings().get(graph.patternsFor("unit").get(0)));
            assertFalse(plan.firings().containsKey(graph.patternsFor("spent").get(0)));
            assertEquals(transfers, plan.firings().get(graph.patternsFor("charge").get(0)));
            assertEquals(Java17Compat.ceilDiv(2 * batches + transfers, 4L),
                    plan.firings().get(graph.patternsFor("fuel").get(0)));
            assertEquals(charged ? Map.of("charge", 1L) : Map.of("spent", 2L), plan.usedStock());
        }
    }

    @Test
    void buysARealStarterAndDoesNotTreatPartialOrAbsentStockAsOne() {
        var builder = circuit(1).pattern("charge", 1, List.of(of("starter", 3)));
        assertNull(recycle(builder.build(), 16_384));
        assertNull(recycle(builder.stock("starter", 2).build(), 16_384));
        var graph = builder.stock("starter", 1).build();
        var plan = recycle(graph, 16_384);
        assertNotNull(plan);
        assertEquals(Map.of("starter", 3L), plan.usedStock());
        assertEquals(1L, plan.firings().get(Java17Compat.last(graph.patternsFor("charge"))));
        assertNull(recycle(graph, 1));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> recycle(graph, 16_384));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aLongAcyclicBillDoesNotEnlargeTheFeedbackCore() {
        var graph = circuit(90).stock("charge", 1).build();
        var plan = recycle(graph, 16_384);
        assertNotNull(plan);
        assertTrue(plan.firings().size() > V3ResidualProof.MAX_RECIPES);
        assertEquals(Map.of("charge", 1L), plan.usedStock());
        assertNull(MaterialDagReplay.tryFeedbackPlan(graph, plan.firings(), "X", ORDER,
                new CraftPlannerV3.Budget(32)));
        assertNull(recycle(circuit(V3ResidualProof.MAX_SLOTS / 2).stock("charge", 1).build(), 16_384));
    }

    @Test
    void aBalancedButUnstartedCircuitCannotBorrowFromAnotherComponent() {
        var builder = circuit(70).stock("charge", 1);
        var graph = builder.build();
        var plan = recycle(graph, 16_384);
        assertNotNull(plan);
        var counts = new LinkedHashMap<>(plan.firings());
        var charge = graph.patternsFor("charge").get(0);
        counts.merge(charge, 1L, Long::sum);
        var fuel = graph.patternsFor("fuel").get(0);
        counts.put(fuel, Java17Compat.ceilDiv(3 * Java17Compat.ceilDiv(ORDER, 3L), 4L));
        var dry = graph.withStockLimits(Map.of());
        assertNull(MaterialDagReplay.tryFeedbackPlan(dry, counts, "X", ORDER,
                new CraftPlannerV3.Budget(16_384)));
    }

    @Test
    void everyDisjointFeedbackLoopNeedsItsOwnStartupEvenWithRepeatedSlots() {
        var builder = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("left", 1), of("right", 1)));
        for (String arm : List.of("left", "right")) {
            builder.pattern(arm, 1, List.of(of(arm + "A", 1), of(arm + "A", 1)),
                            List.of(CraftOutput.of(arm + "B", 1)))
                    .pattern(arm + "A", 2, List.of(of(arm + "B", 1)));
        }
        var graph = builder.stock("leftA", 2).stock("rightB", 1).build();
        var counts = new LinkedHashMap<CraftPattern<String>, Long>();
        for (String key : List.of("X", "left", "right", "leftA", "rightA"))
            counts.put(graph.patternsFor(key).get(0), ORDER);
        var plan = MaterialDagReplay.tryFeedbackPlan(graph, counts, "X", ORDER, new CraftPlannerV3.Budget(128));
        assertNotNull(plan);
        assertEquals(Map.of("leftA", 2L, "rightB", 1L), plan.usedStock());
        var one = graph.withStockLimits(Map.of("leftA", 2L));
        assertNull(MaterialDagReplay.tryFeedbackPlan(one, counts, "X", ORDER, new CraftPlannerV3.Budget(32_768)));
    }

    @Test
    void aSeedAloneCannotAuthorizeAGrowingCircuit() {
        var graph = CraftGraph.<String>builder().stock("cell", 1)
                .pattern("X", 1, List.of(of("cell", 1)), List.of(CraftOutput.of("empty", 2)))
                .pattern("cell", 1, List.of(of("empty", 1))).build();
        var counts = Map.of(graph.patternsFor("X").get(0), ORDER,
                graph.patternsFor("cell").get(0), ORDER - 1);
        assertNull(MaterialDagReplay.tryFeedbackPlan(graph, counts, "X", ORDER,
                new CraftPlannerV3.Budget(32_768)));
    }
}
