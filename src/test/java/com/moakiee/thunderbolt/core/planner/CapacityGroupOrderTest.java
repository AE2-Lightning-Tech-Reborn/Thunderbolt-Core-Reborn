package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.lang.reflect.*;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

class CapacityGroupOrderTest {
    @Test void sourceIdentityGroupsAndEveryCapacityTieKeepTheirOrder() throws Exception {
        Class<?> plannerClass = CraftPlannerV2.class;
        Class<?> diagClass = Class.forName(plannerClass.getName() + "$DiagnosticsCollector");
        var diagCtor = diagClass.getDeclaredConstructors()[0]; diagCtor.setAccessible(true);
        var diag = diagCtor.newInstance(1, 1, new CraftPlannerV2.PlanningSession<Integer>());
        var ctor = Arrays.stream(plannerClass.getDeclaredConstructors())
                .filter(c -> c.getParameterTypes()[0] == CraftGraph.class).findFirst().orElseThrow();
        ctor.setAccessible(true);
        var planner = ctor.newInstance(CraftGraph.<Integer>builder().build(), 1, null, null, diag);
        var method = plannerClass.getDeclaredMethod("groupedCapacityOrder", List.class, ToLongFunction.class, ToLongFunction.class);
        method.setAccessible(true);
        var diagnosticRoute = plannerClass.getDeclaredMethod("diagnosticRoute", long.class, List.class);
        diagnosticRoute.setAccessible(true);
        var workspace = new CapacityRouteOrder<Integer>();
        var random = new Random(2026100127L);
        long[] values = {0, 1, 2, 7, 11, Long.MAX_VALUE / 2, Long.MAX_VALUE};
        int samples = 2048;
        for (int sample = 0; sample < samples; sample++) {
            var sources = new Object[]{null, new String("equal"), new String("equal"), new Object(), new Object()};
            int size = sample % 65;
            var patterns = new ArrayList<CraftPattern<Integer>>();
            var total = new IdentityHashMap<CraftPattern<Integer>, Long>();
            var direct = new IdentityHashMap<CraftPattern<Integer>, Long>();
            for (int i = 0; i < size; i++) {
                var pattern = i > 0 && random.nextInt(7) == 0 ? patterns.get(random.nextInt(i))
                        : new CraftPattern<>(99, 1, List.of(), sample % 3 == 0 ? new Object() : (sample % 3 == 1 ? null : sources[random.nextInt(sources.length)]));
                patterns.add(pattern);
                total.putIfAbsent(pattern, values[random.nextInt(values.length)]);
                direct.putIfAbsent(pattern, values[random.nextInt(values.length)]);
            }
            int[] group = new int[size]; long[] maximum = new long[size];
            var expected = new ArrayList<Integer>();
            for (int i = 0; i < size; i++) {
                group[i] = i; expected.add(i);
                Object source = patterns.get(i).source();
                if (source != null) for (int prior = 0; prior < i; prior++)
                    if (source == patterns.get(prior).source()) { group[i] = prior; break; }
                maximum[group[i]] = Math.max(maximum[group[i]], total.get(patterns.get(i)));
            }
            expected.sort((a, b) -> {
                if (group[a] != group[b]) {
                    int c = Long.compare(maximum[group[b]], maximum[group[a]]);
                    return c != 0 ? c : Integer.compare(group[a], group[b]);
                }
                int c = Long.compare(direct.get(patterns.get(b)), direct.get(patterns.get(a)));
                if (c == 0) c = Long.compare(total.get(patterns.get(b)), total.get(patterns.get(a)));
                return c != 0 ? c : Integer.compare(a, b);
            });
            var before = List.copyOf(patterns);
            ToLongFunction<CraftPattern<Integer>> capacity = total::get;
            ToLongFunction<CraftPattern<Integer>> stocked = direct::get;
            @SuppressWarnings("unchecked")
            var actual = (List<CraftPattern<Integer>>) method.invoke(planner, patterns, capacity, stocked);
            if (!patterns.equals(before) || actual.size() != size) throw new AssertionError("mutation " + sample);
            var repair = CapacityRouteOrder.smallOrder(patterns, capacity);
            if (repair == null) repair = workspace.repairOrder(patterns, capacity, stocked);
            for (int i = 0; i < size; i++) {
                var route = patterns.get(expected.get(i));
                assertSame(route, actual.get(i));
                assertSame(route, repair.get(i));
            }
            if (size > 0) assertSame(actual.getFirst(), diagnosticRoute.invoke(planner, 1L, repair));
        }
    }

    @Test void repeatedOrderSharesOnlySourceMembershipAndRescoresBothCapacities() {
        var source = new Object();
        var a = new CraftPattern<>(99, 1, List.of(), source);
        var b = new CraftPattern<>(99, 1, List.of(), source);
        var singleton = new CraftPattern<>(99, 1, List.of(), new Object());
        var unownedA = new CraftPattern<>(99, 1, List.of(), null);
        var unownedB = new CraftPattern<>(99, 1, List.of(), null);
        var routes = List.of(a, singleton, b, unownedA, unownedB, b);
        var total = new IdentityHashMap<>(Map.of(a, 8L, b, 4L, singleton, 7L, unownedA, 5L, unownedB, 0L));
        var stock = new IdentityHashMap<>(Map.of(a, 0L, b, 4L, singleton, 0L, unownedA, 0L, unownedB, 0L));
        var workspace = new CapacityRouteOrder<Integer>();

        var first = workspace.repairOrder(routes, total::get, stock::get);
        assertSame(workspace, first);
        assertEquals(List.of(b, b, a, singleton, unownedA, unownedB), first);
        total.put(a, 1L);
        total.put(b, 3L);
        total.put(singleton, 12L);
        total.put(unownedA, 4L);
        total.put(unownedB, 4L);
        stock.put(a, 1L);
        stock.put(b, 0L);
        var second = workspace.repairOrder(routes, total::get, stock::get);
        assertSame(first, second);
        assertEquals(List.of(singleton, unownedA, unownedB, a, b, b), second);

        var reranked = new CapacityRouteOrder<Integer>();
        var originalOrder = List.of(singleton, unownedA, unownedB, a, b, b);
        assertSame(originalOrder, reranked.freeze(originalOrder, total::get, stock::get));
        assertSame(originalOrder, workspace.repairOrder(originalOrder, total::get, stock::get));
    }

}
