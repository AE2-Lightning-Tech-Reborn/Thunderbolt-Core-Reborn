package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import net.minecraft.world.level.Level;

import com.moakiee.thunderbolt.core.crafting.batch.SharedBatchInputPattern;
import com.moakiee.thunderbolt.core.crafting.loop.ClosedLoopPatternDetails;
import com.moakiee.thunderbolt.core.crafting.loop.PatternFiringExpander;
import com.moakiee.thunderbolt.core.crafting.pattern.FuzzyPatternInputs;
import com.moakiee.thunderbolt.core.crafting.pattern.IBatchExecutionPattern;
import com.moakiee.thunderbolt.core.crafting.pattern.IProviderLookupPattern;
import com.moakiee.thunderbolt.core.crafting.pattern.IWrappedPatternDetails;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockPattern;

/**
 * Index of raw-stock competition within one AE2 plan. Keeps unbounded, reusable, fuzzy
 * or cyclic inputs out of native replay, and tracks each checked source's return allowance.
 */
final class NativeSlotDependencies {
    private static final int MAX_WIDTH = 512;

    record Source(IPatternDetails pattern, long copies, Set<AEKey> inputs, Map<AEKey, Long> returns,
            Map<AEKey, Long> reserved, Set<AEKey> reservable, boolean overlap, @Nullable Precursor precursor,
            Map<AEKey, Long> intermediates) {}

    private record Consumer(IPatternDetails pattern, long copies, Map<AEKey, Long> fixed, Set<AEKey> flexible) {}

    // P -> A, A + [P,F] -> T. A flexible-first CPU runs T as soon as enough A exists.
    // The first P bundle beyond the flexible budget must already be out of reach then.
    // Once P is too low it only decreases. Before that point every ordering can pay for P.
    record Precursor(AEKey gate, long start, long demand, long output, long perCopy,
            AEKey shared, long bundle, long units, boolean preferred) {
        boolean prepare(Source source, KeyCounter stock) {
            long reserved = source.reserved.get(shared);
            long visible = stock.get(shared);
            if (visible < reserved) return false;
            long affordable = (visible - reserved) / bundle;
            if (preferred && affordable < Math.multiplyExact(units, source.copies)) {
                long needed = Math.multiplyExact(affordable / units + 1, demand) - start;
                long earlier = needed <= 0 ? 0 : (needed - 1) / output + 1;
                if (visible - affordable * bundle - Math.multiplyExact(earlier, perCopy) >= bundle) return false;
            }
            // With stealing excluded, pool the fixed producer first and replay the flexible input.
            stock.add(shared, -reserved);
            stock.set(gate, Math.multiplyExact(demand, source.copies));
            return true;
        }
    }

    private final ArrayList<Source> sources = new ArrayList<>();
    private final Map<Object, AEKey> primaryKeys = new HashMap<>();
    private final Set<AEKey> produced = new HashSet<>();
    private final Map<AEKey, List<Consumer>> consumers = new HashMap<>();
    private final Map<AEKey, Long> upper = new HashMap<>();
    private final Map<AEKey, Long> required = new HashMap<>();

    private final List<NativeSharedInputs> shared = new ArrayList<>();
    private boolean omitted;

    List<NativeSharedInputs> shared() {
        return shared;
    }

    boolean omitted() {
        return omitted;
    }

    List<Source> sources() {
        return sources;
    }

    static boolean hasSecondary(AEKey key) {
        return (key instanceof AEItemKey item && item.hasTag())
                || (key instanceof AEFluidKey fluid && fluid.hasTag())
                || !key.equals(key.dropSecondary());
    }

    boolean known(AEKey key) {
        if (hasSecondary(key)) return false;
        var previous = primaryKeys.putIfAbsent(key.getPrimaryKey(), key);
        return previous == null || previous.equals(key);
    }

    static boolean ordinaryPattern(IPatternDetails pattern) {
        return !(pattern instanceof ClosedLoopPatternDetails || pattern instanceof PatternFiringExpander
                || pattern instanceof ReusableStockPattern || pattern instanceof SharedBatchInputPattern
                || pattern instanceof IBatchExecutionPattern || pattern instanceof IProviderLookupPattern
                || pattern instanceof IWrappedPatternDetails || pattern instanceof FuzzyPatternInputs);
    }

    boolean index(CraftingPlan plan, Level level, boolean nativeOnly) {
        if (plan.simulation() || !plan.emittedItems().isEmpty() || !plan.missingItems().isEmpty()
                || plan.patternTimes().size() > MAX_WIDTH || plan.usedItems().size() > MAX_WIDTH) return false;
        int width = 0;
        for (var entry : plan.usedItems()) {
            if (entry.getLongValue() == 0) continue;
            if (!known(entry.getKey()) || entry.getLongValue() < 0) return false;
            upper.put(entry.getKey(), entry.getLongValue());
        }
        for (var task : plan.patternTimes().entrySet()) {
            PlanningCancellation.check();
            var pattern = task.getKey();
            long copies = task.getValue();
            if (copies <= 0 || !ordinaryPattern(pattern)) return false;
            for (var stack : pattern.getOutputs()) {
                if (++width > MAX_WIDTH || !known(stack.what()) || stack.amount() <= 0) return false;
                produced.add(stack.what());
                upper.merge(stack.what(), Math.multiplyExact(copies, stack.amount()), Math::addExact);
            }
            var owners = new HashMap<AEKey, GenericStack[]>();
            var fixed = new HashMap<AEKey, Long>();
            var flexible = new HashSet<AEKey>();
            var returns = new HashMap<AEKey, Long>();
            boolean overlap = false;
            var competing = new HashSet<AEKey>();
            var slots = pattern.getInputs();
            if (slots.length > MAX_WIDTH - width) return false;
            for (var slot : slots) {
                PlanningCancellation.check();
                var options = slot.getPossibleInputs();
                if (options.length == 0 || options.length > MAX_WIDTH - width || slot.getMultiplier() <= 0) return false;
                width += options.length;
                long units = Math.multiplyExact(copies, slot.getMultiplier());
                if (options.length == 1) {
                    required.merge(options[0].what(), Math.multiplyExact(units, options[0].amount()), Math::addExact);
                    fixed.merge(options[0].what(), Math.multiplyExact(slot.getMultiplier(), options[0].amount()),
                            Math::addExact);
                }
                var outcomes = new HashSet<AEKey>();
                var unique = new HashSet<AEKey>();
                for (var option : options) {
                    var key = option.what();
                    if (!unique.add(key) || !known(key) || option.amount() <= 0 || !slot.isValid(key, level)
                            || option.amount() > Long.MAX_VALUE / slot.getMultiplier()) return false;
                    if (options.length > 1) flexible.add(key);
                    var other = owners.putIfAbsent(key, options);
                    if (other != null) {
                        overlap = true;
                        // Identical ordered choices share one capacity bucket.
                        if (!nativeOnly && !Arrays.equals(other, options)) competing.add(key);
                    }
                    var result = slot.getRemainingKey(key);
                    if (result != null && (!known(result) || result.equals(key))) return false;
                    if (result == null || !outcomes.add(result)) continue;
                    // Count every possible return at its maximum. Other tasks can only produce less.
                    produced.add(result);
                    upper.merge(result, units, Math::addExact);
                    returns.merge(result, slot.getMultiplier(), Math::addExact);
                }
            }
            var consumer = new Consumer(pattern, copies, fixed, flexible);
            for (var key : owners.keySet()) {
                consumers.computeIfAbsent(key, ignored -> new ArrayList<>()).add(consumer);
            }
            if (overlap || !flexible.isEmpty()) {
                Set<AEKey> reservable = nativeOnly ? Set.of() : reservable(slots);
                if (Collections.disjoint(reservable, competing)) {
                    sources.add(new Source(pattern, copies, owners.keySet(), returns, new HashMap<>(),
                            reservable, overlap, null, Map.of()));
                }
            }
        }
        if (nativeOnly && sources.size() > 1) indexSharedInputs();
        for (var it = sources.listIterator(); it.hasNext();) {
            var source = it.next();
            var ordered = withPrecursor(source, plan.usedItems());
            if (ordered != null) it.set(ordered);
            else if (!deterministicInputs(source)) {
                var independent = independentSlots(source);
                if (independent == null) {
                    omitted |= source.overlap;
                    it.remove();
                } else it.set(independent);
            }
        }
        return !sources.isEmpty() || !shared.isEmpty();
    }

    // [P,F] -> A and [P,Z] -> B can starve each other even though each slot
    // has its own fallback. More than one shared key couples the choices again.
    private void indexSharedInputs() {
        nextKey: for (var entry : consumers.entrySet()) {
            var key = entry.getKey();
            var users = entry.getValue();
            if (users.size() < 2 || produced.contains(key)) continue;
            PlanningCancellation.check();
            long bundle = 0;
            var rows = new ArrayList<NativeSharedInputs.Row>();
            for (var user : users) {
                var inputs = user.pattern.getInputs();
                if (inputs.length != 1 || !user.flexible.contains(key)) continue nextKey;
                var slot = inputs[0];
                var options = slot.getPossibleInputs();
                int common = -1;
                for (int i = 0; i < options.length; i++) {
                    var option = options[i];
                    var raw = option.what();
                    if (produced.contains(raw) || slot.getRemainingKey(raw) != null) continue nextKey;
                    if (raw.equals(key)) {
                        if (users.size() > 2 && bundle != 0 && option.amount() != bundle) continue nextKey;
                        bundle = option.amount();
                        common = i;
                    } else if (consumers.get(raw).size() != 1) continue nextKey;
                }
                if (common < 0) continue nextKey;
                rows.add(new NativeSharedInputs.Row(options, common, Math.multiplyExact(user.copies, slot.getMultiplier())));
            }
            shared.add(new NativeSharedInputs(key, rows));
        }
    }

    // LT reserves a contested key only if every flexible row in that conflict
    // component uses the same bundle size. A fixed slot may require any amount.
    private static Set<AEKey> reservable(IPatternDetails.IInput[] slots) {
        var amounts = new HashMap<AEKey, Long>();
        var rows = new ArrayList<GenericStack[]>();
        for (var slot : slots) {
            var options = slot.getPossibleInputs();
            if (options.length == 1) continue;
            rows.add(options);
            for (var option : options) {
                amounts.merge(option.what(), option.amount(), (a, b) -> a.equals(b) ? a : 0L);
            }
        }
        // Propagate a mismatched quantum only through connected rows. Unrelated
        // equal-unit alternatives in the same pattern still get host reservations.
        boolean changed;
        do {
            changed = false;
            for (var row : rows) {
                long size = row[0].amount();
                for (var option : row) {
                    if (amounts.getOrDefault(option.what(), 0L) == size) continue;
                    for (var member : row) changed |= amounts.remove(member.what()) != null;
                    break;
                }
            }
        } while (changed && !amounts.isEmpty());
        return amounts.keySet();
    }

    private @Nullable Source withPrecursor(Source source, KeyCounter used) {
        var slots = source.pattern.getInputs();
        if (!source.returns.isEmpty() || !source.reservable.isEmpty()) return null;
        IPatternDetails.IInput fixed = null;
        GenericStack[] options = null;
        long multiplier = 0;
        for (var slot : slots) {
            var choices = slot.getPossibleInputs();
            if (choices.length == 2 && options == null) {
                options = choices;
                multiplier = slot.getMultiplier();
            } else if (choices.length != 1) {
                return null;
            } else if (fixed == null && produced.contains(choices[0].what())) {
                fixed = slot;
            } else {
                // A mandatory suffix still needs a full preferred bundle. Thus every
                // successful extraction takes the preferred key for every flexible unit.
                // Pooling the producer first cannot hide a later switch to the other key.
                if (options == null || !choices[0].what().equals(options[0].what())
                        || Math.multiplyExact(choices[0].amount(), slot.getMultiplier()) < options[0].amount())
                    return null;
            }
        }
        if (fixed == null || options == null) return null;
        var gate = fixed.getPossibleInputs()[0];
        for (var option : options) {
            var key = option.what();
            var other = (option == options[0] ? options[1] : options[0]).what();
            var users = consumers.get(key);
            if (produced.contains(key) || produced.contains(other) || users.size() != 2
                    || consumers.get(other).size() != 1) continue;
            var producer = users.get(0).pattern == source.pattern ? Java17Compat.last(users) : users.get(0);
            if (producer.pattern.getInputs().length != 1 || !producer.fixed.containsKey(key)
                    || producer.pattern.getInputs()[0].getRemainingKey(key) != null
                    || producer.pattern.getOutputs().length != 1) continue;
            var out = producer.pattern.getOutputs()[0];
            long start = used.get(gate.what());
            long demand = Math.multiplyExact(gate.amount(), fixed.getMultiplier());
            long total = upper.get(gate.what());
            if (!out.what().equals(gate.what()) || total - start != Math.multiplyExact(out.amount(), producer.copies)
                    || total < Math.multiplyExact(demand, source.copies)) continue;
            long perCopy = producer.fixed.get(key);
            var earlier = new Precursor(gate.what(), start, demand, out.amount(), perCopy, key,
                    option.amount(), multiplier, option == options[0]);
            return new Source(source.pattern, source.copies, Set.of(key, other), source.returns,
                    Map.of(key, Math.multiplyExact(perCopy, producer.copies)), Set.of(), false, earlier, Map.of());
        }
        return null;
    }

    // A fixed intermediate can delay an operation but cannot change how its other slots
    // resolve if those raw keys have no other producer or consumer. Stage only that fixed
    // amount for local replay. Preserve the actual upstream tasks and stock withdrawals.
    private @Nullable Source independentSlots(Source source) {
        if (!source.overlap) return null;
        var raw = new HashSet<AEKey>();
        var staged = new HashMap<AEKey, Long>();
        for (var key : source.inputs) {
            PlanningCancellation.check();
            var users = consumers.get(key);
            if (users.size() != 1) return null;
            if (!produced.contains(key)) {
                raw.add(key);
                continue;
            }
            var owner = users.get(0);
            if (owner.flexible.contains(key) || source.returns.containsKey(key)) return null;
            long needed = Math.multiplyExact(owner.fixed.get(key), source.copies);
            if (upper.get(key) < needed) return null;
            staged.put(key, needed);
        }
        if (raw.isEmpty() || staged.isEmpty()) return null;
        for (var output : source.pattern.getOutputs()) if (staged.containsKey(output.what())) return null;
        return new Source(source.pattern, source.copies, raw, source.returns, Map.of(),
                source.reservable, source.overlap, null, staged);
    }

    // In [P,F] -> A, A + P -> T, the final T cannot start until the last A is made.
    // Any successful order must leave a full P bundle at every earlier A. Taking all A
    // first therefore makes the same choices. This does not hold for independent tasks,
    // or if the remaining reservation can be smaller than one of the competing bundles.
    private boolean deterministicInputs(Source source) {
        for (var key : source.inputs) {
            if (produced.contains(key)) return false;
            var users = consumers.get(key);
            if (users.size() == 1) continue;
            if (source.reservable.contains(key)) return false;
            PlanningCancellation.check();
            long largest = 0;
            for (var slot : source.pattern.getInputs()) {
                var options = slot.getPossibleInputs();
                for (var option : options) {
                    if (!key.equals(option.what())) continue;
                    largest = Math.max(largest, option.amount());
                }
            }
            long reserved = 0;
            long pending = 0;
            for (var user : users) {
                if (user.pattern == source.pattern) continue;
                if (user.flexible.contains(key)) return false;
                long perCopy = user.fixed.get(key);
                reserved = Math.addExact(reserved, Math.multiplyExact(perCopy, user.copies));
                long early = user.copies;
                for (var output : source.pattern.getOutputs()) {
                    long gate = user.fixed.getOrDefault(output.what(), 0L);
                    if (gate == 0) continue;
                    long beforeLast = upper.get(output.what()) - output.amount();
                    early = Math.min(early, beforeLast / gate);
                }
                pending = Math.addExact(pending, Math.multiplyExact(perCopy, user.copies - early));
            }
            // For a raw single-slot branch beside an independent strict task, flexible-first
            // is itself a possible CPU order. A plan must survive that order too.
            if (pending < largest && pending < reserved && source.pattern.getInputs().length != 1) return false;
            source.reserved.put(key, reserved);
        }
        return source.overlap || !source.reserved.isEmpty();
    }

    // A single return stream with only strict consumers can be counted exactly. Allow a
    // different mix only when it still covers every consumer and charge the actual returns.
    long minimumReturn(Source source, KeyCounter used) {
        if (source.returns.size() != 1) return -1;
        var key = source.returns.keySet().iterator().next();
        if (upper.get(key) - used.get(key) != Math.multiplyExact(source.copies, source.returns.get(key))) return -1;
        for (var user : consumers.getOrDefault(key, List.of())) {
            if (user.flexible.contains(key)) return -1;
        }
        return Math.max(0, required.getOrDefault(key, 0L) - used.get(key));
    }

    boolean sufficient(Source source, Map<AEKey, Long> returns) {
        for (var possible : source.returns.entrySet()) {
            var key = possible.getKey();
            long lost = Math.multiplyExact(possible.getValue(), source.copies) - returns.getOrDefault(key, 0L);
            if (lost > 0 && upper.get(key) - lost < required.getOrDefault(key, 0L)) return false;
        }
        return true;
    }

    // Rejected substitutions must never reduce the return budget of a later candidate.
    void account(Source source, Map<AEKey, Long> returns) {
        source.returns.forEach((key, perCopy) ->
                upper.merge(key, returns.getOrDefault(key, 0L) - Math.multiplyExact(perCopy, source.copies),
                        Math::addExact));
    }
}
