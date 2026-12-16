package com.moakiee.thunderbolt.core.crafting.batch;

import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;

import appeng.api.networking.crafting.ICraftingProvider;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;

/**
 * Internal integration point for CPUs that own a schedule. A provider snapshot is shared
 * between jobs, but availability and acceptance notifications belong to a single caller.
 */
public final class BatchDispatchScope implements AutoCloseable {
    private final TickProviderDispatchSchedule schedule;
    private final BatchDispatchScope previous;
    final BatchJobView job;
    final Predicate<ICraftingProvider> available;
    final ObjLongConsumer<ICraftingProvider> accepted;

    public BatchDispatchScope(TickProviderDispatchSchedule schedule, BatchJobView job,
            Predicate<ICraftingProvider> available, ObjLongConsumer<ICraftingProvider> accepted) {
        this.schedule = schedule;
        this.previous = schedule.scope;
        this.job = job;
        this.available = available;
        this.accepted = accepted;
        schedule.scope = this;
    }

    @Override
    public void close() {
        if (schedule.scope != this) throw new IllegalStateException("Batch scopes closed out of order");
        schedule.scope = previous;
    }
}
