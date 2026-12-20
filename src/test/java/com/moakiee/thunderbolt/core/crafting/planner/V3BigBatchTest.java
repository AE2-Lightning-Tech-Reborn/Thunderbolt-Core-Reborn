package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.moakiee.thunderbolt.core.crafting.big.BigCraftingPlanner;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class V3BigBatchTest {
    private static final BigInteger N = BigInteger.ONE.shiftLeft(63).add(BigInteger.TWO);
    private static final BigInteger BATCHES = N.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(4));

    private static CraftGraph.Builder<String> wide() {
        var graph = CraftGraph.<String>builder().pattern("R", 1, List.of(of("item0", 1)));
        // Over the default exact diagnostic work limit, below LT's 16384 pattern limit.
        for (int i = 0; i < 11_000; i++) {
            graph.pattern("item" + i, 1, List.of(of("item" + (i + 1), 1), of("u", 1), of("v", 1), of("w", 1)));
        }
        return graph;
    }

    private static BigCraftingPlanner.Result<String> plan(BigInteger raw, int side) {
        var graph = wide().stockExact("R", raw)
                .pattern("T", 1, side == 0 ? List.of(of("A", 1)) : List.of(of("A", 1), of("C", 1)))
                .pattern("A", 4, List.of(of("R", 1)), side == 0 ? List.of() : List.of(CraftOutput.of("C", side)));
        return BigCraftingPlanner.plan(graph.build(), "T", N, Map.of("R", raw));
    }

    private static boolean enabledForWideGraph() {
        assumeTrue(CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK <= 65_536);
        assumeTrue(Math.min(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET, CraftPlannerV2.bigTemplateSearchBudget()) >= 8192);
        return CraftPlannerV3.enabled();
    }

    @ParameterizedTest
    @CsvSource({"1,1,false", "4,1,false", "4,2,false", "7,5,false",
            "1,1,true", "4,0,true", "4,2,true", "7,5,true"})
    void availableIntermediatesAndSeedRecoveryCanShareAWholeOrder(int output, int ready, boolean seed) {
        boolean enabled = enabledForWideGraph();
        var remaining = N.subtract(BigInteger.valueOf(ready));
        var batches = remaining.subtract(BigInteger.ONE).divide(BigInteger.valueOf(output)).add(BigInteger.ONE);
        var stock = new HashMap<String, BigInteger>();
        stock.put("R", batches);
        if (ready > 0) stock.put("A", BigInteger.valueOf(ready));
        var builder = wide().pattern("A", output, List.of(of("raw", 1)))
                .pattern("raw", 1, List.of(of("R", 1)));
        if (seed) {
            stock.put("seed", BigInteger.ONE);
            builder.pattern("T", 1, List.of(of("A", 1), of("seed", 1)), List.of(CraftOutput.of("spent", 1)))
                    .pattern("seed", 1, List.of(of("spent", 1)));
        } else {
            builder.pattern("T", 1, List.of(of("A", 1)));
        }
        stock.forEach(builder::stockExact);
        var graph = builder.build();
        var result = BigCraftingPlanner.plan(graph, "T", N, stock);
        assertEquals(enabled, result.executable());
        if (!enabled) return;
        assertEquals(N, result.program().delta().get("T"));
        assertEquals(batches, result.program().required().get("R"));
        assertEquals(batches, result.diagnostic().firings().get(graph.patternsFor("A").getFirst()));
        if (seed) assertEquals(BigInteger.ONE, result.program().required().get("seed"));
        // Even if the captured graph has more material, only the supplied stock may be escrowed.
        stock.put("R", batches.subtract(BigInteger.ONE));
        assertFalse(BigCraftingPlanner.plan(graph, "T", N, stock).executable());
    }

    @Test
    void exposedBatchSupplierMustBorrowOnePhysicalContainer() {
        boolean enabled = enabledForWideGraph();
        var stock = Map.of("A", BigInteger.TWO, "R", BATCHES.subtract(BigInteger.ONE), "mold", BigInteger.ONE);
        var builder = wide().pattern("T", 1, List.of(of("A", 1)))
                .pattern("A", 4, List.of(of("R", 1), CraftInput.returned("mold", 1)));
        stock.forEach(builder::stockExact);
        var graph = builder.build();
        var result = BigCraftingPlanner.plan(graph, "T", N, stock);
        assertEquals(enabled, result.executable());
        if (!enabled) return;
        assertEquals(stock, result.program().required());
        assertEquals(BigInteger.ZERO, result.program().delta().getOrDefault("mold", BigInteger.ZERO));
        var noMold = Map.of("A", BigInteger.TWO, "R", stock.get("R"));
        assertFalse(BigCraftingPlanner.plan(graph, "T", N, noMold).executable());
    }

    @Test
    void explicitEngineSelectionControlsTheExactTemplateForEachOrder() {
        enabledForWideGraph();
        var graph = wide().stockExact("R", BATCHES)
                .pattern("T", 1, List.of(of("A", 1)))
                .pattern("A", 4, List.of(of("R", 1))).build();
        var stock = Map.of("R", BATCHES);
        assertFalse(BigCraftingPlanner.plan(graph, "T", N, stock, false).executable());
        assertTrue(BigCraftingPlanner.plan(graph, "T", N, stock, true).executable());
        assertFalse(BigCraftingPlanner.plan(graph, "T", N, stock, false).executable());
    }

    @Test
    void largeAlternativeClosureKeepsWholeOrderRounding() {
        boolean enabled = enabledForWideGraph();
        for (BigInteger raw : List.of(N, BATCHES)) {
            var result = plan(raw, 0);
            assertEquals(enabled, result.executable());
            if (!enabled) continue;
            assertEquals(Map.of("R", BATCHES), result.program().required());
            assertEquals(BigInteger.TWO, result.program().delta().get("A"));
            assertEquals(N, result.program().delta().get("T"));
        }
        assertFalse(plan(BATCHES.subtract(BigInteger.ONE), 0).executable());
    }

    @Test
    void repeatedUnitCannotSmuggleExtraPrimaryBatchesForSideOutputs() {
        boolean enabled = enabledForWideGraph();
        assertFalse(plan(N, 3).executable());
        var balanced = plan(N, 4);
        assertEquals(enabled, balanced.executable());
        if (!enabled) return;
        assertEquals(Map.of("R", BATCHES), balanced.program().required());
        assertEquals(BigInteger.TWO, balanced.program().delta().get("A"));
        assertEquals(BigInteger.TWO, balanced.program().delta().get("C"));
    }
}
