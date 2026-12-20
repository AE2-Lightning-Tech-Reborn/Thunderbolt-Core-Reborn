package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToLongFunction;

import org.jetbrains.annotations.Nullable;

import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;
import net.minecraft.world.level.Level;

import com.moakiee.thunderbolt.core.crafting.planner.NativeSlotDependencies.Source;

/**
 * Original provider patterns resolve slots again from the CPU's aggregate stock. A deterministic
 * first choice can strand a competing slot or lose a required return. Replay only raw inputs
 * whose withdrawals are fixed by the slot order and dependencies. Unknown is never a negative proof.
 */
final class NativeSlotReplay {
    record Result(Map<AEKey, Long> grossDemand, long containerDelta) {}

    private final NativeSlotDependencies dependencies = new NativeSlotDependencies();
    private final NativeOrderedInputs ordered = new NativeOrderedInputs();
    private int remainingRetries = 64;

    /** Disjoint slots with exactly funded whole bundles cannot strand another native withdrawal. */
    static boolean independentStock(CraftingPlan plan, Level level) {
        if (plan.patternTimes().size() != 1 || !plan.emittedItems().isEmpty() || plan.simulation()) return false;
        var task = plan.patternTimes().entrySet().iterator().next();
        if (!NativeSlotDependencies.ordinaryPattern(task.getKey())) return false;
        var slots = task.getKey().getInputs();
        var seen = new java.util.HashSet<Object>();
        int funded = 0;
        for (var slot : slots) {
            PlanningCancellation.check();
            long needed = Sat.mul(task.getValue(), slot.getMultiplier());
            if (needed <= 0 || needed >= Sat.SAT) return false;
            for (var option : slot.getPossibleInputs()) {
                var key = option.what();
                if (key.hasComponents() || !key.equals(key.dropSecondary()) || !seen.add(key.getPrimaryKey())
                        || option.amount() <= 0 || !slot.isValid(key, level) || slot.getRemainingKey(key) != null)
                    return false;
                long draw = plan.usedItems().get(key);
                if (draw < 0 || draw % option.amount() != 0) return false;
                needed -= draw / option.amount();
                if (needed < 0) return false;
                if (draw > 0) funded++;
            }
            if (needed != 0) return false;
        }
        return funded == plan.usedItems().size();
    }

    /**
     * Reconcile only the adapter's private export. Return physical demand for byte accounting,
     * unchanged on an inconclusive check, or null to decline this particular candidate.
     */
    static @Nullable Map<AEKey, Long> check(CraftPlan<AEKey> plan, CraftingPlan converted, Level level,
            ToLongFunction<AEKey> available) {
        return check(plan, converted, level, available, false);
    }

    /** A native-only CPU cannot reserve overlapping alternatives for later, stricter slots. */
    static @Nullable Map<AEKey, Long> check(CraftPlan<AEKey> plan, CraftingPlan converted, Level level,
            ToLongFunction<AEKey> available, boolean nativeOnly) {
        var result = reconcile(plan, converted, level, available, nativeOnly);
        return result == null ? null : result.grossDemand;
    }

    static @Nullable Result reconcile(CraftPlan<AEKey> plan, CraftingPlan converted, Level level,
            ToLongFunction<AEKey> available, boolean nativeOnly) {
        var replay = new NativeSlotReplay();
        try {
            boolean indexed = replay.dependencies.index(converted, level, nativeOnly);
            if (nativeOnly && (!indexed || replay.dependencies.omitted())
                    && NativeForcedInputs.underfunded(converted, level, replay.dependencies)) return null;
            if (indexed) return replay.reconcile(plan, converted.usedItems(), level, available);
        } catch (ArithmeticException overflow) {
            // No withdrawals have been applied if indexing or validation overflows.
        }
        return new Result(plan.grossDemand(), 0);
    }

    /** Read-only submission check. An unsupported or inconclusive replay cannot block the job. */
    static boolean blocksNative(CraftingPlan converted, Level level) {
        var replay = new NativeSlotReplay();
        try {
            boolean indexed = replay.dependencies.index(converted, level, true);
            if ((!indexed || replay.dependencies.omitted())
                    && NativeForcedInputs.underfunded(converted, level, replay.dependencies))
                return true;
            if (!indexed) return false;
            for (var group : replay.dependencies.shared()) {
                if (!group.accepts(converted.usedItems())) return true;
            }
            for (var source : replay.dependencies.sources()) {
                var inventory = inventory(source, converted.usedItems());
                var returns = replay.extract(source, inventory, level);
                if (returns == null) return true;
                replay.dependencies.account(source, returns);
            }
            return false;
        } catch (ArithmeticException overflow) {
            return false;
        }
    }

    private static ListCraftingInventory inventory(Source source, KeyCounter used) {
        var inventory = new ListCraftingInventory(key -> {});
        for (var key : source.inputs()) {
            long count = used.get(key);
            if (count > 0) inventory.list.add(key, count);
        }
        return inventory;
    }

    private @Nullable Result reconcile(CraftPlan<AEKey> plan, KeyCounter used,
            Level level, ToLongFunction<AEKey> available) {
        Map<AEKey, Long> updates = null;
        long containerDelta = 0;
        for (var group : dependencies.shared()) {
            if (group.accepts(used)) continue;
            var selected = group.repair(available);
            if (selected == null) return null;
            if (updates == null) updates = new HashMap<>();
            updates.putAll(selected);
        }
        for (var source : dependencies.sources()) {
            var inventory = inventory(source, used);
            var actual = extract(source, inventory, level);
            var expected = plannedReturns(plan, source);
            long minimum = dependencies.minimumReturn(source, used);
            Map<AEKey, Long> selected = null;
            if (actual == null) {
                try {
                    if (dependencies.sufficient(source, expected)) selected = substitute(source, expected, available, level);
                    if (selected == null) {
                        selected = mixedInputs(source, expected, minimum, available, level);
                    }
                    if (selected == null) return null;
                    actual = verifiedUse(source, selected, level);
                    if (actual == null || minimum < 0 && !expected.equals(actual)) return null;
                } catch (ArithmeticException overflow) {
                    // This candidate already failed. An unrepresentable replacement cannot rescue it.
                    return null;
                }
            } else if (source.returns().isEmpty() || minimum >= 0) {
                // A fuzzy slot may have reserved more stock than the CPU ended up taking.
                var trimmed = new HashMap<AEKey, Long>();
                boolean changed = false;
                for (var key : source.inputs()) {
                    long surplus = inventory.list.get(key) - source.reserved().getOrDefault(key, 0L);
                    changed |= surplus > 0;
                    long amount = used.get(key) - surplus;
                    if (amount > 0) trimmed.put(key, amount);
                }
                if (changed && actual.equals(verifiedUse(source, trimmed, level))) selected = trimmed;
            }
            dependencies.account(source, actual);
            if (minimum >= 0) {
                var key = source.returns().keySet().iterator().next();
                containerDelta = Math.addExact(containerDelta,
                        actual.getOrDefault(key, 0L) - expected.getOrDefault(key, 0L));
            }
            if (selected == null) continue;
            if (updates == null) updates = new HashMap<>();
            for (var key : source.inputs()) updates.put(key, selected.getOrDefault(key, 0L));
        }
        if (updates == null) return new Result(plan.grossDemand(), containerDelta);
        // No writes until every independent source has passed.
        var gross = new LinkedHashMap<>(plan.grossDemand());
        updates.forEach((key, count) -> {
            if (count == 0) {
                used.remove(key);
                gross.remove(key);
            } else {
                used.set(key, count);
                gross.put(key, count);
            }
        });
        return new Result(gross, containerDelta);
    }

    private @Nullable Map<AEKey, Long> extract(Source source, ListCraftingInventory inventory, Level level) {
        if (source.precursor() != null && !source.precursor().prepare(source, inventory.list)) return null;
        source.intermediates().forEach(inventory.list::set);
        long remaining = source.copies();
        Map<AEKey, Long> returns = source.returns().isEmpty() ? Map.of() : new HashMap<>();
        while (remaining > 0) {
            PlanningCancellation.check();
            var actual = new KeyCounter();
            var inputs = CraftingCpuHelper.extractPatternInputs(source.pattern(), inventory, level,
                    new KeyCounter(), actual);
            if (inputs == null) return null;
            long copies = advance(inventory.list, inputs, remaining);
            remaining -= copies;
            for (var entry : actual) {
                if (entry.getLongValue() > 0)
                    returns.merge(entry.getKey(), Math.multiplyExact(entry.getLongValue(), copies), Math::addExact);
            }
        }
        if (source.precursor() != null) source.reserved().forEach(inventory.list::add);
        for (var entry : source.reserved().entrySet()) {
            if (inventory.list.get(entry.getKey()) < entry.getValue()) return null;
        }
        return dependencies.sufficient(source, returns) ? returns : null;
    }

    // Ask the CPU which mix it actually draws from visible stock.
    // Check that exact withdrawal again before replacing the adapter's private counters.
    private @Nullable Map<AEKey, Long> mixedInputs(Source source, Map<AEKey, Long> returns, long minimum,
            ToLongFunction<AEKey> available, Level level) {
        var selected = new HashMap<AEKey, Long>();
        for (var key : source.inputs()) {
            PlanningCancellation.check();
            long count = Math.min(Sat.SAT - 1, available.applyAsLong(key));
            if (count > 0) selected.put(key, count);
        }
        if (source.precursor() != null) {
            var precursor = source.precursor();
            long held = source.reserved().get(precursor.shared());
            long amount = selected.getOrDefault(precursor.shared(), 0L);
            if (amount < held) return null;
            selected.put(precursor.shared(), amount - (amount - held) % precursor.bundle());
        }
        var inventory = new ListCraftingInventory(key -> {});
        selected.forEach(inventory.list::add);
        var actual = extract(source, inventory, level);
        if (actual == null || minimum < 0 && !returns.equals(actual)) {
            if (selected.size() != 2 || source.inputs().size() != 2 || source.pattern().getInputs().length != 2)
                return ordered.select(source, selected);
            // Extra stock can enable an early choice that strands a later slot. Try the
            // last partial bundles of two competing keys, sharing a limit across all sources.
            var keys = selected.keySet().iterator();
            var a = keys.next();
            var b = keys.next();
            long leftStock = selected.get(a);
            long rightStock = selected.get(b);
            var limits = NativeSlotLimits.forPair(source, a, leftStock, b, rightStock, minimum);
            boolean recovered = false;
            outer: for (long left : limits.left()) {
                for (long right : limits.right()) {
                    if (left == leftStock && right == rightStock) continue;
                    if (remainingRetries-- <= 0) return null;
                    inventory.list.set(a, left);
                    inventory.list.set(b, right);
                    actual = extract(source, inventory, level);
                    if (actual == null || minimum < 0 && !returns.equals(actual)) continue;
                    selected.put(a, left);
                    selected.put(b, right);
                    recovered = true;
                    break outer;
                }
            }
            if (!recovered) return null;
        }
        selected.replaceAll((key, count) -> count - inventory.list.get(key) + source.reserved().getOrDefault(key, 0L));
        selected.values().removeIf(count -> count <= 0L);
        return selected;
    }

    private @Nullable Map<AEKey, Long> verifiedUse(Source source, Map<AEKey, Long> selected, Level level) {
        var exact = new ListCraftingInventory(key -> {});
        selected.forEach(exact.list::add);
        var actual = extract(source, exact, level);
        if (actual == null) return null;
        source.reserved().forEach((key, count) -> exact.list.add(key, -count));
        exact.list.removeZeros();
        return exact.list.isEmpty() ? actual : null;
    }

    // Native extraction has already charged one copy. Inventory only shrinks, so no earlier
    // choice can become available while all the observed draws still fit. At each change of
    // choices a template is exhausted or makes its last partial draw. Work scales with slots.
    private static long advance(KeyCounter stock, KeyCounter[] inputs, long remaining) {
        if (remaining == 1) return 1;
        var draws = new KeyCounter();
        for (var slot : inputs) draws.addAll(slot);
        long extra = remaining - 1;
        for (var draw : draws) {
            long amount = draw.getLongValue();
            if (amount > 0) extra = Math.min(extra, stock.get(draw.getKey()) / amount);
        }
        if (extra > 0) {
            for (var draw : draws) stock.add(draw.getKey(), -draw.getLongValue() * extra);
        }
        return 1 + extra;
    }

    // Keep the original container counts for ambiguous streams and for byte accounting.
    private static Map<AEKey, Long> plannedReturns(CraftPlan<AEKey> plan, Source source) {
        if (source.returns().isEmpty()) return Map.of();
        var returns = new HashMap<AEKey, Long>();
        for (var entry : plan.firings().entrySet()) {
            if (entry.getKey().source() != source.pattern()) continue;
            for (var input : entry.getKey().inputs()) {
                if (input.remainder() != null) returns.merge(input.remainder(),
                        Math.multiplyExact(entry.getValue(), input.amount()), Math::addExact);
            }
        }
        return returns;
    }

    private @Nullable Map<AEKey, Long> substitute(Source source, Map<AEKey, Long> returns,
            ToLongFunction<AEKey> available, Level level) {
        var slots = source.pattern().getInputs();
        candidate: for (var option : slots[0].getPossibleInputs()) {
            PlanningCancellation.check();
            var key = option.what();
            long needed = 0;
            var actual = new HashMap<AEKey, Long>();
            for (var slot : slots) {
                long amount = 0;
                for (var choice : slot.getPossibleInputs()) {
                    if (choice.what().equals(key)) {
                        amount = choice.amount();
                        break;
                    }
                }
                if (amount == 0) continue candidate;
                long units = Math.multiplyExact(source.copies(), slot.getMultiplier());
                needed = Math.addExact(needed, Math.multiplyExact(amount, units));
                var result = slot.getRemainingKey(key);
                if (result != null) actual.merge(result, units, Math::addExact);
            }
            needed = Math.addExact(needed, source.reserved().getOrDefault(key, 0L));
            if (needed >= Sat.SAT || !actual.equals(returns) || needed > available.applyAsLong(key)) continue;
            if (source.reserved().isEmpty()) return Map.of(key, needed);
            var selected = new HashMap<>(source.reserved());
            selected.put(key, needed);
            for (var entry : selected.entrySet()) {
                if (entry.getValue() > available.applyAsLong(entry.getKey())) continue candidate;
            }
            if (returns.equals(verifiedUse(source, selected, level))) return selected;
        }
        return null;
    }
}
