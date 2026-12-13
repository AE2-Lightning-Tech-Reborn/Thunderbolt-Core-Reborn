package com.moakiee.thunderbolt.ae2.crafting;

import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingPlan;
import com.google.common.collect.MapMaker;

/** Weak identity attachments survive plan finalization without retaining closed menus or jobs. */
public final class ExactPlanReports {
    private static final Map<Object, ExactPlanReport> REPORTS = new MapMaker().weakKeys().makeMap();
    private static final Map<Object, ExactPlanReport.Amounts> ENTRIES = new MapMaker().weakKeys().makeMap();
    private static final Map<Object, Map<IPatternDetails, BigInteger>> FIRINGS = new MapMaker().weakKeys().makeMap();

    private ExactPlanReports() {}

    public static void attach(Object owner, ExactPlanReport report) {
        REPORTS.put(owner, report);
        if (owner instanceof appeng.menu.me.crafting.CraftingPlanSummary summary) {
            for (var entry : summary.getEntries()) {
                var amounts = report.entries().get(entry.getWhat());
                if (amounts != null) ENTRIES.put(entry, amounts);
            }
        }
    }

    public static void attachFirings(Object owner, Map<IPatternDetails, BigInteger> firings) {
        if (owner != null && firings != null && !firings.isEmpty()) {
            FIRINGS.put(owner, Map.copyOf(firings));
        }
    }

    public static Map<IPatternDetails, BigInteger> firings(Object owner) {
        if (owner == null) return Map.of();
        var firings = FIRINGS.get(owner);
        return firings == null ? Map.of() : firings;
    }

    /** Exact previews keep their firings outside AE2's executable task map. */
    public static Set<IPatternDetails> patterns(ICraftingPlan plan) {
        return plan.patternTimes().isEmpty() ? firings(plan).keySet() : plan.patternTimes().keySet();
    }

    public static ExactPlanReport.Amounts amounts(Object entry) {
        return ENTRIES.get(entry);
    }

    public static ExactPlanReport get(Object owner) {
        return owner == null ? null : REPORTS.get(owner);
    }

    public static boolean isPreview(Object plan) {
        var report = get(plan);
        return report != null && report.previewOnly();
    }
}
