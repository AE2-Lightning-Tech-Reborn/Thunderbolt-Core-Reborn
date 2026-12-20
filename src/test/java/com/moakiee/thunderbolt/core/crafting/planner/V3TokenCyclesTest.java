package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class V3TokenCyclesTest {
    private static final String[] STATES = {"seed", "excited", "shining"};
    private static final String[] PRODUCTS = {"gas", "sunlight", "energy"};

    private static CraftGraph.Builder<String> cycle(long amount) {
        var builder = CraftGraph.<String>builder().stock("feed", 3 * amount)
                .pattern("target", 1, List.of(of("gas", 1), of("sunlight", 1), of("energy", 1)));
        for (int i = 0; i < STATES.length; i++) {
            physical(builder, List.of(of(STATES[i], 1), of("feed", 1)),
                    List.of(CraftOutput.of(STATES[(i + 1) % STATES.length], 1),
                            CraftOutput.of(PRODUCTS[i], 1)));
        }
        return builder;
    }

    private static void physical(CraftGraph.Builder<String> builder, List<CraftInput<String>> inputs,
            List<CraftOutput<String>> outputs) {
        var source = new Object();
        for (var primary : outputs) {
            var sides = new ArrayList<>(outputs);
            sides.remove(primary);
            builder.pattern(new CraftPattern<>(primary.key(), primary.exactAmount(), inputs, sides, source));
        }
    }

    private static CraftPlan<String> policy(CraftGraph<String> graph, long amount) {
        var budget = new CraftPlannerV3.Budget(262_144);
        var plan = V3RoutePolicy.tryPlan(graph, "target", amount, budget);
        assertNotNull(plan, () -> "work=" + budget.used + " refused=" + budget.refused);
        assertTrue(plan.feasible());
        assertTrue(plan.missing().isEmpty());
        assertFalse(budget.refused);
        for (var p : plan.firings().keySet()) {
            assertTrue(graph.patternsFor(p.output()).stream().anyMatch(original -> original == p));
        }
        return plan;
    }

    @Test
    void oneManufacturedSeedFundsEveryProductForAMillionTargets() {
        for (long amount : new long[]{1, 2, 1_000, 1_000_000}) {
            var graph = cycle(amount).stock("seed raw", 1)
                    .pattern("seed", 1, List.of(of("seed raw", 1))).build();
            var plan = policy(graph, amount);
            assertEquals(Map.of("seed raw", 1L, "feed", 3 * amount), plan.usedStock());
            assertEquals(1L, plan.firings().get(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(graph.patternsFor("seed"))));
            assertEquals(amount, plan.firings().get(graph.patternsFor("target").get(0)));
            if (amount <= 2) assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", amount));
            assertTrue(CraftPlannerV3.plan(graph, "target", amount).feasible());
        }
    }

    @Test
    void declaredProductPrimariesNeedNoAlternateRegisteredOrientations() {
        for (long amount : new long[]{1, 2, 1_000, 1_000_000}) {
            var graph = declaredPrimaries(amount, 0).stock("seed raw", 1).build();
            var plan = policy(graph, amount);
            assertEquals(Map.of("seed raw", 1L, "feed", 3 * amount), plan.usedStock());
            for (String product : PRODUCTS)
                assertEquals(amount, plan.firings().get(graph.patternsFor(product).get(0)));
            if (amount <= 2) assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", amount));
            assertTrue(CraftPlannerV3.plan(graph, "target", amount).feasible());
        }
    }

    @Test
    void stockedTokenSupportsMixedDeclaredStateAndProductPrimaries() {
        for (int statePrimaries = 1; statePrimaries < 7; statePrimaries++) {
            var graph = declaredPrimaries(2, statePrimaries).stock("seed", 1).build();
            int mask = statePrimaries;
            var plan = assertDoesNotThrow(() -> policy(graph, 2), "state primaries=" + mask);
            assertEquals(Map.of("seed", 1L, "feed", 6L), plan.usedStock());
            assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", 2));
        }
    }

    @Test
    void returningTheTokenCannotJustifyExtraUnrequestedPrimaryBatches() {
        var graph = declaredPrimaries(4, 0).stock("seed raw", 1)
                .pattern("unbalanced", 1, List.of(of("gas", 4), of("sunlight", 1), of("energy", 1)))
                .build();
        assertFalse(CraftPlannerV3.plan(graph, "unbalanced", 1).feasible());
    }

    @Test
    void manufacturedSeedAndPrimaryReturnCannotBothClaimTheSameDemand() {
        var graph = declaredPrimaries(2, 4).stock("seed raw", 1).build();
        assertFalse(CraftPlannerV3.plan(graph, "target", 2).feasible());
    }

    private static CraftGraph.Builder<String> declaredPrimaries(long amount, int statePrimaries) {
        return declaredPrimaries(amount, statePrimaries, 3 * amount);
    }

    private static CraftGraph.Builder<String> declaredPrimaries(long amount, int statePrimaries, long feed) {
        var builder = CraftGraph.<String>builder().stock("feed", feed)
                .pattern("seed", 1, List.of(of("seed raw", 1)))
                .pattern("target", 1, List.of(of("gas", 1), of("sunlight", 1), of("energy", 1)));
        for (int i = 0; i < STATES.length; i++) {
            String state = STATES[(i + 1) % STATES.length];
            boolean statePrimary = (statePrimaries & (1 << i)) != 0;
            builder.pattern(new CraftPattern<>(statePrimary ? state : PRODUCTS[i], 1,
                    List.of(of(STATES[i], 1), of("feed", 1)),
                    List.of(CraftOutput.of(statePrimary ? PRODUCTS[i] : state, 1)), new Object()));
        }
        return builder;
    }

    @Test
    void unfundedSeedAtFirstStateDoesNotHideManufacturableLaterState() {
        var graph = cycle(2).stock("seed raw", 1)
                .pattern("seed", 1, List.of(of("unobtainable", 1)))
                .pattern("excited", 1, List.of(of("seed raw", 1))).build();
        var plan = policy(graph, 2);
        assertEquals(Map.of("seed raw", 1L, "feed", 6L), plan.usedStock());
        assertFalse(plan.grossDemand().containsKey("unobtainable"));
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", 2));
    }

    @Test
    void partialIntermediateStockStillAllowsItsDeeperReplenishmentRoute() {
        var graph = CraftGraph.<String>builder().stock("intermediate", 1).stock("raw", 2)
                .pattern("target", 1, List.of(of("intermediate", 1)))
                .pattern("intermediate", 1, List.of(of("middle", 1)))
                .pattern("middle", 1, List.of(of("raw", 1))).build();
        var budget = new CraftPlannerV3.Budget(262_144);
        var support = V3StockSupport.build(graph, "target", budget);
        assertNotNull(support);
        var plan = support.repair(new V3TokenCycles<>(graph, support, budget), "target", 3, budget);
        assertNotNull(plan);
        assertEquals(Map.of("intermediate", 1L, "raw", 2L), plan.usedStock());
        assertNotNull(MaterialDagReplay.tryPlan(graph, plan.firings(), "target", 3));
    }

    @Test
    void invalidShortReturnDoesNotHideTheFundedCycle() {
        for (long amount : new long[]{2, 1_000, 1_000_000}) {
            var graph = declaredPrimaries(amount, 0).stock("seed raw", 1)
                    .pattern(new CraftPattern<>("seed", 1, List.of(of("excited", 1), of("gas", 1)),
                            List.of(), new Object())).build();
            var plan = policy(graph, amount);
            assertEquals(Map.of("seed raw", 1L, "feed", 3 * amount), plan.usedStock());
            assertFalse(plan.firings().containsKey(com.moakiee.thunderbolt.core.crafting.planner.Java17Compat.last(graph.patternsFor("seed"))));
            if (amount == 2) assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", amount));
        }
    }

    @Test
    void everyStockedStateSupportsEveryConnectedPrimaryOrientation() {
        for (int mask = 0; mask < 7; mask++) {
            for (String seed : STATES) {
                for (long amount : new long[]{1, 2, 1_000_000}) {
                    var graph = declaredPrimaries(amount, mask).stock(seed, 1).build();
                    var plan = policy(graph, amount);
                    assertEquals(Map.of(seed, 1L, "feed", 3 * amount), plan.usedStock());
                    if (amount <= 2)
                        assertNotNull(MaterialDagReplay.trySmallPlan(graph, plan.firings(), "target", amount));
                }
            }
        }
    }

    @Test
    void missingSeedOrFeedCannotBeReplacedWithACyclesNetBalance() {
        for (int mask = 0; mask < 8; mask++) {
            var withoutSeed = declaredPrimaries(2, mask).build();
            assertFalse(CraftPlannerV3.plan(withoutSeed, "target", 2).feasible());
            var insufficientFeed = declaredPrimaries(2, mask, 5).stock("seed", 1).build();
            assertFalse(CraftPlannerV3.plan(insufficientFeed, "target", 2).feasible());
        }
    }

    @Test
    void externalStateConsumersNeverSpendTheSameTokenTwice() {
        for (int mask = 0; mask < 8; mask++) {
            var graph = declaredPrimaries(2, mask).stock("seed", 1)
                    .pattern("state consumer", 1, List.of(of("seed", 1)))
                    .pattern("combined", 1, List.of(of("target", 2), of("state consumer", 1))).build();
            var plan = CraftPlannerV3.plan(graph, "combined", 1);
            if (plan.feasible())
                assertNotNull(MaterialDagReplay.trySmallPlan(graph, plan.firings(), "combined", 1));
        }
    }
}
