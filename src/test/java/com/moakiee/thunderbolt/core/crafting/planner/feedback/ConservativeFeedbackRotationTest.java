package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConservativeFeedbackRotationTest {
    @Test
    void growingRingsKeepTheExactSeedAndSequentialTailOfEveryRotation() {
        for (int width = 1; width <= 8; width++) {
            var patterns = new ArrayList<CraftPattern<Integer>>();
            var states = new LinkedHashSet<Integer>();
            var counts = new LinkedHashMap<CraftPattern<Integer>, Long>();
            for (int i = 0; i < width; i++) {
                states.add(i);
                var pattern = new CraftPattern<>((i + 1) % width, i == 0 ? 2 : 1,
                        List.of(CraftInput.of(i, 1)), null);
                patterns.add(pattern);
                counts.put(pattern, 10_000L + i);
            }
            var actual = ConservativeFeedbackAnalysis.fixedCountSchedules(states, patterns, counts);
            var expected = new LinkedHashSet<Map<Integer, BigInteger>>();
            for (int start : states) expected.add(literalRotation(width, start));
            assertEquals(List.copyOf(expected), actual.stream().map(
                    ConservativeFeedbackAnalysis.ScheduleOption::required).toList(), "width " + width);
            for (var option : actual) {
                for (int i : states) {
                    int previous = (i + width - 1) % width;
                    long net = (10_000L + previous) * (previous == 0 ? 2 : 1) - (10_000L + i);
                    assertEquals(BigInteger.valueOf(net), option.delta().getOrDefault(i, BigInteger.ZERO));
                }
            }
        }
    }

    // The first step supplies one seed. Every subsequent cursor is
    // enabled, so literal replay needs no checkpoint or ordering logic.
    private static Map<Integer, BigInteger> literalRotation(int width, int start) {
        int steps = Math.min(4_096, 65_536 / width / width);
        long[] stock = new long[width], left = new long[width];
        for (int i = 0; i < width; i++) left[i] = 10_000L + i;
        var need = new LinkedHashMap<Integer, BigInteger>();
        need.put(start, BigInteger.ONE);
        stock[start]++;
        for (int step = 0; step < steps - 1; step++) {
            int i = (start + step) % width;
            assertTrue(stock[i] > 0);
            stock[i]--;
            stock[(i + 1) % width] += i == 0 ? 2 : 1;
            left[i]--;
        }
        for (int offset = 0; offset < width; offset++) {
            int i = (start + offset) % width;
            long shortage = (width == 1 ? 1 : left[i]) - stock[i];
            if (shortage > 0) {
                need.merge(i, BigInteger.valueOf(shortage), BigInteger::add);
                stock[i] += shortage;
            }
            stock[i] -= left[i];
            stock[(i + 1) % width] += left[i] * (i == 0 ? 2 : 1);
        }
        return need;
    }
}
