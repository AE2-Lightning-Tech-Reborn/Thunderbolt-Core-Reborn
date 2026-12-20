package com.moakiee.thunderbolt.core.crafting.planner;

/**
 * Measurements exported by one planning request, including optional refinement.
 */
public record PlanningDiagnostics(
        int reachableWorkEstimate,
        int reachableItems,
        int reachablePatterns,
        int inputEdges,
        int contendedOutputs,
        int cycleCuts,
        boolean seedOrdered,
        int configuredSearchBudget,
        int consumedSearchBudget,
        int configuredResolutionBudget,
        int consumedResolutionBudget,
        int configuredFallbackBudget,
        int consumedFallbackBudget,
        int planRuns,
        int compiledOrientations,
        int reusedCompilations,
        int hotNodeVisits,
        int dynamicCapacityEvaluations,
        int equivalentRoutesPruned,
        int failureMemoHits,
        int frontierPeak,
        boolean searchCutoff,
        boolean resolutionCutoff,
        boolean fallbackCutoff,
        long graphCompileNanos,
        long linearPassNanos,
        long searchNanos,
        long totalNanos,
        int separatorWidthPeak,
        int lowWidthAttempts,
        int lowWidthSolved,
        int lowWidthInfeasible,
        int lowWidthCutoffs,
        int lowWidthIntegerNodes,
        int missingRefinementProbes,
        int missingRefinementImprovements,
        long missingRefinementNanos,
        int consumptionOptimizationProbes,
        int consumptionOptimizationImprovements,
        long consumptionOptimizationNanos) {

    /** Source-compatible constructor for callers predating feasible-plan optimization. */
    public PlanningDiagnostics(
            int reachableWorkEstimate, int reachableItems, int reachablePatterns, int inputEdges,
            int contendedOutputs, int cycleCuts, boolean seedOrdered, int configuredSearchBudget,
            int consumedSearchBudget, int configuredResolutionBudget, int consumedResolutionBudget,
            int configuredFallbackBudget, int consumedFallbackBudget, int planRuns,
            int compiledOrientations, int reusedCompilations, int hotNodeVisits,
            int dynamicCapacityEvaluations, int equivalentRoutesPruned, int failureMemoHits,
            int frontierPeak, boolean searchCutoff, boolean resolutionCutoff, boolean fallbackCutoff,
            long graphCompileNanos, long linearPassNanos, long searchNanos, long totalNanos,
            int separatorWidthPeak, int lowWidthAttempts, int lowWidthSolved, int lowWidthInfeasible,
            int lowWidthCutoffs, int lowWidthIntegerNodes, int missingRefinementProbes,
            int missingRefinementImprovements, long missingRefinementNanos) {
        this(reachableWorkEstimate, reachableItems, reachablePatterns, inputEdges, contendedOutputs,
                cycleCuts, seedOrdered, configuredSearchBudget, consumedSearchBudget,
                configuredResolutionBudget, consumedResolutionBudget, configuredFallbackBudget,
                consumedFallbackBudget, planRuns, compiledOrientations, reusedCompilations, hotNodeVisits,
                dynamicCapacityEvaluations, equivalentRoutesPruned, failureMemoHits, frontierPeak,
                searchCutoff, resolutionCutoff, fallbackCutoff, graphCompileNanos, linearPassNanos,
                searchNanos, totalNanos, separatorWidthPeak, lowWidthAttempts, lowWidthSolved,
                lowWidthInfeasible, lowWidthCutoffs, lowWidthIntegerNodes, missingRefinementProbes,
                missingRefinementImprovements, missingRefinementNanos, 0, 0, 0L);
    }

    /** Small-graph recovery spends the existing request-wide search allowance. */
    PlanningDiagnostics withAdditionalSearchWork(int work, long total) {
        return withAdditionalSearchWork(work, total, false);
    }

    /** Additional cutoff is reported only after the shared work counter actually refuses work. */
    PlanningDiagnostics withAdditionalSearchWork(int work, long total, boolean additionalSearchCutoff) {
        return new PlanningDiagnostics(reachableWorkEstimate, reachableItems, reachablePatterns, inputEdges, contendedOutputs,
                cycleCuts, seedOrdered, configuredSearchBudget, consumedSearchBudget + work,
                configuredResolutionBudget, consumedResolutionBudget, configuredFallbackBudget,
                consumedFallbackBudget, planRuns, compiledOrientations, reusedCompilations, hotNodeVisits,
                dynamicCapacityEvaluations, equivalentRoutesPruned, failureMemoHits, frontierPeak,
                searchCutoff || additionalSearchCutoff, resolutionCutoff, fallbackCutoff, graphCompileNanos, linearPassNanos,
                searchNanos, total, separatorWidthPeak, lowWidthAttempts, lowWidthSolved,
                lowWidthInfeasible, lowWidthCutoffs, lowWidthIntegerNodes, missingRefinementProbes,
                missingRefinementImprovements, missingRefinementNanos, consumptionOptimizationProbes,
                consumptionOptimizationImprovements, consumptionOptimizationNanos);
    }

    /** Phase counters describe the initial search; optional probes have separate counters and total time includes both. */
    PlanningDiagnostics withConsumptionOptimization(int probes, int improvements, long nanos, long total) {
        return withOptionalWork(missingRefinementProbes, missingRefinementImprovements, missingRefinementNanos,
                probes, improvements, nanos, total);
    }

    PlanningDiagnostics withOptionalWork(int supplyProbes, int supplyImprovements, long supplyNanos,
            int probes, int improvements, long nanos, long total) {
        return new PlanningDiagnostics(reachableWorkEstimate, reachableItems, reachablePatterns, inputEdges, contendedOutputs,
                cycleCuts, seedOrdered, configuredSearchBudget, consumedSearchBudget,
                configuredResolutionBudget, consumedResolutionBudget, configuredFallbackBudget,
                consumedFallbackBudget, planRuns, compiledOrientations, reusedCompilations, hotNodeVisits,
                dynamicCapacityEvaluations, equivalentRoutesPruned, failureMemoHits, frontierPeak,
                searchCutoff, resolutionCutoff, fallbackCutoff, graphCompileNanos, linearPassNanos,
                searchNanos, total, separatorWidthPeak, lowWidthAttempts, lowWidthSolved,
                lowWidthInfeasible, lowWidthCutoffs, lowWidthIntegerNodes, supplyProbes,
                supplyImprovements, supplyNanos, probes, improvements, nanos);
    }

    /** Retains the existing constructor for integrations that do not report optional refinement. */
    public PlanningDiagnostics(
            int reachableWorkEstimate, int reachableItems, int reachablePatterns, int inputEdges,
            int contendedOutputs, int cycleCuts, boolean seedOrdered, int configuredSearchBudget,
            int consumedSearchBudget, int configuredResolutionBudget, int consumedResolutionBudget,
            int configuredFallbackBudget, int consumedFallbackBudget, int planRuns,
            int compiledOrientations, int reusedCompilations, int hotNodeVisits,
            int dynamicCapacityEvaluations, int equivalentRoutesPruned, int failureMemoHits,
            int frontierPeak, boolean searchCutoff, boolean resolutionCutoff, boolean fallbackCutoff,
            long graphCompileNanos, long linearPassNanos, long searchNanos, long totalNanos,
            int separatorWidthPeak, int lowWidthAttempts, int lowWidthSolved, int lowWidthInfeasible,
            int lowWidthCutoffs, int lowWidthIntegerNodes) {
        this(reachableWorkEstimate, reachableItems, reachablePatterns, inputEdges, contendedOutputs,
                cycleCuts, seedOrdered, configuredSearchBudget, consumedSearchBudget,
                configuredResolutionBudget, consumedResolutionBudget, configuredFallbackBudget,
                consumedFallbackBudget, planRuns, compiledOrientations, reusedCompilations,
                hotNodeVisits, dynamicCapacityEvaluations, equivalentRoutesPruned, failureMemoHits,
                frontierPeak, searchCutoff, resolutionCutoff, fallbackCutoff, graphCompileNanos,
                linearPassNanos, searchNanos, totalNanos, separatorWidthPeak, lowWidthAttempts,
                lowWidthSolved, lowWidthInfeasible, lowWidthCutoffs, lowWidthIntegerNodes, 0, 0, 0L);
    }

    public static PlanningDiagnostics empty() {
        return new PlanningDiagnostics(
                0, 0, 0, 0, 0, 0, false,
                0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0, false, false, false,
                0L, 0L, 0L, 0L,
                0, 0, 0, 0, 0, 0);
    }

}
