package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.function.Predicate;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEKey;
import appeng.crafting.CraftingPlan;
import appeng.crafting.inv.ChildCraftingSimulationState;
import net.minecraft.world.level.Level;

/**
 * A native CPU cannot skip a preferred bundle and still pay a later strict slot for that
 * bundle in the same firing. This necessary condition is independent of producer order.
 */
final class NativeForcedInputs {
    private NativeForcedInputs() {}

    static @Nullable BitSet forPlanning(IPatternDetails.IInput[] slots, Level level,
            ChildCraftingSimulationState stock, FastCraftingPlanner.PrimaryIdentityCraftables catalog) {
        return forced(slots, level, key -> {
            if (catalog.hasLateBoundByproduct(key)) return false;
            for (var variant : stock.findFuzzyTemplates(key)) if (!key.equals(variant)) return false;
            for (var variant : catalog.get(key)) if (!key.equals(variant)) return false;
            return true;
        });
    }

    private static @Nullable BitSet forced(IPatternDetails.IInput[] slots, Level level, Predicate<AEKey> unambiguous) {
        int start = 0;
        while (start < slots.length - 1 && slots[start].getPossibleInputs().length == 1) {
            if ((++start & 63) == 0) PlanningCancellation.check();
        }
        if (start >= slots.length - 1) return null;
        var suffix = new HashMap<AEKey, Long>();
        BitSet forced = null;
        for (int i = slots.length - 1; i >= start; i--) {
            if ((i & 63) == 0) PlanningCancellation.check();
            var slot = slots[i];
            var options = slot.getPossibleInputs();
            if (options.length == 0 || slot.getMultiplier() <= 0) continue;
            var first = options[0];
            if (first == null || first.amount() <= 0 || first.amount() >= Sat.SAT) continue;
            var key = first.what();
            if (options.length > 1 && suffix.getOrDefault(key, 0L) < first.amount()) continue;
            if (key.hasComponents() || !key.equals(key.dropSecondary()) || !slot.isValid(key, level)
                    || slot.getRemainingKey(key) != null) continue;
            if (options.length == 1) {
                suffix.merge(key, Sat.mul(slot.getMultiplier(), first.amount()), Sat::add);
            } else if (unambiguous.test(key)) {
                // If even one unit switched, the residue would be less than one bundle.
                if (forced == null) forced = new BitSet(slots.length);
                forced.set(i);
            }
        }
        return forced;
    }

    // A wider plan or an unrelated catalyst can preclude full replay. Count all potential
    // production, including emitters and returns, before rejecting a native withdrawal.
    static boolean underfunded(CraftingPlan plan, Level level, NativeSlotDependencies keys) {
        if (plan.simulation() || !plan.missingItems().isEmpty()) return false;
        var required = new HashMap<AEKey, Long>();
        var forcedKeys = new HashSet<AEKey>();
        var supplied = new HashMap<AEKey, Long>();
        for (var stock : plan.usedItems()) {
            if (!keys.known(stock.getKey()) || stock.getLongValue() < 0) return false;
            supplied.put(stock.getKey(), stock.getLongValue());
        }
        for (var item : plan.emittedItems()) {
            if (!keys.known(item.getKey()) || item.getLongValue() < 0) return false;
            supplied.merge(item.getKey(), item.getLongValue(), Sat::add);
        }
        for (var task : plan.patternTimes().entrySet()) {
            PlanningCancellation.check();
            var pattern = task.getKey();
            long copies = task.getValue();
            if (!NativeSlotDependencies.ordinaryPattern(pattern) || copies <= 0) return false;
            for (var out : pattern.getOutputs()) {
                if (!keys.known(out.what()) || out.amount() <= 0) return false;
                supplied.merge(out.what(), Sat.mul(out.amount(), copies), Sat::add);
            }
            var slots = pattern.getInputs();
            var enforced = forced(slots, level, key -> true);
            for (int i = 0; i < slots.length; i++) {
                if ((i & 63) == 0) PlanningCancellation.check();
                var slot = slots[i];
                var options = slot.getPossibleInputs();
                if (options.length == 0 || slot.getMultiplier() <= 0) return false;
                long units = Sat.mul(slot.getMultiplier(), copies);
                for (int j = 0; j < options.length; j++) {
                    if ((j & 255) == 255) PlanningCancellation.check();
                    var option = options[j];
                    if (option == null || !keys.known(option.what()) || option.amount() <= 0
                            || !slot.isValid(option.what(), level)) return false;
                    var result = slot.getRemainingKey(option.what());
                    if (result != null) {
                        if (!keys.known(result)) return false;
                        supplied.merge(result, units, Sat::add);
                    }
                }
                var first = options[0];
                if (options.length > 1) {
                    if (enforced == null || !enforced.get(i)) continue;
                    forcedKeys.add(first.what());
                }
                required.merge(first.what(), Sat.mul(first.amount(), units), Sat::add);
            }
        }
        for (var key : forcedKeys) {
            if (required.get(key) > supplied.getOrDefault(key, 0L)) return true;
        }
        return false;
    }
}
