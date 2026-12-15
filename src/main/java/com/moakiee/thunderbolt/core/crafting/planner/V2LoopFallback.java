package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.stacks.AEKey;
import appeng.crafting.CraftingPlan;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;

/** Job-local loop recipes. Each alternative is bound to one execution host. */
@FunctionalInterface
public interface V2LoopFallback {
    @FunctionalInterface
    interface Factory {
        V2LoopFallback capture(IGrid grid, PlanningRequest request);
    }

    record Alternative(Map<AEKey, List<IPatternDetails>> recipes, Predicate<CraftingPlan> accepts,
            long availableBytes) {
        public Alternative(Map<AEKey, List<IPatternDetails>> recipes, Predicate<CraftingPlan> accepts) {
            this(recipes, accepts, Long.MAX_VALUE);
        }

        public Alternative {
            var copy = new LinkedHashMap<AEKey, List<IPatternDetails>>();
            recipes.forEach((key, patterns) -> copy.put(key, List.copyOf(patterns)));
            recipes = Map.copyOf(copy);
        }
    }

    List<Alternative> discover(CraftGraph<AEKey> graph, CraftingPlan incomplete);

    default void onMissingPlan(CraftingPlan plan) {}
}
