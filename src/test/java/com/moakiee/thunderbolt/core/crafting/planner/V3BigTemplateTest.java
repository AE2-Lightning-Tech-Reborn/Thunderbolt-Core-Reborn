package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.big.BigCraftingPlanner;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class V3BigTemplateTest {
    private static final BigInteger AMOUNT = BigInteger.ONE.shiftLeft(63).add(BigInteger.TWO);

    private static CraftGraph<String> wide(Map<String, BigInteger> stock, boolean returns) {
        var graph = CraftGraph.<String>builder()
                .pattern("X", 1, List.of(of("raw", 1), of("seed", 1)), List.of(CraftOutput.of("spent", 1)))
                .pattern("X", 1, List.of(of("item0", 1)));
        if (returns) graph.pattern("seed", 1, List.of(of("spent", 1)));
        for (int i = 0; i < 4_100; i++) graph.pattern("item" + i, 1, List.of(of("item" + (i + 1), 1)));
        stock.forEach(graph::stockExact);
        return graph.build();
    }

    @Test
    void quotaSearchKeepsTheSeedAndHonorsTheWholeSlice() {
        var stock = Map.of("raw", AMOUNT, "seed", BigInteger.ONE, "X", AMOUNT);
        var graph = wide(stock, true);
        var tiny = new CraftPlannerV3.Budget(4096);
        assertNull(V3BigTemplate.search(graph, "X", AMOUNT, stock, tiny));
        var budget = new CraftPlannerV3.Budget(8192);
        var unit = V3BigTemplate.search(graph, "X", AMOUNT, stock, budget);
        assertNotNull(unit);
        assertTrue(budget.used > 4096 && budget.used <= 8192);
        assertEquals(Map.of("raw", 1L, "seed", 1L), unit.usedStock());
        var smaller = new CraftPlannerV3.Budget(budget.used - 1);
        assertNull(V3BigTemplate.search(graph, "X", AMOUNT, stock, smaller));
        assertTrue(smaller.used < budget.used);
    }

    @Test
    void anExecutableWholeOrderRoundsIntermediateBatchesOnlyOnce() {
        var builder = CraftGraph.<String>builder().stockExact("raw", AMOUNT)
                .pattern("X", 1, List.of(of("A", 1)))
                .pattern("A", 7, List.of(of("raw", 1)))
                .pattern("raw", 1, List.of(of("item0", 1)));
        // A long chain behind stocked raw material makes this a large primary closure.
        // Keep it admissible even under the reduced graph guard used for small runs.
        int depth = Math.min(4_100, (CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK - 12) / 3);
        for (int i = 0; i < depth; i++) builder.pattern("item" + i, 1, List.of(of("item" + (i + 1), 1)));
        var result = BigCraftingPlanner.plan(builder.build(), "X", AMOUNT, Map.of("raw", AMOUNT));
        var batches = AMOUNT.add(BigInteger.valueOf(6)).divide(BigInteger.valueOf(7));
        assertTrue(result.executable());
        assertEquals(Map.of("raw", batches), result.program().required());
        assertEquals(AMOUNT, result.program().delta().get("X"));
        assertEquals(BigInteger.valueOf(4), result.program().delta().get("A"));
    }

    @Test
    void repeatedExecutionRequiresTheOriginalExactInventoryAndARealSeedReturn() {
        var stock = Map.of("raw", AMOUNT, "seed", BigInteger.ONE);
        var graph = wide(stock, true);
        var trial = V3BigTemplate.tryUnit(graph, "X", AMOUNT, stock, (template, spend) -> Optional.of(template));
        boolean enough = Math.min(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET,
                CraftPlannerV2.bigTemplateSearchBudget()) >= 8192;
        if (enough) assertEquals(Boolean.getBoolean("thunderbolt.experimentalPlannerV3"), trial.isPresent());
        if (trial.isPresent()) {
            var plan = BigCraftingPlanner.plan(graph, "X", AMOUNT, stock);
            assertTrue(plan.executable());
            assertEquals(stock, plan.program().required());
            assertEquals(AMOUNT, plan.program().delta().get("X"));
            // A complete diagnostic can consume the final seed. A repeated unit returns it.
            var returned = plan.diagnostic().firings().get(graph.patternsFor("seed").getFirst());
            assertEquals(AMOUNT.add(plan.program().delta().getOrDefault("seed", BigInteger.ZERO)), returned);
            assertTrue(returned.equals(AMOUNT) || returned.equals(AMOUNT.subtract(BigInteger.ONE)));
        }
        assertFalse(BigCraftingPlanner.plan(wide(stock, false), "X", AMOUNT, stock).executable());
        var shortStock = Map.of("raw", AMOUNT.subtract(BigInteger.ONE), "seed", BigInteger.ONE, "X", AMOUNT);
        assertFalse(BigCraftingPlanner.plan(wide(shortStock, true), "X", AMOUNT, shortStock).executable());
    }
}
