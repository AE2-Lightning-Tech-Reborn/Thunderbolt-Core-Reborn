package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class V3MaterialQuantityTest {
    // Reduced from QuantityOracle 4/11564. Splitting work between several
    // possible amounts prematurely used to return 127 even when 128 fit.
    @Test
    void partialModeStillFindsTheFullRequest() {
        var graph = fullRequestGraph();
        checkPlan(graph, 128, CraftPlannerV3.solve(graph, 0, 128));
        var session = new CraftPlannerV3.Session<Integer>();
        session.preparePartial(128);
        checkPlan(graph, 128, CraftPlannerV3.solve(graph, 0, 128, session));
    }

    static CraftGraph<Integer> fullRequestGraph() {
        return chain(new int[]{0, 16, 16, 0, 8, 0, 0, 8, 80, 8, 16, 8, 40}, new int[][]{
                {0, 3, 3, 8, 2}, {0, 4, 1, 10, 1}, {0, 3, 1, 11, 3}, {0, 3, 3, 12, 3},
                {1, 3, 3, 8, 2}, {1, 3, 3, 10, 1}, {1, 4, 2, 9, 1},
                {2, 1, 1, 8, 2}, {2, 4, 2, 12, 2}, {2, 4, 2, 8, 2},
                {3, 3, 3, 12, 2}, {3, 4, 3, 9, 3}, {3, 2, 1, 11, 1},
                {4, 2, 2, 8, 1},
                {5, 4, 3, 12, 3}, {5, 4, 1, 8, 3}, {5, 4, 2, 10, 2},
                {6, 4, 2, 9, 2}, {6, 2, 3, 12, 1},
                {7, 4, 3, 11, 1}
        });
    }

    // Reduced from QuantityOracle 4/197876. A whole-batch reference solver
    // verified that 185 is possible and all larger amounts through 256 fail.
    @Test
    void aLowerUpperBoundLeavesWorkForTheFirstFeasibleBatch() {
        var graph = chain(new int[]{0, 17, 0, 17, 0, 0, 17, 272, 187, 51, 102, 85}, new int[][]{
                {0, 4, 3, 11, 2}, {0, 3, 3, 7, 3}, {0, 4, 3, 11, 2},
                {1, 4, 3, 9, 2}, {1, 2, 3, 11, 2}, {1, 4, 3, 11, 3}, {1, 2, 2, 9, 3},
                {2, 1, 3, 10, 2}, {2, 1, 2, 11, 3}, {2, 4, 2, 9, 1},
                {3, 4, 1, 7, 2}, {3, 4, 3, 11, 3},
                {4, 3, 2, 7, 2}, {4, 4, 1, 10, 1}, {4, 4, 1, 10, 3}, {4, 1, 2, 11, 2},
                {5, 1, 2, 7, 1}, {5, 2, 1, 10, 3},
                {6, 3, 3, 10, 3}, {6, 1, 3, 9, 3}
        });
        checkPlan(graph, 185, CraftPlannerV3.solve(graph, 0, 185));
        var session = new CraftPlannerV3.Session<Integer>();
        session.preparePartial(256);
        var preview = CraftPlannerV3.solve(graph, 0, 256, session);
        assertFalse(preview.planning().plan().feasible());
        assertEquals(185, session.certifiedAmountBelow(256));
        var chosen = CraftPlannerV3.solve(graph, 0, 185, session);
        checkPlan(graph, 185, chosen);
        assertEquals(0, chosen.searchWork());
        assertTrue(preview.searchWork() + chosen.searchWork() <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
    }

    private static void checkPlan(CraftGraph<Integer> graph, int amount, CraftPlannerV3.Result<Integer> result) {
        var plan = result.planning().plan();
        assertTrue(plan.feasible());
        assertNotNull(CraftPlannerV3.replay(graph, plan.firings(), 0, amount));
        assertEquals(result.searchWork(), result.planning().diagnostics().consumedSearchBudget());
        assertTrue(result.searchWork() >= 0 && result.searchWork() <= CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
    }

    // Each row gives the output key and amount, quantity of the next item
    // in the chain, then a second input's stock key and quantity.
    private static CraftGraph<Integer> chain(int[] stock, int[][] rows) {
        var builder = CraftGraph.<Integer>builder();
        for (int i = 0; i < stock.length; i++) builder.stock(i, stock[i]);
        for (int[] row : rows) {
            builder.pattern(row[0], row[1], List.of(of(row[0] + 1, row[2]), of(row[3], row[4])));
        }
        return builder.build();
    }
}
