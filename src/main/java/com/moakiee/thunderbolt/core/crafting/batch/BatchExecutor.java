package com.moakiee.thunderbolt.core.crafting.batch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import appeng.api.config.Actionable;
import appeng.api.config.PowerMultiplier;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.ListCraftingInventory;
import appeng.me.service.CraftingService;

import com.moakiee.thunderbolt.api.crafting.batch.BatchDispatchMode;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;
import com.moakiee.thunderbolt.api.crafting.batch.BatchProviderAdapter;
import com.moakiee.thunderbolt.api.crafting.batch.IBatchCraftingProvider;
import com.moakiee.thunderbolt.api.crafting.batch.PreparedBatch;
import com.moakiee.thunderbolt.core.crafting.batch.BatchCopyLimitPattern;
import com.moakiee.thunderbolt.core.crafting.support.CraftingPatternDelegates;

public final class BatchExecutor {
    private static final Set<String> REPORTED_SHARED_SEMANTIC_MISMATCHES =
            ConcurrentHashMap.newKeySet();
    private static final java.util.Comparator<EligibleProvider> CAPACITY_ORDER = java.util.Comparator
            .comparing((EligibleProvider provider) -> provider.mode() != BatchDispatchMode.UNBOUNDED)
            .thenComparingLong(EligibleProvider::capacity);

    private BatchExecutor() {
    }

    /**
     * Patterns matching this rule are skipped by the batch dispatcher (they are handled by another
     * path). Decoupled from content: the host mod installs the rule during setup (e.g. to exclude
     * its host-specific pattern type). Defaults to "skip nothing" so the lib works standalone.
     */
    private static volatile Predicate<IPatternDetails> skipRule = details -> false;
    private static volatile Predicate<IPatternDetails> batchEligibleRule = details -> true;

    /** Adds a pattern skip rule. Registered rules are combined with logical OR. */
    public static synchronized void registerSkipRule(Predicate<IPatternDetails> rule) {
        Objects.requireNonNull(rule, "rule");
        var previous = skipRule;
        skipRule = details -> previous.test(details) || rule.test(details);
    }

    /**
     * Adds a pattern eligibility rule. Registered rules are combined with logical AND, so one
     * integration cannot silently relax another integration's restriction.
     */
    public static synchronized void registerBatchEligibilityRule(
            Predicate<IPatternDetails> rule) {
        Objects.requireNonNull(rule, "rule");
        var previous = batchEligibleRule;
        batchEligibleRule = details -> previous.test(details) && rule.test(details);
    }

    static boolean shouldSkip(IPatternDetails details) {
        return skipRule.test(details);
    }

    static boolean isBatchEligible(IPatternDetails details) {
        return batchEligibleRule.test(details);
    }

    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty) {
        return runBatchOnly(remainingOps, accountingMode, cs, es, job, inv,
                batchedByTask, markDirty, Map.of());
    }

    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty,
                                              Map<appeng.api.stacks.AEKey, Long> reservedStock) {
        return runBatchOnly(
                remainingOps,
                accountingMode,
                cs,
                es,
                job,
                inv,
                batchedByTask,
                markDirty,
                reservedStock,
                Integer.MAX_VALUE,
                Long.MAX_VALUE);
    }

    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty,
                                              Map<appeng.api.stacks.AEKey, Long> reservedStock,
                                              int maxBatchOps,
                                              long maxCopies) {
        return runBatchOnly(
                remainingOps,
                accountingMode,
                cs,
                es,
                job,
                inv,
                batchedByTask,
                markDirty,
                reservedStock,
                maxBatchOps,
                maxCopies,
                false,
                null);
    }

    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty,
                                              Map<appeng.api.stacks.AEKey, Long> reservedStock,
                                              int maxBatchOps,
                                              long maxCopies,
                                              boolean unboundedCpuBatch) {
        return runBatchOnly(
                remainingOps,
                accountingMode,
                cs,
                es,
                job,
                inv,
                batchedByTask,
                markDirty,
                reservedStock,
                maxBatchOps,
                maxCopies,
                unboundedCpuBatch,
                null);
    }

    /** Uses the global {@link com.moakiee.thunderbolt.api.crafting.batch.BatchProviderAdapters} registry. */
    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty,
                                              Map<appeng.api.stacks.AEKey, Long> reservedStock,
                                              int maxBatchOps,
                                              long maxCopies,
                                              boolean unboundedCpuBatch,
                                              TickProviderDispatchSchedule dispatchSchedule) {
        return runBatchOnly(remainingOps, accountingMode, cs, es, job, inv, batchedByTask,
                markDirty, reservedStock, maxBatchOps, maxCopies, unboundedCpuBatch,
                dispatchSchedule, null);
    }

    /** A null adapter selects global lookup; a non-null adapter replaces it for this call. */
    public static BatchRunResult runBatchOnly(int remainingOps,
                                              BatchCpuAccounting.Mode accountingMode,
                                              CraftingService cs,
                                              IEnergyService es,
                                              BatchJobView job,
                                              ListCraftingInventory inv,
                                              Map<IPatternDetails, IdentityHashMap<ICraftingProvider, Boolean>> batchedByTask,
                                              Runnable markDirty,
                                              Map<appeng.api.stacks.AEKey, Long> reservedStock,
                                              int maxBatchOps,
                                              long maxCopies,
                                              boolean unboundedCpuBatch,
                                              TickProviderDispatchSchedule dispatchSchedule,
                                              BatchProviderAdapter providerAdapter) {
        if (job == null) return BatchRunResult.EMPTY;

        var hooks = dispatchSchedule == null ? null : dispatchSchedule.scope;
        if (hooks != null && hooks.job != job) hooks = null;
        var taskIter = job.taskIterator();
        if (!taskIter.hasNext()) return BatchRunResult.EMPTY;

        long totalPushed = 0;
        int consumedOps = 0;
        int opsBudget = remainingOps;
        long copiesBudget = Math.max(0L, maxCopies);
        maxBatchOps = Math.max(1, maxBatchOps);
        if (opsBudget <= 0 || copiesBudget <= 0) return BatchRunResult.EMPTY;
        if (accountingMode == null) accountingMode = BatchCpuAccounting.Mode.LINEAR;
        boolean dirty = false;
        boolean sawBatchProvider = false;

        var batchProviders = dispatchSchedule != null
                ? dispatchSchedule.batchProviders() : new BatchProviderResolutionCache();

        while (taskIter.hasNext()) {
            var task = taskIter.next();
            long taskValue = task.getValue();
            if (taskValue <= 0) {
                taskIter.remove();
                continue;
            }

            var details = task.details();
            var executionDetails = CraftingPatternDelegates.forBatchExecution(details);
            if (shouldSkip(executionDetails)) {
                continue;
            }
            if (!isBatchEligible(executionDetails)) {
                continue;
            }
            boolean hasSharedInputs = SharedBatchInputs.hasSharedInputs(details);

            var providerPattern = CraftingPatternDelegates.forProviderLookup(details);
            var perTaskBatched = batchedByTask.get(details);
            ArrayList<EligibleProvider> eligible = null;
            IBatchCraftingProvider sharedBatch = null;
            ICraftingProvider sharedIdentity = null;
            BatchDispatchMode sharedMode = null;
            boolean hasUnboundedProvider = false;
            long availableBatchCapacity = 0;
            var providerCandidates = dispatchSchedule != null
                    ? dispatchSchedule.candidates(cs, providerPattern, providerPattern)
                    : cs.getProviders(providerPattern);
            for (var provider : providerCandidates) {
                if (hooks != null && !hooks.available.test(provider)) continue;
                IBatchCraftingProvider batch = batchProviders.resolve(
                        provider, executionDetails, job, providerAdapter);
                if (batch == null) continue;
                sawBatchProvider = true;
                if (perTaskBatched != null && perTaskBatched.containsKey(provider)) continue;
                long capacity;
                BatchDispatchMode dispatchMode;
                try {
                    if (hasSharedInputs && !batch.supportsSharedBatchInputs()) continue;
                    capacity = batch.getBatchCapacity(executionDetails);
                    dispatchMode = batch.getBatchDispatchMode(executionDetails);
                } catch (Throwable t) {
                    appeng.core.AELog.warn("[thunderbolt] IBatchCraftingProvider %s threw while reporting capacity; blocking this pattern for the current tick. %s",
                            batch, t);
                    if (dispatchSchedule != null) {
                        dispatchSchedule.recordFailure(providerPattern, provider);
                    }
                    continue;
                }
                // Capacity has a three-state meaning:
                //   0: unavailable/busy (the ordinary path independently observes isBusy());
                //   1: ordinary single-copy provider, let the CPU's bulk-extract/single-push
                //      path handle it without paying BatchExecutor's per-copy bookkeeping;
                //  >1: a real batch candidate.
                //
                // In particular, providers with a disabled batch feature commonly report 1.
                // Treating that as a one-copy batch would bypass pushBulkForTask and repeat batch
                // extraction, template cloning, power simulation and output registration for
                // every physical dispatch.
                if (!usesBatchPath(capacity)) continue;
                if (dispatchMode == null) {
                    dispatchMode = BatchDispatchMode.NORMAL;
                }
                if (hasSharedInputs) {
                    // A reusable seed has a single owner. Still query every provider,
                    // but materialize only the winner, even for increasing capacities.
                    if (sharedBatch == null || betterSharedProvider(
                            dispatchMode, capacity, sharedMode, availableBatchCapacity)) {
                        sharedBatch = batch;
                        sharedIdentity = provider;
                        sharedMode = dispatchMode;
                        availableBatchCapacity = capacity;
                    }
                    continue;
                }
                if (eligible == null) {
                    eligible = new ArrayList<>();
                }
                eligible.add(new EligibleProvider(batch, provider, capacity, dispatchMode, null));
                hasUnboundedProvider |= dispatchMode == BatchDispatchMode.UNBOUNDED;
                availableBatchCapacity = saturatingAdd(availableBatchCapacity, capacity);
            }
            if (sharedBatch != null) {
                eligible = new ArrayList<>(1);
                eligible.add(new EligibleProvider(sharedBatch, sharedIdentity, availableBatchCapacity, sharedMode, null));
                hasUnboundedProvider = sharedMode == BatchDispatchMode.UNBOUNDED;
            }
            if (eligible == null) continue;

            long copyBudget = hasUnboundedProvider
                    || unboundedCpuBatch
                    || accountingMode == BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH
                    ? copiesBudget
                    : BatchCpuAccounting.maxCopiesForBatch(
                            opsBudget, maxBatchOps, copiesBudget, accountingMode);
            if (copyBudget <= 0) {
                if (dirty) markDirty.run();
                return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
            }

            long budget = Math.min(Math.min(taskValue, availableBatchCapacity), copyBudget);
            if (details instanceof BatchCopyLimitPattern limited) {
                budget = Math.min(budget, Math.max(1L, limited.maxBatchCopies()));
            }
            if (budget <= 0) continue;

            var admission = new BatchAdmission(eligible, executionDetails, job);
            ParallelBatchCpuHelper.BulkResult result;
            try (var scope = ParallelBatchCpuHelper.limitBatchCapacity(details, inv, admission)) {
                result = ParallelBatchCpuHelper.bulkExtract(details, inv, budget, true, reservedStock, job.level());
            }
            if (result == null) {
                continue;
            }
            // A host may supply a complete extraction without consulting the limiter.
            admission.ensureOrdered();
            eligible.removeIf(provider -> provider.capacity() <= 0L);
            if (result.hasSharedInputs() && !hasSharedInputs) {
                eligible.removeIf(provider -> !provider.provider().supportsSharedBatchInputs());
                if (eligible.isEmpty()) {
                    ParallelBatchCpuHelper.reinject(result, result.actualCopies, inv);
                    continue;
                }
                if (eligible.size() > 1) {
                    retainBestSharedProvider(eligible);
                }
            }
            if (!sharedBatchSemanticsMatch(details, executionDetails, result)) {
                ParallelBatchCpuHelper.reinject(result, result.actualCopies, inv);
                reportSharedSemanticMismatch(details, executionDetails, eligible);
                continue;
            }

            long realCraft = result.actualCopies;
            var power = BatchPower.of(result);
            long affordable;
            try {
                double availablePower = es.extractAEPower(
                        power.cost(realCraft), Actionable.SIMULATE, PowerMultiplier.CONFIG);
                affordable = power.affordable(realCraft, availablePower);
            } catch (RuntimeException failure) {
                ParallelBatchCpuHelper.reinject(result, realCraft, inv);
                job.failDispatch("BATCH_POWER_SIMULATION_FAILURE", failure);
                return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
            }
            if (affordable < realCraft) {
                ParallelBatchCpuHelper.reinject(result, realCraft - affordable, inv);
                if (affordable == 0) {
                    if (dirty) markDirty.run();
                    return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
                }
                realCraft = affordable;
            }

            long initialRealCraft = realCraft;
            long leftover = realCraft;
            KeyCounter[] oneCopy = null;
            boolean reportingFailure = false;
            boolean settled = false;

            try {
                for (int i = 0; i < eligible.size() && leftover > 0; i++) {
                    var eligibleProvider = eligible.get(i);
                    var batch = eligibleProvider.provider();
                    boolean unbounded = unboundedCpuBatch
                            || eligibleProvider.mode() == BatchDispatchMode.UNBOUNDED;
                    long sliceCap = unbounded
                            || accountingMode == BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH
                            ? copiesBudget
                            : BatchCpuAccounting.maxCopiesForBatch(
                                    opsBudget, maxBatchOps, copiesBudget, accountingMode);
                    if (sliceCap <= 0) break;
                    long slice;
                    if (unbounded) {
                        slice = leftover;
                    } else {
                        int remainingProviders = eligible.size() - i;
                        slice = Math.max(1L, leftover / remainingProviders);
                    }
                    slice = Math.min(slice, leftover);
                    slice = Math.min(slice, sliceCap);
                    slice = Math.min(slice, eligibleProvider.capacity());

                    // Prepared endpoints already own their admission state. Build the
                    // ordinary template only if a non-prepared endpoint gets a slice.
                    if (eligibleProvider.prepared() == null && oneCopy == null) {
                        oneCopy = ParallelBatchCpuHelper.cloneSingleCopy(result);
                    }
                    long subLeftover;
                    try {
                        subLeftover = eligibleProvider.prepared() != null
                                ? eligibleProvider.prepared().push(slice)
                                : batch.pushBatch(executionDetails, oneCopy, slice, job);
                    } catch (Throwable t) {
                        // The provider may already own the whole slice. Only untouched copies
                        // are returned by finally; never replay this ambiguous submission.
                        leftover -= slice;
                        reportingFailure = true;
                        job.failDispatch("AMBIGUOUS_BATCH_PROVIDER_OWNERSHIP", t);
                        return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
                    }
                    if (subLeftover < 0 || subLeftover > slice) {
                        leftover -= slice;
                        reportingFailure = true;
                        job.failDispatch("INVALID_BATCH_PROVIDER_RESULT",
                                new IllegalStateException("leftover=" + subLeftover + ", slice=" + slice));
                        return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
                    }

                    long dispatched = slice - subLeftover;
                    if (dispatched <= 0) {
                        if (dispatchSchedule != null) {
                            dispatchSchedule.recordFailure(providerPattern, eligibleProvider.identity());
                        }
                        continue;
                    }
                    leftover -= dispatched;
                    if (dispatchSchedule != null) {
                        dispatchSchedule.recordSuccess(providerPattern, eligibleProvider.identity());
                    }

                    if (hooks != null) hooks.accepted.accept(eligibleProvider.identity(), dispatched);
                    // A debit failure cannot undo a confirmed delivery. Complete the receipt
                    // before stopping the job, without charging or offering the slice twice.
                    RuntimeException debitFailure = null;
                    try {
                        es.extractAEPower(power.cost(dispatched), Actionable.MODULATE, PowerMultiplier.CONFIG);
                    } catch (RuntimeException failure) {
                        debitFailure = failure;
                    }
                    ParallelBatchCpuHelper.registerExpectedOutputs(job, details, result, dispatched);
                    dirty = true;

                    int opsCost = unbounded
                            || accountingMode == BatchCpuAccounting.Mode.SUCCESSFUL_DISPATCH
                            ? 1
                            : BatchCpuAccounting.cpuOpsForCopies(dispatched, accountingMode);
                    consumedOps += opsCost;
                    opsBudget -= opsCost;

                    long newValue = task.getValue() - dispatched;
                    task.setValue(newValue);
                    totalPushed = saturatingAdd(totalPushed, dispatched);
                    copiesBudget -= dispatched;

                    if (initialRealCraft > 1) {
                        if (perTaskBatched == null) {
                            perTaskBatched = batchedByTask.computeIfAbsent(details, key -> new IdentityHashMap<>());
                        }
                        perTaskBatched.put(eligibleProvider.identity(), Boolean.TRUE);
                    }

                    if (newValue <= 0) taskIter.remove();
                    if (debitFailure != null) {
                        reportingFailure = true;
                        job.failDispatch("AMBIGUOUS_BATCH_ENERGY_DEBIT", debitFailure);
                        return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
                    }
                    if (opsBudget <= 0 || copiesBudget <= 0) {
                        // Settle before notifying the host, even if markDirty reenters the CPU.
                        settled = true;
                        settleBatchInputs(result, initialRealCraft, leftover, inv);
                        if (dirty) markDirty.run();
                        return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
                    }
                    if (newValue <= 0) break;
                }

            } catch (RuntimeException failure) {
                // A job may use the default throwing handler. Never invoke it twice for one slice.
                if (reportingFailure) throw failure;
                job.failDispatch("BATCH_DISPATCH_ACCOUNTING_FAILURE", failure);
                return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
            } finally {
                if (!settled) settleBatchInputs(result, initialRealCraft, leftover, inv);
            }
        }

        if (dirty) markDirty.run();
        return new BatchRunResult(totalPushed, consumedOps, sawBatchProvider);
    }

    /** Only order candidates once a concrete input copy exists. Capacity reports
     * still run for every candidate, even on a tick with insufficient stock. */
    private static final class BatchAdmission implements ParallelBatchCpuHelper.BatchCapacityLimiter {
        private final ArrayList<EligibleProvider> providers;
        private final IPatternDetails details;
        private final BatchJobView job;
        private boolean ordered;

        BatchAdmission(ArrayList<EligibleProvider> providers, IPatternDetails details, BatchJobView job) {
            this.providers = providers;
            this.details = details;
            this.job = job;
        }

        void ensureOrdered() {
            // Unbounded first, then smaller capacities first. Admission may shrink
            // capacities, but must never reorder dispatch after the first probe.
            if (ordered) return;
            if (providers.size() > 1) providers.sort(CAPACITY_ORDER);
            ordered = true;
        }

        @Override
        public long limit(KeyCounter[] prototype, long availableCopies) {
            ensureOrdered();
            long preparedCapacity = 0;
            for (int i = 0; i < providers.size(); i++) {
                var candidate = providers.get(i);
                long capacity = Math.min(candidate.capacity(), availableCopies);
                PreparedBatch prepared = null;
                try {
                    prepared = candidate.provider().prepareBatch(details, prototype, capacity, job);
                    if (prepared != null) {
                        capacity = Math.min(capacity, Math.max(0L, prepared.capacity()));
                    }
                } catch (Throwable failure) {
                    appeng.core.AELog.warn("[thunderbolt] Batch admission failed before bulk extraction: %s", failure);
                    capacity = 0;
                }
                if (prepared != candidate.prepared() || capacity != candidate.capacity()) {
                    providers.set(i, new EligibleProvider(candidate.provider(),
                            candidate.identity(), capacity, candidate.mode(), prepared));
                }
                preparedCapacity = saturatingAdd(preparedCapacity, capacity);
            }
            return preparedCapacity;
        }
    }

    /**
     * The stock for the whole batch was already extracted. Each submission immediately
     * reduces leftover, including a slice whose ownership became uncertain. Only this
     * CPU owns the scaled counters, so debit them once before refunding the untouched
     * tail. Provider notifications, power and expected outputs stay per submission.
     */
    private static void settleBatchInputs(ParallelBatchCpuHelper.BulkResult result,
                                          long admitted, long leftover, ListCraftingInventory inv) {
        try {
            ParallelBatchCpuHelper.markDispatched(result, admitted - leftover);
        } finally {
            if (leftover > 0) ParallelBatchCpuHelper.reinject(result, leftover, inv);
        }
    }

    private static long saturatingAdd(long left, long right) {
        if (right <= 0) return left;
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    static boolean sharedBatchSemanticsMatch(
            IPatternDetails taskDetails,
            IPatternDetails executionDetails,
            ParallelBatchCpuHelper.BulkResult result) {
        if (!result.hasSharedInputs()) return true;

        for (int slot = 0; slot < result.sharedPerBatch.length; slot++) {
            for (var entry : result.sharedPerBatch[slot]) {
                if (!SharedBatchInputs.isSharedInput(
                        executionDetails, slot, entry.getKey())) {
                    return false;
                }
            }
        }

        var taskOutputs = outputAmounts(taskDetails);
        var executionOutputs = outputAmounts(executionDetails);
        if (!taskOutputs.equals(executionOutputs)) return false;

        for (var output : taskOutputs.entrySet()) {
            long taskShared = sharedOutputAmount(
                    taskDetails, output.getKey(), output.getValue());
            long executionShared = sharedOutputAmount(
                    executionDetails, output.getKey(), output.getValue());
            if (taskShared != executionShared) return false;
        }
        return true;
    }

    private static Map<AEKey, Long> outputAmounts(IPatternDetails details) {
        var result = new HashMap<AEKey, Long>();
        for (var output : details.getOutputs()) {
            if (output.what() != null && output.amount() > 0) {
                result.merge(output.what(), output.amount(), BatchExecutor::saturatingAdd);
            }
        }
        return result;
    }

    private static long sharedOutputAmount(
            IPatternDetails details, AEKey outputKey, long totalOutput) {
        if (!(details instanceof SharedBatchInputPattern shared)) return 0L;
        return Math.min(totalOutput, Math.max(0L, shared.sharedBatchOutputAmount(outputKey)));
    }

    private static void reportSharedSemanticMismatch(
            IPatternDetails taskDetails,
            IPatternDetails executionDetails,
            Iterable<EligibleProvider> providers) {
        var providerTypes = new java.util.TreeSet<String>();
        for (var provider : providers) {
            providerTypes.add(provider.identity().getClass().getName());
        }
        var key = taskDetails.getClass().getName() + " -> "
                + executionDetails.getClass().getName() + " -> " + providerTypes;
        if (REPORTED_SHARED_SEMANTIC_MISMATCHES.add(key)) {
            appeng.core.AELog.warn(
                    "[thunderbolt] Blocking shared-input batch because task, execution and provider semantics disagree. task=%s execution=%s providers=%s",
                    taskDetails.getClass().getName(),
                    executionDetails.getClass().getName(),
                    providerTypes);
        }
    }

    static boolean usesBatchPath(long capacity) {
        return capacity > 1L;
    }

    /** Same winner as the stable unbounded-first, largest-capacity sort, without sorting losers. */
    static void retainBestSharedProvider(ArrayList<EligibleProvider> eligible) {
        if (eligible.size() <= 1) return;
        var best = eligible.getFirst();
        for (int i = 1; i < eligible.size(); i++) {
            var candidate = eligible.get(i);
            if (betterSharedProvider(candidate.mode(), candidate.capacity(), best.mode(), best.capacity())) {
                best = candidate;
            }
        }
        eligible.clear();
        eligible.add(best);
    }

    private static boolean betterSharedProvider(BatchDispatchMode mode, long capacity,
                                                BatchDispatchMode bestMode, long bestCapacity) {
        boolean unbounded = mode == BatchDispatchMode.UNBOUNDED;
        boolean bestUnbounded = bestMode == BatchDispatchMode.UNBOUNDED;
        return unbounded != bestUnbounded ? unbounded : capacity > bestCapacity;
    }

    record EligibleProvider(IBatchCraftingProvider provider, ICraftingProvider identity,
                                    long capacity, BatchDispatchMode mode, PreparedBatch prepared) {
    }

    public record BatchRunResult(long dispatchedCopies, int consumedCpuOps, boolean sawBatchProvider) {
        public static final BatchRunResult EMPTY = new BatchRunResult(0L, 0, false);

        public boolean shouldRetryBatchThisTick() {
            return dispatchedCopies > 0;
        }
    }
}
