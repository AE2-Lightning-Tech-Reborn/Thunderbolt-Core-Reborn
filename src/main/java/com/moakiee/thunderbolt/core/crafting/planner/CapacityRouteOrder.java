package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.function.ToLongFunction;

/** Scores one ordered set of routes against the current inventory. */
final class CapacityRouteOrder<K> extends AbstractList<CraftPattern<K>> implements RandomAccess {
    private static final Grouping INDEPENDENT = new Grouping(null, null);
    private static final int[] NO_POSITIONS = new int[0];
    private static final long[] NO_SCORES = new long[0];

    private IdentityHashMap<Object, Integer> firstSource;
    private IdentityHashMap<List<CraftPattern<K>>, Grouping> repairGroups;
    private List<CraftPattern<K>> routes = List.of();
    private int[] groups = NO_POSITIONS;
    private int[] members = NO_POSITIONS;
    private int[] positions = NO_POSITIONS;
    private int[] scratch = NO_POSITIONS;
    private long[] totalScore = NO_SCORES;
    private long[] stockScore = NO_SCORES;
    private long[] maximum = NO_SCORES;
    private long firstScore;

    private record Grouping(int[] groups, int[] members) {
        int group(int position) {
            return groups == null ? position : groups[position];
        }

        boolean hasVariants(int group) {
            return members != null && members[group] > 1;
        }
    }

    static <K> List<CraftPattern<K>> smallOrder(List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> total) {
        int size = patterns.size();
        if (size < 2) return patterns;
        if (size > 3 || !distinctSources(patterns)) return null;
        var first = patterns.get(0);
        var second = patterns.get(1);
        long a = total.applyAsLong(first), b = total.applyAsLong(second);
        if (size == 2) return a >= b ? patterns : List.of(second, first);
        var third = patterns.get(2);
        long c = total.applyAsLong(third);
        if (a >= b) {
            if (b >= c) return patterns;
            return a >= c ? List.of(first, third, second) : List.of(third, first, second);
        }
        if (a >= c) return List.of(second, first, third);
        return b >= c ? List.of(second, third, first) : List.of(third, second, first);
    }

    private static boolean distinctSources(List<? extends CraftPattern<?>> patterns) {
        for (int i = 1, size = patterns.size(); i < size; i++) {
            Object source = patterns.get(i).source();
            if (source == null) continue;
            for (int prior = 0; prior < i; prior++) {
                if (source == patterns.get(prior).source()) return false;
            }
        }
        return true;
    }

    List<CraftPattern<K>> freeze(List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> total, ToLongFunction<CraftPattern<K>> inStock) {
        reserve(patterns.size());
        var grouping = groupSources(patterns, false);
        return scoreAndSort(patterns, grouping, total, inStock) ? patterns : List.copyOf(this);
    }

    /**
     * Scores and sorts {@code patterns} into {@link #positions} without returning {@code this} as
     * a polymorphic {@link List}. Returns {@code true} if {@code patterns} is already in order.
     */
    boolean orderPositions(List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> total, ToLongFunction<CraftPattern<K>> inStock) {
        reserve(patterns.size());
        var grouping = groupSources(patterns, false);
        return scoreAndSort(patterns, grouping, total, inStock);
    }

    int positionAt(int index) {
        return positions[index];
    }

    List<CraftPattern<K>> freezeCurrent() {
        return List.copyOf(this);
    }

    /** Total capacity score computed for index 0 of the most recent {@link #scoreAndSort} call. */
    long firstTotalScore() {
        return firstScore;
    }

    /** The returned view is used before the next score pass replaces its order. */
    List<CraftPattern<K>> repairOrder(List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> total, ToLongFunction<CraftPattern<K>> inStock) {
        reserve(patterns.size());
        if (repairGroups == null) repairGroups = new IdentityHashMap<>();
        var grouping = repairGroups.get(patterns);
        if (grouping == null) {
            grouping = groupSources(patterns, true);
            repairGroups.put(patterns, grouping);
        }
        return scoreAndSort(patterns, grouping, total, inStock) ? patterns : this;
    }

    private void reserve(int required) {
        if (positions.length >= required) return;
        int size = Math.max(required, positions.length * 2);
        groups = new int[size];
        members = new int[size];
        positions = new int[size];
        scratch = new int[size];
        totalScore = new long[size];
        stockScore = new long[size];
        maximum = new long[size];
    }

    private Grouping groupSources(List<CraftPattern<K>> patterns, boolean retain) {
        int size = patterns.size();
        if (size <= 12 && distinctSources(patterns)) return INDEPENDENT;
        if (firstSource == null) firstSource = new IdentityHashMap<>(size);
        Arrays.fill(members, 0, size, 0);
        boolean hasVariants = false;
        for (int i = 0; i < size; i++) {
            Object source = patterns.get(i).source();
            Integer first = source == null ? null : firstSource.putIfAbsent(source, i);
            int group = first == null ? i : first;
            groups[i] = group;
            hasVariants |= ++members[group] > 1;
        }
        firstSource.clear();
        if (!hasVariants) return INDEPENDENT;
        return retain ? new Grouping(Arrays.copyOf(groups, size), Arrays.copyOf(members, size))
                : new Grouping(groups, members);
    }

    private boolean scoreAndSort(List<CraftPattern<K>> patterns, Grouping grouping,
            ToLongFunction<CraftPattern<K>> total, ToLongFunction<CraftPattern<K>> inStock) {
        routes = patterns;
        int size = patterns.size();
        scoreRoutes(grouping, total, inStock);
        if (isOrdered(grouping, size)) {
            firstScore = size > 0 ? totalScore[0] : 0L;
            return true;
        }
        for (int i = 0; i < size; i++) positions[i] = i;
        if (size <= 12) insertionSort(grouping, size);
        else mergeSort(grouping, size);
        firstScore = size > 0 ? totalScore[positions[0]] : 0L;
        return false;
    }

    private void scoreRoutes(Grouping grouping, ToLongFunction<CraftPattern<K>> total,
            ToLongFunction<CraftPattern<K>> inStock) {
        int size = routes.size();
        Arrays.fill(maximum, 0, size, 0L);
        for (int i = 0; i < size; i++) {
            var route = routes.get(i);
            int group = grouping.group(i);
            totalScore[i] = total.applyAsLong(route);
            maximum[group] = Math.max(maximum[group], totalScore[i]);
            if (grouping.hasVariants(group)) stockScore[i] = inStock.applyAsLong(route);
        }
    }

    private boolean isOrdered(Grouping grouping, int size) {
        for (int i = 1; i < size; i++) {
            if (precedes(i, i - 1, grouping)) return false;
        }
        return true;
    }

    private boolean precedes(int left, int right, Grouping grouping) {
        int a = grouping.group(left), b = grouping.group(right);
        if (a != b) {
            long high = maximum[a], low = maximum[b];
            return high != low ? high > low : a < b;
        }
        long direct = stockScore[left], other = stockScore[right];
        if (direct != other) return direct > other;
        return totalScore[left] > totalScore[right];
    }

    private void insertionSort(Grouping grouping, int size) {
        for (int i = 1; i < size; i++) {
            int position = positions[i], at = i;
            while (at > 0 && precedes(position, positions[at - 1], grouping)) {
                positions[at] = positions[--at];
            }
            positions[at] = position;
        }
    }

    private void mergeSort(Grouping grouping, int size) {
        for (int width = 1; width < size; width *= 2) {
            for (int start = 0; start < size; start += 2 * width) {
                int middle = Math.min(size, start + width);
                int end = Math.min(size, start + 2 * width);
                mergePositions(grouping, start, middle, end);
            }
            int[] sorted = scratch;
            scratch = positions;
            positions = sorted;
        }
    }

    private void mergePositions(Grouping grouping, int start, int middle, int end) {
        int left = start, right = middle;
        for (int destination = start; destination < end; destination++) {
            if (right < end && (left == middle || precedes(positions[right], positions[left], grouping))) {
                scratch[destination] = positions[right++];
            } else {
                scratch[destination] = positions[left++];
            }
        }
    }

    @Override
    public CraftPattern<K> get(int position) {
        return routes.get(positions[Objects.checkIndex(position, routes.size())]);
    }

    @Override
    public int size() {
        return routes.size();
    }
}
