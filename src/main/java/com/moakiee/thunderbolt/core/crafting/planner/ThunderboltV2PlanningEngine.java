package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.ThunderboltCore;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

public final class ThunderboltV2PlanningEngine extends ThunderboltPlanningEngine {
    public static final Identifier ID = Identifier.fromNamespaceAndPath(ThunderboltCore.MODID, "v2");
    public static final ThunderboltV2PlanningEngine INSTANCE = new ThunderboltV2PlanningEngine();

    private ThunderboltV2PlanningEngine() {
        super(ID);
    }

    // NeoECO wraps createSession and passes the original loop capture back to the engine.
    @Override
    public PlanningEngineSession createSession(PlanningRequest request, @Nullable Object capturedInput,
                                                PlanningAttemptContext context) {
        return super.createSession(request, capturedInput, context);
    }
}
