package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.ThunderboltCore;
import net.minecraft.resources.ResourceLocation;

public final class ThunderboltV2PlanningEngine extends ThunderboltPlanningEngine {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(ThunderboltCore.MODID, "v2");
    public static final ThunderboltV2PlanningEngine INSTANCE = new ThunderboltV2PlanningEngine();

    private ThunderboltV2PlanningEngine() {
        super(ID);
    }
}
