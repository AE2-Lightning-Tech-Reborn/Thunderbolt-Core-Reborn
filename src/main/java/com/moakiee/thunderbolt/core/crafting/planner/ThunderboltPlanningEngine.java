package com.moakiee.thunderbolt.core.crafting.planner;

import appeng.api.networking.IGrid;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngine;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;

/** Each registered engine keeps its solver for the entire request, including loop retries. */
public abstract sealed class ThunderboltPlanningEngine implements CraftingPlanningEngine
        permits ThunderboltV2PlanningEngine, ThunderboltV3PlanningEngine {
    private final ResourceLocation id;

    ThunderboltPlanningEngine(ResourceLocation id) {
        this.id = id;
    }

    public static void register() {
        CraftingPlanningEngines.register(ThunderboltV3PlanningEngine.INSTANCE, 1_001, false);
        CraftingPlanningEngines.register(ThunderboltV2PlanningEngine.INSTANCE, 1_000, false);
    }

    public static boolean supportsAutoLoop(ResourceLocation id) {
        return ThunderboltV3PlanningEngine.ID.equals(id) || ThunderboltV2PlanningEngine.ID.equals(id);
    }

    private static volatile V2LoopFallback.Factory loopFactory;

    public static void registerLoopFallback(V2LoopFallback.Factory factory) {
        loopFactory = java.util.Objects.requireNonNull(factory);
    }

    private record NativeCapture(@Nullable V2LoopFallback fallback) {}

    @Override
    public @Nullable Object capture(IGrid grid, PlanningRequest request) {
        var factory = loopFactory;
        var fallback = factory == null ? null : factory.capture(grid, request);
        if (!id.equals(ThunderboltV3PlanningEngine.ID)) return fallback;
        // The grid belongs to the submitting thread. Retain only the capability decision,
        // never CPU instances. A busy or low-priority extended pool in a mixed grid
        // does not guarantee that it will receive the job.
        for (var cpu : request.craftingService().getCpus()) {
            if (cpu.getClass() == CraftingCPUCluster.class) return new NativeCapture(fallback);
        }
        return fallback;
    }

    @Override
    public ResourceLocation id() {
        return id;
    }

    @Override
    public Component getName() {
        return Component.translatable(id.toLanguageKey("algorithm"));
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
        var solver = id.equals(ThunderboltV3PlanningEngine.ID)
                ? FastCraftingPlanner.CalculationSession.v3(capturedInput instanceof NativeCapture)
                : FastCraftingPlanner.CalculationSession.v2();
        var loops = capturedInput instanceof NativeCapture captured ? captured.fallback() : capturedInput;
        return new FastPlannerEngineSession(request, solver, loops instanceof V2LoopFallback fallback ? fallback : null);
    }
}
