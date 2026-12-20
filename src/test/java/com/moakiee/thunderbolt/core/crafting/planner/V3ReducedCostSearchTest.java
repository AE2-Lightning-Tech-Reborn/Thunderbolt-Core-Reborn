package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.V3ReducedCostSearch.Result.EXCLUDED;
import static com.moakiee.thunderbolt.core.crafting.planner.V3ReducedCostSearch.Result.FOUND;
import static com.moakiee.thunderbolt.core.crafting.planner.V3ReducedCostSearch.Result.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;

class V3ReducedCostSearchTest {
    @Test
    void fixedGapRequiresAWholeVectorIncludingFreeColumnsAndSlack() {
        // With denominator three the signed gap is (-4 + 2y) / 3. Gap zero
        // fixes y = 2. The free column z must make (2 - z) / 3 integral.
        long[] table = {
                0, 2, 1, 0,
                -4, 2, 0, 0,
                -4, 2, 0, 3,
                2, 0, -1, 4,
                6, -3, 0, 5
        };
        long[] counts = new long[3];
        var levels = new V3ReducedCostSearch(table, 4, 3, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(EXCLUDED, levels.at(1)); // Residue seven is odd.
        assertEquals(FOUND, levels.at(0));
        assertArrayEquals(new long[]{2, 2, 0}, counts);
        assertEquals(EXCLUDED, levels.at(2)); // y = 5 violates the last row.
        assertEquals(UNKNOWN, levels.at(Long.MAX_VALUE));
        assertArrayEquals(new long[]{2, 2, 0}, counts);
    }

    @Test
    void aFreeColumnMayRepairNegativeRowsAfterAWholePeriod() {
        // y + z is the objective. The free variable t can repair -2y + z.
        // At level two, (1, 1, 1) is valid but t = 0 never works.
        long[] table = {
                0, 1, 2, 3, 0,
                0, 1, 1, 0, 0,
                0, -2, 1, 1, 4,
                1, 0, -1, 0, 5
        };
        long[] counts = new long[3];
        var levels = new V3ReducedCostSearch(table, 5, 1, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(UNKNOWN, levels.at(2));
        // At level one the first combination has the same ambiguity, but the
        // other combination already works within the first period.
        assertEquals(FOUND, levels.at(1));
        assertArrayEquals(new long[]{0, 1, 0}, counts);
    }

    @Test
    void simultaneousDivisibilitySkipsUnusableCostCombinations() {
        // All six patterns cost one. Each pair must sum to 31 (mod 32).
        // At 93 every pair must sum to 31. At 92 even the residues conflict.
        long[] table = {
                0, 1, 2, 3, 4, 5, 6, 0,
                -93, 1, 1, 1, 1, 1, 1, 0,
                1, 1, 1, 0, 0, 0, 0, 7,
                1, 0, 0, 1, 1, 0, 0, 8,
                1, 0, 0, 0, 0, 1, 1, 9
        };
        long[] counts = new long[9];
        var levels = new V3ReducedCostSearch(table, 8, 32, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(FOUND, levels.at(0));
        for (int i = 0; i < 6; i += 2) assertEquals(31, counts[i] + counts[i + 1]);
        assertArrayEquals(new long[]{1, 1, 1}, Arrays.copyOfRange(counts, 6, 9));
        long[] saved = counts.clone();
        table[8] = -92;
        var conflict = new V3ReducedCostSearch(table, 8, 32, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(EXCLUDED, conflict.at(0));
        var cutoff = new V3ReducedCostSearch(table, 8, 32, counts, new CraftPlannerV3.Budget(52)::spend);
        assertEquals(UNKNOWN, cutoff.at(0));
        assertArrayEquals(saved, counts);
    }

    @Test
    void aNonUnitPivotConstrainsEarlierCounts() {
        // 1 + x + 2y = 0 (mod 6) forces x odd. Three total batches leave
        // only x = 1, y = 2. Neither division by two nor x = 0 is valid.
        long[] table = {
                0, 1, 2, 3, 4, 5, 6, 0,
                -3, 1, 1, 1, 1, 1, 1, 0,
                1, 1, 2, 0, 0, 0, 0, 7
        };
        long[] counts = new long[7];
        var levels = new V3ReducedCostSearch(table, 8, 6, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(FOUND, levels.at(0));
        assertArrayEquals(new long[]{1, 2, 0, 0, 0, 0, 1}, counts);
    }

    @Test
    void aFreeColumnCanMakeAnOtherwiseInconsistentBatchIntegral() {
        // 2x + 4y + 2 must be divisible by 12. In the next row the
        // zero-price column t can repair the odd residue of x.
        long[] table = {
                0, 1, 2, 3, 4, 5, 6, 7, 0,
                -7, 1, 1, 1, 1, 1, 1, 0, 0,
                2, 2, 4, 0, 0, 0, 0, 0, 8,
                0, 1, 0, 0, 0, 0, 0, 1, 9
        };
        long[] counts = new long[9];
        var levels = new V3ReducedCostSearch(table, 9, 12, counts, new CraftPlannerV3.Budget(1024)::spend);
        assertEquals(FOUND, levels.at(0));
        assertEquals(12, counts[0] + counts[6]);
        assertEquals(0, (2 + 2 * counts[0] + 4 * counts[1]) % 12);
        assertEquals(7, Arrays.stream(counts, 0, 6).sum());
    }

    @Test
    void overflowDuringSubstitutionFallsBackToAnExactVectorCheck() {
        // 2 * MAX_VALUE is too large for a modular row. A vector consisting
        // entirely of the first column still fits the original dictionary.
        long[] table = {
                0, 1, 2, 3, 4, 5, 6, 0,
                -3, 3, 2, 2, 2, 2, 2, 0,
                0, 0, Long.MAX_VALUE, 0, 0, 0, 0, 7
        };
        long[] counts = new long[7];
        var levels = new V3ReducedCostSearch(table, 8, 3, counts, new CraftPlannerV3.Budget(256)::spend);
        assertEquals(FOUND, levels.at(0));
        assertArrayEquals(new long[]{1, 0, 0, 0, 0, 0, 0}, counts);
    }

    @Test
    void aLongFreePeriodHonorsCutoffAndCancellation() {
        long[] table = {
                0, 1, 0,
                0, 0, 0,
                1, 1, 2
        };
        long[] counts = {7};
        var small = new CraftPlannerV3.Budget(24);
        var levels = new V3ReducedCostSearch(table, 3, Long.MAX_VALUE, counts, small::spend);
        assertEquals(UNKNOWN, levels.at(0));
        assertArrayEquals(new long[]{7}, counts);
        var fresh = new V3ReducedCostSearch(table, 3, Long.MAX_VALUE, counts, new CraftPlannerV3.Budget(24)::spend);
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> fresh.at(0));
        } finally {
            Thread.interrupted();
        }
    }
}
