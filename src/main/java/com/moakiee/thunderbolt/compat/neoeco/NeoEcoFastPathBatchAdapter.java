package com.moakiee.thunderbolt.compat.neoeco;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.ListCraftingInventory;
import com.moakiee.thunderbolt.core.crafting.batch.SharedBatchInputs;
import com.moakiee.thunderbolt.core.crafting.batch.SharedBatchInputPattern;
import cn.dancingsnow.neoecoae.api.me.ECOFastPathFacade;
import cn.dancingsnow.neoecoae.api.me.provider.ECOFastPathDispatchProvider;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;
import com.moakiee.thunderbolt.api.crafting.batch.BatchProviderResolver;
import com.moakiee.thunderbolt.api.crafting.batch.IBatchCraftingProvider;

/** Optional bridge for all crafting CPUs from its allocated batch contract to NeoECO's public FastPath API. */
public final class NeoEcoFastPathBatchAdapter implements BatchProviderResolver {
    @Override
    public boolean cacheResolutionAcrossTicks() { return true; }

    @Override
    public @Nullable IBatchCraftingProvider resolve(ICraftingProvider provider) {
        // prepareAllocated only accepts native providers. supports() also includes bridges
        // that require NeoECO's inventory-owned transaction and cannot use this contract.
        return provider instanceof ECOFastPathDispatchProvider ? new AdaptedProvider(provider) : null;
    }

    // The CPU lends one template. Only unchanged, self-returning keys can be owned once
    // for the whole batch. ECO may admit a prefix, so verify its physical totals before submit.
    record SharedAllocation(KeyCounter consumables, KeyCounter catalysts, KeyCounter outputs) {
        static @Nullable SharedAllocation from(IPatternDetails pattern, KeyCounter[] template) {
            var inputs = pattern.getInputs();
            if (inputs.length != template.length) return null;
            var consumables = new KeyCounter();
            var catalysts = new KeyCounter();
            var outputs = new KeyCounter();
            for (int slot = 0; slot < template.length; slot++) {
                for (var entry : template[slot]) {
                    var key = entry.getKey();
                    var remainder = inputs[slot].getRemainingKey(key);
                    boolean shared = SharedBatchInputs.isSharedInput(pattern, slot, key);
                    if (shared ? !key.equals(remainder) : remainder != null) return null;
                    var counter = shared ? catalysts : consumables;
                    counter.set(key, Math.addExact(counter.get(key), entry.getLongValue()));
                }
            }
            if (catalysts.isEmpty()) return null;
            for (var output : pattern.getOutputs()) {
                if (pattern instanceof SharedBatchInputPattern explicit
                        && explicit.sharedBatchOutputAmount(output.what()) > 0) return null;
                outputs.set(output.what(), Math.addExact(outputs.get(output.what()), output.amount()));
            }
            return new SharedAllocation(consumables, catalysts, outputs);
        }

        KeyCounter inputs(long copies) {
            var total = new KeyCounter();
            total.addAll(catalysts);
            for (var entry : consumables) {
                var key = entry.getKey();
                total.set(key, Math.addExact(total.get(key), Math.multiplyExact(copies, entry.getLongValue())));
            }
            return total;
        }

        private static boolean matches(KeyCounter expected, java.util.List<GenericStack> actual) {
            for (var stack : actual) {
                if (stack.amount() <= 0 || stack.amount() > expected.get(stack.what())) return false;
                expected.remove(stack.what(), stack.amount());
            }
            expected.removeZeros();
            return expected.isEmpty();
        }

        boolean matches(long copies, java.util.List<GenericStack> inputs, java.util.List<GenericStack> returns) {
            var remaining = new KeyCounter();
            remaining.addAll(catalysts);
            return matches(inputs(copies), inputs) && matches(remaining, returns);
        }
    }

    static final class AdaptedProvider implements IBatchCraftingProvider {
        private final ICraftingProvider delegate;
        // Capability identity is stable; ordinary fallback is only valid for its physical tick.
        private final Set<IPatternDetails> ordinaryPatterns =
                Collections.newSetFromMap(new IdentityHashMap<>());

        AdaptedProvider(ICraftingProvider delegate) {
            this.delegate = delegate;
        }

        private long dispatchTick = Long.MIN_VALUE;

        @Override
        public void beginDispatchTick(long tick) {
            if (dispatchTick == tick) return;
            dispatchTick = tick;
            ordinaryPatterns.clear();
        }

        @Override
        public java.util.List<IPatternDetails> getAvailablePatterns() {
            return delegate.getAvailablePatterns();
        }

        @Override
        public boolean isBusy() {
            return delegate.isBusy();
        }

        @Override
        public boolean supportsSharedBatchInputs() {
            return true;
        }

        @Override
        public long getBatchCapacity(IPatternDetails details) {
            // NeoECO performs the authoritative recipe, cache, coolant and lane checks while
            // preparing the concrete allocated batch below.
            if (delegate.isBusy()) return 0L;
            return ordinaryPatterns.contains(details) ? 1L : Long.MAX_VALUE;
        }

        @Override
        public long pushBatch(IPatternDetails details, KeyCounter[] oneCopy, long maxCraft) {
            // Allocated FastPath requires a current job. Leave ownership with context-free callers.
            return Math.max(0L, maxCraft);
        }

        @Override
        public long pushBatch(IPatternDetails details, KeyCounter[] oneCopy, long maxCraft, BatchJobView job) {
            if (maxCraft <= 0L) {
                return 0L;
            }
            var prepared = SharedBatchInputs.hasSharedInputs(details)
                    ? prepareShared(details, oneCopy, maxCraft, job)
                    : ECOFastPathFacade.prepareAllocated(
                            delegate, details, oneCopy, maxCraft, job.level(), job.craftingId());
            if (prepared == null) {
                return pushSingleCopy(details, oneCopy, maxCraft, job.craftingId());
            }

            long offered = prepared.craftCount();
            // An indeterminate submission propagates to the executor so the job stops
            // without refunding inputs whose ownership may have crossed the API boundary.
            boolean accepted = prepared.submit(amount -> new ECOFastPathFacade.Reservation() {
                @Override
                public void commit() {
                }

                @Override
                public void refund() {
                }
            });
            if (accepted) {
                return maxCraft - offered;
            }
            return pushSingleCopy(details, oneCopy, maxCraft, job.craftingId());
        }

        private @Nullable ECOFastPathFacade.PreparedBatch prepareShared(
                IPatternDetails details, KeyCounter[] oneCopy, long maxCraft, BatchJobView job) {
            try {
                var allocation = SharedAllocation.from(details, oneCopy);
                if (allocation == null) return null;
                var ledger = new ListCraftingInventory(ignored -> {});
                ledger.list.addAll(allocation.inputs(maxCraft));
                var batch = ECOFastPathFacade.prepare(delegate, details, oneCopy, allocation.outputs(),
                        allocation.catalysts(), ledger, maxCraft, 0, null, job.level(), job.craftingId());
                if (batch == null || batch.craftCount() <= 0 || batch.craftCount() > maxCraft
                        || !allocation.matches(batch.craftCount(), batch.inputTotal(), batch.remainders())) return null;
                return batch;
            } catch (ArithmeticException overflow) {
                return null;
            }
        }

        private long pushSingleCopy(IPatternDetails details, KeyCounter[] oneCopy, long maxCraft,
                java.util.UUID craftingId) {
            // Do not extract and refund a full batch again for every subsequent single copy.
            // Capacity 1 sends later visits through the CPU's ordinary bulk-extraction path.
            ordinaryPatterns.add(details);
            // A declined batch must still get the ordinary attempt before BatchExecutor
            // blocks this provider.
            // pushPattern takes ownership; the batch template itself is borrowed read-only.
            var inputs = new KeyCounter[oneCopy.length];
            for (int slot = 0; slot < oneCopy.length; slot++) {
                inputs[slot] = new KeyCounter();
                inputs[slot].addAll(oneCopy[slot]);
            }
            return NeoEcoFastPathCompat.pushPattern(delegate, details, inputs, craftingId)
                    ? maxCraft - 1L : maxCraft;
        }
    }
}
