package com.moakiee.thunderbolt.core.crafting.planner;

import appeng.api.networking.IGrid;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import com.moakiee.thunderbolt.ThunderboltCore;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngine;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;

/** Adapter that exposes Thunderbolt's V2 planner through the multi-algorithm API. */
public final class ThunderboltV2PlanningEngine implements CraftingPlanningEngine {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(
            ThunderboltCore.MODID, "v2");
    public static final ThunderboltV2PlanningEngine INSTANCE = new ThunderboltV2PlanningEngine();

    private static volatile V2LoopFallback.Factory loopFactory;

    public static void registerLoopFallback(V2LoopFallback.Factory factory) {
        loopFactory = java.util.Objects.requireNonNull(factory);
    }

    @Override
    public @Nullable Object capture(IGrid grid, PlanningRequest request) {
        var factory = loopFactory;
        return factory == null ? null : factory.capture(grid, request);
    }

    private ThunderboltV2PlanningEngine() {
    }

    @Override
    public ResourceLocation id() {
        return ID;
    }

    @Override
    public Component getName() {
        return Component.translatable("algorithm.thunderbolt.v2");
    }

    @Override
    public boolean check(IGrid grid, PlanningRequest request) {
        return request.requestedAmount() > 0
                && request.output() != null
                && request.requester().getGridNode() != null
                && request.requester().getGridNode().getGrid() == grid;
    }

    @Override
    public PlanningEngineSession createSession(
            PlanningRequest request,
            @Nullable Object capturedInput,
            PlanningAttemptContext context) {
        return new FastPlannerEngineSession(request, new FastCraftingPlanner.CalculationSession(),
                capturedInput instanceof V2LoopFallback fallback ? fallback : null);
    }
}
