package com.moakiee.thunderbolt.core.crafting.big;

import com.moakiee.thunderbolt.core.crafting.planner.*;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;

import java.math.BigInteger;
import java.util.*;
import java.util.function.IntPredicate;

/** Exact candidate generation followed by an independent executable-prefix certificate. */
public final class BigCraftingPlanner {
    // One exact recount per newly exposed supply layer, bounded independently of order size.
    private static final int MAX_RECOUNT_LAYERS = 16;

    private BigCraftingPlanner() {}

    /** Keep the diagnostic quantities for reports, including intermediate work absent from escrow. */
    public record Result<K>(
            BigExecutionProgram<K> program, Map<K, BigInteger> missing, boolean verified,
            ExactCraftPlan<K> diagnostic) {
        public Result(BigExecutionProgram<K> program, Map<K, BigInteger> missing, boolean verified) {
            this(program, missing, verified, null);
        }

        public Result {
            missing = Map.copyOf(missing);
        }

        public boolean executable() {
            return verified && missing.isEmpty();
        }
    }

    public static <K> Result<K> plan(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        return plan(graph, target, amount, stock, V3BigTemplate.enabledByDefault());
    }

    /** A selected engine supplies its policy before the order reaches the planning worker. */
    public static <K> Result<K> plan(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock, boolean useV3Template) {
        if (BigAmounts.nonNegative(amount).signum() == 0)
            throw new IllegalArgumentException("amount");
        var result = planCandidate(graph, target, amount, stock, useV3Template);
        if (!result.verified()) return result;
        var reserved = V3BigTemplate.seedShortages(graph, result.program().delta());
        if (reserved.isEmpty()) return result;
        var missing = new HashMap<>(result.missing());
        reserved.forEach((key, n) -> missing.merge(key, n, BigInteger::max));
        return new Result<>(result.program(), missing, true, result.diagnostic());
    }

    private static <K> Result<K> planCandidate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock, boolean useV3Template) {
        // The exact recount and prefix certificate still use the original inventory.
        if (useV3Template) {
            var projected = V3BigTemplate.tryUnit(graph, target, amount, stock,
                    (template, spend) -> certifyUnit(graph, target, amount, stock, template, spend));
            if (projected.isPresent()) return projected.get();
        }
        var result = diagnosticResult(graph, target, amount, stock);
        if (!result.verified() && needsPhysicalRecount(result.diagnostic(), target)) {
            // Keep the original report unless the alternative passes the entire exact proof.
            var physical = recount(graph, target, amount, stock, graph.patternsFor(target), ignored -> true);
            if (physical.isPresent()) return physical.get();
        }
        if (!result.executable() && amount.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            return BigExecutionRecovery.recover(graph, target, amount, stock).orElse(result);
        }
        return result;
    }

    private static <K> boolean needsPhysicalRecount(ExactCraftPlan<K> candidate, K target) {
        // A caller can include pre-existing output in the graph. A new job may never draw it.
        if (candidate.usedStock().containsKey(target)) return true;
        for (var route : candidate.firings().keySet()) {
            PlanningCancellation.check();
            if (!BigExecutionProgram.canRepresent(route)) return true;
        }
        return false;
    }

    private static <K> Optional<Result<K>> certifyUnit(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template, IntPredicate spend) {
        var compact = V3BigRecount.tryPlan(graph, target, amount, stock, template, spend);
        if (compact.isPresent()) return compact;
        if (!hasPartialBatch(template, target)) {
            var repeated = BigExecutionRecovery.fromTemplate(graph, target, amount, stock, template, spend);
            if (repeated.isPresent()) return repeated;
        }
        return recount(graph, target, amount, stock, template.firings().keySet(), spend);
    }

    // Add producers only for actual whole-order shortages. A stocked intermediate
    // may hide a large supply chain that no physical execution would touch.
    private static <K> Optional<Result<K>> recount(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            Collection<CraftPattern<K>> first, IntPredicate spend) {
        int remaining = CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET;
        if (first.size() > remaining || stock.size() > remaining) return Optional.empty();
        var selected = CraftGraph.<K>builder();
        var stockKeys = new HashSet<K>();
        var expanded = new HashSet<K>();
        var next = new ArrayList<>(first);
        expanded.add(target);
        int work = 0;
        for (int layer = 0; layer < MAX_RECOUNT_LAYERS && !next.isEmpty(); layer++) {
            boolean added = false;
            for (var route : next) {
                PlanningCancellation.check();
                long width = 3L + 2L * (route.inputs().size() + (long) route.byproducts().size());
                if (width > remaining || !spend.test((int) width)) return Optional.empty();
                remaining -= (int) width;
                work += (int) width;
                if (route.executionCost() == 0) continue;
                // The physical program accepts a returned mold, but cannot borrow from a
                // private host or infer the states of a finite-durability tool.
                if (!BigExecutionProgram.canRepresent(route)) continue;
                selected.pattern(route);
                added = true;
                expanded.add(route.output());
                int slot = 0;
                for (var input : route.inputs()) {
                    if ((++slot & 255) == 0) PlanningCancellation.check();
                    K key = input.key();
                    if (target.equals(key) || !stockKeys.add(key)) continue;
                    var available = graph.exactStock(key).min(stock.getOrDefault(key, BigInteger.ZERO));
                    if (available.signum() > 0) selected.stockExact(key, available);
                }
            }
            if (!added) return Optional.empty();
            if (work > remaining - stock.size() || !spend.test(work + stock.size())) return Optional.empty();
            remaining -= work + stock.size();
            var exact = diagnosticResult(selected.build(), target, amount, stock);
            if (exact.executable()) return Optional.of(exact);
            next.clear();
            for (K key : exact.diagnostic().missing().keySet()) {
                PlanningCancellation.check();
                if (!expanded.add(key)) continue;
                var routes = graph.patternsFor(key);
                if (routes.size() > remaining || !spend.test(routes.size())) return Optional.empty();
                remaining -= routes.size();
                next.addAll(routes);
            }
        }
        return Optional.empty();
    }

    // Repeating a partly used intermediate batch charges the full yield for every unit.
    // All producers of one key share the same primary demand, even across recipes.
    private static <K> boolean hasPartialBatch(CraftPlan<K> template, K target) {
        var remaining = new HashMap<>(template.grossDemand());
        for (var entry : template.firings().entrySet()) {
            PlanningCancellation.check();
            var route = entry.getKey();
            if (target.equals(route.output())) continue;
            long demand = remaining.getOrDefault(route.output(), 0L);
            long times = entry.getValue();
            if (times > demand / route.outputAmount()) return true;
            remaining.put(route.output(), demand - times * route.outputAmount());
        }
        return false;
    }

    private static <K> Result<K> diagnosticResult(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        var candidate = CraftPlannerV2.planExactDiagnostic(
                graph, target, amount, new CraftPlannerV2.PlanningSession<>(), Set.of());
        // Diagnostics allow wider arithmetic than physical requests and LT's missing-item
        // counters. Keep such a report intact without publishing a truncated withdrawal.
        for (var n : candidate.missing().values()) {
            if (n.bitLength() > BigAmounts.MAX_BITS) return new Result<>(null, Map.of(), false, candidate);
        }
        var supplied = new LinkedHashMap<K, BigInteger>(stock);
        // A craft request always makes fresh output, matching the native AE2 order semantics.
        supplied.remove(target);
        candidate.missing().forEach((k, n) -> supplied.merge(k, n, BigInteger::add));
        var certified = BigExecutionProgram.certify(candidate.firings(), supplied);
        if (certified.isEmpty()) return new Result<>(null, candidate.missing(), false, candidate);
        var program = certified.get();
        var finalStock = new LinkedHashMap<>(program.required());
        BigExecutionProgram.apply(finalStock, program.delta(), BigInteger.ONE);
        if (finalStock.getOrDefault(target, BigInteger.ZERO).compareTo(amount) < 0)
            return new Result<>(null, candidate.missing(), false, candidate);
        var missing = new LinkedHashMap<K, BigInteger>();
        program.required()
                .forEach(
                        (k, n) -> {
                            var have =
                                    Objects.equals(k, target)
                                            ? BigInteger.ZERO
                                            : stock.getOrDefault(k, BigInteger.ZERO);
                            var shortage = n.subtract(have);
                            if (shortage.signum() > 0) missing.put(k, shortage);
                        });
        return new Result<>(program, missing, true, candidate);
    }
}
