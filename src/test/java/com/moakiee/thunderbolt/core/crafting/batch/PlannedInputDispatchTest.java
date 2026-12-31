package com.moakiee.thunderbolt.core.crafting.batch;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.ListCraftingInventory;
import com.moakiee.thunderbolt.api.crafting.batch.BatchDispatchMode;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;
import com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle;
import com.moakiee.thunderbolt.api.crafting.batch.IBatchCraftingProvider;
import com.moakiee.thunderbolt.api.crafting.batch.PreparedBatch;
import com.moakiee.thunderbolt.core.crafting.pattern.PlannedInputPattern;
import com.moakiee.thunderbolt.core.crafting.support.CraftingPatternDelegates;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class PlannedInputDispatchTest {
    private static final TestKey A = new TestKey("a");
    private static final TestKey B = new TestKey("b");

    @Test
    void changedInputCountsCannotRestoreAnUnexecutableAllocation() {
        assertThrows(IllegalArgumentException.class,
                () -> new PlannedInputPattern(pattern(input(2, A, B)), List.of(Map.of(A, 1L))));
        assertThrows(IllegalArgumentException.class,
                () -> new PlannedInputPattern(pattern(input(1, A, B)), List.of(Map.of(A, 1L, B, 1L))));
    }

    @Test
    void ambiguousBatchDoesNotReplayAndReturnsOnlyUntouchedCopies() throws Exception {
        for (String mode : List.of("throw", "invalid", "accounting", "simulate", "debit")) {
            var source = pattern(input(1, A));
            var planned = new PlannedInputPattern(source, List.of(Map.of(A, 1L)));
            var stock = inventory(10, 0);
            long[] progress = {10};
            int[] calls = {0};
            String[] error = {null};
            var providerType = com.moakiee.thunderbolt.api.crafting.batch.IBatchCraftingProvider.class;
            var provider = (com.moakiee.thunderbolt.api.crafting.batch.IBatchCraftingProvider)
                    java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {providerType},
                            (proxy, method, args) -> switch (method.getName()) {
                                case "getBatchCapacity" -> 10L;
                                case "getBatchDispatchMode" -> com.moakiee.thunderbolt.api.crafting.batch.BatchDispatchMode.NORMAL;
                                case "isBusy", "supportsSharedBatchInputs" -> false;
                                case "pushBatch" -> {
                                    calls[0]++;
                                    if (mode.equals("throw")) throw new IllegalStateException("accepted then failed");
                                    yield mode.equals("invalid") ? -1L : 0L;
                                }
                                default -> null;
                            });
            var schedule = new TickProviderDispatchSchedule();
            // Two providers reserve ten copies; the first receives five. Failure must leave
            // the second half available without attempting the second provider.
            var secondProvider = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {providerType}, java.lang.reflect.Proxy.getInvocationHandler(provider));
            schedule.candidates(null, Long.MIN_VALUE, source, () -> List.of(provider,
                    (appeng.api.networking.crafting.ICraftingProvider) secondProvider));
            var handle = new com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle() {
                public IPatternDetails details() { return planned; }
                public long getValue() { return progress[0]; }
                public void setValue(long value) {
                    if (mode.equals("accounting")) throw new IllegalStateException("accounting failed");
                    progress[0] = value;
                }
            };
            var job = new com.moakiee.thunderbolt.api.crafting.batch.BatchJobView() {
                public Level level() { return null; }
                public java.util.UUID craftingId() { return null; }
                public java.util.Iterator<com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle> taskIterator() {
                    return List.<com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle>of(handle).iterator();
                }
                public ListCraftingInventory waitingFor() { return new ListCraftingInventory(key -> {}); }
                public void addContainerMaxItems(long count, AEKeyType type) { }
                public void failDispatch(String reason, Throwable cause) { error[0] = reason; }
            };
            var energyType = appeng.api.networking.energy.IEnergyService.class;
            var energy = (appeng.api.networking.energy.IEnergyService)
                    java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {energyType},
                            (proxy, method, args) -> {
                                if (!method.getName().equals("extractAEPower")) return null;
                                if (mode.equals("simulate") && args[1] == Actionable.SIMULATE
                                        || mode.equals("debit") && args[1] == Actionable.MODULATE)
                                    throw new IllegalStateException("energy failure");
                                return args[0];
                            });
            var result = BatchExecutor.runBatchOnly(10, BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH, null, energy,
                    job, stock, new java.util.HashMap<>(), () -> {}, Map.of(), 10, 10, false, schedule);
            assertNotNull(error[0], mode);
            assertEquals(mode.equals("simulate") ? 0 : 1, calls[0], mode);
            assertEquals(mode.equals("simulate") ? 10 : 5, held(stock, A), mode);
            assertEquals(mode.equals("debit") ? 5 : 10, progress[0], mode);
            if (mode.equals("debit")) {
                assertEquals("AMBIGUOUS_BATCH_ENERGY_DEBIT", error[0]);
                assertEquals(5L, result.dispatchedCopies());
                assertEquals(1, result.consumedCpuOps());
            }
        }
    }

    @Test
    void dispatchSelectionKeepsSharedSeedOwnershipAndOrdinaryCopyBudgets() {
        checkProviderSelection(false);
    }

    @Test
    void preparedWinnerWithUnchangedCapacityCanPrecedeAnOrdinaryEndpoint() {
        checkProviderSelection(true);
    }

    private void checkProviderSelection(boolean prepared) {
        for (boolean shared : List.of(false, true)) {
            var source = pattern(new Input(new AEKey[]{A}, 1, false, shared ? A : null), input(1, B));
            var planned = new PlannedInputPattern(source, List.of(Map.of(A, 1L), Map.of(B, 1L)));
            var stock = inventory(shared ? 1 : 20, 20);
            var waiting = inventory(0, 0);
            var calls = new java.util.ArrayList<String>();
            var admissions = new java.util.ArrayList<String>();
            class Provider implements IBatchCraftingProvider {
                final String name;
                final long capacity;
                final BatchDispatchMode mode;
                Provider(String name, long capacity, boolean unbounded) {
                    this.name = name;
                    this.capacity = capacity;
                    this.mode = unbounded ? BatchDispatchMode.UNBOUNDED
                            : BatchDispatchMode.NORMAL;
                }
                public List<IPatternDetails> getAvailablePatterns() { return List.of(source); }
                public boolean isBusy() { return false; }
                public boolean supportsSharedBatchInputs() { return true; }
                public long getBatchCapacity(IPatternDetails details) { return capacity; }
                public BatchDispatchMode getBatchDispatchMode(IPatternDetails details) {
                    return mode;
                }
                public PreparedBatch prepareBatch(IPatternDetails details, KeyCounter[] inputs, long limit,
                        BatchJobView job) {
                    admissions.add(name + ":" + limit);
                    // Shrinking a later candidate must not move it ahead of the already ordered endpoints.
                    boolean shrink = !shared && name.equals("unbounded-tie");
                    if (!prepared || (!shrink && !name.equals(shared ? "unbounded-large" : "unbounded-small"))) {
                        return null;
                    }
                    return new PreparedBatch() {
                        public long capacity() { return shrink ? 1 : limit; }
                        public long push(long copies) {
                            calls.add(name + ":" + copies);
                            return 0;
                        }
                    };
                }
                public long pushBatch(IPatternDetails details, KeyCounter[] inputs, long copies) {
                    assertFalse(prepared && name.equals(shared ? "unbounded-large" : "unbounded-small"));
                    assertSame(source, details);
                    assertEquals(1, inputs[0].get(A));
                    assertEquals(1, inputs[1].get(B));
                    calls.add(name + ":" + copies);
                    return 0;
                }
            }
            var providers = List.<appeng.api.networking.crafting.ICraftingProvider>of(
                    new Provider("normal-large", 20, false), new Provider("unbounded-small", 3, true),
                    new Provider("unbounded-large", 5, true), new Provider("unbounded-tie", 5, true));
            var schedule = new TickProviderDispatchSchedule();
            schedule.beginTick(0);
            schedule.candidates(null, 0, source, () -> providers);
            var remaining = new long[]{20};
            var task = new BatchTaskHandle() {
                public IPatternDetails details() { return planned; }
                public long getValue() { return remaining[0]; }
                public void setValue(long value) { remaining[0] = value; }
            };
            var job = new BatchJobView() {
                public Level level() { return null; }
                public java.util.UUID craftingId() { return null; }
                public java.util.Iterator<BatchTaskHandle> taskIterator() {
                    return List.<BatchTaskHandle>of(task).iterator();
                }
                public ListCraftingInventory waitingFor() { return waiting; }
                public void addContainerMaxItems(long count, AEKeyType type) { }
            };
            var energyType = appeng.api.networking.energy.IEnergyService.class;
            var energy = (appeng.api.networking.energy.IEnergyService) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{energyType},
                    (proxy, method, args) -> method.getName().equals("extractAEPower") ? args[0] : null);
            var notifications = new java.util.ArrayList<String>();
            var policies = new java.util.ArrayList<String>();
            try (var scope = new BatchDispatchScope(schedule, job,
                    provider -> policies.add(((Provider) provider).name),
                    (provider, count) -> notifications.add(((Provider) provider).name + ":" + count))) {
                try (var deny = new BatchDispatchScope(schedule, job, provider -> false,
                        (provider, count) -> fail("Rejected provider was dispatched"))) {
                    assertEquals(0, BatchExecutor.runBatchOnly(10, BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH,
                            null, energy, job, stock, new java.util.HashMap<>(), () -> {}, Map.of(), 10, 7,
                            false, schedule).dispatchedCopies());
                    assertTrue(calls.isEmpty());
                }
                // Missing a required input still probes availability, but may not prepare a provider.
                var shortStock = inventory(1, 0);
                var skipped = BatchExecutor.runBatchOnly(10, BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH,
                        null, energy, job, shortStock, new java.util.HashMap<>(), () -> fail("dirty without input"),
                        Map.of(), 10, 7, false, schedule);
                assertTrue(skipped.sawBatchProvider());
                assertEquals(0, skipped.dispatchedCopies());
                assertTrue(admissions.isEmpty());
                assertTrue(calls.isEmpty());
                assertEquals(1, held(shortStock, A));
                assertEquals(providers.size(), policies.size());
                policies.clear();
                var result = BatchExecutor.runBatchOnly(10, BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH,
                    null, energy, job, stock, new java.util.HashMap<>(), () -> {}, Map.of(), 10, 7, false, schedule);
                assertEquals(shared ? 5 : 7, result.dispatchedCopies());
                assertEquals(calls, notifications);
                assertEquals(providers.size(), policies.size());
            }
            assertNull(schedule.scope);
            assertEquals(shared ? List.of("unbounded-large:5")
                    : List.of("unbounded-small:3", "unbounded-large:5", "unbounded-tie:5", "normal-large:7"),
                    admissions);
            assertEquals(shared ? List.of("unbounded-large:5") : List.of("unbounded-small:3", "unbounded-large:4"), calls);
            assertEquals(shared ? 15 : 13, remaining[0]);
            assertEquals(shared ? 0 : 13, held(stock, A));
            assertEquals(shared ? 15 : 13, held(stock, B));
            assertEquals(shared ? 1 : 0, held(waiting, A));
        }
    }

    @Test
    void partialReceiptThenAmbiguousOfferOrBudgetStopRefundsOnlyUntouchedInputs() {
        var details = pattern(input(1, A), input(2, B));
        var energyType = appeng.api.networking.energy.IEnergyService.class;
        var energy = (appeng.api.networking.energy.IEnergyService) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{energyType},
                (proxy, method, args) -> method.getName().equals("extractAEPower") ? args[0] : null);
        for (String mode : List.of("throw", "invalid", "budget", "dirty-failure")) {
            boolean budgetStop = mode.equals("budget") || mode.equals("dirty-failure");
            var stock = inventory(12, 24);
            var offers = new java.util.ArrayList<Long>();
            class Provider implements IBatchCraftingProvider {
                public List<IPatternDetails> getAvailablePatterns() { return List.of(details); }
                public boolean isBusy() { return false; }
                public long getBatchCapacity(IPatternDetails pattern) { return 12; }
                public long pushBatch(IPatternDetails pattern, KeyCounter[] template, long copies) {
                    offers.add(copies);
                    if (offers.size() == 1) return 1; // Three accepted, nine still unassigned.
                    if (mode.equals("throw")) throw new IllegalStateException("unknown receipt");
                    return -1;
                }
            }
            class Job implements BatchJobView, BatchTaskHandle {
                long remaining = 12;
                int dirtyCalls;
                String failure;
                public IPatternDetails details() { return details; }
                public long getValue() { return remaining; }
                public void setValue(long value) { remaining = value; }
                public Level level() { return null; }
                public java.util.UUID craftingId() { return null; }
                public java.util.Iterator<BatchTaskHandle> taskIterator() {
                    return List.<BatchTaskHandle>of(this).iterator();
                }
                public ListCraftingInventory waitingFor() { throw new AssertionError("no outputs"); }
                public void addContainerMaxItems(long count, AEKeyType type) { fail("no remainders"); }
                public void failDispatch(String reason, Throwable cause) {
                    assertNull(failure, "job failure reported twice");
                    failure = reason;
                }
                void dirty() {
                    dirtyCalls++;
                    assertEquals(9, held(stock, A), "notify only after refund");
                    assertEquals(18, held(stock, B));
                    if (mode.equals("dirty-failure")) throw new IllegalStateException("save failed");
                }
            }
            var schedule = new TickProviderDispatchSchedule();
            schedule.beginTick(0);
            schedule.candidates(null, 0, details, () -> List.of(new Provider(), new Provider(), new Provider()));
            var job = new Job();
            var result = BatchExecutor.runBatchOnly(budgetStop ? 1 : 3, BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH,
                    null, energy, job, stock, new java.util.HashMap<>(), job::dirty, Map.of(), 3, 12, false, schedule);
            assertEquals(3, result.dispatchedCopies(), mode);
            assertEquals(1, result.consumedCpuOps(), mode);
            assertEquals(9, job.remaining, mode);
            assertEquals(budgetStop ? 1 : 0, job.dirtyCalls, mode);
            assertEquals(budgetStop ? List.of(4L) : List.of(4L, 4L), offers, mode);
            assertEquals(switch (mode) {
                case "throw" -> "AMBIGUOUS_BATCH_PROVIDER_OWNERSHIP";
                case "invalid" -> "INVALID_BATCH_PROVIDER_RESULT";
                case "dirty-failure" -> "BATCH_DISPATCH_ACCOUNTING_FAILURE";
                default -> null;
            }, job.failure, mode);
            // Never re-offer the four copies with an uncertain receipt.
            assertEquals(budgetStop ? 9 : 5, held(stock, A), mode);
            assertEquals(budgetStop ? 18 : 10, held(stock, B), mode);
        }
    }

    @Test
    void fixedInputsArePaidOnceEvenIfOnlyOneCopyIsAccepted() {
        var fixed = new KeyCounter();
        var variable = new KeyCounter();
        fixed.add(A, 1);
        variable.add(B, 5);
        var inputs = new ParallelBatchCpuHelper.BulkResult(new KeyCounter[]{fixed, variable}, 5,
                new AEKey[]{A, B}, new long[]{1, 1}, new boolean[]{true, false});
        var cost = BatchPower.of(inputs);
        assertEquals(6.0, cost.cost(5));
        assertEquals(2.0, cost.cost(1));
        assertEquals(0.0, cost.cost(0));
        assertEquals(0, cost.affordable(5, 1.5));
        assertEquals(2, cost.affordable(5, 3));
        assertEquals(5, new BatchPower(1, 0).affordable(5, 1));
        assertEquals(0, new BatchPower(1, 0).affordable(5, 0));
    }

    @Test
    void concreteInputArrayCanBeWrappedWithoutChangingTheSource() {
        Input[] sourceInputs = {input(1, B, A)};
        var source = pattern(sourceInputs);
        var planned = new PlannedInputPattern(source, List.of(Map.of(A, 1L)));
        assertSame(sourceInputs, source.getInputs());
        assertSame(sourceInputs[0], source.getInputs()[0]);
        assertEquals(Input.class, source.getInputs().getClass().getComponentType());
        var inventory = inventory(1, 1);
        var extracted = ParallelBatchCpuHelper.extractPatternInputs(
                planned, inventory, null, new KeyCounter(), new KeyCounter());
        assertNotNull(extracted);
        assertEquals(1, extracted[0].get(A));
        assertEquals(1, held(inventory, B));
    }

    @Test
    void singleDispatchLeavesTheFirstCandidateForItsStrictConsumer() {
        var inventory = inventory(1, 1);
        var source = pattern(input(1, B, A));
        var planned = new PlannedInputPattern(source, List.of(Map.of(A, 1L)));
        var extracted = ParallelBatchCpuHelper.extractPatternInputs(
                planned, inventory, null, new KeyCounter(), new KeyCounter());
        assertNotNull(extracted);
        assertEquals(1, extracted[0].get(A));
        assertEquals(1, held(inventory, B));
        assertNotNull(ParallelBatchCpuHelper.extractPatternInputs(
                pattern(input(1, B)), inventory, null, new KeyCounter(), new KeyCounter()));
        assertSame(source, CraftingPatternDelegates.forProviderLookup(planned));
        assertSame(source, CraftingPatternDelegates.forBatchExecution(planned));
    }

    @Test
    void missingPlannedMaterialWaitsWithoutBorrowingASiblingAndRollsBackEarlierSlots() {
        var inventory = inventory(0, 5);
        var planned = new PlannedInputPattern(pattern(input(1, B), input(1, B, A)),
                List.of(Map.of(B, 1L), Map.of(A, 1L)));
        assertNull(ParallelBatchCpuHelper.extractPatternInputs(
                planned, inventory, null, new KeyCounter(), new KeyCounter()));
        assertEquals(5, held(inventory, B));
        assertNull(ParallelBatchCpuHelper.bulkExtract(planned, inventory, 5, false, Map.of(), null));
        assertEquals(5, held(inventory, B));
    }

    @Test
    void mixedSlotKeepsExactAmountsAcrossBulkPartialAcceptanceAndRetry() {
        for (boolean shared : List.of(false, true)) {
            var inventory = inventory(10, 20);
            var planned = new PlannedInputPattern(pattern(input(3, B, A)), List.of(Map.of(A, 1L, B, 2L)));
            var result = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 4, shared, Map.of(), null);
            assertNotNull(result);
            assertEquals(4, result.actualCopies);
            assertEquals(4, result.scaledInputs[0].get(A));
            assertEquals(8, result.scaledInputs[0].get(B));
            ParallelBatchCpuHelper.markDispatched(result, 1);
            ParallelBatchCpuHelper.reinject(result, 3, inventory);
            assertEquals(9, held(inventory, A));
            assertEquals(18, held(inventory, B));
            var retry = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 3, shared, Map.of(), null);
            assertNotNull(retry);
            assertEquals(3, retry.scaledInputs[0].get(A));
            assertEquals(6, retry.scaledInputs[0].get(B));
            ParallelBatchCpuHelper.reinject(retry, 3, inventory);
            assertEquals(9, held(inventory, A));
            assertEquals(18, held(inventory, B));
        }
    }

    @Test
    void concreteAdmissionBoundsExtractionAndRefundsRejectedOrFailedPrototypes() {
        var planned = new PlannedInputPattern(pattern(input(3, B, A)), List.of(Map.of(A, 1L, B, 2L)));
        var stock = inventory(10, 20);
        var admitted = ParallelBatchCpuHelper.withBatchCapacityLimiter(planned, stock, (prototype, copies) -> {
            assertEquals(1, prototype[0].get(A));
            assertEquals(2, prototype[0].get(B));
            assertEquals(10, copies);
            return 2;
        }, () -> ParallelBatchCpuHelper.bulkExtract(planned, stock, 10, false, Map.of(), null));
        assertNotNull(admitted);
        assertEquals(2, admitted.actualCopies);
        assertEquals(8, held(stock, A));
        assertEquals(16, held(stock, B));
        ParallelBatchCpuHelper.reinject(admitted, 2, stock);
        assertNull(ParallelBatchCpuHelper.withBatchCapacityLimiter(planned, stock, (prototype, copies) -> 0,
                () -> ParallelBatchCpuHelper.bulkExtract(planned, stock, 10, false, Map.of(), null)));
        assertEquals(10, held(stock, A));
        assertEquals(20, held(stock, B));
        assertThrows(IllegalStateException.class, () ->
                ParallelBatchCpuHelper.withBatchCapacityLimiter(planned, stock, (prototype, copies) -> {
                    throw new IllegalStateException("admission failed");
                }, () -> ParallelBatchCpuHelper.bulkExtract(planned, stock, 10, false, Map.of(), null)));
        assertEquals(10, held(stock, A));
        assertEquals(20, held(stock, B));
        assertNull(ParallelBatchCpuHelper.currentBatchCapacityLimiter(planned, stock));
    }

    @Test
    void singleCopyCannotSpendTheWholeMixedSlotOnOneAvailableKey() {
        var inventory = inventory(10, 10);
        var planned = new PlannedInputPattern(pattern(input(3, B, A)), List.of(Map.of(A, 2L, B, 1L)));
        var result = ParallelBatchCpuHelper.extractPatternInputs(
                planned, inventory, null, new KeyCounter(), new KeyCounter());
        assertNotNull(result);
        assertEquals(2, result[0].get(A));
        assertEquals(1, result[0].get(B));
    }

    @Test
    void independentSlotsKeepTheirOwnAllocationsEvenWhenBothAcceptTheSameKeys() {
        var inventory = inventory(1, 1);
        var planned = new PlannedInputPattern(pattern(input(1, A, B), input(1, A, B)),
                List.of(Map.of(B, 1L), Map.of(A, 1L)));
        var result = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 1, false, Map.of(), null);
        assertNotNull(result);
        assertEquals(1, result.scaledInputs[0].get(B));
        assertEquals(1, result.scaledInputs[1].get(A));
    }

    @Test
    void componentVariantsRemainExactButDynamicSlotsRetainNativeMatching() {
        var encoded = new TestKey("tool", "encoded");
        var plannedKey = new TestKey("tool", "planned");
        var other = new TestKey("tool", "other");
        var fuzzy = new Input(new AEKey[] {encoded}, 1, true, null);
        var inventory = inventory(0, 0);
        inventory.insert(other, 2, Actionable.MODULATE);
        var exact = new PlannedInputPattern(pattern(fuzzy), List.of(Map.of(plannedKey, 1L)));
        assertNull(ParallelBatchCpuHelper.bulkExtract(exact, inventory, 1, false, Map.of(), null));
        inventory.insert(plannedKey, 1, Actionable.MODULATE);
        var resolved = ParallelBatchCpuHelper.bulkExtract(exact, inventory, 1, false, Map.of(), null);
        assertNotNull(resolved);
        assertEquals(1, resolved.scaledInputs[0].get(plannedKey));
        assertEquals(2, held(inventory, other));
        var dynamic = new PlannedInputPattern(pattern(fuzzy), List.of(Map.of()));
        assertNotNull(ParallelBatchCpuHelper.bulkExtract(dynamic, inventory, 2, false, Map.of(), null));
    }

    @Test
    void reservedStockAndNonUnitTemplateAmountsAreRespected() {
        var inventory = inventory(10, 20);
        var units = new IPatternDetails.IInput() {
            public GenericStack[] getPossibleInputs() { return new GenericStack[] {new GenericStack(B, 2), new GenericStack(A, 2)}; }
            public long getMultiplier() { return 3; }
            public boolean isValid(AEKey key, Level level) { return key.equals(A) || key.equals(B); }
            public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var planned = new PlannedInputPattern(pattern(units), List.of(Map.of(A, 2L, B, 4L)));
        var result = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 10, false, Map.of(A, 8L), null);
        assertNotNull(result);
        assertEquals(1, result.actualCopies);
        assertEquals(8, held(inventory, A));
        assertEquals(16, held(inventory, B));
    }

    @Test
    void sharedSeedAndRemaindersAreStillAccountedOncePerAcceptedBatch() {
        var inventory = inventory(1, 8);
        var planned = new PlannedInputPattern(pattern(new Input(new AEKey[] {A}, 1, false, A), input(1, B)),
                List.of(Map.of(A, 1L), Map.of(B, 1L)));
        var result = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 8, true, Map.of(), null);
        assertNotNull(result);
        assertEquals(8, result.actualCopies);
        assertEquals(1, result.scaledInputs[0].get(A));
        ParallelBatchCpuHelper.markDispatched(result, 1);
        ParallelBatchCpuHelper.reinject(result, 7, inventory);
        assertEquals(0, held(inventory, A));
        assertEquals(7, held(inventory, B));
    }

    @Test
    void legacyTasksAndUnplannedPatternsRetainSubstitutionBehavior() {
        var source = pattern(input(1, B, A));
        assertSame(source, PlannedInputPattern.readFromTag(source, new CompoundTag(), null));
        var inventory = inventory(1, 1);
        var result = ParallelBatchCpuHelper.extractPatternInputs(source, inventory, null, new KeyCounter(), new KeyCounter());
        assertNotNull(result);
        assertEquals(1, result[0].get(B));
    }

    @Test
    void dynamicSlotFailureRestoresTheLaterExactSlotAndAllowsRetry() {
        var source = pattern(input(1, A, B), input(1, A));
        var planned = new PlannedInputPattern(source, List.of(Map.of(), Map.of(A, 1L)));
        var inventory = inventory(1, 0);
        assertNull(ParallelBatchCpuHelper.extractPatternInputs(
                planned, inventory, null, new KeyCounter(), new KeyCounter()));
        assertEquals(1, held(inventory, A));
        assertNull(ParallelBatchCpuHelper.bulkExtract(planned, inventory, 10, false, Map.of(), null));
        assertEquals(1, held(inventory, A));
        inventory.insert(B, 1, Actionable.MODULATE);
        var result = ParallelBatchCpuHelper.bulkExtract(planned, inventory, 10, false, Map.of(), null);
        assertNotNull(result);
        assertEquals(1, result.actualCopies);
        assertEquals(1, result.scaledInputs[0].get(B));
        assertEquals(1, result.scaledInputs[1].get(A));
        ParallelBatchCpuHelper.reinject(result, 1, inventory);
        assertEquals(1, held(inventory, A));
        assertEquals(1, held(inventory, B));
    }

    @Test
    void persistedMixedAllocationStillProtectsItsSiblingAfterReload() throws Exception {
        if (net.minecraftforge.fml.loading.LoadingModList.get() == null) {
            net.minecraftforge.fml.loading.LoadingModList.of(
                    List.of(),
                    List.of(),
                    new net.minecraftforge.fml.loading.EarlyLoadingException(
                            "test bootstrap", null, List.of()));
        }
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var registryField = appeng.api.stacks.AEKeyTypesInternal.class.getDeclaredField("registry");
        registryField.setAccessible(true);
        var previous = registryField.get(null);
        var forgeRegistry = newForgeKeyRegistry();
        forgeRegistry.register(new ResourceLocation("ae2lt_test", "key"), TestKey.TYPE);
        appeng.api.stacks.AEKeyTypesInternal.setRegistry(() -> forgeRegistry);
        try {
            net.minecraft.core.HolderLookup.Provider lookups =
                    new net.minecraft.core.HolderLookup.Provider() {
                        @Override
                        public <T>
                                java.util.Optional<net.minecraft.core.HolderLookup.RegistryLookup<T>> lookup(
                                        net.minecraft.resources.ResourceKey<? extends net.minecraft.core.Registry<? extends T>>
                                                key) {
                            return java.util.Optional.empty();
                        }
                    };
            var source = pattern(input(3, B, A));
            var planned = new PlannedInputPattern(source, List.of(Map.of(A, 1L, B, 2L)));
            var tag = new CompoundTag();
            planned.writeToTag(tag, lookups);
            var restored = (PlannedInputPattern) PlannedInputPattern.readFromTag(source, tag, lookups);
            assertEquals(planned.allocations(), restored.allocations());
            var inventory = inventory(4, 10);
            var result = ParallelBatchCpuHelper.bulkExtract(restored, inventory, 4, false, Map.of(), null);
            assertNotNull(result);
            assertEquals(4, result.scaledInputs[0].get(A));
            assertEquals(8, result.scaledInputs[0].get(B));
            assertEquals(2, held(inventory, B));
            var invalid = tag.copy();
            invalid.putString(PlannedInputPattern.NBT_INPUTS, "invalid");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> PlannedInputPattern.readFromTag(source, invalid, lookups));
        } finally {
            registryField.set(null, previous);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static net.minecraftforge.registries.ForgeRegistry newForgeKeyRegistry() {
        try {
            var constructor = net.minecraftforge.registries.ForgeRegistry.class.getDeclaredConstructor(
                    net.minecraftforge.registries.RegistryManager.class,
                    ResourceLocation.class,
                    net.minecraftforge.registries.RegistryBuilder.class);
            constructor.setAccessible(true);
            return (net.minecraftforge.registries.ForgeRegistry) constructor.newInstance(
                    net.minecraftforge.registries.RegistryManager.ACTIVE,
                    new ResourceLocation("ae2lt_test", "key_types"),
                    new net.minecraftforge.registries.RegistryBuilder<>());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static ListCraftingInventory inventory(long a, long b) {
        var result = new ListCraftingInventory(key -> {});
        result.insert(A, a, Actionable.MODULATE);
        result.insert(B, b, Actionable.MODULATE);
        return result;
    }
    private static long held(ListCraftingInventory inventory, AEKey key) {
        return inventory.extract(key, Long.MAX_VALUE, Actionable.SIMULATE);
    }
    private static Input input(long multiplier, AEKey... keys) { return new Input(keys, multiplier, false, null); }
    private static IPatternDetails pattern(IPatternDetails.IInput... inputs) { return new Pattern(inputs); }
    private record Pattern(IPatternDetails.IInput[] inputs) implements IPatternDetails {
        public AEItemKey getDefinition() { return null; }
        public IInput[] getInputs() { return inputs; }
        public GenericStack[] getOutputs() { return new GenericStack[0]; }
    }
    private record Input(AEKey[] keys, long multiplier, boolean fuzzy, AEKey remainder) implements IPatternDetails.IInput {
        public GenericStack[] getPossibleInputs() { return java.util.Arrays.stream(keys).map(key -> new GenericStack(key, 1)).toArray(GenericStack[]::new); }
        public long getMultiplier() { return multiplier; }
        public boolean isValid(AEKey key, Level level) { return java.util.Arrays.stream(keys).anyMatch(option -> fuzzy ? option.getPrimaryKey().equals(key.getPrimaryKey()) : option.equals(key)); }
        public AEKey getRemainingKey(AEKey key) { return remainder; }
    }
    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String primaryId;
        private final String id;

        private TestKey(String id) {
            this(id, id);
        }

        private TestKey(String primaryId, String id) {
            this.primaryId = primaryId.intern();
            this.id = id;
        }

        @Override
        public AEKeyType getType() {
            return TYPE;
        }

        @Override
        public AEKey dropSecondary() {
            return this;
        }

        @Override
        public CompoundTag toTag() {
            var tag = new CompoundTag();
            tag.putString("primary", primaryId);
            tag.putString("id", id);
            return tag;
        }

        @Override
        public Object getPrimaryKey() {
            return primaryId;
        }

        @Override
        public ResourceLocation getId() {
            return new ResourceLocation("ae2lt_test", primaryId);
        }

        @Override
        public void writeToPacket(FriendlyByteBuf data) {
        }

        @Override
        protected Component computeDisplayName() {
            return Component.literal(id);
        }

        @Override
        public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {
        }


        @Override
        public boolean equals(Object obj) {
            return obj instanceof TestKey other
                    && primaryId.equals(other.primaryId)
                    && id.equals(other.id);
        }

        @Override
        public int hashCode() {
            return 31 * primaryId.hashCode() + id.hashCode();
        }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(new ResourceLocation("ae2lt_test", "key"), TestKey.class,
                    Component.literal("test key"));
        }


        @Override public AEKey loadKeyFromTag(CompoundTag tag) { return new TestKey(tag.getString("primary"), tag.getString("id")); }

        @Override
        public AEKey readFromPacket(FriendlyByteBuf input) {
            return null;
        }
    }
}
