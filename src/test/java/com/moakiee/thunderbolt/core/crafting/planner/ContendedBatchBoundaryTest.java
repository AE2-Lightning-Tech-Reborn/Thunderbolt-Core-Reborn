package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ContendedBatchBoundaryTest {
    @Test
    void smallSharedStockModelsAgreeWithAnIndependentExhaustiveBoundary() {
        for (int a = 44; a <= 46; a++)
            for (int b = 51; b <= 53; b++)
                for (int c = 108; c <= 110; c++)
                    for (int d = 90; d <= 92; d++) {
                        var graph = CraftGraph.<String>builder()
                                .stock("A", a).stock("B", b).stock("C", c).stock("D", d)
                                .pattern("X", 5, List.of(CraftInput.of("A", 1), CraftInput.of("B", 4),
                                        CraftInput.of("C", 4), CraftInput.of("D", 2)))
                                .pattern("X", 3, List.of(CraftInput.of("A", 1), CraftInput.of("B", 2),
                                        CraftInput.of("D", 4)))
                                .pattern("X", 5, List.of(CraftInput.of("C", 5), CraftInput.of("D", 3)))
                                .pattern("X", 3, List.of(CraftInput.of("A", 4), CraftInput.of("C", 4),
                                        CraftInput.of("D", 2))).build();
                        int max = maximum(a, b, c, d);
                        var witness = CraftPlannerV2.plan(graph, "X", max);
                        assertTrue(witness.feasible(), a + "/" + b + "/" + c + "/" + d);
                        assertNotNull(MaterialDagReplay.tryPlan(graph, witness.firings(), "X", max));
                        assertFalse(CraftPlannerV2.plan(graph, "X", max + 1L).feasible());
                    }
    }

    private static int maximum(int a, int b, int c, int d) {
        int best = 0;
        for (int i = 0; i <= a && 4*i <= b && 4*i <= c && 2*i <= d; i++)
            for (int j = 0; i+j <= a && 4*i+2*j <= b && 2*i+4*j <= d; j++)
                for (int k = 0; 4*i+5*k <= c && 2*i+4*j+3*k <= d; k++) {
                    int last = Math.min((a-i-j)/4, Math.min((c-4*i-5*k)/4, (d-2*i-4*j-3*k)/2));
                    best = Math.max(best, 5*i+3*j+5*k+3*last);
                }
        return best;
    }
}
