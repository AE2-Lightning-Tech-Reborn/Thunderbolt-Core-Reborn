package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class V3CostSearchTest {
    private static CraftPattern<String> route(int cost, String... materials) {
        var inputs = Arrays.stream(materials).map(key -> of(key, 1)).toList();
        return CraftPattern.weighted("X", 1, inputs, List.of(), "direct", cost);
    }

    private static CraftPlan<String> replay(CraftGraph<String> graph, CraftPattern<String> route) {
        var plan = CraftPlannerV3.replay(graph, Map.of(route, 1L), "X", 1);
        assertNotNull(plan);
        return plan;
    }

    @Test
    void aShortPriceAloneCannotDisplaceTheRankedAlternative() {
        var stock = IntStream.range(0, FeasibleConsumptionOptimizer.REGION_ALTERNATIVES)
                .mapToObj(i -> "part" + i).toArray(String[]::new);
        var price = route(15, stock);
        var cheap = route(1, "raw");
        var builder = CraftGraph.<String>builder().pattern(price).pattern(cheap).stock("raw", 1);
        for (String key : stock) builder.stock(key, 1);
        var leaves = builder.build();
        int wide = V3Replenishment.MAX_WORK + 1;
        assertTrue(V3CostSearch.startWithPrice(leaves, replay(leaves, cheap), wide));
        assertFalse(V3CostSearch.startWithPrice(leaves, replay(leaves, price), wide));

        for (String key : stock) builder.pattern(key, 1, List.of(of("raw", 1)));
        var stocked = builder.build();
        var plan = replay(stocked, price);
        assertTrue(V3CostSearch.startWithPrice(stocked, plan, wide));
        assertFalse(V3CostSearch.startWithPrice(stocked, plan, V3Replenishment.MAX_WORK));
    }

    @Test
    void onlyCheaperPricesWithAdditionalStockChoicesOrALargeGainGetAnEarlyPass() {
        var seed = route(20, "a", "b");
        var same = route(10, "a", "b");
        var cheaper = route(9, "a", "b");
        var leaves = route(9, "raw", "other");
        var extra = route(19, "a", "b", "c", "d");
        var builder = CraftGraph.<String>builder().stock("raw", 1).stock("other", 1);
        for (String key : List.of("a", "b", "c", "d"))
            builder.stock(key, 1).pattern(key, 1, List.of(of("raw", 1)));
        var graph = builder.pattern(seed).pattern(same).pattern(cheaper).pattern(leaves).pattern(extra).build();
        var incumbent = replay(graph, seed);
        assertFalse(V3CostSearch.preferBufferedPrice(graph, incumbent, replay(graph, same)));
        assertTrue(V3CostSearch.preferBufferedPrice(graph, incumbent, replay(graph, cheaper)));
        assertFalse(V3CostSearch.preferBufferedPrice(graph, incumbent, replay(graph, leaves)));
        assertTrue(V3CostSearch.preferBufferedPrice(graph, incumbent, replay(graph, extra)));
        assertFalse(V3CostSearch.preferBufferedPrice(graph, replay(graph, cheaper), replay(graph, extra)));
    }

    @Test
    void aWideExchangeKeepsTheAlternativeAndStillProvesShortageWhenPricingFails() {
        var builder = CraftGraph.<String>builder()
                .pattern("target", 1, List.of(of("tag", 1), of("fuel", 1)), List.of(CraftOutput.of("dust", 1)))
                .pattern(CraftPattern.tagConversion("other", "tag", null))
                .pattern(CraftPattern.tagConversion("target", "tag", null))
                .pattern("fuel", 1, List.of(of("coal", 1)))
                .stock("other", 2).stock("coal", 1_000);
        // A wide fuel closure does not affect the finite number of exchangeable units.
        for (int i = 0; i < 1_800; i++) builder.pattern("fuel", 1, List.of(of("blocked" + i, 1)));
        var graph = builder.build();
        var result = CraftPlannerV3.solve(graph, "target", 2);
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.PRICED));
        assertTrue(result.attempts().contains(CraftPlannerV3.Path.PRODUCIBILITY_ORIENTATION));
        assertEquals(CraftPlannerV3.Status.FEASIBLE, result.status());
        var plan = result.planning().plan();
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), "target", 2));
        assertEquals(Map.of("other", 2L, "coal", 2L), plan.usedStock());

        var shortage = CraftPlannerV3.solve(graph, "target", 3);
        assertTrue(shortage.attempts().contains(CraftPlannerV3.Path.PRICED));
        assertEquals(CraftPlannerV3.Status.PROVEN_INFEASIBLE, shortage.status());
        var preview = shortage.planning().plan();
        assertEquals(Map.of("other", 1L), preview.missing());
        var funded = graph.withAdditionalStock(preview.missing());
        assertNotNull(CraftPlannerV3.replay(funded, preview.firings(), "target", 3));
    }
}
