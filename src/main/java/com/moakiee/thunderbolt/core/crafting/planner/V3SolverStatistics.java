package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.function.Consumer;

/** Optional local observations for offline probes. No persistence or network activity. */
final class V3SolverStatistics {
    record Observation(V3SolverProfile.Features features, String strategy, int allocation, int work, int firstVectorWork,
            boolean exhausted, boolean incomplete, long cost, long lowerBound) {}
    record Model(long[] root, int width, int patterns, V3IntegerDictionary.Mode mode, int workLimit) {}

    private static final ThreadLocal<Consumer<Observation>> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Consumer<Model>> MODELS = new ThreadLocal<>();

    static PlanningCancellation.Scope observe(Consumer<Observation> observer) {
        var previous = CURRENT.get();
        CURRENT.set(observer);
        return () -> {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        };
    }

    static void report(Observation observation) {
        var observer = CURRENT.get();
        if (observer != null) observer.accept(observation);
    }

    static PlanningCancellation.Scope observeModels(Consumer<Model> observer) {
        var previous = MODELS.get();
        MODELS.set(observer);
        return () -> {
            if (previous == null) MODELS.remove();
            else MODELS.set(previous);
        };
    }

    static void model(long[] root, int width, int patterns, V3IntegerDictionary.Mode mode, int workLimit) {
        var observer = MODELS.get();
        if (observer != null) observer.accept(new Model(root.clone(), width, patterns, mode, workLimit));
    }
}
