package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.V3ReturnDemand.Route;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class V3FeedbackMixTest {
    private static CraftPattern<String> conversion(String output, String input, long n) {
        return new CraftPattern<>(output, 1, List.of(of(input, n)), output);
    }

    @Test
    void aBulkRefundCanUnlockMoreCompetingDrawsThanItsOwnInputReplenishes() {
        var spent = CraftOutput.of("spent", 2);
        var source = new CraftPattern<>("dust", 2, List.of(of("feed", 1)), List.of(spent), "source");
        var pack = conversion("pack", "dust", 2);
        var fine = new CraftPattern<>("Y", 1, List.of(of("pack", 2)), List.of(CraftOutput.of("dust", 2)), "fine");
        var bulk = new CraftPattern<>("Y", 3, List.of(of("pack", 4)), List.of(CraftOutput.of("dust", 4)), "bulk");
        var bridge = conversion("ore", "spent", 1);
        var second = conversion("salt", "spent", 1);
        var start = conversion("ore", "base", 1);
        var feed = new CraftPattern<>("feed", 1, List.of(of("ore", 1), of("salt", 1)), "feed");
        var finish = new CraftPattern<>("X", 1, List.of(of("Y", 1), of("ore", 1)), "finish");
        var bill = List.of(finish, feed, fine, pack, source, bridge, start, second);
        var builder = CraftGraph.<String>builder().stock("base", 5).stock("salt", 10).pattern(bulk);
        bill.forEach(builder::pattern);
        var graph = builder.build();
        var first = new Route<>(fine, List.of(pack), 1, 2, 2);
        var larger = new Route<>(bulk, List.of(pack), 1, 4, 4);
        var active = Map.of(finish, 9L, feed, 10L, fine, 9L, pack, 18L, source, 10L, bridge, 14L, start, 5L, second, 1L);
        assertNotNull(MaterialDagReplay.tryFeedbackPlan(graph, active, "X", 9, new CraftPlannerV3.Budget(16_384)));

        for (var lots : List.of(List.of(first, larger), List.of(larger, first))) {
            var budget = new CraftPlannerV3.Budget(16_384);
            var mix = V3FeedbackMix.quote(graph, source, spent, first, lots, bill, Map.of(), active, budget);
            assertNotNull(mix);
            // Each bulk sale unlocks three finishing draws but pays back only
            // two net ore. One more goes to the second outlet (salt).
            assertEquals(2.0, mix.funding().net().get(start));
            assertEquals(-2.0, mix.funding().net().get(bulk));
            assertEquals(List.of(second), mix.funding().outlets());
            var batch = V3CandidateBalance.partialSupply(graph::ordinaryStock, mix.bill(), "X", 30,
                    List.of(mix.band()), mix.funding(), budget, (counts, amount) -> {
                        var ordered = new LinkedHashMap<CraftPattern<String>, Long>();
                        for (var p : mix.bill()) if (counts.containsKey(p)) ordered.put(p, counts.get(p));
                        return MaterialDagReplay.tryFeedbackPlan(graph, ordered, "X", amount, budget);
                    });
            assertNotNull(batch);
            assertFalse(batch.maximum());
            assertEquals(13, batch.amount());
            assertEquals(4L, batch.plan().firings().get(bulk));
            assertEquals(1L, batch.plan().firings().get(fine));
            var unfunded = graph.withoutStock(Map.of("base", 5L));
            assertNull(MaterialDagReplay.tryFeedbackPlan(unfunded, batch.plan().firings(), "X", batch.amount(),
                    new CraftPlannerV3.Budget(16_384)));
            assertNull(V3FeedbackMix.quote(graph, source, spent, first, lots, bill, Map.of(), active,
                    new CraftPlannerV3.Budget(1)));
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> V3FeedbackMix.quote(
                        graph, source, spent, first, lots, bill, Map.of(), active, new CraftPlannerV3.Budget(512)));
            } finally {
                Thread.interrupted();
            }
        }
    }
}
