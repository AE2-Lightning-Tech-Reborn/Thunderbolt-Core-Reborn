package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.ThunderboltCore;
import net.minecraft.resources.ResourceLocation;

public final class ThunderboltV3PlanningEngine extends ThunderboltPlanningEngine {
    public static final ResourceLocation ID = new ResourceLocation(ThunderboltCore.MODID, "v3");
    public static final ThunderboltV3PlanningEngine INSTANCE = new ThunderboltV3PlanningEngine();

    private ThunderboltV3PlanningEngine() {
        super(ID);
    }
}
