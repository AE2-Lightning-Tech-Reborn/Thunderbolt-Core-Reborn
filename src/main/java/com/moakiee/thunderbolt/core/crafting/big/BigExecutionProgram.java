package com.moakiee.thunderbolt.core.crafting.big;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.*;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;

import java.math.BigInteger;
import java.util.*;

/**
 * Executable-prefix proof with repeated blocks; neither quantities nor repetitions become loops.
 */
public record BigExecutionProgram<K>(
        List<Block<K>> blocks, Map<K, BigInteger> required, Map<K, BigInteger> delta) {
    private static final BigInteger ZERO = BigInteger.ZERO, ONE = BigInteger.ONE;
    private static final int MAX_CERTIFICATE_WORK = 200_000;
    private static final int MAX_REPEAT_WINDOW_SWEEPS = 32;
    private static final int MAX_REPEAT_WINDOW_STEPS = 1024;

    public BigExecutionProgram {
        blocks = List.copyOf(blocks);
        required = Map.copyOf(required);
        delta = Map.copyOf(delta);
    }

    public record Step<K>(CraftPattern<K> recipe, BigInteger copies) {
        public Step {
            if (BigAmounts.nonNegative(copies).signum() == 0)
                throw new IllegalArgumentException("empty step");
        }
    }

    public record Block<K>(
            List<Step<K>> steps,
            BigInteger repetitions,
            Map<K, BigInteger> required,
            Map<K, BigInteger> delta) {
        public Block {
            steps = List.copyOf(steps);
            required = Map.copyOf(required);
            delta = Map.copyOf(delta);
        }
    }

    public record Summary<K>(Map<K, BigInteger> required, Map<K, BigInteger> delta) {}

    /** Per-firing physical pre/post arcs. Unchanged catalysts appear on both sides. */
    public static <K> Summary<K> arcs(CraftPattern<K> p) {
        var pre = new LinkedHashMap<K, BigInteger>();
        var post = new LinkedHashMap<K, BigInteger>();
        for (var in : p.inputs()) {
            if (in.reusableStockSource() != null
                    || (in.returned() && in.uses() != CraftInput.INFINITE_USES))
                throw new IllegalArgumentException(
                        "Physical exact program requires explicit tool/seed arcs");
            pre.merge(in.key(), in.exactAmount(), BigInteger::add);
            if (in.returned()) post.merge(in.key(), in.exactAmount(), BigInteger::add);
        }
        post.merge(p.output(), p.exactOutputAmount(), BigInteger::add);
        for (var out : p.byproducts()) post.merge(out.key(), out.exactAmount(), BigInteger::add);
        var delta = new LinkedHashMap<K, BigInteger>(post);
        pre.forEach((k, n) -> delta.merge(k, n.negate(), BigInteger::add));
        delta.values().removeIf(n -> n.signum() == 0);
        return new Summary<>(Map.copyOf(pre), Map.copyOf(delta));
    }

    public static <K> Summary<K> repeat(Summary<K> s, BigInteger n) {
        if (n.signum() <= 0) throw new IllegalArgumentException("repetitions");
        if (n.equals(ONE)) return s;
        var pre = new LinkedHashMap<K, BigInteger>(s.required());
        var delta = Maps.<K, BigInteger>newLinkedHashMapWithExpectedSize(s.delta().size());
        var previousRepetitions = n.subtract(ONE);
        s.delta()
                .forEach(
                        (k, d) -> {
                            if (d.signum() < 0)
                                pre.merge(k, d.negate().multiply(previousRepetitions), BigInteger::add);
                            delta.put(k, d.multiply(n));
                        });
        return new Summary<>(Map.copyOf(pre), Map.copyOf(delta));
    }

    public static <K> Summary<K> compose(List<Step<K>> steps) {
        return compose(steps, null);
    }

    private static <K> Summary<K> compose(
            List<Step<K>> steps, Map<CraftPattern<K>, Summary<K>> recipeArcs) {
        var pre = new LinkedHashMap<K, BigInteger>();
        var delta = new LinkedHashMap<K, BigInteger>();
        for (int i = 0, len = steps.size(); i < len; i++) {
            PlanningCancellation.check();
            var step = steps.get(i);
            var physical = recipeArcs == null ? arcs(step.recipe())
                    : recipeArcs.computeIfAbsent(step.recipe(), BigExecutionProgram::arcs);
            appendRepeated(pre, delta, physical, step.copies());
        }
        return new Summary<>(Map.copyOf(pre), Map.copyOf(delta));
    }

    private static <K> void appendRepeated(
            Map<K, BigInteger> pre, Map<K, BigInteger> delta, Summary<K> physical, BigInteger copies) {
        if (copies.equals(ONE)) {
            append(pre, delta, physical);
            return;
        }
        BigInteger prevReps = copies.subtract(ONE);
        Map<K, BigInteger> physReq = physical.required();
        Map<K, BigInteger> physDelta = physical.delta();
        for (var entry : physReq.entrySet()) {
            K k = entry.getKey();
            BigInteger req = entry.getValue();
            BigInteger d = physDelta.get(k);
            if (d != null && d.signum() < 0) {
                req = req.add(d.negate().multiply(prevReps));
            }
            BigInteger curDelta = delta.get(k);
            BigInteger needed = curDelta == null ? req : req.subtract(curDelta).max(ZERO);
            pre.merge(k, needed, BigInteger::max);
        }
        for (var entry : physDelta.entrySet()) {
            K k = entry.getKey();
            BigInteger d = entry.getValue();
            if (d.signum() < 0 && !physReq.containsKey(k)) {
                BigInteger req = d.negate().multiply(prevReps);
                BigInteger curDelta = delta.get(k);
                BigInteger needed = curDelta == null ? req : req.subtract(curDelta).max(ZERO);
                pre.merge(k, needed, BigInteger::max);
            }
            delta.merge(k, d.multiply(copies), BigInteger::add);
        }
    }

    private static <K> void append(Map<K, BigInteger> pre, Map<K, BigInteger> delta, Summary<K> s) {
        for (var entry : s.required().entrySet()) {
            K k = entry.getKey();
            BigInteger n = entry.getValue();
            BigInteger curDelta = delta.get(k);
            BigInteger needed = curDelta == null ? n : n.subtract(curDelta).max(ZERO);
            pre.merge(k, needed, BigInteger::max);
        }
        for (var entry : s.delta().entrySet()) {
            delta.merge(entry.getKey(), entry.getValue(), BigInteger::add);
        }
    }

    public static <K> Block<K> block(List<Step<K>> steps, BigInteger repetitions) {
        return block(steps, repetitions, null);
    }

    private static <K> Block<K> block(
            List<Step<K>> steps, BigInteger repetitions, Map<CraftPattern<K>, Summary<K>> recipeArcs) {
        if (steps.isEmpty()) throw new IllegalArgumentException("empty block");
        var s = repeat(compose(steps, recipeArcs), repetitions);
        return new Block<>(steps, repetitions, s.required(), s.delta());
    }

    public static <K> BigExecutionProgram<K> of(List<Block<K>> blocks) {
        var pre = new LinkedHashMap<K, BigInteger>();
        var delta = new LinkedHashMap<K, BigInteger>();
        var verified = new ArrayList<Block<K>>(blocks.size());
        var verifyArcs = new IdentityHashMap<CraftPattern<K>, Summary<K>>();
        for (var block : blocks) {
            var checked = block(block.steps(), block.repetitions(), verifyArcs);
            verified.add(checked);
            append(pre, delta, new Summary<>(checked.required(), checked.delta()));
        }
        pre.values().removeIf(n -> n.signum() == 0);
        delta.values().removeIf(n -> n.signum() == 0);
        return new BigExecutionProgram<>(verified, pre, delta);
    }

    /** Rebuilds and verifies raw step/repetition specs once, avoiding double block composition. */
    static <K> BigExecutionProgram<K> ofRaw(List<PendingBlock<K>> rawBlocks) {
        var pre = new LinkedHashMap<K, BigInteger>();
        var delta = new LinkedHashMap<K, BigInteger>();
        var verified = new ArrayList<Block<K>>(rawBlocks.size());
        var verifyArcs = new IdentityHashMap<CraftPattern<K>, Summary<K>>();
        for (var raw : rawBlocks) {
            var checked = block(raw.steps(), raw.repetitions(), verifyArcs);
            verified.add(checked);
            append(pre, delta, new Summary<>(checked.required(), checked.delta()));
        }
        pre.values().removeIf(n -> n.signum() == 0);
        delta.values().removeIf(n -> n.signum() == 0);
        return new BigExecutionProgram<>(verified, pre, delta);
    }

    public static <K> BigInteger supported(
            Summary<K> s, Map<K, BigInteger> stock, BigInteger limit) {
        if (limit.signum() <= 0) return ZERO;
        Map<K, BigInteger> reqMap = s.required();
        for (var entry : reqMap.entrySet()) {
            BigInteger available = stock.getOrDefault(entry.getKey(), ZERO);
            if (available.compareTo(entry.getValue()) < 0) return ZERO;
        }
        BigInteger result = limit;
        if (result.equals(ONE)) return ONE;
        Map<K, BigInteger> deltaMap = s.delta();
        for (var entry : reqMap.entrySet()) {
            BigInteger d = deltaMap.get(entry.getKey());
            if (d == null || d.signum() >= 0) continue;
            BigInteger available = stock.getOrDefault(entry.getKey(), ZERO);
            BigInteger req = entry.getValue();
            BigInteger negD = d.negate();
            BigInteger cap;
            if (negD.equals(req)) {
                cap = req.equals(ONE) ? available : available.divide(req);
            } else if (negD.equals(ONE)) {
                cap = available.subtract(req).add(ONE);
            } else {
                cap = ONE.add(available.subtract(req).divide(negD));
            }
            if (cap.compareTo(result) < 0) {
                result = cap;
                if (result.equals(ONE)) return ONE;
            }
        }
        return result;
    }

    public static <K> void apply(
            Map<K, BigInteger> stock, Map<K, BigInteger> delta, BigInteger times) {
        BigAmounts.nonNegative(times);
        var updates = new LinkedHashMap<K, BigInteger>();
        delta.forEach(
                (k, n) ->
                        updates.put(
                                k,
                                BigAmounts.nonNegative(
                                        stock.getOrDefault(k, ZERO).add(n.multiply(times)))));
        updates.forEach(
                (k, n) -> {
                    if (n.signum() == 0) stock.remove(k);
                    else stock.put(k, n);
                });
    }

    private static <K> void applyInPlace(
            Map<K, BigInteger> stock, Map<K, BigInteger> delta, BigInteger times) {
        BigAmounts.nonNegative(times);
        if (times.signum() == 0) return;
        boolean single = times.equals(ONE);
        for (var entry : delta.entrySet()) {
            K k = entry.getKey();
            BigInteger change = single ? entry.getValue() : entry.getValue().multiply(times);
            BigInteger cur = stock.get(k);
            BigInteger next = BigAmounts.nonNegative(cur == null ? change : cur.add(change));
            if (next.signum() == 0) stock.remove(k);
            else stock.put(k, next);
        }
    }

    record PendingBlock<K>(List<Step<K>> steps, BigInteger repetitions) {}

    /**
     * Orders a candidate and accelerates repeatable sweeps. Failure is not an unreachability proof.
     */
    public static <K> Optional<BigExecutionProgram<K>> certify(
            Map<CraftPattern<K>, BigInteger> counts, Map<K, BigInteger> supplied) {
        var left = new LinkedHashMap<CraftPattern<K>, BigInteger>();
        for (var entry : counts.entrySet()) {
            if (BigAmounts.nonNegative(entry.getValue()).signum() > 0)
                left.put(entry.getKey(), entry.getValue());
        }
        var stock = new LinkedHashMap<K, BigInteger>(supplied);
        var pendingBlocks = new ArrayList<PendingBlock<K>>();
        // CraftPattern is immutable. Keep physical arcs local to this certificate attempt;
        // inventory, remaining counts and execution order must never enter this cache.
        var recipeArcs = new IdentityHashMap<CraftPattern<K>, Summary<K>>(
                Math.min(left.size(), MAX_CERTIFICATE_WORK));
        left = dependencyOrder(left, recipeArcs, supplied);
        int work = 0;
        while (!left.isEmpty()) {
            PlanningCancellation.check();
            var steps = new ArrayList<Step<K>>();
            for (var pending = left.entrySet().iterator(); pending.hasNext();) {
                var e = pending.next();
                if (++work > MAX_CERTIFICATE_WORK) return Optional.empty();
                var arcs = recipeArcs.computeIfAbsent(e.getKey(), BigExecutionProgram::arcs);
                var n = supported(arcs, stock, e.getValue());
                if (n.signum() == 0) continue;
                steps.add(new Step<>(e.getKey(), n));
                applyInPlace(stock, arcs.delta(), n);
                var remaining = e.getValue().subtract(n);
                if (remaining.signum() == 0) pending.remove();
                else e.setValue(remaining);
            }
            if (steps.isEmpty()) return Optional.empty();
            BigInteger repeats = null;
            for (int i = 0, len = steps.size(); i < len; i++) {
                var step = steps.get(i);
                BigInteger rem = left.get(step.recipe());
                if (rem == null) {
                    repeats = ZERO;
                    break;
                }
                BigInteger n = rem.divide(step.copies());
                if (n.signum() == 0) {
                    repeats = ZERO;
                    break;
                }
                repeats = repeats == null ? n : repeats.min(n);
            }
            if (repeats != null && repeats.signum() > 0) {
                var summary = compose(steps, recipeArcs);
                repeats = supported(summary, stock, repeats);
                if (repeats.signum() > 0) {
                    applyInPlace(stock, summary.delta(), repeats);
                    for (int i = 0, len = steps.size(); i < len; i++) {
                        var step = steps.get(i);
                        var n = left.get(step.recipe()).subtract(step.copies().multiply(repeats));
                        if (n.signum() == 0) left.remove(step.recipe());
                        else left.put(step.recipe(), n);
                    }
                }
            } else {
                repeats = ZERO;
            }
            pendingBlocks.add(new PendingBlock<>(steps, repeats.add(ONE)));
            if (!left.isEmpty() && repeats.signum() == 0) {
                work += repeatRecentSweeps(left, stock, pendingBlocks, recipeArcs,
                        MAX_CERTIFICATE_WORK - work);
            }
        }
        // Rebuild every block from its recipes at the public verification boundary. The cached
        // arcs and internally assembled summaries above are not trusted by this final proof;
        // deduplicate physical recipe summaries strictly within this independent verification pass.
        var pre = new LinkedHashMap<K, BigInteger>();
        var delta = new LinkedHashMap<K, BigInteger>();
        var verified = new ArrayList<Block<K>>(pendingBlocks.size());
        var finalVerifyArcs = new IdentityHashMap<CraftPattern<K>, Summary<K>>();
        for (int i = 0, len = pendingBlocks.size(); i < len; i++) {
            var pb = pendingBlocks.get(i);
            var checked = block(pb.steps(), pb.repetitions(), finalVerifyArcs);
            verified.add(checked);
            append(pre, delta, new Summary<>(checked.required(), checked.delta()));
        }
        pre.values().removeIf(n -> n.signum() == 0);
        delta.values().removeIf(n -> n.signum() == 0);
        var program = new BigExecutionProgram<>(verified, pre, delta);
        for (var e : program.required().entrySet())
            if (e.getValue().compareTo(supplied.getOrDefault(e.getKey(), ZERO)) > 0)
                throw new IllegalStateException("Invalid executable prefix proof");
        return Optional.of(program);
    }

    /** A seed can return to its starting state only after several differently ordered sweeps. */
    private static <K> int repeatRecentSweeps(
            LinkedHashMap<CraftPattern<K>, BigInteger> left,
            Map<K, BigInteger> stock,
            List<PendingBlock<K>> blocks,
            Map<CraftPattern<K>, Summary<K>> recipeArcs,
            int remainingWork) {
        var copies = new IdentityHashMap<CraftPattern<K>, BigInteger>();
        int work = 0;
        int stepCount = 0;
        int end = blocks.size();
        for (int start = end - 1, min = Math.max(0, end - MAX_REPEAT_WINDOW_SWEEPS);
                start >= min; start--) {
            PlanningCancellation.check();
            var previous = blocks.get(start);
            if (!previous.repetitions().equals(ONE)) break;
            for (var step : previous.steps()) {
                if (work >= remainingWork || ++stepCount > MAX_REPEAT_WINDOW_STEPS) return work;
                work++;
                if (!left.containsKey(step.recipe())) return work;
                copies.merge(step.recipe(), step.copies(), BigInteger::add);
            }
            if (start == end - 1) continue;
            BigInteger repetitions = null;
            for (var entry : copies.entrySet()) {
                if (work >= remainingWork) return work;
                work++;
                var bound = left.get(entry.getKey()).divide(entry.getValue());
                repetitions = repetitions == null ? bound : repetitions.min(bound);
            }
            if (repetitions.signum() == 0) return work;
            var steps = new ArrayList<Step<K>>(stepCount);
            for (int i = start; i < end; i++) steps.addAll(blocks.get(i).steps());
            var summary = compose(steps, recipeArcs);
            repetitions = supported(summary, stock, repetitions);
            if (repetitions.signum() == 0) continue;
            applyInPlace(stock, summary.delta(), repetitions);
            for (var entry : copies.entrySet()) {
                var remaining = left.get(entry.getKey()).subtract(entry.getValue().multiply(repetitions));
                if (remaining.signum() == 0) left.remove(entry.getKey());
                else left.put(entry.getKey(), remaining);
            }
            blocks.add(new PendingBlock<>(steps, repetitions));
            return work;
        }
        return work;
    }

    /**
     * A reverse-listed DAG must not spend the sweep budget rediscovering each dependency.
     * This only changes the candidate order: the normal physical-stock replay and final
     * independent proof still validate every firing. Cycles retain the repeatable-sweep path.
     */
    private static <K> LinkedHashMap<CraftPattern<K>, BigInteger> dependencyOrder(
            LinkedHashMap<CraftPattern<K>, BigInteger> counts,
            Map<CraftPattern<K>, Summary<K>> recipeArcs,
            Map<K, BigInteger> supplied) {
        if (counts.size() > MAX_CERTIFICATE_WORK) return counts;
        var recipes = new ArrayList<>(counts.keySet());
        var producers = new HashMap<K, List<Integer>>();
        int work = 0;
        for (int i = 0; i < recipes.size(); i++) {
            PlanningCancellation.check();
            if (++work > MAX_CERTIFICATE_WORK) return counts;
            var physical = recipeArcs.computeIfAbsent(recipes.get(i), BigExecutionProgram::arcs);
            for (var output : physical.delta().entrySet()) {
                if (++work > MAX_CERTIFICATE_WORK) return counts;
                if (output.getValue().signum() > 0)
                    producers.computeIfAbsent(output.getKey(), ignored -> new ArrayList<>()).add(i);
            }
        }
        var successors = new ArrayList<Set<Integer>>(recipes.size());
        for (int i = 0; i < recipes.size(); i++) successors.add(new LinkedHashSet<>());
        var indegree = new int[recipes.size()];
        for (int consumer = 0; consumer < recipes.size(); consumer++) {
            PlanningCancellation.check();
            for (var requirement : recipeArcs.get(recipes.get(consumer)).required().entrySet()) {
                var key = requirement.getKey();
                if (++work > MAX_CERTIFICATE_WORK) return counts;
                // Initial stock can start this process before its producers. Every actual firing
                // still checks the current physical stock, including after that initial seed is used.
                if (supplied.getOrDefault(key, ZERO).compareTo(requirement.getValue()) >= 0) continue;
                for (int producer : producers.getOrDefault(key, List.of())) {
                    if (++work > MAX_CERTIFICATE_WORK) return counts;
                    if (successors.get(producer).add(consumer)) indegree[consumer]++;
                }
            }
        }
        var ready = new ArrayDeque<Integer>();
        for (int i = 0; i < recipes.size(); i++) if (indegree[i] == 0) ready.add(i);
        var ordered = new LinkedHashMap<CraftPattern<K>, BigInteger>();
        while (!ready.isEmpty()) {
            PlanningCancellation.check();
            int producer = ready.remove();
            var recipe = recipes.get(producer);
            ordered.put(recipe, counts.get(recipe));
            for (int consumer : successors.get(producer))
                if (--indegree[consumer] == 0) ready.add(consumer);
        }
        return ordered.size() == counts.size() ? ordered : counts;
    }
}
