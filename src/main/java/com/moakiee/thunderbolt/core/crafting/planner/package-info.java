/**
 * Thunderbolt's production fast-planning pipeline.
 *
 * <p>{@link com.moakiee.thunderbolt.core.crafting.planner.FastCraftingPlanner} adapts AE2 snapshots,
 * overload matching and closed-loop reusable stock into the generic graph solved by
 * {@link com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3} by default.
 *
 * <p>The planner owns the search session, prepared graph and rollback state. The {@code flow}
 * package solves material balances under a shared work budget. The {@code feedback} package checks
 * cycle startup stock and whether the resulting firing counts can execute safely. These packages
 * are internal to the core and share no compatibility contract with {@code com.moakiee.thunderbolt.api}.
 */
package com.moakiee.thunderbolt.core.crafting.planner;
