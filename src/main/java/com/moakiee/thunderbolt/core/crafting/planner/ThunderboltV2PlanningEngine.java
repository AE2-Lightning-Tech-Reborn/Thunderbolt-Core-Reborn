package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.ThunderboltCore;
import net.minecraft.resources.Identifier;

public final class ThunderboltV2PlanningEngine extends ThunderboltPlanningEngine {
    public static final Identifier ID = Identifier.fromNamespaceAndPath(ThunderboltCore.MODID, "v2");
    public static final ThunderboltV2PlanningEngine INSTANCE = new ThunderboltV2PlanningEngine();

    private ThunderboltV2PlanningEngine() {
        super(ID);
    }
}
