package com.moakiee.thunderbolt.core.crafting.planner;

import appeng.api.networking.IGrid;
import appeng.me.cluster.implementations.CraftingCPUCluster;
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

    private record NativeCapture(@Nullable V2LoopFallback fallback) {}

    @Override
    public @Nullable Object capture(IGrid grid, PlanningRequest request) {
        var factory = loopFactory;
        var fallback = factory == null ? null : factory.capture(grid, request);
        if (!CraftPlannerV3.enabled()) return fallback;
        // The grid belongs to the submitting thread. Retain only the capability decision,
        // never CPU instances. A busy or low-priority extended pool in a mixed grid
        // does not guarantee that it will receive the job.
        for (var cpu : request.craftingService().getCpus()) {
            if (cpu.getClass() == CraftingCPUCluster.class) return new NativeCapture(fallback);
        }
        return fallback;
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
        boolean requireNative = capturedInput instanceof NativeCapture;
        var solver = CraftPlannerV3.enabled()
                ? FastCraftingPlanner.CalculationSession.v3(requireNative) : new FastCraftingPlanner.CalculationSession();
        var loops = capturedInput instanceof NativeCapture captured ? captured.fallback() : capturedInput;
        return new FastPlannerEngineSession(request, solver, loops instanceof V2LoopFallback fallback ? fallback : null);
    }
}
