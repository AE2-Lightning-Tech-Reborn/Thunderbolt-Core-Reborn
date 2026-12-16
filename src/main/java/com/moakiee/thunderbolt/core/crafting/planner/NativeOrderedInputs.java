package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.Nullable;

import appeng.api.stacks.AEKey;

import com.moakiee.thunderbolt.core.crafting.planner.NativeSlotDependencies.Source;

/**
 * Raw input selection in declared CPU order. When alternatives admit a common
 * preference order, each key covers a prefix of the outstanding units of each
 * eligible slot. Cyclic preferences use bounded chronological replay instead.
 * The caller verifies every proposed withdrawal with AE2 before accepting it.
 */
final class NativeOrderedInputs {
    private static final int MAX_KEYS = 32;
    private static final int MAX_SLOTS = 16;
    private static final int MAX_STATES = 64;
    private static final int MAX_SPLITS = 32;
    private int remainingTransitions = 2048; // Shared by every source in one replay.

    private static final class Material {
        final AEKey key;
        final int index;
        long smallest = Long.MAX_VALUE;
        final List<Material> next = new ArrayList<>();
        final long[] amount;
        int incoming;
        int slots;
        int last;

        Material(AEKey key, int width, int index) {
            this.index = index;
            this.key = key;
            amount = new long[width];
        }
    }

    private record State(long[] filled, long[] withdrawn) {
        // A more complete prefix can follow the same continuation by withholding
        // the later keys that the already covered units would have consumed.
        boolean dominates(State other) {
            for (int i = 0; i < filled.length; i++) if (filled[i] < other.filled[i]) return false;
            return true;
        }
    }

    @Nullable Map<AEKey, Long> select(Source source, Map<AEKey, Long> stock) {
        var inputs = source.pattern().getInputs();
        if (!source.reserved().isEmpty() || !source.returns().isEmpty() || source.precursor() != null
                || remainingTransitions <= 0 || inputs.length > MAX_SLOTS || source.inputs().size() > MAX_KEYS)
            return null;
        var materials = new LinkedHashMap<AEKey, Material>();
        var units = new long[inputs.length];
        for (int i = 0; i < inputs.length; i++) {
            units[i] = inputs[i].getMultiplier();
            var options = inputs[i].getPossibleInputs();
            // The replay supplies independent fixed intermediates locally. Only
            // raw stock participates in choosing a smaller network withdrawal.
            if (options.length == 1 && source.intermediates().containsKey(options[0].what())) continue;
            Material prior = null;
            for (var option : options) {
                if (stock.getOrDefault(option.what(), 0L) < option.amount()) continue;
                var current = materials.computeIfAbsent(option.what(),
                        key -> new Material(key, inputs.length, materials.size()));
                current.slots |= 1 << i;
                current.amount[i] = option.amount();
                current.smallest = Math.min(current.smallest, option.amount());
                if (prior != null) {
                    prior.next.add(current);
                    current.incoming++;
                }
                prior = current;
            }
            if (prior == null) return null;
            prior.last |= 1 << i;
        }
        var order = new ArrayList<Material>();
        for (var key : materials.values()) if (key.incoming == 0) order.add(key);
        for (int i = 0; i < order.size(); i++) {
            for (var next : order.get(i).next) if (--next.incoming == 0) order.add(next);
        }
        if (order.size() != materials.size()) return cyclic(source, stock, materials);

        var states = new ArrayList<State>();
        states.add(new State(new long[inputs.length], new long[order.size()]));
        for (int i = 0; i < order.size(); i++) {
            PlanningCancellation.check();
            var key = order.get(i);
            long visible = stock.getOrDefault(key.key, 0L);
            var step = new Step(key, i, units, source.copies());
            for (var state : states) {
                if (!step.assign(state, state.filled, key.slots, visible, 0)) return null;
            }
            if (step.next.isEmpty()) return null;
            states = step.next;
        }
        var result = new LinkedHashMap<AEKey, Long>();
        var used = states.getFirst().withdrawn;
        for (int i = 0; i < used.length; i++) if (used[i] > 0) result.put(order.get(i).key, used[i]);
        return result;
    }

    private record Slot(long units, Material[] choices) {}

    // Opposite preferences (e.g. A,B in one slot and B,A in another) prevent
    // assigning keys independently. Follow the CPU's order and split only where
    // a smaller visible inventory could change the draws preceding a failure.
    private @Nullable Map<AEKey, Long> cyclic(Source source, Map<AEKey, Long> stock,
            Map<AEKey, Material> materials) {
        var upper = new long[materials.size()];
        for (var key : materials.values()) upper[key.index] = stock.get(key.key);
        var lower = upper.clone();
        var slots = new ArrayList<Slot>();
        var inputs = source.pattern().getInputs();
        for (int i = 0; i < inputs.length; i++) {
            var choices = new ArrayList<Material>();
            for (var option : inputs[i].getPossibleInputs()) {
                var key = materials.get(option.what());
                if (key == null || key.amount[i] == 0) continue;
                choices.add(key);
                // At the first skipped unit we could insert its entire bundle and
                // remove the draw it replaces, preserving every preceding and later
                // draw. Thus the lexicographically first successful sequence needs
                // to withhold less than one largest bundle of each key.
                lower[key.index] = Math.min(lower[key.index], upper[key.index] - key.amount[i] + 1);
            }
            slots.add(new Slot(inputs[i].getMultiplier(), choices.toArray(Material[]::new)));
        }
        var paid = search(slots.toArray(Slot[]::new), source.copies(), upper, lower, 0);
        if (paid == null) return null;
        var result = new LinkedHashMap<AEKey, Long>();
        for (var key : materials.values()) if (paid[key.index] > 0) result.put(key.key, paid[key.index]);
        return result;
    }

    private long @Nullable [] search(Slot[] slots, long requested, long[] upper, long[] lower, int depth) {
        if (depth > MAX_SPLITS || remainingTransitions <= 0) return null;
        var left = upper.clone();
        var before = new long[left.length];
        var cuts = new long[left.length];
        long remaining = requested;
        while (remaining > 0) {
            if (--remainingTransitions < 0) return null;
            if ((remainingTransitions & 31) == 0) PlanningCancellation.check();
            System.arraycopy(left, 0, before, 0, left.length);
            for (int i = 0; i < slots.length; i++) {
                var slot = slots[i];
                if (slot.choices.length == 0) continue; // Independently staged input.
                long missing = slot.units;
                for (var key : slot.choices) {
                    int k = key.index;
                    long size = key.amount[i];
                    long take = Math.min(missing, left[k] / size);
                    left[k] -= take * size;
                    // If the first change skips this bundle, at least one smaller
                    // draw must use its residue. Otherwise restoring the bundle
                    // would still fit and give a more preferred sequence.
                    if (take > 0 && key.smallest < size && left[k] < size - 1 && (key.last & (1 << i)) == 0)
                        cuts[k] = upper[k] - left[k];
                    missing -= take;
                    if (missing == 0) break;
                }
                if (missing > 0) return split(slots, requested, upper, lower, depth, cuts, slot);
            }
            // Repeat the same mix in bulk. Visit its last copy to record the
            // boundary where a bundle can first become unaffordable.
            long extra = --remaining;
            for (int i = 0; i < left.length; i++) {
                long draw = before[i] - left[i];
                if (draw > 0) extra = Math.min(extra, left[i] / draw);
            }
            if (extra > 1) {
                extra--;
                for (int i = 0; i < left.length; i++) left[i] -= (before[i] - left[i]) * extra;
                remaining -= extra;
            }
        }
        for (int i = 0; i < left.length; i++) left[i] = upper[i] - left[i];
        return left;
    }

    private long @Nullable [] split(Slot[] slots, long copies, long[] upper, long[] lower,
            int depth, long[] cuts, Slot failed) {
        var floor = lower.clone();
        // Try the final alternatives of the starved slot first. Raise each lower
        // bound after trying it so the remaining branches cannot repeat that region.
        for (int j = -failed.choices.length; j < upper.length; j++) {
            int i = j < 0 ? failed.choices[-j - 1].index : j;
            if (cuts[i] <= floor[i]) continue;
            long old = upper[i];
            upper[i] = cuts[i] - 1;
            var paid = search(slots, copies, upper, floor, depth + 1);
            upper[i] = old;
            if (paid != null) return paid;
            floor[i] = cuts[i];
        }
        return null;
    }

    private final class Step {
        final Material key;
        final int index;
        final long[] units;
        final long copies;
        final ArrayList<State> next = new ArrayList<>();

        Step(Material key, int index, long[] units, long copies) {
            this.key = key;
            this.index = index;
            this.units = units;
            this.copies = copies;
        }

        // Once any bundle has failed, the remaining stock cannot pay another largest
        // bundle. Keep all affordable largest bundles, or skip just the last one. A plan
        // skipping an earlier one can be covered by funding the prefix up to this last
        // bundle and leaving the same (< largest) residue for its suffix. Recurse only
        // on smaller bundles, so the depth is bounded by the number of slots.
        boolean assign(State state, long[] prior, int slots, long available, long spent) {
            if (--remainingTransitions < 0) return false;
            if ((remainingTransitions & 63) == 0) PlanningCancellation.check();
            var filled = prior.clone();
            long left = fillPrefix(filled, slots, available);
            long largest = 0;
            int large = 0;
            boolean complete = true;
            for (int mask = slots; mask != 0; mask &= mask - 1) {
                int i = Integer.numberOfTrailingZeros(mask);
                long size = key.amount[i];
                if (size > largest) {
                    largest = size;
                    large = 0;
                }
                if (size == largest) large |= 1 << i;
                if (filled[i] < copies * units[i]) complete = false;
            }
            for (int mask = large & key.last; mask != 0; mask &= mask - 1) {
                int i = Integer.numberOfTrailingZeros(mask);
                if (filled[i] < copies * units[i]) return true;
            }
            if (large == slots || complete) {
                var used = state.withdrawn.clone();
                used[index] = spent + (available - left);
                var candidate = new State(filled, used);
                for (var other : next) if (other.dominates(candidate)) return true;
                next.removeIf(candidate::dominates);
                next.add(candidate);
                return next.size() <= MAX_STATES;
            }

            long copy = -1;
            int last = -1;
            for (int mask = large; mask != 0; mask &= mask - 1) {
                int i = Integer.numberOfTrailingZeros(mask);
                if (filled[i] <= prior[i]) continue;
                long position = (filled[i] - 1) / units[i];
                if (position >= copy) {
                    copy = position;
                    last = i;
                }
            }
            int smaller = slots & ~large;
            if (last < 0) return assign(state, prior, smaller, available, spent);
            // Undo all smaller draws after that last bundle. They can compete for
            // the residue in either branch, even across many later copies.
            for (int mask = smaller; mask != 0; mask &= mask - 1) {
                int i = Integer.numberOfTrailingZeros(mask);
                long end = (copy + (i < last ? 1 : 0)) * units[i];
                long undo = Math.max(0, filled[i] - Math.max(end, prior[i]));
                filled[i] -= undo;
                left += undo * key.amount[i];
            }
            long paid = spent + (available - left);
            if (!assign(state, filled, smaller, left, paid)) return false;
            if ((key.last & (1 << last)) != 0) return true;
            filled[last]--;
            return assign(state, filled, smaller, largest - 1, paid - largest);
        }

        // Find the longest uninterrupted prefix without visiting each copy. The
        // index has checked that copies * units[i] fits. Check costs before multiplying.
        private long fillPrefix(long[] filled, int slots, long available) {
            long low = 0, high = copies;
            while (low < high) {
                long mid = low + (high - low) / 2 + 1;
                long left = available;
                for (int mask = slots; mask != 0; mask &= mask - 1) {
                    int i = Integer.numberOfTrailingZeros(mask);
                    long need = Math.max(0, mid * units[i] - filled[i]);
                    if (need > left / key.amount[i]) {
                        left = -1;
                        break;
                    }
                    left -= need * key.amount[i];
                }
                if (left < 0) high = mid - 1;
                else low = mid;
            }
            long left = available;
            for (int mask = slots; mask != 0; mask &= mask - 1) {
                int i = Integer.numberOfTrailingZeros(mask);
                long draw = Math.max(0, low * units[i] - filled[i]);
                filled[i] += draw;
                left -= draw * key.amount[i];
            }
            if (low < copies) {
                for (int mask = slots; mask != 0; mask &= mask - 1) {
                    int i = Integer.numberOfTrailingZeros(mask);
                    long need = Math.max(0, (low + 1) * units[i] - filled[i]);
                    long draw = Math.min(left / key.amount[i], need);
                    filled[i] += draw;
                    left -= draw * key.amount[i];
                    if (draw < need) break;
                }
            }
            return left;
        }
    }
}
