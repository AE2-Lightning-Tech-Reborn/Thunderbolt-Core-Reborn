package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Primary demand assigned to one route during fixed-vector replay. */
final class FixedPatternAllocation<K> {
    private final CraftPattern<K> pattern;
    private final long times;
    private final long produced;
    private final long minimumOwn;
    private long allocated;

    private FixedPatternAllocation(
            CraftPattern<K> pattern, long times, long produced, long minimumOwn) {
        this.pattern = pattern;
        this.times = times;
        this.produced = produced;
        this.minimumOwn = minimumOwn;
    }

    CraftPattern<K> pattern() {
        return pattern;
    }

    long times() {
        return times;
    }

    long allocated() {
        return allocated;
    }

    private long produced() {
        return produced;
    }

    private long minimumOwn() {
        return minimumOwn;
    }

    /**
     * Graph traversal counts every registration. A firing quota belongs to the pattern object
     * and may be claimed only once, even when several registrations point to it. Expansions
     * with the same source but different identities remain independent.
     */
    static <K> List<CraftPattern<K>> distinctRoutes(List<CraftPattern<K>> routes) {
        int n = routes.size();
        if (n < 2) return routes;
        if (n == 2) return routes.get(0) == Java17Compat.last(routes) ? List.of(routes.get(0)) : routes;
        var seen = n > 8 ? new IdentityHashMap<CraftPattern<K>, Boolean>(n) : null;
        List<CraftPattern<K>> distinct = null;
        for (int i = 0; i < n; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            var route = routes.get(i);
            boolean duplicate = seen != null && seen.put(route, Boolean.TRUE) != null;
            if (seen == null) {
                for (int j = 0; j < i; j++) duplicate |= routes.get(j) == route;
            }
            if (duplicate) {
                if (distinct == null) distinct = new ArrayList<>(routes.subList(0, i));
            } else if (distinct != null) distinct.add(route);
        }
        return distinct == null ? routes : distinct;
    }

    /**
     * Assigns primary demand to an exact firing vector. Every active route receives enough demand to
     * justify its final firing; any remaining batch surplus is still available to the shared pool.
     */
    static <K> List<FixedPatternAllocation<K>> allocate(
            long demand,
            List<CraftPattern<K>> patterns,
            Map<CraftPattern<K>, Long> quotas) {
        patterns = distinctRoutes(patterns);
        List<FixedPatternAllocation<K>> selected = new ArrayList<>();
        long minimumAllocated = 0L;
        long totalProduced = 0L;
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            long times = quotas.getOrDefault(pattern, 0L);
            if (times <= 0L) continue;
            long produced = Sat.mul(times, pattern.outputAmount());
            long minimumOwn = Sat.add(
                    Sat.mul(times - 1L, pattern.outputAmount()), 1L);
            minimumAllocated = Sat.add(minimumAllocated, minimumOwn);
            totalProduced = Sat.add(totalProduced, produced);
            selected.add(new FixedPatternAllocation<>(pattern, times, produced, minimumOwn));
        }
        if (selected.isEmpty() || minimumAllocated > demand || totalProduced < demand) {
            return List.of();
        }

        long remainingExtra = demand - minimumAllocated;
        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            long extra = Math.min(
                    remainingExtra, allocation.produced() - allocation.minimumOwn());
            allocation.allocated = Sat.add(allocation.minimumOwn(), extra);
            remainingExtra -= extra;
        }
        return remainingExtra == 0L ? selected : List.of();
    }

    static <K> long minimumDemand(
            List<CraftPattern<K>> patterns, Map<CraftPattern<K>, Long> quotas) {
        patterns = distinctRoutes(patterns);
        long required = 0L;
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            long times = quotas.getOrDefault(pattern, 0L);
            if (times > 0L) required = Sat.add(required,
                    Sat.add(Sat.mul(times - 1L, pattern.outputAmount()), 1L));
        }
        return required;
    }
}
