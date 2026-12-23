package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;

/**
 * Indexed minimum queue for a pricing pass. Each material owns one pending
 * offer. Improving it moves its key up in place, without retaining stale
 * offers. Equal prices settle by key, and equal offers keep the first route.
 * Callers add only unsettled keys. Routes are final only after removal.
 */
final class V3PriceQueue {
    private final double[] prices;
    private final int[] via;
    private final int[] heap, position;
    private int size;

    V3PriceQueue(double[] prices, int[] via) {
        this.prices = prices;
        this.via = via;
        heap = new int[prices.length];
        position = new int[prices.length];
    }

    void reset() {
        size = 0;
        Arrays.fill(prices, Double.POSITIVE_INFINITY);
    }

    boolean isEmpty() { return size == 0; }

    void offer(int key, int route, double price) {
        double old = prices[key];
        if (!(price < old)) return;
        int i = old == Double.POSITIVE_INFINITY ? size++ : position[key];
        prices[key] = price;
        via[key] = route;
        while (i > 0) {
            int parent = (i - 1) >>> 1;
            int other = heap[parent];
            if (!before(key, other)) break;
            put(i, other);
            i = parent;
        }
        put(i, key);
    }

    int remove() {
        int first = heap[0];
        int key = heap[--size];
        int i = 0;
        while (i < size / 2) {
            int child = 2 * i + 1;
            if (child + 1 < size && before(heap[child + 1], heap[child])) child++;
            int other = heap[child];
            if (!before(other, key)) break;
            put(i, other);
            i = child;
        }
        if (size != 0) put(i, key);
        return first;
    }

    private boolean before(int a, int b) {
        return prices[a] < prices[b] || prices[a] == prices[b] && a < b;
    }

    private void put(int index, int key) {
        heap[index] = key;
        position[key] = index;
    }
}
