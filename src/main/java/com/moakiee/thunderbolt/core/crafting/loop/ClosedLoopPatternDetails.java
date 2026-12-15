package com.moakiee.thunderbolt.core.crafting.loop;

import appeng.api.crafting.IPatternDetails;
import java.util.List;

/** Marker for a contracted closed-loop pattern exposed to the crafting planner. */
public interface ClosedLoopPatternDetails extends IPatternDetails {
    /** Raw member routes cannot bootstrap their own loop in a contracted shortage report. */
    default List<IPatternDetails> memberPatterns() {
        return List.of();
    }
}
