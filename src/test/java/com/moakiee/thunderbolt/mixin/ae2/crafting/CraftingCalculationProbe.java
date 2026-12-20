package com.moakiee.thunderbolt.mixin.ae2.crafting;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingSimulationRequester;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingCalculation;
import appeng.crafting.inv.NetworkCraftingSimulationState;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngine;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;

/** Exercise the actual AE2 and candidate quantity loops without a level or tick scheduler. */
public final class CraftingCalculationProbe extends CraftingCalculationMixin {
    @Override Level getLevel() { return null; }

    public static ICraftingPlan nativePlan(PlanningRequest request, IStorageService storage)
            throws ReflectiveOperationException {
        var grid = proxy(IGrid.class, (proxy, method, args) -> switch (method.getName()) {
            case "getStorageService" -> storage;
            case "getCraftingService" -> request.craftingService();
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var node = proxy(IGridNode.class, (proxy, method, args) -> switch (method.getName()) {
            case "getGrid" -> grid;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var requester = proxy(ICraftingSimulationRequester.class, (proxy, method, args) -> switch (method.getName()) {
            case "getGridNode" -> node;
            case "getActionSource" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var job = new CraftingCalculation(null, grid, requester,
                new GenericStack(request.output(), request.requestedAmount()), request.strategy());
        // AE2 1.20.1 skips populating networkInv when actionSource is null (and reads AEConfig otherwise).
        var networkInvField = CraftingCalculation.class.getDeclaredField("networkInv");
        networkInvField.setAccessible(true);
        var networkInv = (NetworkCraftingSimulationState) networkInvField.get(job);
        var listField = NetworkCraftingSimulationState.class.getDeclaredField("list");
        listField.setAccessible(true);
        ((KeyCounter) listField.get(networkInv)).addAll(storage.getCachedInventory());
        // No simulateFor thread in this test. The unstarted stopwatch keeps the job in one slice.
        set(CraftingCalculation.class, job, "running", true);
        var compute = CraftingCalculation.class.getDeclaredMethod("computePlan");
        compute.setAccessible(true);
        return (ICraftingPlan) compute.invoke(job);
    }

    public static ICraftingPlan candidate(PlanningRequest request, PlanningEngineSession session,
            PlanningAttemptContext context) throws ReflectiveOperationException {
        var router = new CraftingCalculationProbe();
        set(CraftingCalculationMixin.class, router, "requestedAmount", request.requestedAmount());
        set(CraftingCalculationMixin.class, router, "strategy", request.strategy());
        var run = CraftingCalculationMixin.class.getDeclaredMethod("thunderbolt$runEngineCandidate",
                CraftingPlanningEngine.class, PlanningRequest.class, Object.class, PlanningAttemptContext.class);
        run.setAccessible(true);
        var engine = new CraftingPlanningEngine() {
            @Override public ResourceLocation id() { return new ResourceLocation("test", "probe"); }
            @Override public boolean check(IGrid grid, PlanningRequest req) { return true; }
            @Override public PlanningEngineSession createSession(
                    PlanningRequest req, Object input, PlanningAttemptContext ctx) { return session; }
        };
        return (ICraftingPlan) run.invoke(router, engine, request, null, context);
    }

    private static void set(Class<?> type, Object instance, String name, Object value)
            throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
