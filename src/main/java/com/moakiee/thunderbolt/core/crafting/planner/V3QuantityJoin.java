package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Exact fixed-quantity join for assembly parts sharing at most two raw materials. */
final class V3QuantityJoin {
    @FunctionalInterface
    interface Work {
        boolean spend();
    }

    record Result(boolean complete, List<V3AssemblyChoices.QuantityOption> choices) {}

    private static final class Node {
        final long first;
        final long second;
        final long cost;
        final Node parent;
        final V3AssemblyChoices.QuantityOption choice;

        Node(long first, long second, long cost, Node parent,
                V3AssemblyChoices.QuantityOption choice) {
            this.first = first;
            this.second = second;
            this.cost = cost;
            this.parent = parent;
            this.choice = choice;
        }
    }

    private V3QuantityJoin() {}

    static Result find(List<List<V3AssemblyChoices.QuantityOption>> groups, long batches,
            long[] capacity, Work work) {
        if (batches <= 0 || capacity.length > 2) return new Result(false, null);
        for (long value : capacity) if (value < 0) return new Result(true, null);
        var choices = new ArrayList<List<V3AssemblyChoices.QuantityOption>>(groups.size());
        for (var group : groups) {
            if (capacity.length == 2) {
                var local = new TreeMap<Long, V3AssemblyChoices.QuantityOption>();
                for (var option : group) {
                    if (!work.spend()) return new Result(false, null);
                    if (option.low() > batches || option.high() < batches
                            || option.units().length != 2
                            || option.units()[0] > capacity[0]
                            || option.units()[1] > capacity[1]) continue;
                    insertOption(local, option);
                }
                if (local.isEmpty()) return new Result(true, null);
                choices.add(new ArrayList<>(local.values()));
            } else {
                V3AssemblyChoices.QuantityOption best = null;
                long units = Long.MAX_VALUE;
                for (var option : group) {
                    if (!work.spend()) return new Result(false, null);
                    if (option.low() > batches || option.high() < batches
                            || option.units().length != capacity.length) continue;
                    long use = capacity.length == 0 ? 0 : option.units()[0];
                    if (use <= (capacity.length == 0 ? 0 : capacity[0])
                            && (best == null || use < units
                            || use == units && option.cost() < best.cost())) {
                        best = option;
                        units = use;
                    }
                }
                if (best == null) return new Result(true, null);
                choices.add(List.of(best));
            }
        }
        if (capacity.length < 2) {
            if (capacity.length == 1) {
                long total = 0;
                for (var choice : choices) {
                    total = Sat.add(total, choice.get(0).units()[0]);
                    if (total > capacity[0]) return new Result(true, null);
                }
            }
            return new Result(true, choices.stream().map(Java17Compat::first).toList());
        }

        var reached = new TreeMap<Long, Node>();
        reached.put(0L, new Node(0, 0, 0, null, null));
        for (var group : choices) {
            var next = new TreeMap<Long, Node>();
            for (var previous : reached.values()) {
                for (var option : group) {
                    if (!work.spend()) return new Result(false, null);
                    long[] units = option.units();
                    if (units[0] > capacity[0] - previous.first
                            || units[1] > capacity[1] - previous.second) continue;
                    long first = previous.first + units[0];
                    long second = previous.second + units[1];
                    long cost = Sat.add(previous.cost, option.cost());
                    if (insertState(next, first, second, cost))
                        next.put(first, new Node(first, second, cost, previous, option));
                }
            }
            if (next.isEmpty()) return new Result(true, null);
            reached = next;
        }

        Node best = null;
        for (var node : reached.values())
            if (best == null || node.cost < best.cost) best = node;
        var result = new V3AssemblyChoices.QuantityOption[groups.size()];
        for (int i = result.length - 1; i >= 0; i--) {
            result[i] = best.choice;
            best = best.parent;
        }
        return new Result(true, List.of(result));
    }

    /** Keep only the resource-minimal options for this fixed quantity. */
    private static void insertOption(NavigableMap<Long, V3AssemblyChoices.QuantityOption> frontier,
            V3AssemblyChoices.QuantityOption option) {
        long first = option.units()[0];
        long second = option.units()[1];
        var previous = frontier.floorEntry(first);
        if (previous != null && previous.getValue().units()[1] <= second) {
            var old = previous.getValue();
            if (old.units()[0] == first && old.units()[1] == second && option.cost() < old.cost())
                frontier.put(first, option);
            else return;
        }
        var next = frontier.ceilingEntry(first);
        while (next != null && next.getValue().units()[1] >= second) {
            frontier.remove(next.getKey());
            next = frontier.ceilingEntry(first);
        }
        frontier.put(first, option);
    }

    /** Keep a Pareto frontier of cumulative withdrawals after each part. */
    private static boolean insertState(NavigableMap<Long, Node> frontier, long first, long second, long cost) {
        var previous = frontier.floorEntry(first);
        if (previous != null && previous.getValue().second <= second) {
            Node old = previous.getValue();
            if (old.first == first && old.second == second && cost < old.cost) return true;
            return false;
        }
        var next = frontier.ceilingEntry(first);
        while (next != null && next.getValue().second >= second) {
            frontier.remove(next.getKey());
            next = frontier.ceilingEntry(first);
        }
        return true;
    }
}
