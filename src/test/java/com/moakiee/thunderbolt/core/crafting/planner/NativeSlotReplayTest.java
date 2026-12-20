package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakeInput;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakePattern;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.TestKey;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.network;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.service;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import net.minecraft.world.level.Level;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;
import com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle;
import com.moakiee.thunderbolt.core.crafting.batch.ParallelBatchCpuHelper;
import com.moakiee.thunderbolt.mixin.ae2.crafting.CraftingCalculationProbe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class NativeSlotReplayTest {
    private final AEKey plain = new TestKey("plain");
    private final AEKey filled = new TestKey("filled");
    private final AEKey empty = new TestKey("empty");
    private final AEKey mid = new TestKey("mid");
    private final AEKey target = new TestKey("target");
    private final FakePattern pack = new FakePattern(target, new IPatternDetails.IInput[] {
            new FakeInput(1, new GenericStack(mid, 1)), new FakeInput(1, new GenericStack(empty, 1))});

    private FakePattern stage(long bundle, boolean filledFirst, boolean secondFlexible, AEKey plainReturn) {
        return stage(bundle, filledFirst, secondFlexible, plainReturn, 1);
    }

    private FakePattern stage(long bundle, boolean filledFirst, boolean secondFlexible, AEKey plainReturn, long units) {
        var p = new GenericStack(plain, 1);
        var f = new GenericStack(filled, bundle);
        var first = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return filledFirst ? new GenericStack[] {f, p} : new GenericStack[] {p, f};
            }
            @Override public long getMultiplier() { return units; }
            @Override public boolean isValid(AEKey key, Level level) {
                return plain.equals(key) || filled.equals(key);
            }
            @Override public AEKey getRemainingKey(AEKey key) { return filled.equals(key) ? empty : plainReturn; }
        };
        var second = secondFlexible ? new FakeInput(1, p, f) : new FakeInput(1, p);
        return new FakePattern(mid, new IPatternDetails.IInput[] {first, second});
    }

    private KeyCounter stock(long copies, long bundle) {
        var stock = new KeyCounter();
        stock.add(plain, copies);
        stock.add(filled, copies * bundle);
        return stock;
    }

    @ParameterizedTest
    @CsvSource({"1,false,false", "1,false,true", "1,true,false", "1,true,true",
            "3,false,false", "3,false,true", "3,true,false", "3,true,true"})
    void v3VerifiesOriginalPatternsAgainstNativeAndBatchExtraction(
            long bundle, boolean filledFirst, boolean secondFlexible) {
        var stage = stage(bundle, filledFirst, secondFlexible, null);
        var service = service(Map.of(mid, List.of(stage), target, List.of(pack)), Set.of());
        var stock = stock(1, bundle);
        var v2 = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v2()).plan();
        assertNotNull(v2);
        assertFalse(v2.simulation());
        assertEquals(Map.of(stage, 1L, pack, 1L), v2.patternTimes());
        assertEquals(1, v2.usedItems().get(plain));
        assertEquals(bundle, v2.usedItems().get(filled));

        var nativeStock = new ListCraftingInventory(key -> {});
        var bulkStock = new ListCraftingInventory(key -> {});
        nativeStock.list.addAll(v2.usedItems());
        bulkStock.list.addAll(v2.usedItems());
        var outputs = new KeyCounter();
        var returned = new KeyCounter();
        var inputs = CraftingCpuHelper.extractPatternInputs(stage, nativeStock, null, outputs, returned);
        var bulk = ParallelBatchCpuHelper.bulkExtract(stage, bulkStock, 1, true, Map.of(), null);
        if (filledFirst || secondFlexible) {
            assertNotNull(inputs);
            assertNotNull(bulk);
            var job = new Job();
            ParallelBatchCpuHelper.registerExpectedOutputs(job, stage, bulk, bulk.actualCopies);
            assertEquals(filledFirst ? bundle : 0, inputs[0].get(filled));
            assertEquals(inputs[0].get(filled), bulk.scaledInputs[0].get(filled));
            assertEquals(filledFirst ? 1 : 0, returned.get(empty));
            assertEquals(returned.get(empty), job.containers);
            nativeStock.list.addAll(outputs);
            nativeStock.list.addAll(returned);
            bulkStock.list.addAll(job.waitingFor().list);
            assertEquals(filledFirst, CraftingCpuHelper.extractPatternInputs(pack, nativeStock, null,
                    new KeyCounter(), new KeyCounter()) != null);
            assertEquals(filledFirst, ParallelBatchCpuHelper.bulkExtract(pack, bulkStock, 1,
                    true, Map.of(), null) != null);
        } else {
            assertNull(inputs);
            assertNull(bulk);
            for (var untouched : List.of(nativeStock, bulkStock)) {
                assertEquals(1, untouched.list.get(plain));
                assertEquals(bundle, untouched.list.get(filled));
            }
        }

        for (boolean simulate : new boolean[] {false, true}) {
            var v3 = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, simulate,
                    null, FastCraftingPlanner.CalculationSession.v3());
            // Same-unit flexible + strict is recoverable by an allocation-aware CPU.
            boolean hostCanReserve = bundle == 1 && !secondFlexible;
            assertEquals(filledFirst || hostCanReserve, v3.handled());
            if (filledFirst || hostCanReserve) {
                assertNotNull(v3.plan());
                assertFalse(v3.plan().simulation());
                assertEquals(v2.patternTimes(), v3.plan().patternTimes());
                // V2 discounts both memberships when the two flexible slots overlap.
                assertEquals(v2.bytes() + (secondFlexible ? 16 : 8), v3.plan().bytes());
                assertEquals(1, v3.plan().usedItems().get(plain));
                assertEquals(bundle, v3.plan().usedItems().get(filled));
            } else {
                assertNull(v3.plan());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void usesSpareStockOnlyWhenItPreservesEveryReturnAndTheRequesterAllowsIt(int bundle) {
        var stage = stage(bundle, false, true, null);
        var service = service(Map.of(mid, List.of(stage), target, List.of(pack)), Set.of());
        var stock = stock(1, bundle);
        stock.add(filled, bundle);
        var v3 = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(v3);
        assertFalse(v3.simulation());
        assertEquals(Map.of(stage, 1L, pack, 1L), v3.patternTimes());
        assertEquals(0, v3.usedItems().get(plain));
        assertEquals(2L * bundle, v3.usedItems().get(filled));
        assertEquals(0, v3.usedItems().get(empty));
        assertEquals(1, stock.get(plain));
        assertEquals(2L * bundle, stock.get(filled));
        var onlyFilled = FastCraftingPlanner.tryAttempt(service, network(filled, 2L * bundle), null, target, 1,
                false, null, FastCraftingPlanner.CalculationSession.v2()).plan();
        assertNotNull(onlyFilled);
        // The two flexible slots draw the same key, but occupy two AE2 nodes.
        assertEquals(onlyFilled.bytes() + 8, v3.bytes());

        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(v3.usedItems());
        var out = new KeyCounter();
        var returns = new KeyCounter();
        assertNotNull(CraftingCpuHelper.extractPatternInputs(stage, inventory, null, out, returns));
        assertEquals(1, returns.get(empty));
        inventory.list.addAll(out);
        inventory.list.addAll(returns);
        assertNotNull(CraftingCpuHelper.extractPatternInputs(pack, inventory, null, out, returns));

        var reserved = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                (key, available) -> key.equals(filled) ? bundle : available, FastCraftingPlanner.CalculationSession.v3());
        assertFalse(reserved.handled());
        assertNull(reserved.plan());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void singleFuzzySlotChargesOnlyTheReturningInput(int bundle) {
        var fuzzy = stage(bundle, false, true, null).inputs()[0];
        var one = new FakePattern(mid, new IPatternDetails.IInput[] {fuzzy});
        var service = service(Map.of(mid, List.of(one), target, List.of(pack)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, 1);
        stock.add(filled, bundle);
        var result = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(result);
        assertEquals(Map.of(one, 1L, pack, 1L), result.patternTimes());
        assertEquals(0, result.usedItems().get(plain));
        assertEquals(bundle, result.usedItems().get(filled));
        // Four nodes (T, M, empty, filled), gross demand (3 + bundle), two tasks, one return.
        assertEquals(4 * 8 + (3 + bundle) + 2 + 1, result.bytes());
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(result.usedItems());
        var out = new KeyCounter();
        var returned = new KeyCounter();
        assertNotNull(CraftingCpuHelper.extractPatternInputs(one, inventory, null, out, returned));
        assertEquals(1, returned.get(empty));
        inventory.list.addAll(out);
        inventory.list.addAll(returned);
        assertNotNull(CraftingCpuHelper.extractPatternInputs(pack, inventory, null, out, returned));
    }

    @Test
    void unequalUnitsCanBlockEvenWithoutContainerReturns() {
        var p = new GenericStack(plain, 1);
        var f = new GenericStack(filled, 3);
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, p, f), new FakeInput(1, p)});
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = stock(1, 3);
        assertFalse(FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3()).handled());
        stock.add(plain, 1);
        var result = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(result);
        assertEquals(2, result.usedItems().get(plain));
        assertEquals(0, result.usedItems().get(filled));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyNativeCpusMustFollowTheOriginalOrderForOverlappingEqualUnits(boolean secondFlexible) {
        var p = new GenericStack(plain, 1);
        var f = new GenericStack(filled, 1);
        var second = secondFlexible ? new FakeInput(1, p, new GenericStack(empty, 1)) : new FakeInput(1, p);
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {new FakeInput(1, p, f), second});
        var converted = plan(stock(33, 1), Map.of(pattern, 33L));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        assertEquals(33, converted.usedItems().get(plain));
        assertEquals(33, converted.usedItems().get(filled));
        assertNotNull(NativeSlotReplay.check(logical, converted, null, key -> 0));
        assertNotNull(NativeSlotReplay.check(logical, converted, null, key -> 0, false));
        assertNull(NativeSlotReplay.check(logical, converted, null, key -> 0, true));
        assertEquals(33, converted.usedItems().get(plain));
        assertEquals(33, converted.usedItems().get(filled));
        var repaired = NativeSlotReplay.check(logical, converted, null, key -> key.equals(plain) ? 66 : 0, true);
        assertEquals(Map.of(plain, 66L), repaired);
        assertEquals(66, converted.usedItems().get(plain));
        assertEquals(0, converted.usedItems().get(filled));
        assertFalse(NativeSlotReplay.blocksNative(converted, null));
    }

    @ParameterizedTest
    @CsvSource({"1,1,true", "1,2,false", "2,2,false"})
    void hostReservationsNeedTheSameBundleSizeAcrossFlexibleRows(
            int secondPlain, int secondFilled, boolean canReserve) {
        var p = new GenericStack(plain, 1);
        var first = new FakeInput(1, p, new GenericStack(filled, 1));
        var second = new FakeInput(1, new GenericStack(plain, secondPlain), new GenericStack(filled, secondFilled));
        var stage = new FakePattern(mid, new IPatternDetails.IInput[] {first, second});
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 1)), new FakeInput(1, p)});
        var catalog = service(Map.of(mid, List.of(stage), target, List.of(assemble)), Set.of());
        var stock = stock(1, 1 + secondFilled);
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(false)).plan();
        assertEquals(canReserve, result != null);
        if (canReserve) assertTrue(PlanningMetadataStore.blocksNative(result));
    }

    @Test
    void unequalBundleSizesPropagateOnlyAlongTheCompetingKeys() {
        var c = new TestKey("third");
        var d = new TestKey("fourth");
        var p = new GenericStack(plain, 1);
        var f = new GenericStack(filled, 1);
        var first = new FakeInput(1, p, f);
        var linked = new FakeInput(1, f, new GenericStack(c, 1));
        var different = new FakeInput(1, new GenericStack(c, 2), new GenericStack(d, 2));
        var strict = new FakeInput(1, p);
        var stock = stock(1, 1);
        stock.add(c, 1);
        stock.add(d, 2);
        var linkedPattern = new FakePattern(target, new IPatternDetails.IInput[] {first, strict, linked, different});
        var independent = new FakePattern(target, new IPatternDetails.IInput[] {first, strict, different});
        assertTrue(blocked(plan(stock, Map.of(linkedPattern, 1L)), null));
        assertFalse(blocked(plan(stock, Map.of(independent, 1L)), null));
        assertTrue(NativeSlotReplay.blocksNative(plan(stock, Map.of(independent, 1L)), null));
    }

    @Test
    void commitsIndependentWithdrawalsOnlyWhenEveryTaskCanRun() {
        var other = new TestKey("other");
        var first = mixedPattern(mid, plain, filled);
        var second = mixedPattern(target, empty, other);
        var tasks = new java.util.LinkedHashMap<IPatternDetails, Long>();
        tasks.put(first, 33L);
        tasks.put(second, 33L);
        var stock = stock(33, 1);
        stock.add(empty, 33);
        stock.add(other, 33);
        var converted = plan(stock, tasks);
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        assertNull(NativeSlotReplay.check(logical, converted, null, key -> key.equals(filled) ? 66 : 33, true));
        assertEquals(33, stock.get(filled));
        assertEquals(33, stock.get(other));
        var gross = NativeSlotReplay.check(logical, converted, null,
                key -> key.equals(filled) || key.equals(other) ? 66 : 33, true);
        assertEquals(Map.of(plain, 33L, empty, 33L, filled, 49L, other, 49L), gross);
        assertFalse(NativeSlotReplay.blocksNative(converted, null));
        assertEquals(49, stock.get(filled));
        assertEquals(49, stock.get(other));
    }

    private static FakePattern mixedPattern(AEKey output, AEKey first, AEKey second) {
        var p = new GenericStack(first, 1);
        return new FakePattern(output, new IPatternDetails.IInput[] {
                new FakeInput(1, p, new GenericStack(second, 2)),
                new FakeInput(1, p, new GenericStack(second, 1))});
    }

    @ParameterizedTest
    @ValueSource(longs = {64, 65, 32_768})
    void rejectsLateStrictSlotConflictsInAnOtherwiseFundedOrder(long copies) {
        var p = new GenericStack(plain, 1);
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, p, new GenericStack(filled, 3)), new FakeInput(1, p)});
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = stock(copies, 3);
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(stock);
        if (copies <= 65) {
            for (int i = 0; i < 32; i++) {
                assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                        new KeyCounter(), new KeyCounter()));
            }
            assertNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
        }
        var v3 = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, copies, false,
                null, FastCraftingPlanner.CalculationSession.v3());
        assertFalse(v3.handled());
        assertNull(v3.plan());
    }

    @Test
    void batchesActualReturnsAcrossChoiceChangesWithoutWalkingTheWholeOrder() {
        var stage = stage(3, false, true, null);
        long copies = 1_000_000_000_000L;
        var stock = stock(copies, 3);
        var tasks = Map.<IPatternDetails, Long>of(stage, copies, pack, copies);
        // Both slots start with plain. Only the second half of the copies return an empty.
        stock.add(empty, copies / 2 - 1);
        try (var ignored = PlanningCancellation.bind(new FastPlannerFixtures.AttemptContext() {
            int checks;
            @Override public void checkpoint() { assertTrue(++checks < 64); }
        })) {
            assertTrue(blocked(plan(stock, tasks), null));
            stock.add(empty, 1);
            assertFalse(blocked(plan(stock, tasks), null));
        }
        assertEquals(copies, stock.get(plain));
        assertEquals(3 * copies, stock.get(filled));
    }

    @Test
    void replaysThePartialSlotAtAChangeOfInputs() {
        var stage = stage(3, false, true, null, 3);
        var tasks = Map.<IPatternDetails, Long>of(stage, 65L, pack, 65L);
        var stock = new KeyCounter();
        stock.add(plain, 242);
        stock.add(filled, 54);
        // 60 all-plain copies, one mixed copy returning 1, then 4 copies returning 3 each.
        stock.add(empty, 51);
        assertTrue(blocked(plan(stock, tasks), null));
        stock.add(empty, 1);
        assertFalse(blocked(plan(stock, tasks), null));
    }

    @ParameterizedTest
    @CsvSource({"32,48", "33,49", "50,75"})
    void mixesOnlyTheVisibleUnitsActuallyWithdrawnByTheCpu(long copies, long expectedFilled) {
        var pattern = mixedPattern(target, plain, filled);
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = stock(copies, 2);
        var plan = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, copies, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(plan);
        assertFalse(plan.simulation());
        assertEquals(Map.of(pattern, copies), plan.patternTimes());
        assertEquals(copies, plan.usedItems().get(plain));
        assertEquals(expectedFilled, plan.usedItems().get(filled));
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(plan.usedItems());
        for (int i = 0; i < copies; i++) {
            assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
        }
        assertEquals(0, inventory.list.get(plain));
        assertEquals(0, inventory.list.get(filled));
        assertEquals(copies, stock.get(plain));
        assertEquals(2 * copies, stock.get(filled));
        var restricted = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, copies, false,
                (key, available) -> key.equals(filled) ? expectedFilled - 1 : available,
                FastCraftingPlanner.CalculationSession.v3());
        assertFalse(restricted.handled());
    }

    @Test
    void trimsACompetingSlotsSurplusOnlyAfterReplayingTheSmallerWithdrawal() {
        var pattern = mixedPattern(target, plain, filled);
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = stock(1, 2);
        var plan = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(plan);
        assertEquals(1, plan.usedItems().get(plain));
        assertEquals(1, plan.usedItems().get(filled));
        assertEquals(2, stock.get(filled));
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(plan.usedItems());
        assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                new KeyCounter(), new KeyCounter()));
        assertEquals(0, inventory.list.get(plain));
        assertEquals(0, inventory.list.get(filled));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 1000})
    void withholdingPartOfAFirstChoiceCanFundALaterSlot(long unit) {
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(plain, 4 * unit), new GenericStack(filled, unit)),
                new FakeInput(1, new GenericStack(plain, 2 * unit), new GenericStack(filled, 3 * unit))});
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, 4 * unit);
        stock.add(filled, 5 * unit);
        var plan = FastCraftingPlanner.tryAttempt(service, network(stock), null, target, 2, false,
                null, FastCraftingPlanner.CalculationSession.v3()).plan();
        assertNotNull(plan);
        assertEquals(2 * unit, plan.usedItems().get(plain));
        assertEquals(5 * unit, plan.usedItems().get(filled));
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(plan.usedItems());
        for (int i = 0; i < 2; i++) {
            assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
        }
        assertEquals(0, inventory.list.get(plain));
        assertEquals(0, inventory.list.get(filled));
    }

    @ParameterizedTest
    @CsvSource({"1024,340,49", "4096,1638,234"})
    void partialOrdersKeepTheLastSingleAfterThreePreferredPairs(int requested, int raw, int expected)
            throws ReflectiveOperationException {
        // After the first copy that uses an alternative, the strict slot consumes
        // the only possible leftover. Every earlier copy must therefore spend seven.
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(3, new GenericStack(plain, 2), new GenericStack(filled, 2)),
                new FakeInput(1, new GenericStack(plain, 1)), new FakeInput(1, new GenericStack(mid, 1))});
        var catalog = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, raw);
        stock.add(filled, 6L * requested);
        stock.add(mid, requested);
        assertEquals(1 + (raw - 1) / 7, expected);
        var order = new PlanningRequest(null, catalog, network(stock), target, requested,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new FastPlannerFixtures.AttemptContext();
        try (var ignored = PlanningCancellation.bind(context)) {
            var session = new FastPlannerEngineSession(order, FastCraftingPlanner.CalculationSession.v3(true));
            var result = CraftingCalculationProbe.candidate(order, session, context);
            assertFalse(result.simulation());
            assertEquals(expected, result.finalOutput().amount());
            assertEquals(Map.of(pattern, (long) expected), result.patternTimes());
            assertEquals(7L * expected, result.usedItems().get(plain) + result.usedItems().get(filled));
            assertEquals(expected, result.usedItems().get(mid));
            var inventory = new ListCraftingInventory(key -> {});
            inventory.list.addAll(result.usedItems());
            for (int i = 0; i < expected; i++) {
                assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                        new KeyCounter(), new KeyCounter()));
            }
            inventory.list.removeZeros();
            assertTrue(inventory.list.isEmpty());
        }
        assertEquals(raw, stock.get(plain));
        assertNull(FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, expected + 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan());
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 49, 1_000_000_000_000L})
    void limitsTwoIndependentPairsWithoutVisitingEveryCopy(long copies) {
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(3, new GenericStack(plain, 2), new GenericStack(filled, 2)),
                new FakeInput(1, new GenericStack(plain, 1)),
                new FakeInput(3, new GenericStack(mid, 2), new GenericStack(empty, 2)),
                new FakeInput(1, new GenericStack(mid, 1))});
        var stock = new KeyCounter();
        long needed = (copies - 1) * 7 + 1;
        for (var key : List.of(plain, mid)) stock.add(key, needed + 1);
        for (var key : List.of(filled, empty)) stock.add(key, 6);
        var used = new KeyCounter();
        used.addAll(stock);
        var converted = plan(used, Map.of(pattern, copies));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        try (var ignored = PlanningCancellation.bind(new FastPlannerFixtures.AttemptContext() {
            int checks;
            @Override public void checkpoint() { assertTrue(++checks < 256); }
        })) {
            assertTrue(NativeSlotReplay.blocksNative(converted, null));
            var repaired = NativeSlotReplay.check(logical, converted, null, stock::get, true);
            assertEquals(Map.of(plain, needed, mid, needed, empty, 6L, filled, 6L), repaired);
            assertFalse(NativeSlotReplay.blocksNative(converted, null));
        }
        assertEquals(needed + 1, stock.get(plain));
        assertEquals(needed + 1, stock.get(mid));
    }

    @Test
    void threeDifferentBundleSizesCanRequireWithholdingSeveralItems() {
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(2, new GenericStack(plain, 3), new GenericStack(filled, 6), new GenericStack(mid, 6)),
                new FakeInput(2, new GenericStack(plain, 5), new GenericStack(filled, 6), new GenericStack(mid, 1)),
                new FakeInput(2, new GenericStack(plain, 4), new GenericStack(filled, 2), new GenericStack(mid, 2))});
        var stock = new KeyCounter();
        stock.add(plain, 12);
        stock.add(filled, 11);
        stock.add(mid, 15);
        var used = new KeyCounter();
        used.addAll(stock);
        var converted = plan(used, Map.of(pattern, 2L));
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        assertNotNull(NativeSlotReplay.check(logical, converted, null, stock::get, true));
        assertTrue(used.get(plain) <= 9);
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(used);
        for (int i = 0; i < 2; i++) {
            assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
        }
        inventory.list.removeZeros();
        assertTrue(inventory.list.isEmpty());
    }

    @Test
    void mixedSlotsDoNotLoseTheOnlyExecutableCombinationBeyondTheCartesianLimit() {
        // Each slot tries the same pair first. Only the first slot must use it.
        // The six other slots all need their less preferred alternative, beyond
        // the first 64 combinations of the original seven binary choices.
        var slots = new IPatternDetails.IInput[7];
        var alternatives = new AEKey[slots.length];
        var stock = new KeyCounter();
        stock.add(plain, 2);
        for (int i = 0; i < slots.length; i++) {
            alternatives[i] = new TestKey("other" + i);
            slots[i] = new FakeInput(1, new GenericStack(plain, 2), new GenericStack(alternatives[i], 1));
            if (i != 0) stock.add(alternatives[i], 1);
        }
        var pattern = new FakePattern(target, slots);
        var catalog = service(Map.of(target, List.of(pattern)), Set.of());
        var legacy = FastCraftingPlanner.CalculationSession.v2();
        FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false, null, legacy);
        assertEquals(FastCraftingPlanner.FUZZY_NONCYCLE_STEPS, legacy.graph().patternsFor(target).size());
        for (boolean nativeOnly : List.of(false, true)) {
            var session = FastCraftingPlanner.CalculationSession.v3(nativeOnly);
            var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                    null, session).plan();
            assertNotNull(result);
            assertEquals(1, session.graph().patternsFor(target).size());
            assertEquals(Map.of(pattern, 1L), result.patternTimes());
            assertEquals(2, result.usedItems().get(plain));
            for (int i = 1; i < slots.length; i++) assertEquals(1, result.usedItems().get(alternatives[i]));
            assertEquals(7, result.usedItems().size());
            assertEquals(8 * 8 + 9 + 1, result.bytes());
            var inventory = new ListCraftingInventory(key -> {});
            inventory.list.addAll(result.usedItems());
            assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
            inventory.list.removeZeros();
            assertTrue(inventory.list.isEmpty());
            var restricted = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, true,
                    (key, available) -> key.equals(plain) ? 1 : available,
                    FastCraftingPlanner.CalculationSession.v3(nativeOnly)).plan();
            assertNotNull(restricted);
            assertTrue(restricted.simulation());
            assertFalse(restricted.missingItems().isEmpty());
            for (var item : restricted.missingItems()) assertFalse(IdOnlyInputGroups.isGroup(item.getKey()));
        }
    }

    @Test
    void aSharedMemberListWithDifferentCostsKeepsSeparateBindingAndPhysicalPreviews() {
        var pair = new GenericStack(plain, 2);
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, pair, new GenericStack(filled, 1)),
                new FakeInput(1, pair, new GenericStack(filled, 3))});
        var catalog = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = new KeyCounter();
        stock.add(filled, 2);
        var session = FastCraftingPlanner.CalculationSession.v3(true);
        var preview = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, true,
                null, session).plan();
        assertNotNull(preview);
        assertTrue(preview.simulation());
        assertFalse(preview.missingItems().isEmpty());
        var inputs = session.graph().patternsFor(target).getFirst().inputs();
        assertFalse(inputs.getFirst().key().equals(inputs.getLast().key()));
        for (var item : preview.missingItems()) assertTrue(Set.of(plain, filled).contains(item.getKey()));
        var exact = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, Long.MAX_VALUE, true,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(exact);
        assertTrue(exact.simulation());
        var report = ExactPlanReports.get(exact);
        assertNotNull(report);
        for (var key : report.entries().keySet()) assertTrue(Set.of(plain, filled, target).contains(key));
        stock.add(filled, 2);
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(result);
        assertEquals(4, result.usedItems().get(filled));
        assertEquals(1, result.usedItems().size());
        assertEquals(Map.of(pattern, 1L), result.patternTimes());
    }

    private FakePattern opposingChoices(long unit) {
        return new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(plain, 5 * unit), new GenericStack(filled, 4 * unit)),
                new FakeInput(1, new GenericStack(filled, 3 * unit), new GenericStack(plain, unit)),
                new FakeInput(2, new GenericStack(filled, unit), new GenericStack(plain, 2 * unit)),
                new FakeInput(1, new GenericStack(filled, 4 * unit), new GenericStack(plain, 2 * unit))});
    }

    @ParameterizedTest
    @CsvSource({"2,1", "2,100000000000000000", "1000000000000,100000"})
    void opposingPreferencesLeaveTheSmallerBundlesForLaterDraws(long copies, long unit) {
        var pattern = opposingChoices(unit);
        // The first copies spend 5 plain and 9 filled each. With two left, giving
        // the CPU all 6 plain exhausts its first choice, leaving one unusable item.
        // Giving it only 4 funds both final two-item draws from plain instead.
        var stock = new KeyCounter();
        long a = ((copies - 2) * 5 + 6) * unit;
        long b = ((copies - 2) * 9 + 21) * unit;
        stock.add(plain, a);
        stock.add(filled, b);
        var used = new KeyCounter();
        used.addAll(stock);
        var converted = plan(used, Map.of(pattern, copies));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        try (var ignored = PlanningCancellation.bind(new FastPlannerFixtures.AttemptContext() {
            int checks;
            @Override public void checkpoint() { assertTrue(++checks < 256); }
        })) {
            assertTrue(NativeSlotReplay.blocksNative(converted, null));
            var repaired = NativeSlotReplay.check(logical, converted, null, stock::get, true);
            assertEquals(Map.of(plain, a - 2 * unit, filled, b), repaired);
            assertFalse(NativeSlotReplay.blocksNative(converted, null));
        }
        assertEquals(a, stock.get(plain));
        assertEquals(b, stock.get(filled));
    }

    @Test
    void everySmallWithdrawalForOpposingPreferencesMatchesActualExtraction() {
        var pattern = opposingChoices(1);
        var feasible = new boolean[13][27];
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        for (int a = 0; a < feasible.length; a++) {
            for (int b = 0; b < feasible[a].length; b++) {
                var stock = new KeyCounter();
                stock.add(plain, a);
                stock.add(filled, b);
                var cpu = new ListCraftingInventory(key -> {});
                cpu.list.addAll(stock);
                boolean full = true;
                for (int i = 0; i < 2; i++) {
                    if (CraftingCpuHelper.extractPatternInputs(pattern, cpu, null,
                            new KeyCounter(), new KeyCounter()) == null) {
                        full = false;
                        break;
                    }
                }
                // Prefix union of every possible smaller withdrawal, independent of the planner.
                feasible[a][b] = full || a > 0 && feasible[a - 1][b] || b > 0 && feasible[a][b - 1];
                var used = new KeyCounter();
                used.addAll(stock);
                var converted = plan(used, Map.of(pattern, 2L));
                var result = NativeSlotReplay.check(logical, converted, null, stock::get, true);
                assertEquals(feasible[a][b], result != null, "stock " + a + "/" + b);
                if (result == null) {
                    assertEquals(a, used.get(plain));
                    assertEquals(b, used.get(filled));
                    continue;
                }
                assertTrue(used.get(plain) <= a && used.get(filled) <= b);
                assertFalse(NativeSlotReplay.blocksNative(converted, null));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"1,1", "2,3", "33,33", "33,65"})
    void nativeWithdrawalMustSurviveFlexFirstAcrossTasks(int copies, int plainStock) {
        var p = new GenericStack(plain, 1);
        var branch = new TestKey("branch");
        var requiresMid = new FakeInput(1, new GenericStack(mid, 1));
        var requiresBranch = new FakeInput(1, new GenericStack(branch, 1));
        var fixed = new FakePattern(branch, new IPatternDetails.IInput[] {new FakeInput(1, p)});
        var join = new FakePattern(target, new IPatternDetails.IInput[] {requiresMid, requiresBranch});
        var chain = new FakePattern(target, new IPatternDetails.IInput[] {requiresMid, new FakeInput(1, p)});
        for (int bundle : List.of(1, 2)) {
            var f = new GenericStack(filled, bundle);
            for (boolean preferPlain : List.of(true, false)) {
                var choice = preferPlain ? new FakeInput(1, p, f) : new FakeInput(1, f, p);
                var stage = new FakePattern(mid, new IPatternDetails.IInput[] {choice});
                for (boolean fork : List.of(false, true)) {
                    var catalog = service(fork
                            ? Map.of(mid, List.of(stage), branch, List.of(fixed), target, List.of(join))
                            : Map.of(mid, List.of(stage), target, List.of(chain)), Set.of());
                    var stock = stock(copies, bundle);
                    stock.set(plain, plainStock);
                    for (boolean nativeOnly : List.of(false, true)) {
                        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, copies,
                                false, null, FastCraftingPlanner.CalculationSession.v3(nativeOnly)).plan();
                        if (preferPlain && (nativeOnly || bundle != 1)) {
                            assertNull(result);
                        } else {
                            assertNotNull(result);
                            assertEquals(preferPlain, NativeSlotReplay.blocksNative(result, null));
                            assertEquals(preferPlain, PlanningMetadataStore.blocksNative(result));
                        }
                    }
                    // An all-plain assignment is safe even if the abstract plan preferred filled.
                    stock.set(plain, 2L * copies);
                    var full = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, copies,
                            false, null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
                    assertNotNull(full);
                    assertFalse(NativeSlotReplay.blocksNative(full, null));
                    if (preferPlain) {
                        assertEquals(2L * copies, full.usedItems().get(plain));
                        assertEquals(0, full.usedItems().get(filled));
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"1,1,true", "2,2,false", "2,3,true", "33,64,false", "33,65,true"})
    void reverseDependencyMustLeaveEnoughForTheLastProducer(int copies, int raw, boolean safe) {
        var p = new GenericStack(plain, 1);
        var producer = new FakePattern(mid, new IPatternDetails.IInput[] {new FakeInput(1, p)});
        var consumer = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 1)), new FakeInput(1, p, new GenericStack(filled, 1))});
        var catalog = service(Map.of(mid, List.of(producer), target, List.of(consumer)), Set.of());
        var stock = stock(copies, 1);
        stock.set(plain, raw);
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, copies, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertEquals(safe, result != null);
        var allocated = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, copies, false,
                null, FastCraftingPlanner.CalculationSession.v3(false)).plan();
        assertNotNull(allocated);
        assertEquals(!safe, NativeSlotReplay.blocksNative(allocated, null));
        if (!safe) return;
        // The flexible task runs immediately after each prerequisite, before the next producer.
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(result.usedItems());
        for (int i = 0; i < copies; i++) {
            for (var task : List.of(producer, consumer)) {
                var outputs = new KeyCounter();
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task, inventory, null, outputs, new KeyCounter()));
                inventory.list.addAll(outputs);
            }
        }
        assertEquals(copies, inventory.list.get(target));
    }

    @ParameterizedTest
    @CsvSource({"7,53,47,1,59,1,1,false,274,194", "3,44,25,11,7,30,4,false,1016,430",
            "2,35,19,3,1,21,2,true,205,50", "8,50,8,2,1,51,7,true,455,2182"})
    void findsTheLastPreferredBundleEvenWhenBothStockLimitsMustChange(int copies, int a, int b, int first,
            int c, int d, int second, boolean reverse, int x, int y) {
        var one = new FakeInput(first, new GenericStack(plain, a), new GenericStack(filled, b));
        var p = new GenericStack(plain, c);
        var f = new GenericStack(filled, d);
        var two = reverse ? new FakeInput(second, f, p) : new FakeInput(second, p, f);
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {one, two});
        var catalog = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, x);
        stock.add(filled, y);
        assertTrue(NativeSlotReplay.blocksNative(plan(stock, Map.of(pattern, (long) copies)), null));
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, copies, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(result);
        assertTrue(result.usedItems().get(plain) <= x);
        assertTrue(result.usedItems().get(filled) <= y);
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(result.usedItems());
        for (int i = 0; i < copies; i++) {
            assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory, null,
                    new KeyCounter(), new KeyCounter()));
        }
        assertEquals(0, inventory.list.get(plain));
        assertEquals(0, inventory.list.get(filled));
    }

    @Test
    void leavesThePartialBundleForTheFixedProducerInAReverseChain() {
        var producer = new FakePattern(mid, new IPatternDetails.IInput[] {new FakeInput(1, new GenericStack(plain, 3))});
        var consumer = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 1)),
                new FakeInput(3, new GenericStack(plain, 4), new GenericStack(filled, 3))});
        var tasks = Map.<IPatternDetails, Long>of(producer, 2L, consumer, 2L);
        var stock = new KeyCounter();
        stock.add(plain, 13);
        stock.add(filled, 15);
        var converted = plan(stock, tasks);
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        // At 13 plain, the first consumer can take two bundles and strand the second producer.
        // At 10 only one fits, leaving the three plain that the second producer needs.
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        var checked = NativeSlotReplay.reconcile(logical, converted, null, stock::get, true);
        assertNotNull(checked);
        assertEquals(Map.of(plain, 10L, filled, 15L), checked.grossDemand());
        assertFalse(NativeSlotReplay.blocksNative(converted, null));
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(converted.usedItems());
        for (var task : List.of(producer, consumer, producer, consumer)) {
            var outputs = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(task, inventory, null, outputs, new KeyCounter()));
            inventory.list.addAll(outputs);
        }
        assertEquals(2, inventory.list.get(target));
    }

    @Test
    void countsAdditionalContainersInTheRepairedWithdrawal() {
        var stage = stage(1, true, true, null);
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 3)), new FakeInput(1, new GenericStack(empty, 1)),
                new FakeInput(1, new GenericStack(plain, 1))});
        var catalog = service(Map.of(mid, List.of(stage), target, List.of(assemble)), Set.of());
        var stock = stock(4, 1);
        stock.add(plain, 1);
        var plan = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(plan);
        assertEquals(4, plan.usedItems().get(plain));
        assertEquals(3, plan.usedItems().get(filled));
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(plan.usedItems());
        for (int i = 0; i < 3; i++) {
            var out = new KeyCounter();
            var returns = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(stage, inventory, null, out, returns));
            inventory.list.addAll(out);
            inventory.list.addAll(returns);
        }
        assertEquals(3, inventory.list.get(empty));
        assertNotNull(CraftingCpuHelper.extractPatternInputs(assemble, inventory, null,
                new KeyCounter(), new KeyCounter()));
        assertEquals(2, inventory.list.get(empty));
        // Six charged nodes, twelve gross units, four firings and three actual containers.
        assertEquals(6 * 8 + 12 + 4 + 3, plan.bytes());
    }

    @Test
    void limitsTheLastSharedDrawWithoutLosingRequiredReturns() {
        var first = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[] {new GenericStack(plain, 3), new GenericStack(filled, 2)};
            }
            @Override public long getMultiplier() { return 3; }
            @Override public boolean isValid(AEKey key, Level level) {
                return plain.equals(key) || filled.equals(key);
            }
            @Override public AEKey getRemainingKey(AEKey key) { return key.equals(filled) ? empty : null; }
        };
        var stage = new FakePattern(mid, new IPatternDetails.IInput[] {
                first, new FakeInput(4, new GenericStack(plain, 4), new GenericStack(filled, 1))});
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 3)), new FakeInput(1, new GenericStack(plain, 2)),
                new FakeInput(1, new GenericStack(empty, 2))});
        var stock = new KeyCounter();
        stock.add(plain, 46);
        stock.add(filled, 23);
        var tasks = Map.<IPatternDetails, Long>of(stage, 3L, assemble, 1L);
        assertTrue(NativeSlotReplay.blocksNative(plan(stock, tasks), null));
        var catalog = service(Map.of(mid, List.of(stage), target, List.of(assemble)), Set.of());
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(result);
        assertEquals(tasks, result.patternTimes());
        assertTrue(result.usedItems().get(plain) < 46);
        assertTrue(result.usedItems().get(filled) <= 23);
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(result.usedItems());
        for (var task : List.of(stage, stage, stage, assemble)) {
            var outputs = new KeyCounter();
            var returns = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(task, inventory, null, outputs, returns));
            inventory.list.addAll(outputs);
            inventory.list.addAll(returns);
        }
        assertEquals(1, inventory.list.get(target));
        assertEquals(0, inventory.list.get(plain));
        assertEquals(0, inventory.list.get(filled));
    }

    @Test
    void countsOnlyLostReturnsThatCannotBeReplaced() {
        var stage = stage(3, false, true, new TestKey("other"));
        var tasks = Map.<IPatternDetails, Long>of(stage, 2L, pack, 2L);
        var stock = stock(2, 3);
        var plan = plan(stock, tasks);
        assertTrue(blocked(plan, null));
        stock.add(empty, 1);
        assertFalse(blocked(plan, null));
        assertFalse(blocked(plan(stock(2, 3), Map.of(stage, 2L)), null));

        var supplemental = new FakePattern(empty, new IPatternDetails.IInput[0]);
        assertFalse(blocked(plan(stock(2, 3),
                Map.of(stage, 2L, pack, 2L, supplemental, 1L)), null));
        var sameReturn = stage(3, false, true, empty);
        assertFalse(blocked(plan(stock(2, 3), Map.of(sameReturn, 2L, pack, 2L)), null));
    }

    @Test
    void inconclusiveOrSharedInputsAreNotEvidenceAgainstAPlan() {
        var stage = stage(1, false, true, null);
        var supply = new FakePattern(plain, new IPatternDetails.IInput[0]);
        var other = new FakePattern(new TestKey("other"), new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(plain, 1))});
        for (var task : List.of(supply, other)) {
            var converted = plan(stock(1, 1), Map.of(stage, 1L, pack, 1L, task, 1L));
            assertFalse(blocked(converted, null));
            assertFalse(NativeSlotReplay.blocksNative(converted, null));
        }
        var emitted = plan(stock(1, 1), Map.of(stage, 1L, pack, 1L));
        emitted.emittedItems().add(plain, 1);
        assertFalse(blocked(emitted, null));
        assertFalse(NativeSlotReplay.blocksNative(emitted, null));
        var missing = plan(stock(1, 1), Map.of(stage, 1L, pack, 1L));
        missing.missingItems().add(empty, 1);
        assertFalse(NativeSlotReplay.blocksNative(missing, null));
        var oversized = stock(1, 1);
        for (int i = 0; i < 512; i++) oversized.add(new TestKey("spare" + i), 1);
        assertFalse(NativeSlotReplay.blocksNative(plan(oversized, Map.of(stage, 1L, pack, 1L)), null));
        assertFalse(blocked(plan(stock(1, 1),
                Map.of(stage, Long.MAX_VALUE, pack, 1L, supply, 1L)), null));
    }

    @Test
    void variableChoiceOrderOrDuplicateTemplatesCannotProveFailure() {
        var reverse = stage(1, false, true, null);
        reverse.inputs()[1] = new FakeInput(1, new GenericStack(filled, 1), new GenericStack(plain, 1));
        assertFalse(blocked(plan(stock(1, 1), Map.of(reverse, 1L, pack, 1L)), null));
        var duplicate = stage(1, false, true, null);
        duplicate.inputs()[1] = new FakeInput(1, new GenericStack(plain, 1), new GenericStack(plain, 2));
        assertFalse(blocked(plan(stock(1, 1), Map.of(duplicate, 1L, pack, 1L)), null));
    }

    @Test
    void preservesCancellation() {
        var plan = plan(stock(1, 1), Map.of(stage(1, false, false, null), 1L, pack, 1L));
        try (var ignored = PlanningCancellation.bind(new FastPlannerFixtures.AttemptContext() {
            @Override public void checkpoint() { throw new CancellationException(); }
        })) {
            assertThrows(CancellationException.class, () -> blocked(plan, null));
            assertThrows(CancellationException.class, () -> NativeSlotReplay.blocksNative(plan, null));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void independentFixedIntermediateCannotMaskOverlappingSlots(boolean gateFirst, boolean strictFirst) {
        var raw = new TestKey("raw");
        var producer = new FakePattern(mid, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(raw, 1))});
        var gate = new FakeInput(2, new GenericStack(mid, 1));
        var flexible = new FakeInput(1, new GenericStack(plain, 1), new GenericStack(filled, 1));
        var strict = new FakeInput(1, new GenericStack(plain, 1));
        var first = strictFirst ? strict : flexible;
        var second = strictFirst ? flexible : strict;
        var finish = new FakePattern(target, gateFirst
                ? new IPatternDetails.IInput[]{gate, first, second}
                : new IPatternDetails.IInput[]{first, second, gate});
        var catalog = service(Map.of(mid, List.of(producer), target, List.of(finish)), Set.of());
        var available = stock(10, 1);
        available.add(raw, 19);
        available.add(mid, 1);
        var pool = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 10, false,
                null, FastCraftingPlanner.CalculationSession.v3(false)).plan();
        assertNotNull(pool);
        // Across copies even a strict-first row can strand the last strict input.
        assertTrue(PlanningMetadataStore.blocksNative(pool));
        assertEquals(1, pool.usedItems().get(mid));
        assertEquals(19, pool.usedItems().get(raw));
        var nativeFull = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 10, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNull(nativeFull);
        int count = 5;
        var safe = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, count, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(safe);
        assertFalse(PlanningMetadataStore.blocksNative(safe));
        assertEquals(Map.of(producer, 9L, finish, 5L), safe.patternTimes());
        assertEquals(1, safe.usedItems().get(mid));
        assertEquals(9, safe.usedItems().get(raw));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(safe.usedItems());
        for (var task : List.of(producer, finish)) {
            for (long n = safe.patternTimes().get(task); n > 0; n--) {
                var output = new KeyCounter();
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, output, new KeyCounter()));
                cpu.list.addAll(output);
            }
        }
        assertEquals(count, cpu.list.get(target));
        assertEquals(0, cpu.list.get(mid));
    }

    @Test
    void limitingAnOrderedChoiceNeverChargesForProducedIntermediates() {
        var makeMid = new FakePattern(mid, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(empty, 1))});
        var finish = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(3, new GenericStack(plain, 2), new GenericStack(filled, 2)),
                new FakeInput(1, new GenericStack(mid, 1)), new FakeInput(1, new GenericStack(plain, 1))});
        var available = new KeyCounter();
        available.add(plain, 340);
        available.add(filled, 6);
        available.add(mid, 1);
        available.add(empty, 48);
        var used = new KeyCounter();
        used.addAll(available);
        var converted = plan(used, Map.of(makeMid, 48L, finish, 49L));
        assertTrue(NativeSlotReplay.blocksNative(converted, null));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(mid, 49L, empty, 48L), 0, false);
        var demand = NativeSlotReplay.check(logical, converted, null, available::get, true);
        assertEquals(Map.of(plain, 339L, filled, 4L, mid, 49L, empty, 48L), demand);
        assertEquals(339, used.get(plain));
        assertEquals(4, used.get(filled));
        assertEquals(1, used.get(mid));
        assertEquals(48, used.get(empty));
        assertFalse(NativeSlotReplay.blocksNative(converted, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"emitter", "catalyst", "wide", "preferred", "alternative"})
    void mandatorySuffixSurvivesUnrelatedInputsAndUpstreamAlternatives(String caseName) {
        var first = new FakeInput(1, new GenericStack(plain, 1), new GenericStack(filled, 1));
        var strict = new FakeInput(1, new GenericStack(plain, 1));
        var slots = new java.util.ArrayList<IPatternDetails.IInput>(List.of(first, strict));
        var table = new java.util.HashMap<AEKey, List<IPatternDetails>>();
        var available = stock(1, 1);
        var raw = new GenericStack(empty, 1);
        Set<AEKey> emissions = Set.of();
        switch (caseName) {
            case "emitter" -> {
                slots.add(new FakeInput(1, raw));
                emissions = Set.of(empty);
            }
            case "catalyst" -> {
                slots.add(new FakeInput(empty, 1, raw));
                available.add(empty, 1);
            }
            case "wide" -> {
                slots.addAll(Collections.nCopies(509, new FakeInput(1, raw)));
                available.add(empty, 509);
            }
            case "preferred", "alternative" -> {
                var key = caseName.equals("preferred") ? plain : filled;
                available.remove(key);
                available.add(empty, 1);
                table.put(key, List.of(new FakePattern(key, new FakeInput[]{new FakeInput(1, raw)})));
            }
            default -> throw new AssertionError();
        }
        var finish = new FakePattern(target, slots.toArray(IPatternDetails.IInput[]::new));
        table.put(target, List.of(finish));
        var catalog = service(table, emissions);
        var pool = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(false)).plan();
        assertNotNull(pool);
        assertFalse(pool.simulation());
        assertTrue(PlanningMetadataStore.blocksNative(pool));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(pool.usedItems());
        cpu.list.addAll(pool.emittedItems());
        for (var task : pool.patternTimes().entrySet()) {
            if (task.getKey() == finish) continue;
            var made = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(task.getKey(), cpu, null, made, new KeyCounter()));
            cpu.list.addAll(made);
        }
        assertNull(CraftingCpuHelper.extractPatternInputs(finish, cpu, null, new KeyCounter(), new KeyCounter()));
        var legacy = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v2()).plan();
        assertNotNull(legacy);
        assertFalse(PlanningMetadataStore.blocksNative(legacy));
        assertNull(FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan());

        var payment = caseName.equals("preferred") ? empty : plain;
        available.add(payment, 1);
        if (!caseName.equals("alternative")) available.add(filled, 8);
        var safe = FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(safe);
        assertFalse(safe.simulation());
        assertFalse(PlanningMetadataStore.blocksNative(safe));
        assertEquals(2, safe.usedItems().get(payment));
        assertEquals(0, safe.usedItems().get(filled));
        assertEquals(1, safe.patternTimes().get(finish));
        if (payment == empty) assertEquals(2, safe.patternTimes().get(table.get(plain).getFirst()));
        var nativeCpu = new ListCraftingInventory(key -> {});
        nativeCpu.list.addAll(safe.usedItems());
        nativeCpu.list.addAll(safe.emittedItems());
        for (var task : safe.patternTimes().entrySet()) {
            if (task.getKey() == finish) continue;
            for (long i = 0; i < task.getValue(); i++) {
                var made = new KeyCounter();
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task.getKey(), nativeCpu, null, made,
                        new KeyCounter()));
                nativeCpu.list.addAll(made);
            }
        }
        assertNotNull(CraftingCpuHelper.extractPatternInputs(finish, nativeCpu, null, new KeyCounter(), new KeyCounter()));
        nativeCpu.list.removeZeros();
        assertTrue(nativeCpu.list.isEmpty());
        assertNull(FastCraftingPlanner.tryAttempt(catalog, network(available), null, target, 1, false,
                (key, n) -> key.equals(payment) ? 1 : n, FastCraftingPlanner.CalculationSession.v3(true)).plan());
    }

    @Test
    void everyUnitMustUseTheFirstBundleOnlyIfTheStrictSuffixCanPayForIt() {
        var first = new FakeInput(3, new GenericStack(plain, 2), new GenericStack(filled, 1));
        var strict = new FakeInput(1, new GenericStack(plain, 1));
        var pattern = new FakePattern(target, new FakeInput[]{first, strict, strict});
        var catalog = service(Map.of(target, List.of(pattern)), Set.of());
        var stock = stock(7, 2);
        assertNull(FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan());
        stock.add(plain, 1);
        var exact = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(exact);
        assertEquals(8, exact.usedItems().get(plain));
        assertEquals(0, exact.usedItems().get(filled));
        var shorter = new FakePattern(target, new FakeInput[]{first, strict});
        var shortOrder = FastCraftingPlanner.tryAttempt(service(Map.of(target, List.of(shorter)), Set.of()),
                network(stock(1, 3)), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(shortOrder);
        assertEquals(1, shortOrder.usedItems().get(plain));
        assertEquals(3, shortOrder.usedItems().get(filled));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSuffixThatAlsoAcceptsAVariantDoesNotForceTheFirstChoice(boolean craftable) {
        var variant = new AEKey() {
            @Override public AEKeyType getType() { return plain.getType(); }
            @Override public Object getPrimaryKey() { return plain.getPrimaryKey(); }
            @Override public AEKey dropSecondary() { return plain; }
            @Override public boolean hasComponents() { return true; }
            @Override public net.minecraft.resources.ResourceLocation getId() { return plain.getId(); }
            @Override public net.minecraft.nbt.CompoundTag toTag(net.minecraft.core.HolderLookup.Provider registries) {
                return plain.toTag(registries);
            }
            @Override public void writeToPacket(net.minecraft.network.RegistryFriendlyByteBuf data) {}
            @Override protected net.minecraft.network.chat.Component computeDisplayName() { return plain.getDisplayName(); }
            @Override public void addDrops(long n, List<net.minecraft.world.item.ItemStack> drops,
                    Level level, net.minecraft.core.BlockPos pos) {}
        };
        var suffix = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() { return new GenericStack[]{new GenericStack(plain, 1)}; }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) { return key.dropSecondary().equals(plain); }
            @Override public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var pattern = new FakePattern(target, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(plain, 1), new GenericStack(filled, 1)), suffix});
        var makeVariant = new FakePattern(variant, new FakeInput[]{new FakeInput(1, new GenericStack(empty, 1))});
        var catalog = service(craftable ? Map.of(target, List.of(pattern), variant, List.of(makeVariant))
                : Map.of(target, List.of(pattern)), Set.of());
        var stock = new KeyCounter();
        stock.add(filled, 1);
        stock.add(craftable ? empty : variant, 1);
        var result = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(result);
        assertFalse(NativeSlotReplay.blocksNative(result, null));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(result.usedItems());
        if (craftable) {
            var made = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(makeVariant, cpu, null, made, new KeyCounter()));
            cpu.list.addAll(made);
        }
        assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, cpu, null, new KeyCounter(), new KeyCounter()));
        cpu.list.removeZeros();
        assertTrue(cpu.list.isEmpty());
    }

    @Test
    void anInvalidFirstTemplateIsNeverMandatory() {
        var slots = new IPatternDetails.IInput[]{new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[]{new GenericStack(plain, 1), new GenericStack(filled, 1)};
            }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) { return key.equals(filled); }
            @Override public AEKey getRemainingKey(AEKey key) { return null; }
        }, new FakeInput(1, new GenericStack(plain, 1))};
        var recipe = new FakePattern(target, slots);
        var result = FastCraftingPlanner.tryAttempt(service(Map.of(target, List.of(recipe)), Set.of()),
                network(stock(1, 1)), null, target, 1, false, null,
                FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(result);
        assertFalse(NativeSlotReplay.blocksNative(result, null));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(result.usedItems());
        assertNotNull(CraftingCpuHelper.extractPatternInputs(recipe, cpu, null, new KeyCounter(), new KeyCounter()));
    }

    @Test
    void anIntermediateUsedAsAnAlternativeCannotBeStagedAsFixed() {
        var makeMid = new FakePattern(mid, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(empty, 1))});
        var finish = new FakePattern(target, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(mid, 1), new GenericStack(plain, 1)),
                new FakeInput(1, new GenericStack(mid, 1))});
        var available = new KeyCounter();
        available.add(empty, 1);
        available.add(plain, 1);
        var converted = plan(available, Map.of(makeMid, 1L, finish, 1L));
        assertFalse(new NativeSlotDependencies().index(converted, null, true));
    }

    @ParameterizedTest
    @CsvSource({"1,1,1,false", "1,1,2,true", "2,2,1,false", "2,3,1,true"})
    void precursorAndStrictSuffixBothConsumeThePreferredRaw(int bundle, int suffix, int units, boolean gateFirst) {
        var producer = new FakePattern(mid, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(plain, 1))});
        var gate = new FakeInput(1, new GenericStack(mid, 1));
        var flexible = new FakeInput(units, new GenericStack(plain, bundle), new GenericStack(filled, 1));
        var strict = new FakeInput(suffix, new GenericStack(plain, 1));
        var finish = new FakePattern(target, gateFirst
                ? new IPatternDetails.IInput[]{gate, flexible, strict}
                : new IPatternDetails.IInput[]{flexible, strict, gate});
        var catalog = service(Map.of(mid, List.of(producer), target, List.of(finish)), Set.of());
        int available = 10 * (1 + suffix);
        var stock = new KeyCounter();
        stock.add(plain, available);
        stock.add(filled, 10 * units);
        int cost = 1 + suffix + bundle * units;
        int maximum = available / cost;
        var tooMany = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, maximum + 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNull(tooMany);
        var safe = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, maximum, false,
                null, FastCraftingPlanner.CalculationSession.v3(true)).plan();
        assertNotNull(safe);
        assertEquals((long) maximum * cost, safe.usedItems().get(plain));
        assertEquals(0, safe.usedItems().get(filled));
        assertEquals(0, safe.usedItems().get(mid));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(safe.usedItems());
        for (int i = 0; i < maximum; i++) {
            for (var task : List.of(producer, finish)) {
                var made = new KeyCounter();
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, made, new KeyCounter()));
                cpu.list.addAll(made);
            }
        }
        assertEquals(maximum, cpu.list.get(target));
    }

    @Test
    void smallerSuffixDoesNotForceThePreferredBundle() {
        var producer = new FakePattern(mid, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(plain, 1))});
        var finish = new FakePattern(target, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(plain, 2), new GenericStack(filled, 1)),
                new FakeInput(1, new GenericStack(plain, 1)), new FakeInput(1, new GenericStack(mid, 1))});
        var available = new KeyCounter();
        available.add(plain, 2);
        available.add(filled, 1);
        var candidate = plan(available, Map.of(producer, 1L, finish, 1L));
        assertFalse(new NativeSlotDependencies().index(candidate, null, true));
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(available);
        for (var task : List.of(producer, finish)) {
            var made = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, made, new KeyCounter()));
            cpu.list.addAll(made);
        }
        assertEquals(1, cpu.list.get(target));
    }

    private static boolean blocked(CraftingPlan converted, Level level) {
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        return NativeSlotReplay.check(logical, converted, level, key -> 0) == null;
    }

    private CraftingPlan plan(KeyCounter stock, Map<IPatternDetails, Long> tasks) {
        return new CraftingPlan(new GenericStack(target, 1), 0, false, true, stock,
                new KeyCounter(), new KeyCounter(), tasks);
    }

    private static final class Job implements BatchJobView {
        final ListCraftingInventory waiting = new ListCraftingInventory(key -> {});
        long containers;
        @Override public Level level() { return null; }
        @Override public Iterator<BatchTaskHandle> taskIterator() { return Collections.emptyIterator(); }
        @Override public ListCraftingInventory waitingFor() { return waiting; }
        @Override public UUID craftingId() { return null; }
        @Override public void addContainerMaxItems(long count, AEKeyType type) { containers += count; }
    }
}
