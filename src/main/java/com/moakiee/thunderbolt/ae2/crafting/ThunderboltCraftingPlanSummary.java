package com.moakiee.thunderbolt.ae2.crafting;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEKey;
import appeng.menu.me.crafting.CraftingPlanSummary;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;
import com.moakiee.thunderbolt.api.crafting.ExactCraftingPlan;

/** Builds confirmation summaries for plans produced by Thunderbolt-proxied planning engines. */
public final class ThunderboltCraftingPlanSummary {
    private ThunderboltCraftingPlanSummary() {
    }

    /** Native AE2 plans retain AE2's native summary path; every proxy engine uses this one. */
    public static boolean handles(@Nullable ResourceLocation selectedAlgorithm) {
        return selectedAlgorithm != null
                && !CraftingPlanningEngines.VANILLA_ID.equals(selectedAlgorithm);
    }

    /**
     * Builds a summary from the inventory split already captured by the completed plan.
     *
     * <p>Unlike AE2's native summary factory, this does not query the live network after planning.
     * {@link ICraftingPlan#usedItems()} is the amount obtained from the planning snapshot and
     * {@link ICraftingPlan#missingItems()} is its shortfall. Keeping that split makes the displayed
     * result describe the same inventory state that the proxied algorithm actually planned.
     */
    public static CraftingPlanSummary fromPlan(ICraftingPlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (plan instanceof ExactCraftingPlan exactPlan) {
            var summary = exactPlan.summary();
            Ae2CraftingTreeSummaryBridge.attach(summary, exactPlan);
            return summary;
        }
        var exact = ExactPlanReports.get(plan);
        if (exact != null) {
            var entries = new ArrayList<CraftingPlanSummaryEntry>();
            exact.entries().forEach((key, value) -> entries.add(new CraftingPlanSummaryEntry(key,
                    ExactPlanReport.project(value.missing()), ExactPlanReport.project(value.stored()),
                    ExactPlanReport.project(value.crafting()))));
            entries.sort((left, right) -> {
                var a = exact.entries().get(left.getWhat());
                var b = exact.entries().get(right.getWhat());
                int comparison = b.missing().compareTo(a.missing());
                if (comparison == 0) comparison = b.crafting().compareTo(a.crafting());
                if (comparison == 0) comparison = b.stored().compareTo(a.stored());
                return comparison;
            });
            var summary = new CraftingPlanSummary(ExactPlanReport.project(exact.bytes()), true, List.copyOf(entries));
            ExactPlanReports.attach(summary, exact);
            Ae2CraftingTreeSummaryBridge.attach(summary, plan);
            GtlCraftingPlanSummaryBridge.attach(summary, plan);
            return summary;
        }
        var stats = new HashMap<AEKey, KeyStats>();

        for (var entry : plan.usedItems()) {
            var keyStats = mapping(stats, entry.getKey());
            keyStats.stored = keyStats.stored.add(BigInteger.valueOf(entry.getLongValue()));
        }
        for (var entry : plan.missingItems()) {
            var keyStats = mapping(stats, entry.getKey());
            if (plan.simulation()) {
                keyStats.missing = keyStats.missing.add(BigInteger.valueOf(entry.getLongValue()));
            } else {
                keyStats.stored = keyStats.stored.add(BigInteger.valueOf(entry.getLongValue()));
            }
        }
        for (var entry : plan.emittedItems()) {
            var keyStats = mapping(stats, entry.getKey());
            keyStats.stored = keyStats.stored.add(BigInteger.valueOf(entry.getLongValue()));
            keyStats.crafting = keyStats.crafting.add(BigInteger.valueOf(entry.getLongValue()));
        }
        for (var patternEntry : plan.patternTimes().entrySet()) {
            for (var output : patternEntry.getKey().getOutputs()) {
                var keyStats = mapping(stats, output.what());
                keyStats.crafting = keyStats.crafting.add(BigInteger.valueOf(output.amount())
                        .multiply(BigInteger.valueOf(patternEntry.getValue())));
            }
        }

        var entries = new ArrayList<CraftingPlanSummaryEntry>(stats.size());
        for (var entry : stats.entrySet()) {
            var value = entry.getValue();
            entries.add(new CraftingPlanSummaryEntry(
                    entry.getKey(), ExactPlanReport.project(value.missing),
                    ExactPlanReport.project(value.stored), ExactPlanReport.project(value.crafting)));
        }
        Collections.sort(entries);

        var summary = new CraftingPlanSummary(
                plan.bytes(), plan.simulation(), List.copyOf(entries));
        if (stats.values().stream().anyMatch(value -> value.missing.bitLength() > 63
                || value.stored.bitLength() > 63 || value.crafting.bitLength() > 63)) {
            var amounts = new HashMap<AEKey, ExactPlanReport.Amounts>();
            stats.forEach((key, value) -> amounts.put(key,
                    new ExactPlanReport.Amounts(value.stored, value.missing, value.crafting)));
            // Display metadata only: do not turn an executable plan into a preview-only plan.
            ExactPlanReports.attach(summary, new ExactPlanReport(
                    BigInteger.valueOf(plan.bytes()), amounts, false, false));
        }
        Ae2CraftingTreeSummaryBridge.attach(summary, plan);
        GtlCraftingPlanSummaryBridge.attach(summary, plan);
        return summary;
    }

    private static KeyStats mapping(Map<AEKey, KeyStats> stats, AEKey key) {
        return stats.computeIfAbsent(
                Objects.requireNonNull(key, "plan key"), ignored -> new KeyStats());
    }

    private static final class KeyStats {
        private BigInteger missing = BigInteger.ZERO;
        private BigInteger stored = BigInteger.ZERO;
        private BigInteger crafting = BigInteger.ZERO;
    }
}
