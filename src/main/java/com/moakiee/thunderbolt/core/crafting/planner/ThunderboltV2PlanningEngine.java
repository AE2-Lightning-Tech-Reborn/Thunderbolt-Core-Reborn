package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Set;

import appeng.api.networking.IGrid;
import com.moakiee.thunderbolt.ThunderboltCore;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

public final class ThunderboltV2PlanningEngine extends ThunderboltPlanningEngine {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(ThunderboltCore.MODID, "v2");
    public static final ThunderboltV2PlanningEngine INSTANCE = new ThunderboltV2PlanningEngine();

    private ThunderboltV2PlanningEngine() {
        super(ID);
    }

    // Called only when an add-on supplies its own V2 capture. Both snapshots have
    // to be taken on the grid thread, before the worker receives the request.
    @Nullable Object withLoopCapture(Object input, IGrid grid, PlanningRequest request) {
        if (!(input instanceof Set<?> items)) return input;
        var nativeInput = super.capture(grid, request);
        if (items.isEmpty()) return nativeInput;
        if (!(nativeInput instanceof V2LoopFallback loops)) return input;
        return new ComponentCapture(items, loops);
    }

    // Retain NeoEco's Set contract while carrying the job-local fallback to createSession.
    private static final class ComponentCapture extends AbstractSet<Object> {
        private final Set<Object> items;
        private final V2LoopFallback loops;

        ComponentCapture(Set<?> items, V2LoopFallback loops) {
            this.items = Set.copyOf(items);
            this.loops = loops;
        }

        @Override public Iterator<Object> iterator() { return items.iterator(); }
        @Override public int size() { return items.size(); }
        @Override public boolean contains(Object item) { return items.contains(item); }
    }

    // NeoEco 21.3 targets this exact V2 method. An inherited implementation
    // resolves for Java callers but is not an injection point on this class.
    @Override
    public PlanningEngineSession createSession(PlanningRequest request, @Nullable Object capturedInput,
                                                PlanningAttemptContext context) {
        // NeoEco has already used the Set to adapt this request at method entry.
        var nativeInput = capturedInput instanceof ComponentCapture both ? both.loops : capturedInput;
        return super.createSession(request, nativeInput, context);
    }
}
