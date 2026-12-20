package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.ArrayList;
import java.util.Random;

import org.junit.jupiter.api.Test;

class V3QuantityJoinTest {
    @Test
    void joinsAlternativeMaterialBundlesWithoutLosingTheFeasibleCrossing() {
        var r = option(2, 5, 4, 0, 1);
        var s = option(1, 4, 0, 4, 2);
        var groups = List.of(List.of(r, s), List.of(r, s));

        var found = V3QuantityJoin.find(groups, 3, new long[]{4, 4}, () -> true);

        assertTrue(found.complete());
        assertNotNull(found.choices());
        assertEquals(2, found.choices().size());
        long first = found.choices().stream().mapToLong(choice -> choice.units()[0]).sum();
        long second = found.choices().stream().mapToLong(choice -> choice.units()[1]).sum();
        assertTrue(first <= 4);
        assertTrue(second <= 4);
    }

    @Test
    void rejectsBundlesThatCannotFitTogetherAndHonorsTheCandidateQuantity() {
        var r = option(1, 2, 4, 0, 1);
        var s = option(1, 2, 0, 4, 1);
        var tooTight = V3QuantityJoin.find(List.of(List.of(r, s), List.of(r, s)), 2,
                new long[]{3, 3}, () -> true);
        assertTrue(tooTight.complete());
        assertNull(tooTight.choices());

        var wrongBatch = V3QuantityJoin.find(List.of(List.of(option(3, 4, 0, 0, 1))), 2,
                new long[]{1, 1}, () -> true);
        assertTrue(wrongBatch.complete());
        assertNull(wrongBatch.choices());
    }

    @Test
    void oneMaterialUsesTheCheapestWithdrawalForEachIndependentPart() {
        var expensive = oneRaw(1, 4, 5, 9);
        var cheap = oneRaw(2, 3, 2, 2);
        var result = V3QuantityJoin.find(List.of(List.of(expensive, cheap), List.of(cheap)), 3,
                new long[]{4}, () -> true);
        assertTrue(result.complete());
        assertNotNull(result.choices());
        assertEquals(List.of(cheap, cheap), result.choices());
    }

    @Test
    void interruptedJoinNeverClaimsAnInfeasibilityProof() {
        var option = option(1, 2, 1, 1, 1);
        var result = V3QuantityJoin.find(List.of(List.of(option), List.of(option)), 1,
                new long[]{2, 2}, new WorkCounter(2));
        assertFalse(result.complete());
        assertNull(result.choices());
    }

    @Test
    void agreesWithExhaustiveSearchAcrossSmallRandomFrontiers() {
        var random = new Random(0x51A7E);
        for (int sample = 0; sample < 1_000; sample++) {
            int batches = 1 + random.nextInt(4);
            long[] capacity = {random.nextInt(13), random.nextInt(13)};
            var groups = new ArrayList<List<V3AssemblyChoices.QuantityOption>>();
            int groupCount = 1 + random.nextInt(5);
            for (int g = 0; g < groupCount; g++) {
                var options = new ArrayList<V3AssemblyChoices.QuantityOption>();
                int optionCount = 1 + random.nextInt(5);
                for (int i = 0; i < optionCount; i++) {
                    int low = 1 + random.nextInt(4);
                    int high = low + random.nextInt(5 - low);
                    options.add(option(low, high, random.nextInt(9), random.nextInt(9), random.nextInt(10)));
                }
                groups.add(options);
            }
            boolean expected = bruteForce(groups, batches, capacity, 0, 0, 0);
            var result = V3QuantityJoin.find(groups, batches, capacity, () -> true);
            assertTrue(result.complete(), "sample=" + sample);
            assertEquals(expected, result.choices() != null, "sample=" + sample);
            if (result.choices() != null) {
                assertEquals(groupCount, result.choices().size());
                long first = 0, second = 0;
                for (var choice : result.choices()) {
                    assertTrue(choice.low() <= batches && choice.high() >= batches);
                    first += choice.units()[0];
                    second += choice.units()[1];
                }
                assertTrue(first <= capacity[0], "sample=" + sample);
                assertTrue(second <= capacity[1], "sample=" + sample);
            }
        }
    }

    private static boolean bruteForce(List<List<V3AssemblyChoices.QuantityOption>> groups,
            int batches, long[] capacity, int depth, long first, long second) {
        if (depth == groups.size()) return true;
        for (var option : groups.get(depth)) {
            if (option.low() <= batches && option.high() >= batches
                    && first + option.units()[0] <= capacity[0]
                    && second + option.units()[1] <= capacity[1]
                    && bruteForce(groups, batches, capacity, depth + 1,
                            first + option.units()[0], second + option.units()[1])) return true;
        }
        return false;
    }

    private static V3AssemblyChoices.QuantityOption option(long low, long high,
            long first, long second, long cost) {
        return new V3AssemblyChoices.QuantityOption(low, high, new long[]{first, second},
                new long[]{1}, cost);
    }

    private static V3AssemblyChoices.QuantityOption oneRaw(long low, long high, long units, long cost) {
        return new V3AssemblyChoices.QuantityOption(low, high, new long[]{units}, new long[]{1}, cost);
    }

    private static final class WorkCounter implements V3QuantityJoin.Work {
        private int remaining;

        private WorkCounter(int remaining) {
            this.remaining = remaining;
        }

        @Override
        public boolean spend() {
            return remaining-- > 0;
        }
    }
}
