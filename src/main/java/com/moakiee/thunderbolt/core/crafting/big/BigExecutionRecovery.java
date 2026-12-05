package com.moakiee.thunderbolt.core.crafting.big;

import com.moakiee.thunderbolt.core.crafting.planner.*;
import java.math.BigInteger;
import java.util.*;

/** Builds a repeatable physical template; final acceptance uses the original exact inventory. */
final class BigExecutionRecovery {
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final BigInteger ONE = BigInteger.ONE;
    private static final int MAX_SEED_ROUTE_KEYS = 256;
    private static final int MAX_TEMPLATE_STEPS = 200_000;

    private BigExecutionRecovery() {}

    static <K> Optional<BigCraftingPlanner.Result<K>> recover(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        return CraftPlannerV2.findExactExecutionTemplate(graph, target, amount, stock)
                .flatMap(template -> fromTemplate(graph, target, amount, stock, template));
    }

    static <K> Optional<BigCraftingPlanner.Result<K>> fromTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template) {
        var counts = new IdentityHashMap<CraftPattern<K>, BigInteger>();
        template.firings().forEach((pattern, times) -> counts.put(pattern, BigInteger.valueOf(times)));
        var supplied = new LinkedHashMap<K, BigInteger>(stock);
        supplied.remove(target);
        closeSeeds(counts, graph, supplied, amount);
        var certified = BigExecutionProgram.certify(counts, supplied);
        if (certified.isEmpty()) return Optional.empty();
        BigInteger output = certified.get().delta().getOrDefault(target, ZERO);
        if (output.signum() <= 0) return Optional.empty();
        BigInteger repetitions = amount.subtract(ONE).divide(output).add(ONE);
        var steps = new ArrayList<BigExecutionProgram.Step<K>>();
        for (var block : certified.get().blocks()) {
            int room = (MAX_TEMPLATE_STEPS - steps.size()) / block.steps().size();
            if (block.repetitions().compareTo(BigInteger.valueOf(room)) > 0) return Optional.empty();
            for (int repeat = block.repetitions().intValueExact(); repeat > 0; repeat--) {
                PlanningCancellation.check();
                steps.addAll(block.steps());
            }
        }
        var program = BigExecutionProgram.of(List.of(BigExecutionProgram.block(steps, repetitions)));
        for (var entry : program.required().entrySet()) {
            PlanningCancellation.check();
            if (entry.getValue().compareTo(supplied.getOrDefault(entry.getKey(), ZERO)) > 0) {
                return Optional.empty();
            }
        }
        if (program.required().getOrDefault(target, ZERO).signum() > 0
                || program.delta().getOrDefault(target, ZERO).compareTo(amount) < 0) {
            return Optional.empty();
        }
        var firings = new IdentityHashMap<CraftPattern<K>, BigInteger>();
        for (var step : steps) {
            firings.merge(step.recipe(), step.copies().multiply(repetitions), BigInteger::add);
        }
        var gross = new HashMap<K, BigInteger>();
        gross.put(target, amount);
        firings.forEach((pattern, times) -> {
            PlanningCancellation.check();
            for (var input : pattern.inputs()) {
                gross.merge(input.key(), input.unitsForExact(times), BigInteger::add);
            }
        });
        var diagnostic = new ExactCraftPlan<>(firings, program.required(), Map.of(), gross, false);
        return Optional.of(new BigCraftingPlanner.Result<>(program, Map.of(), true, diagnostic));
    }

    private static <K> void closeSeeds(
            Map<CraftPattern<K>, BigInteger> counts, CraftGraph<K> graph,
            Map<K, BigInteger> stock, BigInteger repetitions) {
        var delta = new LinkedHashMap<K, BigInteger>();
        counts.forEach((pattern, times) -> {
            PlanningCancellation.check();
            BigExecutionProgram.arcs(pattern).delta().forEach((key, value) ->
                    delta.merge(key, value.multiply(times), BigInteger::add));
        });
        for (var deficit : new ArrayList<>(delta.entrySet())) {
            PlanningCancellation.check();
            var have = stock.getOrDefault(deficit.getKey(), ZERO);
            if (deficit.getValue().signum() >= 0 || have.signum() == 0
                    || have.compareTo(deficit.getValue().negate().multiply(repetitions)) >= 0) continue;
            var demand = deficit.getValue().negate();
            var queue = new ArrayDeque<K>();
            var seen = new HashSet<K>();
            var next = new HashMap<K, CraftPattern<K>>();
            queue.add(deficit.getKey());
            seen.add(deficit.getKey());
            K source = null;
            while (!queue.isEmpty() && seen.size() < MAX_SEED_ROUTE_KEYS) {
                PlanningCancellation.check();
                K key = queue.remove();
                if (delta.getOrDefault(key, ZERO).compareTo(demand) >= 0) {
                    source = key;
                    break;
                }
                for (var pattern : graph.patternsFor(key)) {
                    PlanningCancellation.check();
                    if (pattern.inputs().size() != 1 || !pattern.byproducts().isEmpty()) continue;
                    var input = pattern.inputs().getFirst();
                    if (input.returned() || input.remainder() != null || input.reusableStockSource() != null
                            || !input.exactAmount().equals(ONE)
                            || !pattern.exactOutputAmount().equals(ONE)) continue;
                    if (seen.add(input.key())) {
                        next.put(input.key(), pattern);
                        queue.add(input.key());
                    }
                }
            }
            if (source == null) continue;
            K cursor = source;
            while (!cursor.equals(deficit.getKey())) {
                PlanningCancellation.check();
                var pattern = next.get(cursor);
                counts.merge(pattern, demand, BigInteger::add);
                cursor = pattern.output();
            }
            delta.merge(source, demand.negate(), BigInteger::add);
            delta.merge(deficit.getKey(), demand, BigInteger::add);
        }
    }
}
