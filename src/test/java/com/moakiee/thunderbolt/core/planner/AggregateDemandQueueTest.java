package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class AggregateDemandQueueTest {
    @Test
    void sparseAndSharedDemandsMatchAnOrderedMapAcrossReuseAndEarlyClears() {
        var queue = new FixedOrderAllocator.AggregateDemands(131_073);
        var expected = new TreeMap<Integer, Long>();
        var random = new Random(20261106);
        int[] boundaries = {0, 63, 64, 65, 127, 128, 65_535, 65_536, 131_072};
        for (int round = 0; round < 200; round++) {
            for (int i = 0; i < 100; i++) {
                int rank = i % 2 == 0 ? boundaries[random.nextInt(boundaries.length)] : random.nextInt(131_073);
                long amount = random.nextInt(8) == 0 ? Sat.SAT / 2 : 1 + random.nextInt(1000);
                expected.merge(rank, amount, Sat::add);
                queue.add(rank, amount);
                if (i % 11 == 0) assertFirst(expected, queue);
            }
            if (round % 3 == 0) {
                queue.clear();
                expected.clear();
            } else {
                while (!expected.isEmpty()) assertFirst(expected, queue);
            }
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void rootDemandRetainsItsFullLongValueBeforeChildAggregationSaturates() {
        var queue = new FixedOrderAllocator.AggregateDemands(65);
        queue.put(0, Long.MAX_VALUE);
        queue.add(64, Sat.SAT - 1);
        queue.add(64, 10);
        assertEquals(0, queue.removeFirst());
        assertEquals(Long.MAX_VALUE, queue.take(0));
        assertEquals(64, queue.removeFirst());
        assertEquals(Sat.SAT, queue.take(64));
        assertTrue(queue.isEmpty());
        queue.put(0, 1);
        assertEquals(0, queue.removeFirst());
        assertEquals(1, queue.take(0));
    }

    private static void assertFirst(TreeMap<Integer, Long> expected, FixedOrderAllocator.AggregateDemands queue) {
        assertFalse(queue.isEmpty());
        var first = expected.pollFirstEntry();
        int rank = queue.removeFirst();
        assertEquals(first.getKey().intValue(), rank);
        assertEquals(first.getValue().longValue(), queue.take(rank));
    }
}
