package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Bind free conversions before opening the next physical layer. Direct demands own their
 * inventory first. Two unresolved tags can share one new producer if they have a common
 * member. Each conversion still consumes its own whole bundles in the final replay.
 */
final class V3LargeTags<K> {
    private final V3LargeFrontier<K> plan;
    private final Map<K, Long> material;
    private final Map<K, Option<K>> pending = new HashMap<>();

    private static final class Demand<K> {
        long remaining;
        CraftPattern<K> best;

        Demand(long amount) { remaining = amount; }
    }

    private record Option<K>(Demand<K> demand, CraftPattern<K> route) {}

    V3LargeTags(V3LargeFrontier<K> plan, Map<K, Long> material) {
        this.plan = plan;
        this.material = material;
    }

    boolean bind(Map<K, Long> tags) {
        var deferred = new ArrayList<Demand<K>>();
        for (var entry : tags.entrySet()) {
            if (!plan.budget.spend()) return false;
            long missing = plan.withdraw(entry.getKey(), entry.getValue());
            if (missing <= 0) continue;
            var demand = new Demand<K>(missing);
            var prior = plan.stocked ? null : plan.bindings.get(entry.getKey());
            if (prior != null) {
                if (!take(demand, prior, missing)) return false;
                continue;
            }
            if (!choose(entry.getKey(), demand)) return false;
            if (demand.remaining > 0) deferred.add(demand);
        }
        for (var demand : deferred) {
            if (!plan.budget.spend()) return false;
            if (demand.remaining > 0 && !take(demand, demand.best, demand.remaining)) return false;
        }
        return true;
    }

    private boolean choose(K tag, Demand<K> demand) {
        long smallestGap = Sat.SAT;
        boolean shared = false;
        for (var route : plan.routes(tag)) {
            if (!plan.budget.spend(2) || route.executionCost() != 0) return false;
            var slot = route.inputs().getFirst();
            K key = slot.key();
            long units = Sat.mul(demand.remaining, slot.amount());
            if (units >= Sat.SAT) continue;
            long spare = Math.max(0, plan.available(key) - material.getOrDefault(key, 0L));
            boolean touched = material.containsKey(key);
            if (spare >= units) return take(demand, route, demand.remaining);
            if (spare >= slot.amount()) {
                if (!take(demand, route, spare / slot.amount())) return false;
                demand.best = route;
                smallestGap = Sat.mul(demand.remaining, slot.amount());
                shared = true;
                continue;
            }
            if (!plan.stocked && !plan.graph.patternsFor(key).isEmpty()) {
                if (touched) return take(demand, route, demand.remaining);
                if (slot.amount() == 1) {
                    var previous = pending.put(key, new Option<>(demand, route));
                    if (previous != null && previous.demand != demand && previous.demand.remaining > 0)
                        return take(previous.demand, previous.route, previous.demand.remaining)
                                && take(demand, route, demand.remaining);
                }
            }
            long gap = units - spare;
            if (gap < smallestGap || gap == smallestGap && touched && !shared) {
                demand.best = route;
                smallestGap = gap;
                shared = touched;
            }
        }
        return demand.best != null && (!plan.stocked || take(demand, demand.best, demand.remaining));
    }

    private boolean take(Demand<K> demand, CraftPattern<K> route, long times) {
        var slot = route.inputs().getFirst();
        if (!plan.stocked && times == demand.remaining && !plan.graph.patternsFor(slot.key()).isEmpty())
            plan.bindings.put(route.output(), route);
        demand.remaining -= times;
        return plan.record(route, times)
                && material.merge(slot.key(), Sat.mul(times, slot.amount()), Sat::add) < Sat.SAT;
    }
}
