# Checking V3 quantity selection through the AE2 adapter

Run the focused JUnit suites from a Thunderbolt checkout with JDK 21.

```bash
base=com.moakiee.thunderbolt.core.crafting
./gradlew test \
  --tests "$base.planner.FastPlannerQuantityTest" \
  --tests "$base.planner.FastPlannerNativeQuantityTest" \
  --tests "$base.planner.NativeSharedInputsTest" \
  --tests "$base.planner.NativeSlotReplayTest" \
  --tests "$base.planner.FastCraftingPlannerExactAndTagGroupTest" \
  --tests "$base.planner.FastPlannerEngineSessionTest" \
  --tests "$base.planner.V3InputRepairTest" \
  --tests "$base.planner.V3BulkMixTest" \
  --tests "$base.algorithm.PlanningAttemptMonitorTest" \
  --tests "$base.algorithm.PlanningCandidateExecutorTest" \
  --tests "$base.algorithm.RegisteredPlanningEngineCancellationContractTest"
```

[CraftingCalculationProbe](../../src/test/java/com/moakiee/thunderbolt/mixin/ae2/crafting/CraftingCalculationProbe.java) calls AE2's `CraftingCalculation.computePlan` and Thunderbolt's `CraftingCalculationMixin.thunderbolt$runEngineCandidate` by reflection. The native calculation runs in a single slice. The candidate receives a test engine with an explicit V2 or V3 session. Both sides use in-memory patterns, keys and simulated network stock. This exercises real quantity selection and AE2 plan conversion without launching Minecraft.

## What determines the amount

[FastPlannerQuantityTest](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/FastPlannerQuantityTest.java) covers these cases. It shares [FastPlannerFixtures](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/FastPlannerFixtures.java) with the [adapter oracle](adapter-oracle.md) and the [exact preview and tag tests](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/FastCraftingPlannerExactAndTagGroupTest.java). Only the quantity suite injects exit signals into the shared planning context.

* For a one-to-one recipe, `craftLessMatchesNativeAmountsAndBytesForLinearOrders` compares both planners against native AE2. The seven request/stock pairs are 1/1, 2/1, 4/1, 8/1, 128/1, 128/0 and 15/11. Assertions cover output, simulation status, bytes, recipe counts, withdrawals and missing raw material. The candidate probe counts are 1, 2, 3, 4, 8, 8 and 5 respectively.
* `craftLessRecoversTheNextByproductBatchOnlyWithV3AndTimeLeft` steps through the probes for an order of eight T with two R in stock. Each R makes four A and three C. Each T requires one A and one C. Four T justify one primary batch, leaving a shortage of one C. Five or six T justify two batches, so both amounts work. After 8 and 4 fail and 2 and 3 succeed, V2 keeps 3. V3 can convert a previously verified plan for 6 in one extra probe. An expired deadline keeps 3.
* `aReplayedGlobalMaximumNeedsOnlyOneConversionAfterTheFullRequest` checks a faster path. When a replayed ordinary plan reaches a proven upper bound, `maximumPartial` can offer it for a second AE2 probe immediately. For 1 to 240 independent co-product pairs, an order of 1,048,576,000 selects 1,046,529 in two probes. The second plan must be executable at exactly that amount. Otherwise the usual descending-bit probes continue. A material bound cannot take this shortcut if the job has extra host recipes, emitters, durability tracking, flexible slots, native replay requirements or closed loops.
* `v3ExactPreviewIsDisplayOnlyDuringPartialSearch` tests a recipe with an oversized secondary output. A full order for seven retains its exact preview. For an order of eight, six is executable and the probe for seven returns only a preview. V3 keeps six and its three actual raw items.
* `craftLessPricesTheSelectedBatchInEitherRecipeOrder` adds a choice between a single-unit recipe and a bulk recipe. For bundle sizes 1,024 and 1,048,576 with either recipe listed first, V3 selects six T using two co-product batches, six bulk batches and six assemblies. The byte count must match a fresh order for six.
* `duplicatePatternReferencesCannotFundAnExtraByproductBatch` lists the same producer 1, 2, 8, 9 or 64 times. Both planners retain one route and report the same one-unit shortage. Repeated references cannot justify extra primary batches.

## Limits and side effects

`FastPlannerEngineSession.finish` considers an extra conversion only for `CRAFT_LESS`. The ordinary V3 session must already have a feasible plan below the request without shortages or private reusable stock. It belongs to the same graph, target and calculation thread. Exact display previews are preserved. The converted plan must produce the remembered quantity, carry no shortage and use no closed-loop pattern. A real selected plan can only be replaced by a larger real plan.

* The stock-policy test exposes zero, one or two of 17 raw items with 50 finished targets already present. Expected outcomes are a simulated order of eight, three crafted items and six crafted items. Both inventories stay unchanged and none of the finished stock is consumed.
* The host tests cover a rejected loop with an ordinary route still available, a closed loop ineligible for promotion and a private seed charged once for the selected job. `FastPlannerEngineSessionTest` checks metadata by plan identity. Only a selected shortage triggers the missing-plan callback. `REPORT_MISSING_ITEMS` retains the original full-order simulation.
* A completed full-order shortage simulation remains available if the budget expires as the first probe returns. Once the smaller-amount search has started, an exit before any successful smaller probe ends the candidate.
* Only a built-in V3 session may recover an earlier success after a later probe hits the monitor's cooperative budget. With eight requested and stock for four, V3 keeps four when the probe for six expires and skips five. V2, CP-SAT and third-party sessions retain the original exit contract. Wrapping a V3 session does not opt the wrapper in. An explicit `DECLINE`, an unrelated exit or an external cancellation cannot authorize recovery.
* An optional work cutoff keeps the selected plan. When a monitor checkpoint fires first, only that monitor's own budget exit during cooperative grace permits the same fallback. The monitor tests include an unrelated exception with identical text and an external cancellation after budget expiry with the thread's interrupt flag cleared. The executor still checks the returned result. Its tests cover interruption, isolation and cleanup separately.

`V3InputRepairTest` and `V3BulkMixTest` work on planner graphs. One case allocates all 189 items across overlapping tag slots and a fixed input to produce nine units. A fresh direct order for nine must replay, and ten must report a shortage. The bulk tests compare bounded mixes with independent enumeration and exercise large intermediate products.

## Native input order

`FastPlannerNativeQuantityTest` compares the chosen quantity with an independent enumeration of initial withdrawals. It then feeds those withdrawals into AE2's `CraftingCpuHelper.extractPatternInputs`. The cases cover different numbers of items per slot, a container returned only by the first slot, and the 32 to 33 copy boundary. `NativeSlotReplayTest` adds cross-pattern dependencies and verifies which plans require a CPU with its own allocation policy.

`NativeSharedInputsTest` covers independent single-slot patterns which compete for one common raw item. An order may reserve alternate inputs for either pattern to run last. The CPU returns unused reserves and the byte cost includes the actual withdrawal. The proof supports two patterns with different common bundle sizes, or more patterns when the bundle size matches. The small inventory checks include both task priorities and all smaller withdrawals. These cases do not establish a general solution for arbitrary overlapping tasks. See the [NeoForge service and CPU matrices](neo-probe/README.md) for the submission and delivery checks.

## Scope

The probe bypasses engine discovery, input capture, default selection and live Mixin application. The separate executor tests use synthetic candidates. These checks do not establish in-game tick latency, live host or CPU acceptance, or actual item delivery. The [quantity oracle](quantity-oracle.md) covers independently bounded graph orders. A feasible cached amount alone does not establish that every larger amount is impossible.
