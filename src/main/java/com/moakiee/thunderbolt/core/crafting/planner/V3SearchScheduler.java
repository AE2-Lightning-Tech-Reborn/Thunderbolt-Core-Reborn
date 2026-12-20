package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/** Deterministic cooperative scheduling over one shared work counter. */
final class V3SearchScheduler {
    interface Task {
        /** Smallest indivisible operation. A quantum is a scheduling hint, never a new budget. */
        int minimumWork();
        Step advance(int quantum);
        default double prior(int work) { return 1; }
        default boolean enabled() { return true; }
        /** Tasks in one group share a fixed total share while their relative priors vary. */
        default int weightGroup() { return -1; }
    }

    record Step(int work, boolean done, boolean progress) {
        Step {
            if (work < 0) throw new IllegalArgumentException("negative search work");
        }
    }

    private final int quantum;
    private final IntSupplier remaining;
    private final BooleanSupplier complete;
    private final List<Entry> entries = new ArrayList<>();

    V3SearchScheduler(IntSupplier remaining, BooleanSupplier complete) {
        this(remaining, complete, Integer.getInteger("thunderbolt.plannerV3.searchQuantum", 1_024));
    }

    V3SearchScheduler(IntSupplier remaining, BooleanSupplier complete, int quantum) {
        this.remaining = remaining;
        this.complete = complete;
        this.quantum = Java17Compat.clamp(quantum, 1, 4_096);
    }

    void add(Task task) { entries.add(new Entry(task)); }

    void run() {
        var rawWeights = new double[entries.size()];
        var weights = new double[entries.size()];
        var groups = new int[entries.size()];
        while (!complete.getAsBoolean()) {
            int available = remaining.getAsInt();
            normalizeWeights(rawWeights, weights, groups);
            Entry next = null;
            double nextWeight = 0;
            double nextFinish = Double.POSITIVE_INFINITY;
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                if (entry.done || !entry.task.enabled() || entry.task.minimumWork() > available) continue;
                double weight = weights[i];
                double finish = entry.service + Math.max(quantum, entry.task.minimumWork()) / weight;
                if (next == null || finish < nextFinish || finish == nextFinish && weight > nextWeight) {
                    next = entry;
                    nextWeight = weight;
                    nextFinish = finish;
                }
            }
            if (next == null) return;
            PlanningCancellation.check();
            int before = remaining.getAsInt();
            // A continuation may finish a rollback or certify its last vector after
            // the final paid operation. Such a task advertises minimumWork() == 0.
            var step = next.task.advance(Math.max(1, Math.min(available, quantum)));
            int charged = before - remaining.getAsInt();
            if (step.work() != charged || charged > available)
                throw new IllegalStateException("search work escaped its shared counter");
            if (charged == 0 && !step.done() && next.task.minimumWork() <= remaining.getAsInt())
                throw new IllegalStateException("non-progressing search");
            next.done = step.done();
            next.work += charged;
            next.service += Math.max(1, charged) / nextWeight;
            // Plateaus retain their prior and a strictly positive share. Only certified
            // incumbent/bound improvements may supply the small, decaying online boost.
            next.reward = next.reward * 0.875 + (step.progress() ? 0.125 : 0);
        }
    }

    /** Normalize each portfolio's active weights so training changes order, not its budget share. */
    private void normalizeWeights(double[] rawWeights, double[] weights, int[] groups) {
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            boolean active = !entry.done && entry.task.enabled();
            groups[i] = active ? entry.task.weightGroup() : -2;
            rawWeights[i] = active ? entry.weight() : 1;
            weights[i] = rawWeights[i];
        }
        for (int i = 0; i < entries.size(); i++) {
            int group = groups[i];
            if (group < 0) continue;
            double total = 0;
            int size = 0;
            for (int j = 0; j < entries.size(); j++) {
                if (groups[j] == group) {
                    total += rawWeights[j];
                    size++;
                }
            }
            if (Double.isFinite(total) && total > 0) {
                for (int j = 0; j < entries.size(); j++)
                    if (groups[j] == group) weights[j] = rawWeights[j] * size / total;
            }
        }
    }

    static boolean enabled() {
        return Boolean.getBoolean("thunderbolt.plannerV3.adaptiveScheduling");
    }

    private static final class Entry {
        final Task task;
        int work;
        boolean done;
        double service;
        double reward;

        Entry(Task task) { this.task = task; }

        double weight() {
            double prior = task.prior(work);
            if (!Double.isFinite(prior) || prior <= 0) prior = 1;
            return Java17Compat.clamp(prior, 0.25, 4) * (1 + 2 * reward);
        }
    }
}
