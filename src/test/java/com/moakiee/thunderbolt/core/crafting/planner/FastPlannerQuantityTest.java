package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.AttemptContext;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakeInput;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakePattern;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.TestKey;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.network;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.service;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.storage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingSimulationRequester;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;
import com.moakiee.thunderbolt.api.crafting.PlanningAttempt;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.core.crafting.algorithm.PlanningCandidateDeclinedException;
import com.moakiee.thunderbolt.core.crafting.loop.ClosedLoopPatternDetails;
import com.moakiee.thunderbolt.core.crafting.loop.ReusableSeedPattern;
import com.moakiee.thunderbolt.core.crafting.pattern.CraftingStockPolicy;
import com.moakiee.thunderbolt.mixin.ae2.crafting.CraftingCalculationProbe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Quantity probes, host retries and final plan selection through the built-in AE2 adapter. */
class FastPlannerQuantityTest {
    @ParameterizedTest
    @ValueSource(longs = {7, 8})
    void v3ExactPreviewIsDisplayOnlyDuringPartialSearch(long requested) throws ReflectiveOperationException {
        record Recipe(AEKey raw, long cost, List<GenericStack> outputs) implements IPatternDetails {
            @Override public AEItemKey getDefinition() { return null; }
            @Override public IInput[] getInputs() {
                return new IInput[]{new FakeInput(1, new GenericStack(raw, cost))};
            }
            @Override public GenericStack[] getOutputs() { return outputs.toArray(GenericStack[]::new); }
        }
        AEKey raw = new TestKey("raw"), target = new TestKey("target"), extra = new TestKey("extra");
        var pair = new Recipe(raw, 1, List.of(new GenericStack(target, 2)));
        var oversized = new Recipe(raw, 2, List.of(new GenericStack(target, 5), new GenericStack(extra, Sat.SAT + 1)));
        var request = new PlanningRequest(null, service(Map.of(target, List.of(pair, oversized)), Set.of()),
                network(raw, 3), target, requested, CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        try (var ignored = PlanningCancellation.bind(context)) {
            var selected = CraftingCalculationProbe.candidate(request,
                    new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3()), context);
            if (requested == 7) {
                // The full request keeps the exact report and starts no smaller probes.
                assertTrue(ExactPlanReports.isPreview(selected));
                assertTrue(selected.simulation());
                assertEquals(7, selected.finalOutput().amount());
                assertEquals(1, context.planningCalls);
            } else {
                // Eight is an ordinary shortage. Four and six execute, seven can only be displayed.
                assertFalse(ExactPlanReports.isPreview(selected));
                assertFalse(selected.simulation());
                assertTrue(selected.missingItems().isEmpty());
                assertEquals(6, selected.finalOutput().amount());
                assertEquals(Map.of(pair, 3L), selected.patternTimes());
                assertEquals(3, selected.usedItems().get(raw));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({",true", "true,true", "false,false"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void selectedEngineOverridesStandaloneDefault(String setting, boolean defaultV3)
            throws ReflectiveOperationException {
        String key = "thunderbolt.experimentalPlannerV3";
        String previous = setting == null ? System.clearProperty(key) : System.setProperty(key, setting);
        try {
            assertEquals(defaultV3, new FastCraftingPlanner.CalculationSession().usesV3());
            ThunderboltPlanningEngine.register();
            checkRegisteredEngine(false);
            checkRegisteredEngine(true);
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    private void checkRegisteredEngine(boolean v3) throws ReflectiveOperationException {
        AEKey raw = new TestKey("raw"), item = new TestKey("item");
        AEKey extra = new TestKey("extra"), target = new TestKey("target");
        var source = jointPattern(raw, item, 4, extra, 3);
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(item, 1)), new FakeInput(1, new GenericStack(extra, 1))});
        var catalog = service(Map.of(item, List.of(source), target, List.of(assemble)), Set.of());
        var id = v3 ? ThunderboltV3PlanningEngine.ID : ThunderboltV2PlanningEngine.ID;
        var engine = CraftingPlanningEngines.get(id);
        assertEquals(v3 ? "thunderbolt:v3" : "thunderbolt:v2", engine.id().toString());
        assertTrue(ThunderboltPlanningEngine.supportsAutoLoop(id));
        for (var strategy : List.of(CalculationStrategy.CRAFT_LESS, CalculationStrategy.REPORT_MISSING_ITEMS)) {
            var request = new PlanningRequest(null, catalog, network(raw, 2), target, 8, strategy, null);
            var context = new AttemptContext();
            try (var bound = PlanningCancellation.bind(context)) {
                var selected = CraftingCalculationProbe.candidate(request,
                        engine.createSession(request, null, context), context);
                if (strategy == CalculationStrategy.REPORT_MISSING_ITEMS) {
                    assertTrue(selected.simulation());
                    assertEquals(8, selected.finalOutput().amount());
                    assertFalse(selected.missingItems().isEmpty());
                } else {
                    assertFalse(selected.simulation());
                    assertEquals(v3 ? 6 : 3, selected.finalOutput().amount());
                    assertEquals(v3 ? 2 : 1, selected.usedItems().get(raw));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"1,1,1", "2,1,2", "4,1,3", "8,1,4", "128,1,8", "128,0,8", "15,11,5"})
    void craftLessMatchesNativeAmountsAndBytesForLinearOrders(long amount, long available, int probes)
            throws ReflectiveOperationException {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var source = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(raw, 1))});
        var catalog = service(Map.of(target, List.of(source)), Set.of());
        var stock = new KeyCounter();
        stock.add(raw, available);
        var request = new PlanningRequest(null, catalog, network(stock), target, amount,
                CalculationStrategy.CRAFT_LESS, null);
        var nativePlan = CraftingCalculationProbe.nativePlan(request, storage(stock));
        for (var session : List.of(FastCraftingPlanner.CalculationSession.v2(),
                FastCraftingPlanner.CalculationSession.v3())) {
            var context = new AttemptContext();
            try (var bound = PlanningCancellation.bind(context)) {
                var plan = CraftingCalculationProbe.candidate(request,
                        new FastPlannerEngineSession(request, session), context);
                assertEquals(probes, context.planningCalls);
                assertEquals(nativePlan.finalOutput(), plan.finalOutput());
                assertEquals(nativePlan.simulation(), plan.simulation());
                assertEquals(nativePlan.bytes(), plan.bytes());
                assertEquals(nativePlan.patternTimes(), plan.patternTimes());
                assertEquals(nativePlan.usedItems().get(raw), plan.usedItems().get(raw));
                assertEquals(nativePlan.missingItems().get(raw), plan.missingItems().get(raw));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicatePatternReferencesCannotFundAnExtraByproductBatch(boolean v3) {
        AEKey raw = new TestKey("raw"), item = new TestKey("item");
        AEKey extra = new TestKey("extra"), target = new TestKey("target");
        var source = jointPattern(raw, item, 2, extra, 1);
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(item, 1)), new FakeInput(1, new GenericStack(extra, 1))});
        for (int copies : new int[]{1, 2, 8, 9, 64}) {
            var catalog = service(Map.of(item, java.util.Collections.nCopies(copies, source),
                    target, List.of(assemble)), Set.of());
            var session = v3 ? FastCraftingPlanner.CalculationSession.v3() : FastCraftingPlanner.CalculationSession.v2();
            var attempt = FastCraftingPlanner.tryAttempt(catalog, network(raw, 2), null, target, 2, false, null, session);
            assertNull(attempt.plan());
            assertEquals(1, attempt.simulationFallback().missingItems().get(extra));
            assertFalse(attempt.simulationFallback().multiplePaths());
            assertEquals(1, session.graph().patternsFor(item).size());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,3", "true,false,6", "true,true,3"})
    void craftLessRecoversTheNextByproductBatchOnlyWithV3AndTimeLeft(
            boolean v3, boolean expired, long expected) {
        AEKey raw = new TestKey("raw"), item = new TestKey("item");
        AEKey extra = new TestKey("extra"), target = new TestKey("target");
        var source = jointPattern(raw, item, 4, extra, 3);
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(item, 1)), new FakeInput(1, new GenericStack(extra, 1))});
        var catalog = service(Map.of(item, List.of(source), target, List.of(assemble)), Set.of());
        var request = new PlanningRequest(null, catalog, network(raw, 2), target, 8,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        var session = v3 ? FastCraftingPlanner.CalculationSession.v3() : FastCraftingPlanner.CalculationSession.v2();
        try (var bound = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, session)) {
            // The standard quantity probes miss 5 and 6. At 4 the last primary batch
            // is not justified, so the assembly lacks one co-product.
            assertNull(engine.attempt(8, false, context).plan());
            assertNull(engine.attempt(4, false, context).plan());
            assertNotNull(engine.attempt(2, false, context).plan());
            var smaller = engine.attempt(3, false, context).plan();
            assertEquals(3L, smaller.finalOutput().amount());
            if (expired) context.deadline = System.nanoTime();
            var selected = engine.finish(smaller, context);
            assertFalse(selected.simulation());
            assertTrue(selected.missingItems().isEmpty());
            assertEquals(expected, selected.finalOutput().amount());
            assertEquals(Map.of(source, expected / 3, assemble, expected), selected.patternTimes());
            assertEquals(expected / 3, selected.usedItems().get(raw));
            assertEquals(expected > 3 ? 5 : 4, context.planningCalls);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4, 16, 128, 240})
    void aReplayedGlobalMaximumNeedsOnlyOneConversionAfterTheFullRequest(int width)
            throws ReflectiveOperationException {
        AEKey target = new TestKey("T");
        var catalog = new HashMap<AEKey, List<IPatternDetails>>();
        var slots = new ArrayList<IPatternDetails.IInput>();
        var stock = new KeyCounter();
        for (int i = 0; i < width; i++) {
            AEKey a = new TestKey("A" + i), c = new TestKey("C" + i), r = new TestKey("R" + i);
            stock.add(r, 1_024_000);
            catalog.put(a, List.of(jointPattern(r, a, 1_024, c, 1_023)));
            slots.add(new FakeInput(1, new GenericStack(a, 1)));
            slots.add(new FakeInput(1, new GenericStack(c, 1)));
        }
        var assemble = new FakePattern(target, slots.toArray(IPatternDetails.IInput[]::new));
        catalog.put(target, List.of(assemble));
        var request = new PlanningRequest(null, service(catalog, Set.of()), network(stock), target,
                1_048_576_000L, CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        try (var bound = PlanningCancellation.bind(context)) {
            var selected = CraftingCalculationProbe.candidate(request,
                    new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3()), context);
            assertEquals(2, context.planningCalls);
            assertFalse(selected.simulation());
            assertTrue(selected.missingItems().isEmpty());
            assertEquals(1_023L * 1_023, selected.finalOutput().amount());
            assertEquals(width + 1, selected.patternTimes().size());
            for (var raw : stock) assertEquals(1_023, selected.usedItems().get(raw.getKey()));
        }
    }

    @Test
    void anOrdinaryMaximumCannotExcludeAnExtraHostRoute() throws ReflectiveOperationException {
        AEKey raw = new TestKey("raw"), target = new TestKey("target"), seed = new TestKey("seed");
        AEKey hostRaw = new TestKey("host_raw");
        var stock = new KeyCounter();
        stock.add(raw, 2);
        // The ordinary route supplies at most six. One extra host firing raises that to seven.
        stock.add(hostRaw, 1);
        var request = splitOrder(target, raw, stock, 2, CalculationStrategy.CRAFT_LESS, false);
        var loop = new TestLoop(target, seed, hostRaw);
        var context = new AttemptContext();
        var solver = FastCraftingPlanner.CalculationSession.v3();
        V2LoopFallback host = (graph, incomplete) -> List.of(new V2LoopFallback.Alternative(
                Map.of(target, List.of(loop)), plan -> plan.patternTimes().containsKey(loop)));
        try (var ignored = PlanningCancellation.bind(context)) {
            var session = new FastPlannerEngineSession(request, solver, host);
            var selected = CraftingCalculationProbe.candidate(request, session, context);
            assertEquals(0, FastCraftingPlanner.maximumPartial(session));
            assertFalse(selected.simulation());
            assertEquals(7, selected.finalOutput().amount());
            assertEquals(1, selected.usedItems().get(hostRaw));
            assertEquals(2, selected.usedItems().get(raw));
        }
    }

    @ParameterizedTest
    @CsvSource({"1024,false", "1024,true", "1048576,false", "1048576,true"})
    void craftLessPricesTheSelectedBatchInEitherRecipeOrder(long bundle, boolean bulkFirst)
            throws ReflectiveOperationException {
        AEKey raw = new TestKey("raw"), item = new TestKey("item");
        AEKey extra = new TestKey("extra"), target = new TestKey("target");
        AEKey unit = new TestKey("unit"), scarce = new TestKey("scarce"), bulk = new TestKey("bulk");
        var source = jointPattern(raw, item, 4, extra, 3);
        var expensive = new FakePattern(unit, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(scarce, 1_000))});
        var efficient = new IPatternDetails() {
            @Override public AEItemKey getDefinition() { return null; }
            @Override public IInput[] getInputs() {
                return new IInput[] {new FakeInput(1, new GenericStack(bulk, 1))};
            }
            @Override public GenericStack[] getOutputs() { return new GenericStack[] { new GenericStack(unit, bundle) }; }
        };
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(item, 1)), new FakeInput(1, new GenericStack(extra, 1)),
                new FakeInput(1, new GenericStack(unit, bundle))});
        var catalog = service(Map.of(item, List.of(source), target, List.of(assemble),
                unit, bulkFirst ? List.of(efficient, expensive) : List.of(expensive, efficient)), Set.of());
        var stock = new KeyCounter();
        stock.add(raw, 2);
        stock.add(scarce, 6_000 * bundle);
        stock.add(bulk, 6);
        var request = new PlanningRequest(null, catalog, network(stock), target, 8,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        try (var bound = PlanningCancellation.bind(context)) {
            var selected = CraftingCalculationProbe.candidate(request,
                    new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3()), context);
            assertFalse(selected.simulation());
            assertTrue(selected.missingItems().isEmpty());
            assertEquals(6, selected.finalOutput().amount());
            assertEquals(Map.of(source, 2L, efficient, 6L, assemble, 6L), selected.patternTimes());
            assertEquals(6, selected.usedItems().get(bulk));
            assertEquals(0, selected.usedItems().get(scarce));
            var direct = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 6, false,
                    null, FastCraftingPlanner.CalculationSession.v3()).plan();
            assertNotNull(direct);
            assertEquals(direct.bytes(), selected.bytes());
        }
    }

    @ParameterizedTest
    @CsvSource({"0,8,true", "1,3,false", "2,6,false"})
    void v3FinishRespectsReservedStockAndLeavesBothInventoriesUntouched(
            long visible, long amount, boolean simulation) throws ReflectiveOperationException {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var stock = new KeyCounter();
        stock.add(raw, 17);
        stock.add(target, 50);
        var request = splitOrder(target, raw, stock, visible, CalculationStrategy.CRAFT_LESS, false);
        var context = new AttemptContext();
        try (var ignored = PlanningCancellation.bind(context)) {
            var selected = CraftingCalculationProbe.candidate(request,
                    new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3()), context);
            assertEquals(amount, selected.finalOutput().amount());
            assertEquals(simulation, selected.simulation());
            assertEquals(visible, selected.usedItems().get(raw));
            assertEquals(0, selected.usedItems().get(target));
            assertEquals(17, stock.get(raw));
            assertEquals(50, stock.get(target));
            assertEquals(17, request.networkInventory().extract(raw, Long.MAX_VALUE, Actionable.SIMULATE));
            assertEquals(50, request.networkInventory().extract(target, Long.MAX_VALUE, Actionable.SIMULATE));
        }
    }

    @Test
    void v3RetriesUseOnePrivateSeedAndNeverSpendTheMissingProbe() {
        AEKey seed = new TestKey("seed"), raw = new TestKey("raw"), target = new TestKey("target");
        var recipe = new TestLoop(target, seed, raw);
        var request = new PlanningRequest(null, service(Map.of(), Set.of()), network(raw, 7), target, 16,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        var graphSession = FastCraftingPlanner.CalculationSession.v3();
        V2LoopFallback fallback = (graph, incomplete) -> List.of(new V2LoopFallback.Alternative(
                Map.of(target, List.of(recipe)), candidate -> candidate.patternTimes().containsKey(recipe)));
        try (var bound = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, graphSession, fallback)) {
            for (long n : new long[]{16, 8, 4, 6, 7}) {
                var result = engine.attempt(n, false, context);
                assertEquals(PlanningAttempt.Status.HANDLED, result.status());
                if (n > 7) {
                    assertNull(result.plan());
                    continue;
                }
                var plan = result.plan();
                assertFalse(plan.simulation());
                assertEquals(Map.of(recipe, n), plan.patternTimes());
                assertEquals(n, plan.usedItems().get(raw));
                assertEquals(0, plan.usedItems().get(seed));
                assertTrue(PlanningMetadataStore.take(plan).isEmpty());
                if (n == 7) {
                    engine.finish(plan, context);
                    var metadata = PlanningMetadataStore.take(plan);
                    assertEquals(1, metadata.size());
                    var entry = metadata.entrySet().iterator().next();
                    assertEquals(1L, entry.getValue());
                    assertEquals(seed, entry.getKey().actualKey());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void craftLessRetainsTheOrdinaryRouteWhenAHostRejectsItsLoop(boolean v3) {
        AEKey raw = new TestKey("raw"), seed = new TestKey("seed"), target = new TestKey("target");
        var ordinary = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(raw, 2))});
        var loop = new TestLoop(target, seed, raw);
        var request = new PlanningRequest(null, service(Map.of(target, List.of(ordinary)), Set.of()),
                network(raw, 14), target, 16, CalculationStrategy.CRAFT_LESS, null);
        V2LoopFallback fallback = (graph, incomplete) -> List.of(new V2LoopFallback.Alternative(
                Map.of(target, List.of(loop)), candidate -> false));
        var context = new AttemptContext();
        var session = v3 ? FastCraftingPlanner.CalculationSession.v3() : FastCraftingPlanner.CalculationSession.v2();
        try (var bound = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, session, fallback)) {
            for (long amount : new long[]{16, 8, 4, 6, 7, 8}) {
                var attempt = engine.attempt(amount, false, context);
                assertEquals(PlanningAttempt.Status.HANDLED, attempt.status());
                if (amount > 7) {
                    assertNull(attempt.plan());
                    continue;
                }
                var plan = attempt.plan();
                assertNotNull(plan);
                assertFalse(plan.simulation());
                assertEquals(Map.of(ordinary, amount), plan.patternTimes());
                assertEquals(2 * amount, plan.usedItems().get(raw));
                assertTrue(plan.missingItems().isEmpty());
                plan.usedItems().clear();
            }
            var selected = engine.attempt(7, false, context).plan();
            assertEquals(14, selected.usedItems().get(raw));
            assertEquals(selected, engine.finish(selected, context));
            assertTrue(PlanningMetadataStore.take(selected).isEmpty());
        }
    }

    @Test
    void v3FinishNeverPromotesAnUnacceptedClosedLoop() {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var stock = new KeyCounter();
        stock.add(raw, 2);
        var request = splitOrder(target, raw, stock, 2, CalculationStrategy.CRAFT_LESS, true);
        var context = new AttemptContext();
        var session = FastCraftingPlanner.CalculationSession.v3();
        try (var ignored = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, session)) {
            assertNull(engine.attempt(8, false, context).plan());
            var smaller = engine.attempt(3, false, context).plan();
            assertNotNull(smaller);
            assertEquals(6, session.certifiedAmountBelow(8));
            assertEquals(0, FastCraftingPlanner.maximumPartial(engine));
            assertSame(smaller, engine.finish(smaller, context));
            assertTrue(PlanningMetadataStore.take(smaller).isEmpty());
        }
    }

    @Test
    void v3FinishOnlyReportsTheSelectedShortage() {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var stock = new KeyCounter();
        stock.add(raw, 2);
        for (var strategy : List.of(CalculationStrategy.CRAFT_LESS, CalculationStrategy.REPORT_MISSING_ITEMS)) {
            var request = splitOrder(target, raw, stock, 2, strategy, false);
            var context = new AttemptContext();
            var session = FastCraftingPlanner.CalculationSession.v3();
            var observed = new ArrayList<CraftingPlan>();
            V2LoopFallback fallback = new V2LoopFallback() {
                @Override public List<Alternative> discover(CraftGraph<AEKey> graph, CraftingPlan missing) {
                    return List.of();
                }
                @Override public void onMissingPlan(CraftingPlan missing) { observed.add(missing); }
            };
            try (var ignored = PlanningCancellation.bind(context);
                    var engine = new FastPlannerEngineSession(request, session, fallback)) {
                var full = engine.attempt(8, false, context).simulationFallback();
                assertNotNull(full);
                assertTrue(observed.isEmpty());
                var selected = engine.finish(full, context);
                if (strategy == CalculationStrategy.CRAFT_LESS) {
                    assertFalse(selected.simulation());
                    assertEquals(6, selected.finalOutput().amount());
                    assertTrue(observed.isEmpty());
                } else {
                    assertSame(full, selected);
                    assertEquals(List.of(full), observed);
                    assertEquals(1, context.planningCalls);
                }
            }
        }
    }

    @Test
    void v3ExitInsidePlanningDeclinesWithoutAStaleSimulation() {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var recipe = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(raw, 1))});
        var request = new PlanningRequest(null, service(Map.of(target, List.of(recipe)), Set.of()),
                network(raw, 5), target, 6, CalculationStrategy.REPORT_MISSING_ITEMS, null);
        var context = new StoppingContext();
        context.finishStop = FinishStop.CANCEL;
        try (var bound = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3())) {
            assertEquals(PlanningAttempt.DECLINE, engine.attempt(6, false, context));
            assertTrue(context.planning);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,2", "false,3", "true,2", "true,3"})
    void onlyV3RetainsAnEarlierSuccessAcrossAProbeBudgetExit(boolean v3, int stopAt)
            throws ReflectiveOperationException {
        var request = linearShortage();
        var context = new StoppingContext();
        context.stopAt = stopAt;
        context.finishStop = FinishStop.DEADLINE;
        var solver = v3 ? FastCraftingPlanner.CalculationSession.v3() : FastCraftingPlanner.CalculationSession.v2();
        var session = new FastPlannerEngineSession(request, solver);
        try (var bound = PlanningCancellation.bind(context)) {
            assertEquals(v3, FastCraftingPlanner.canRetainPartial(session));
            if (v3 && stopAt == 3) {
                var result = CraftingCalculationProbe.candidate(request, session, context);
                assertFalse(result.simulation());
                assertEquals(4, result.finalOutput().amount());
                assertTrue(result.missingItems().isEmpty());
            } else {
                var failure = assertThrows(InvocationTargetException.class,
                        () -> CraftingCalculationProbe.candidate(request, session, context));
                if (v3) assertSame(context.pendingExit, failure.getCause());
                else assertTrue(failure.getCause() instanceof PlanningCandidateDeclinedException);
            }
            assertEquals(stopAt, context.planningCalls);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fuzzyPlanKeepsItsExecutionRestrictionAcrossALaterTimeout(boolean restricted)
            throws ReflectiveOperationException {
        AEKey a = new TestKey("a"), b = new TestKey("b"), target = new TestKey("target");
        var flexible = new FakeInput(1, new GenericStack(a, 1), new GenericStack(b, 1));
        var strict = new FakeInput(1, new GenericStack(a, 1));
        var source = new FakePattern(target, restricted
                ? new IPatternDetails.IInput[] {flexible, strict}
                : new IPatternDetails.IInput[] {flexible});
        var stock = new KeyCounter();
        stock.add(a, 5);
        if (restricted) stock.add(b, 5);
        var request = new PlanningRequest(null, service(Map.of(target, List.of(source)), Set.of()),
                network(stock), target, 8, CalculationStrategy.CRAFT_LESS, null);
        var context = new StoppingContext();
        context.stopAt = 3;
        context.finishStop = FinishStop.DEADLINE;
        try (var bound = PlanningCancellation.bind(context)) {
            var session = new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3());
            var selected = CraftingCalculationProbe.candidate(request, session, context);
            assertFalse(selected.simulation());
            assertEquals(4, selected.finalOutput().amount());
            assertEquals(3, context.planningCalls);
            assertEquals(restricted, PlanningMetadataStore.blocksNative(selected));
            assertEquals(restricted, PlanningMetadataStore.blocksNative(selected));
            var copy = new CraftingPlan(selected.finalOutput(), selected.bytes(), false, selected.multiplePaths(),
                    selected.usedItems(), selected.emittedItems(), selected.missingItems(), selected.patternTimes());
            assertEquals(selected, copy);
            assertFalse(PlanningMetadataStore.blocksNative(copy));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overlappingSlotsKeepLegacyBytesWhileV3ChargesOneNodePerSlot(boolean strict) {
        AEKey a = new TestKey("a"), b = new TestKey("b"), target = new TestKey("target");
        var flexible = new FakeInput(1, new GenericStack(a, 1), new GenericStack(b, 1));
        var second = strict ? new FakeInput(1, new GenericStack(a, 1)) : flexible;
        var source = new FakePattern(target, new IPatternDetails.IInput[] {flexible, second});
        var service = service(Map.of(target, List.of(source)), Set.of());
        for (boolean split : new boolean[] {false, true}) {
            var stock = new KeyCounter();
            stock.add(a, split ? 4 : 8);
            if (split) stock.add(b, 4);
            assertTrue(CpSatIntegerLinearSolver.initializeFromTestClasspath());
            for (var solver : List.of(FastCraftingPlanner.CalculationSession.v2(),
                    FastCraftingPlanner.CalculationSession.cpSat(), FastCraftingPlanner.CalculationSession.v3())) {
                var plan = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 4, false, null, solver).plan();
                assertNotNull(plan);
                int legacyNodes = split && !strict ? 1 : 2;
                assertEquals((solver.usesV3() ? 3 : legacyNodes) * 8 + 4 * 3 + 4, plan.bytes());
                assertEquals(split ? 4 : 8, plan.usedItems().get(a));
                assertEquals(split ? 4 : 0, plan.usedItems().get(b));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,1", "true,1", "true,2", "true,3"})
    void aCompletedFirstFallbackOrV3SuccessSurvivesAnExpiredDeadline(boolean v3, int completed)
            throws ReflectiveOperationException {
        var request = linearShortage();
        // The router observes the deadline after an amount returns. Keep the solver's
        // internal timing calls independent of that transition.
        var computation = new AttemptContext();
        var context = new StoppingContext() {
            @Override public long deadlineNanos() {
                if (computation.planningCalls == completed && pendingExit == null) {
                    finishStop = FinishStop.DEADLINE;
                    pendingExit = new PlanningExitException("stop");
                    deadline = System.nanoTime();
                }
                return deadline;
            }
        };
        var solver = v3 ? FastCraftingPlanner.CalculationSession.v3() : FastCraftingPlanner.CalculationSession.v2();
        try (var bound = PlanningCancellation.bind(computation)) {
            var plan = CraftingCalculationProbe.candidate(request, new FastPlannerEngineSession(request, solver), context);
            assertEquals(completed, computation.planningCalls);
            assertEquals(completed == 1, plan.simulation());
            assertEquals(completed == 1 ? 8 : 4, plan.finalOutput().amount());
            assertEquals(completed == 1 ? 1 : 0, plan.missingItems().size());
        }
    }

    @Test
    void cpSatRetainsTheOriginalExitContract() {
        var solver = FastCraftingPlanner.CalculationSession.cpSat();
        var context = new StoppingContext();
        context.finishStop = FinishStop.DEADLINE;
        context.pendingExit = new PlanningExitException("stop");
        try (var session = new FastPlannerEngineSession(linearShortage(), solver)) {
            assertFalse(FastCraftingPlanner.canRetainPartial(session));
            assertSame(PlanningAttempt.DECLINE, session.attempt(4, false, context));
        }
    }

    @ParameterizedTest
    @EnumSource(value = FinishStop.class, names = {"CANCEL", "UNRELATED_LATE_EXIT"})
    void v3NeverResumesAfterCancellationOrAnUnrelatedExit(FinishStop stop) {
        var request = linearShortage();
        var context = new StoppingContext();
        context.stopAt = 3;
        context.finishStop = stop;
        var session = new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3());
        try (var bound = PlanningCancellation.bind(context)) {
            var failure = assertThrows(InvocationTargetException.class,
                    () -> CraftingCalculationProbe.candidate(request, session, context));
            assertTrue(failure.getCause() instanceof PlanningCandidateDeclinedException);
            assertEquals(3, context.planningCalls);
        }
    }

    private enum WalkStop { MID_PROBE, AFTER_MISS, EMPTY_MISS, FIRST_FALLBACK, DECLINE, OTHER_EXIT, LATE_CANCEL }

    @ParameterizedTest
    @EnumSource(WalkStop.class)
    void externalSessionKeepsTheOriginalBudgetAndExitContract(WalkStop stop) throws ReflectiveOperationException {
        var request = linearShortage();
        var context = new StoppingContext();
        var delegate = new FastPlannerEngineSession(request, new FastCraftingPlanner.CalculationSession());
        var session = new PlanningEngineSession() {
            final List<Long> amounts = new ArrayList<>();
            CraftingPlan fallback;
            int finishes, closes;

            @Override public PlanningAttempt attempt(long amount, boolean simulate, PlanningAttemptContext ctx) {
                amounts.add(amount);
                assertFalse(simulate);
                ctx.checkpoint();
                var attempt = delegate.attempt(amount, false, ctx);
                if (amount == 8) fallback = attempt.simulationFallback();
                if (amount == 6 || stop == WalkStop.FIRST_FALLBACK) {
                    context.deadline = System.nanoTime();
                    context.finishStop = stop == WalkStop.LATE_CANCEL ? FinishStop.CANCEL : FinishStop.DEADLINE;
                    context.pendingExit = new PlanningExitException("stop");
                    if (stop == WalkStop.MID_PROBE || stop == WalkStop.LATE_CANCEL) ctx.checkpoint();
                    if (stop == WalkStop.DECLINE) return PlanningAttempt.DECLINE;
                    if (stop == WalkStop.OTHER_EXIT) throw new PlanningExitException("stop");
                    if (stop == WalkStop.EMPTY_MISS) return PlanningAttempt.infeasible(null);
                }
                return attempt;
            }

            @Override public ICraftingPlan finish(ICraftingPlan plan, PlanningAttemptContext ctx) {
                finishes++;
                return delegate.finish(plan, ctx);
            }

            @Override public void close() {
                closes++;
                delegate.close();
            }
        };
        try (var ignored = PlanningCancellation.bind(context)) {
            assertFalse(FastCraftingPlanner.canRetainPartial(session));
            if (stop == WalkStop.FIRST_FALLBACK) {
                var selected = CraftingCalculationProbe.candidate(request, session, context);
                assertSame(session.fallback, selected);
                assertTrue(selected.simulation());
                assertEquals(8, selected.finalOutput().amount());
                assertEquals(1, session.finishes);
                assertEquals(List.of(8L), session.amounts);
            } else {
                var failure = assertThrows(InvocationTargetException.class,
                        () -> CraftingCalculationProbe.candidate(request, session, context));
                if (stop == WalkStop.DECLINE || stop == WalkStop.EMPTY_MISS) {
                    assertTrue(failure.getCause() instanceof PlanningCandidateDeclinedException);
                } else {
                    assertTrue(failure.getCause() instanceof PlanningExitException);
                }
                assertEquals(0, session.finishes);
                assertEquals(stop == WalkStop.AFTER_MISS ? List.of(8L, 4L, 6L, 5L) : List.of(8L, 4L, 6L),
                        session.amounts);
            }
            assertEquals(1, session.closes);
        }
    }

    private static PlanningRequest linearShortage() {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var source = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(raw, 1))});
        return new PlanningRequest(null, service(Map.of(target, List.of(source)), Set.of()),
                network(raw, 4), target, 8, CalculationStrategy.CRAFT_LESS, null);
    }

    private enum FinishStop { LOCAL_LIMIT, DEADLINE, UNRELATED_LATE_EXIT, CANCEL }

    @ParameterizedTest
    @EnumSource(FinishStop.class)
    void v3OptionalFinishKeepsTheSelectedPlanOnTimeoutAndPropagatesCancellation(FinishStop stop) {
        AEKey raw = new TestKey("raw"), target = new TestKey("target");
        var stock = new KeyCounter();
        stock.add(raw, 2);
        var request = splitOrder(target, raw, stock, 2, CalculationStrategy.CRAFT_LESS, false);
        var context = new StoppingContext();
        try (var ignored = PlanningCancellation.bind(context);
                var engine = new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3())) {
            assertNull(engine.attempt(8, false, context).plan());
            var smaller = engine.attempt(3, false, context).plan();
            assertNotNull(smaller);
            switch (stop) {
                case LOCAL_LIMIT -> {
                    try (var limit = PlanningCancellation.limitOptionalWork(0)) {
                        assertSame(smaller, engine.finish(smaller, context));
                    }
                }
                case DEADLINE -> {
                    context.finishStop = stop;
                    assertSame(smaller, engine.finish(smaller, context));
                    assertEquals(3, context.planningCalls);
                }
                case UNRELATED_LATE_EXIT, CANCEL -> {
                    context.finishStop = stop;
                    var exit = assertThrows(PlanningExitException.class, () -> engine.finish(smaller, context));
                    assertSame(context.pendingExit, exit);
                }
            }
            assertEquals(3, smaller.finalOutput().amount());
            assertEquals(1, smaller.usedItems().get(raw));
        }
    }

    private static class StoppingContext extends AttemptContext implements PlanningCancellation.CooperativeBudget {
        int stopAt;
        FinishStop finishStop;
        PlanningExitException pendingExit;

        @Override public boolean canReturnAfter(PlanningExitException exit) {
            return finishStop == FinishStop.DEADLINE && exit == pendingExit;
        }

        @Override public void report(PlanningDiagnosticSnapshot snapshot) {
            super.report(snapshot);
            if (planning && planningCalls >= stopAt && finishStop != null) {
                if (finishStop != FinishStop.CANCEL) deadline = System.nanoTime();
                pendingExit = new PlanningExitException("stop");
            }
        }

        @Override public void checkpoint() {
            if (pendingExit != null) throw pendingExit;
        }
    }

    private record LimitedStock(AEKey raw, long visible)
            implements ICraftingSimulationRequester, CraftingStockPolicy {
        @Override public IActionSource getActionSource() { return null; }
        @Override public long usablePreexistingStock(AEKey key, long snapshotAmount) {
            return raw.equals(key) ? Math.min(snapshotAmount, visible) : snapshotAmount;
        }
    }

    private static PlanningRequest splitOrder(AEKey target, AEKey raw, KeyCounter stock, long visible,
            CalculationStrategy strategy, boolean closed) {
        AEKey item = new TestKey("item"), extra = new TestKey("extra");
        var source = jointPattern(raw, item, 4, extra, 3);
        IPatternDetails producer = !closed ? source : new ClosedLoopPatternDetails() {
            @Override public AEItemKey getDefinition() { return source.getDefinition(); }
            @Override public IInput[] getInputs() { return source.getInputs(); }
            @Override public GenericStack[] getOutputs() { return source.getOutputs(); }
        };
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(item, 1)), new FakeInput(1, new GenericStack(extra, 1))});
        var catalog = service(Map.of(item, List.of(producer), target, List.of(assemble)), Set.of());
        return new PlanningRequest(null, catalog, network(stock), target, 8, strategy, new LimitedStock(raw, visible));
    }

    private static IPatternDetails jointPattern(AEKey raw, AEKey item, long count, AEKey extra, long side) {
        return new IPatternDetails() {
            @Override public AEItemKey getDefinition() { return null; }
            @Override public IInput[] getInputs() {
                return new IInput[] {new FakeInput(1, new GenericStack(raw, 1))};
            }
            @Override public GenericStack[] getOutputs() {
                return new GenericStack[] { new GenericStack(item, count), new GenericStack(extra, side) };
            }
        };
    }

    private record TestLoop(AEKey target, AEKey seed, AEKey raw) implements ClosedLoopPatternDetails, ReusableSeedPattern {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() {
            return new IInput[] {new FakeInput(seed, 1, new GenericStack(seed, 1)),
                    new FakeInput(1, new GenericStack(raw, 1))};
        }
        @Override public GenericStack[] getOutputs() { return new GenericStack[] { new GenericStack(target, 1) }; }
        @Override public Object reusableSeedStorageScope() { return "host"; }
        @Override public java.util.UUID reusableSeedGroupId() { return new java.util.UUID(0, 1); }
        @Override public Set<AEKey> reusableSeedCycleKeys() { return Set.of(seed); }
        @Override public boolean hasSingleSeedInputPerMember() { return true; }
        @Override public Map<AEKey, Long> totalReusableSeedRequirements() { return Map.of(seed, 1L); }
        @Override public Map<AEKey, Long> availableReusableSeedSnapshot() { return Map.of(seed, 1L); }
    }
}
