package com.moakiee.thunderbolt.core.crafting.big;

import com.moakiee.thunderbolt.core.crafting.planner.*;
import java.math.BigInteger;
import java.util.*;
import java.util.function.IntPredicate;

/** Builds a repeatable physical template; final acceptance uses the original exact inventory. */
final class BigExecutionRecovery {
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final BigInteger ONE = BigInteger.ONE;
    private static final int[] MIXED_BATCHES = {2, 3, 4, 6, 8, 12, 16, 24, 32};
    private static final int MAX_SEED_ROUTE_KEYS = 256;
    private static final int MAX_TEMPLATE_STEPS = 200_000;

    private BigExecutionRecovery() {}

    static <K> Optional<BigCraftingPlanner.Result<K>> recover(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        long started = System.nanoTime();
        // The same stock bound rules out both single-recipe and mixed templates.
        boolean mixedRoutes = hasSmallChoice(graph);
        if (mixedRoutes && insufficientRawStock(graph, target, amount, stock)) return Optional.empty();

        var direct = CraftPlannerV2.findExactExecutionTemplate(graph, target, amount, stock)
                .flatMap(template -> fromTemplate(graph, target, amount, stock, template));
        if (direct.isPresent()) return direct;

        // Avoid repeating multi-second whole-pack template searches on huge graphs.
        long firstElapsed = Math.max(0L, System.nanoTime() - started);
        if (firstElapsed > 1_500_000_000L) {
            return Optional.empty();
        }

        long inferredBatch = CraftPlannerV2.inferExactTemplateBatch(graph, target);
        if (inferredBatch > 1L) {
            var scaled = recoverScaledBatch(graph, target, amount, stock, inferredBatch, false);
            if (scaled.isPresent()) return scaled;
            if (System.nanoTime() - started < 2_000_000_000L) {
                scaled = recoverScaledBatch(graph, target, amount, stock, inferredBatch, true);
                if (scaled.isPresent()) return scaled;
            }
        }
        if (System.nanoTime() - started < 2_000_000_000L) {
            var unitQuota = recoverScaledBatch(graph, target, amount, stock, 1L, false);
            if (unitQuota.isPresent()) return unitQuota;
        }
        // Output LCM misses stock ratios (e.g. two one-output recipes must alternate).
        // Bound retries by graph size as well as elapsed time, independently of order magnitude.
        if (mixedRoutes) {
            for (int batch : MIXED_BATCHES) {
                if (batch == inferredBatch) continue;
                if (System.nanoTime() - started >= 2_000_000_000L
                        || PlanningCancellation.remainingNanos(100_000_000L) < 100_000_000L) break;
                var mixed = recoverScaledBatch(graph, target, amount, stock, batch, false);
                if (mixed.isPresent()) return mixed;
            }
        }
        return Optional.empty();
    }

    /**
     * Pool the raw inputs of all target recipes as if they were interchangeable. Even a
     * mixture must pay at least the cheapest raw cost per output. Round only after scaling
     * to the whole order, since different recipes can supply the last partial batch.
     */
    static <K> boolean insufficientRawStock(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        // Side outputs can replenish a raw input or supply the target itself.
        if (graph.hasByproducts()) return false;
        var counted = new HashSet<K>();
        BigInteger available = ZERO;
        BigInteger minimum = null;
        for (var pattern : graph.patternsFor(target)) {
            BigInteger raw = ZERO;
            for (var input : pattern.inputs()) {
                PlanningCancellation.check();
                if (input.returned() || !graph.patternsFor(input.key()).isEmpty()) continue;
                raw = raw.add(input.exactAmount());
                if (counted.add(input.key())) {
                    available = available.add(stock.getOrDefault(input.key(), ZERO).max(ZERO));
                }
            }
            if (raw.signum() == 0) return false;
            var required = amount.multiply(raw).subtract(ONE).divide(pattern.exactOutputAmount()).add(ONE);
            minimum = minimum == null ? required : minimum.min(required);
        }
        return minimum != null && available.compareTo(minimum) < 0;
    }

    private static <K> boolean hasSmallChoice(CraftGraph<K> graph) {
        if (graph.outputKeys().size() > 256) return false;
        int patterns = 0;
        boolean choice = false;
        for (var key : graph.outputKeys()) {
            int count = graph.patternsFor(key).size();
            if (count > 512 - patterns) return false;
            patterns += count;
            choice |= count > 1;
        }
        return choice;
    }

    static <K> Optional<BigCraftingPlanner.Result<K>> fromTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template) {
        return fromTemplate(graph, target, amount, stock, template, ignored -> true);
    }

    static <K> Optional<BigCraftingPlanner.Result<K>> fromTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template, IntPredicate spend) {
        var certified = certifyTemplate(graph, target, amount, stock, template, spend);
        if (certified.isEmpty()) return Optional.empty();
        var supplied = suppliedStock(stock, target);
        BigInteger output = certified.get().delta().getOrDefault(target, ZERO);
        if (output.signum() <= 0) return Optional.empty();
        BigInteger repetitions = amount.subtract(ONE).divide(output).add(ONE);
        var repeatedRaw = repeatAsRawBlock(certified.get(), repetitions);
        if (repeatedRaw.isEmpty()) return Optional.empty();
        return assembleVerifiedRawResult(List.of(repeatedRaw.get()), target, amount, supplied);
    }

    /**
     * Plans a {@code batchAmount}-unit main block repeated {@code floor(amount / batchOutput)} times
     * under exact per-batch stock quotas, then covers any positive remainder with a tail block from
     * residual exact inventory. Final acceptance verifies the assembled blocks against original stock.
     */
    private static <K> Optional<BigCraftingPlanner.Result<K>> recoverScaledBatch(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            long batchAmount, boolean keepSubBatchSeeds) {
        var templateOpt = CraftPlannerV2.findScaledExactExecutionTemplate(
                graph, target, amount, batchAmount, stock, keepSubBatchSeeds);
        if (templateOpt.isEmpty()) return Optional.empty();
        var supplied = suppliedStock(stock, target);
        var certifiedMain = certifyTemplate(graph, target, amount, stock, templateOpt.get(), ignored -> true);
        if (certifiedMain.isEmpty()) return Optional.empty();
        var mainProgram = certifiedMain.get();
        BigInteger mainOut = mainProgram.delta().getOrDefault(target, ZERO);
        if (mainOut.signum() <= 0) return Optional.empty();

        BigInteger[] divRem = amount.divideAndRemainder(mainOut);
        BigInteger fullReps = divRem[0];
        BigInteger remainder = divRem[1];
        if (remainder.signum() == 0) {
            var rawOpt = repeatAsRawBlock(mainProgram, fullReps);
            if (rawOpt.isEmpty()) return Optional.empty();
            return assembleVerifiedRawResult(List.of(rawOpt.get()), target, amount, supplied);
        }
        // First check if simply rounding up by 1 batch fits original exact stock.
        BigInteger ceilReps = fullReps.add(ONE);
        var ceilRawOpt = repeatAsRawBlock(mainProgram, ceilReps);
        if (ceilRawOpt.isPresent()) {
            var rounded = assembleVerifiedRawResult(List.of(ceilRawOpt.get()), target, amount, supplied);
            if (rounded.isPresent()) return rounded;
        }
        if (fullReps.signum() == 0 || remainder.compareTo(BigInteger.valueOf(Sat.SAT - 1)) > 0) {
            return Optional.empty();
        }
        var mainRawOpt = repeatAsRawBlock(mainProgram, fullReps);
        if (mainRawOpt.isEmpty()) return Optional.empty();
        var mainProgramRepeated = BigExecutionProgram.ofRaw(List.of(mainRawOpt.get()));
        if (!mainProgramRepeated.fitsExecutionBounds()) return Optional.empty();
        for (var entry : mainProgramRepeated.required().entrySet()) {
            PlanningCancellation.check();
            if (entry.getValue().compareTo(supplied.getOrDefault(entry.getKey(), ZERO)) > 0) {
                return Optional.empty();
            }
        }

        // Compute residual exact stock after executing the main block, then plan the exact tail.
        var residualStock = new LinkedHashMap<K, BigInteger>(supplied);
        BigExecutionProgram.applyToPlanningStock(residualStock, mainProgramRepeated.delta(), ONE);
        residualStock.remove(target);

        long remLong = remainder.longValueExact();
        var tailPlanOpt = CraftPlannerV2.findResidualExactPlan(graph, target, remLong, residualStock);
        if (tailPlanOpt.isEmpty()) return Optional.empty();
        var certifiedTail = certifyTemplate(graph, target, remainder, residualStock, tailPlanOpt.get(), ignored -> true);
        if (certifiedTail.isEmpty()) return Optional.empty();

        var rawBlocks = new ArrayList<BigExecutionProgram.PendingBlock<K>>(
                1 + certifiedTail.get().blocks().size());
        rawBlocks.add(mainRawOpt.get());
        for (var tb : certifiedTail.get().blocks()) {
            rawBlocks.add(new BigExecutionProgram.PendingBlock<>(tb.steps(), tb.repetitions()));
        }
        return assembleVerifiedRawResult(rawBlocks, target, amount, supplied);
    }

    private static <K> Optional<BigExecutionProgram<K>> certifyTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template, IntPredicate spend) {
        var counts = new IdentityHashMap<CraftPattern<K>, BigInteger>();
        for (var entry : template.firings().entrySet()) {
            if (!BigExecutionProgram.canRepresent(entry.getKey())) return Optional.empty();
            counts.put(entry.getKey(), BigInteger.valueOf(entry.getValue()));
        }
        var supplied = suppliedStock(stock, target);
        return certifyWithSeeds(counts, graph, supplied, amount, spend);
    }

    private static <K> Map<K, BigInteger> suppliedStock(Map<K, BigInteger> stock, K target) {
        var supplied = new LinkedHashMap<K, BigInteger>(stock);
        supplied.remove(target);
        return supplied;
    }

    private static <K> Optional<BigExecutionProgram.PendingBlock<K>> repeatAsRawBlock(
            BigExecutionProgram<K> certified, BigInteger repetitions) {
        var blocks = certified.blocks();
        if (blocks.size() == 1) {
            var only = blocks.getFirst();
            return Optional.of(new BigExecutionProgram.PendingBlock<>(
                    only.steps(), only.repetitions().multiply(repetitions)));
        }
        var steps = new ArrayList<BigExecutionProgram.Step<K>>();
        for (var block : blocks) {
            int room = (MAX_TEMPLATE_STEPS - steps.size()) / block.steps().size();
            if (block.repetitions().compareTo(BigInteger.valueOf(room)) > 0) return Optional.empty();
            for (int repeat = block.repetitions().intValueExact(); repeat > 0; repeat--) {
                PlanningCancellation.check();
                steps.addAll(block.steps());
            }
        }
        return Optional.of(new BigExecutionProgram.PendingBlock<>(steps, repetitions));
    }

    private static <K> Optional<BigCraftingPlanner.Result<K>> assembleVerifiedRawResult(
            List<BigExecutionProgram.PendingBlock<K>> rawBlocks, K target, BigInteger amount,
            Map<K, BigInteger> supplied) {
        var program = BigExecutionProgram.ofRaw(rawBlocks);
        if (!program.fitsExecutionBounds()) return Optional.empty();
        return finish(program, target, amount, supplied);
    }

    /** A whole-order recount still needs its physical startup seeds and every executable prefix. */
    static <K> Optional<BigCraftingPlanner.Result<K>> fromWholeCounts(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            Map<CraftPattern<K>, BigInteger> counts, IntPredicate spend) {
        var supplied = suppliedStock(stock, target);
        return certifyWithSeeds(counts, graph, supplied, ONE, spend)
                .flatMap(program -> finish(program, target, amount, supplied));
    }

    private static <K> Optional<BigCraftingPlanner.Result<K>> finish(
            BigExecutionProgram<K> program, K target, BigInteger amount, Map<K, BigInteger> supplied) {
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
        for (var block : program.blocks()) {
            BigInteger reps = block.repetitions();
            for (var step : block.steps()) {
                firings.merge(step.recipe(), step.copies().multiply(reps), BigInteger::add);
            }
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

    private static <K> Optional<BigExecutionProgram<K>> certifyWithSeeds(
            Map<CraftPattern<K>, BigInteger> counts, CraftGraph<K> graph,
            Map<K, BigInteger> stock, BigInteger repetitions, IntPredicate spend) {
        var arcs = new IdentityHashMap<CraftPattern<K>, BigExecutionProgram.Summary<K>>(counts.size());
        var delta = new LinkedHashMap<K, BigInteger>();
        counts.forEach((pattern, times) -> {
            PlanningCancellation.check();
            var physical = BigExecutionProgram.arcs(pattern);
            arcs.put(pattern, physical);
            physical.delta().forEach((key, value) ->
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
                    if (!spend.test(1)) return Optional.empty();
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
        return BigExecutionProgram.certify(counts, stock, arcs);
    }
}
