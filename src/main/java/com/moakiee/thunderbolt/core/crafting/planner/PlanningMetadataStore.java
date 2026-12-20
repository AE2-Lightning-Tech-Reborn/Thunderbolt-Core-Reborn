package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

import com.google.common.collect.MapMaker;

import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEKey;
import appeng.crafting.CraftingPlan;

/** Short-lived bridge from a planning-engine session to Thunderbolt's plan finalizer. */
public final class PlanningMetadataStore {

    private static final Map<CraftingPlan, Map<ReusableStockUsageKey<AEKey>, Long>> REUSABLE_STOCK =
            Collections.synchronizedMap(new IdentityHashMap<>());

    // A CPU can appear between calculation and confirmation. Keep the restriction for
    // repeated submissions, scoped to the exact plan and never retaining it or its grid.
    private static final Map<CraftingPlan, Boolean> NATIVE_BLOCKED = new MapMaker().weakKeys().makeMap();

    static void blockNative(CraftingPlan plan) {
        NATIVE_BLOCKED.put(plan, Boolean.TRUE);
    }

    public static boolean blocksNative(ICraftingPlan plan) {
        return plan instanceof CraftingPlan concrete && NATIVE_BLOCKED.containsKey(concrete);
    }

    private PlanningMetadataStore() {
    }

    public static void record(
            CraftingPlan plan, Map<ReusableStockUsageKey<AEKey>, Long> usedReusableStock) {
        if (plan != null && usedReusableStock != null && !usedReusableStock.isEmpty()) {
            REUSABLE_STOCK.put(plan, Map.copyOf(usedReusableStock));
        }
    }

    public static Map<ReusableStockUsageKey<AEKey>, Long> take(CraftingPlan plan) {
        var metadata = REUSABLE_STOCK.remove(plan);
        return metadata != null ? metadata : Map.of();
    }
}
