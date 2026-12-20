package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.LinkedHashSet;
import java.util.Set;

import appeng.api.stacks.AEKey;

import com.moakiee.thunderbolt.core.crafting.planner.NativeSlotDependencies.Source;

/**
 * Candidate withdrawal limits for two competing slots. Only the native extractor can
 * approve a pair. Keep both orders of tightening the limits, since reducing one key
 * can change the last preferred draw of the other.
 */
record NativeSlotLimits(Set<Long> left, Set<Long> right) {
    private static final int MAX_TAIL_CHOICES = 8;

    static NativeSlotLimits forPair(Source source, AEKey a, long leftStock, AEKey b, long rightStock,
            long minimum) {
        long leftLimit = lastPreferred(source, a, leftStock, rightStock);
        long rightLimit = lastPreferred(source, b, rightStock, leftStock);
        return new NativeSlotLimits(limits(source, a, leftStock, leftLimit, rightLimit, minimum),
                limits(source, b, rightStock, rightLimit, leftLimit, minimum));
    }

    // Locate the last preferred bundle that can be taken. Removing just that bundle
    // lets a later, cheaper slot use its residue. The earlier copies draw all their
    // preferred units here, plus the other slot's shortfall after its alternative runs out.
    // This bound is monotone even though the success of the entire order need not be.
    private static long lastPreferred(Source source, AEKey key, long count, long otherCount) {
        var slots = source.pattern().getInputs();
        var first = slots[0].getPossibleInputs()[0];
        var second = slots[1].getPossibleInputs()[0];
        if (!first.what().equals(key) && !second.what().equals(key)) return count;
        boolean later = !first.what().equals(key) || second.what().equals(key) && second.amount() > first.amount();
        var mine = slots[later ? 1 : 0];
        var other = slots[later ? 0 : 1];
        long size = mine.getPossibleInputs()[0].amount();
        var prior = other.getPossibleInputs()[0];
        long alternate = key.equals(prior.what()) ? 0 : otherCount / prior.amount();
        long otherSize = 0;
        for (var option : other.getPossibleInputs()) {
            if (option.what().equals(key)) otherSize = option.amount();
        }
        if (otherSize == 0 || size == otherSize) return count;
        long low = 0;
        long high = source.copies();
        long limit = count;
        while (low < high) {
            long copy = low + (high - low) / 2;
            long demand = Sat.mul(copy + (later ? 1 : 0), other.getMultiplier());
            long before = Sat.add(Sat.mul(copy, Sat.mul(size, mine.getMultiplier())),
                    Sat.mul(Math.max(0, demand - alternate), otherSize));
            if (count - before < size) {
                high = copy;
            } else {
                limit = before + Math.min(mine.getMultiplier(), (count - before) / size) * size - 1;
                low = copy + 1;
            }
        }
        return limit;
    }

    private static Set<Long> limits(Source source, AEKey key, long count, long limit, long otherLimit,
            long minimum) {
        var choices = new LinkedHashSet<Long>();
        choices.add(count);
        choices.add(limit);
        choices.add(lastPreferred(source, key, count, otherLimit));
        var slots = source.pattern().getInputs();
        long held = source.reserved().getOrDefault(key, 0L);
        if (minimum > 0) {
            // For a returning alternative in the first slot, cap the preferred input
            // before the first unit that must come from the returning alternative.
            var first = slots[0].getPossibleInputs();
            if (first.length == 2 && key.equals(first[0].what()) && slots[0].getRemainingKey(key) == null
                    && slots[0].getRemainingKey(first[1].what()) != null) {
                long multiplier = slots[0].getMultiplier();
                long plain = Math.multiplyExact(source.copies(), multiplier) - minimum;
                if (plain >= 0) {
                    long cap = Sat.mul(plain, first[0].amount());
                    var second = slots[1].getPossibleInputs();
                    long units = Sat.mul(plain / multiplier, slots[1].getMultiplier());
                    for (var option : second) {
                        if (!key.equals(option.what())) continue;
                        // All earlier first-slot units were preferred. The other slot only
                        // needs this key after exhausting its own preferred alternative.
                        long alternate = key.equals(second[0].what()) ? 0 : otherLimit / second[0].amount();
                        cap = Sat.add(cap, Sat.mul(Math.max(0, units - alternate), option.amount()));
                        if (cap > count && cap < Sat.SAT) {
                            // The last earlier slot may itself have received a partial bundle.
                            cap = count - Math.floorMod(count - cap, option.amount());
                        }
                    }
                    if (cap < 0) cap = 0;
                    choices.add(Sat.add(cap, held));
                    choices.add(Sat.add(cap, first[0].amount() - 1));
                }
            }
        }
        if (held > 0 || !source.returns().isEmpty()) {
            choices.add(held);
            long largest = 0;
            for (var slot : slots) {
                var first = slot.getPossibleInputs()[0];
                if (!first.what().equals(key)) continue;
                largest = Math.max(largest, first.amount());
                choices.add(Sat.add(held, first.amount() - 1));
                if (count >= held) choices.add(count - (count - held) % first.amount() - first.amount());
            }
            // A protected raw input may owe part of its last bundle to a later task.
            for (int i = 1; i < Math.min(MAX_TAIL_CHOICES, largest); i++) choices.add(count - i);
        }
        choices.removeIf(choice -> choice < held || choice > count);
        return choices;
    }
}
