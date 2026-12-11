package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.crafting.inv.ChildCraftingSimulationState;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;

import org.junit.jupiter.api.Test;

class FastCraftingPlannerCatalogCacheTest {
    private static final AEKey PAPER = new TestKey("paper", "");
    private static final AEKey PAPER_V1 = new TestKey("paper", "v1");
    private static final AEKey PAPER_V2 = new TestKey("paper", "v2");
    private static final AEKey IRON = new TestKey("iron", "");

    @Test
    void revisionChangesInvalidateIncrementallyAndSupportEmptyCatalogAndImmutableOldSnapshot() {
        var revision = new AtomicLong(1L);
        var scans = new AtomicInteger();
        var catalog = new AtomicReference<Set<AEKey>>(orderedSet(PAPER, PAPER_V1, IRON));
        var service = revisionedService(revision::get, () -> {
            scans.incrementAndGet();
            return catalog.get();
        }, Map.of());

        var first = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        List<AEKey> oldPaperSnapshot = first.get(PAPER.dropSecondary());
        assertEquals(List.of(PAPER, PAPER_V1), oldPaperSnapshot);
        assertEquals(List.of(IRON), first.get(IRON.dropSecondary()));
        assertEquals(1, scans.get());

        // Same revision reuses cached snapshot across new planner instances.
        var second = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1), second.get(PAPER.dropSecondary()));
        assertEquals(1, scans.get());

        // Add variant + bump revision -> rebuilds once; previous snapshot remains immutable and intact.
        catalog.set(orderedSet(PAPER, PAPER_V1, PAPER_V2));
        revision.incrementAndGet();
        var third = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1, PAPER_V2), third.get(PAPER.dropSecondary()));
        assertEquals(List.of(), third.get(IRON.dropSecondary()));
        assertEquals(2, scans.get());
        assertEquals(List.of(PAPER, PAPER_V1), oldPaperSnapshot);
        assertThrows(UnsupportedOperationException.class, () -> oldPaperSnapshot.add(IRON));

        // Remove all -> empty catalog cached cleanly.
        catalog.set(Set.of());
        revision.incrementAndGet();
        var fourth = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(), fourth.get(PAPER.dropSecondary()));
        var fifth = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(), fifth.get(PAPER.dropSecondary()));
        assertEquals(3, scans.get());
    }

    @Test
    void localByproductsStayPrivateToOnePlanningInstance() {
        var revision = new AtomicLong(1L);
        var scans = new AtomicInteger();
        var service = revisionedService(revision::get, () -> {
            scans.incrementAndGet();
            return orderedSet(PAPER, IRON);
        }, Map.of());

        var first = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        first.beginPass();
        assertEquals(List.of(PAPER), first.get(PAPER.dropSecondary()));
        first.addByproduct(PAPER_V2);
        assertTrue(first.hasLateByproducts());
        first.beginPass();
        assertEquals(List.of(PAPER, PAPER_V2), first.get(PAPER.dropSecondary()));

        var second = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER), second.get(PAPER.dropSecondary()));
        assertFalse(second.hasLateByproducts());
        assertEquals(1, scans.get());
    }

    @Test
    void concurrentReadsAcrossTwoAlternatingServicesScanEachNetworkOnceAndIsolateByproducts() throws Exception {
        var scansA = new AtomicInteger();
        var scansB = new AtomicInteger();
        var serviceA = revisionedService(() -> 7L, () -> {
            scansA.incrementAndGet();
            return orderedSet(PAPER, PAPER_V1);
        }, Map.of());
        var serviceB = revisionedService(() -> 7L, () -> {
            scansB.incrementAndGet();
            return orderedSet(PAPER, IRON);
        }, Map.of());

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            for (int task = 0; task < 16; task++) {
                final int id = task;
                futures.add(pool.submit((Callable<Void>) () -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    AEKey localByproduct = new TestKey("paper", "thread-" + id);
                    for (int round = 0; round < 64; round++) {
                        boolean useA = ((id + round) & 1) == 0;
                        ICraftingService svc = useA ? serviceA : serviceB;
                        var index = new FastCraftingPlanner.PrimaryIdentityCraftables(svc, null);
                        List<AEKey> nativePaper = index.get(PAPER.dropSecondary());
                        assertEquals(useA ? List.of(PAPER, PAPER_V1) : List.of(PAPER), nativePaper);
                        if ((round & 7) == 0) {
                            index.addByproduct(localByproduct);
                            List<AEKey> withLocal = index.get(PAPER.dropSecondary());
                            assertTrue(withLocal.contains(localByproduct));
                        }
                        if (!useA) {
                            assertEquals(List.of(IRON), index.get(IRON.dropSecondary()));
                        } else {
                            assertEquals(List.of(), index.get(IRON.dropSecondary()));
                        }
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Void> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, scansA.get());
        assertEquals(1, scansB.get());
    }

    @Test
    void midScanRevisionChangeDoesNotPublishStaleSnapshot() {
        var revision = new AtomicLong(1L);
        var scans = new AtomicInteger();
        var service = revisionedService(revision::get, () -> {
            int attempt = scans.incrementAndGet();
            if (attempt == 1) {
                revision.incrementAndGet(); // mutate during first scan
                return orderedSet(PAPER);
            }
            return orderedSet(PAPER, PAPER_V1);
        }, Map.of());

        var first = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER), first.get(PAPER.dropSecondary()));
        assertEquals(1, scans.get());

        // Because revision changed mid-scan, snapshot was not published; next lookup rescans and publishes.
        var second = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1), second.get(PAPER.dropSecondary()));
        assertEquals(2, scans.get());

        var third = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1), third.get(PAPER.dropSecondary()));
        assertEquals(2, scans.get());
    }

    @Test
    void midScanCancellationDoesNotPublishPartialSnapshotAndRebuildsCleanly() {
        var scans = new AtomicInteger();
        var service = revisionedService(() -> 3L, () -> {
            scans.incrementAndGet();
            return orderedSet(PAPER, PAPER_V1, IRON, PAPER_V2);
        }, Map.of());

        var cancellingContext = new PlanningAttemptContext() {
            private int checks;
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) {}
            @Override public void checkpoint() {
                if (++checks == 3) throw new CancellationException("mid-scan cancel");
            }
        };

        try (var ignored = PlanningCancellation.bind(cancellingContext)) {
            var cancelled = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
            assertThrows(CancellationException.class, () -> cancelled.get(PAPER.dropSecondary()));
        }
        assertEquals(1, scans.get());

        var recovered = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1, PAPER_V2), recovered.get(PAPER.dropSecondary()));
        assertEquals(List.of(IRON), recovered.get(IRON.dropSecondary()));
        assertEquals(2, scans.get());

        var cached = new FastCraftingPlanner.PrimaryIdentityCraftables(service, null);
        assertEquals(List.of(PAPER, PAPER_V1, PAPER_V2), cached.get(PAPER.dropSecondary()));
        assertEquals(2, scans.get());
    }

    @Test
    void servicesAreIsolatedByIdentityAndUnrevisionedServiceFallsBackToLocalScan() {
        var scansRevisioned = new AtomicInteger();
        var scansOther = new AtomicInteger();
        var scansPlain = new AtomicInteger();

        var service1 = revisionedService(() -> 1L, () -> {
            scansRevisioned.incrementAndGet();
            return orderedSet(PAPER);
        }, Map.of());
        var service2 = revisionedService(() -> 1L, () -> {
            scansOther.incrementAndGet();
            return orderedSet(IRON);
        }, Map.of());
        var plainService = unrevisionedService(() -> {
            scansPlain.incrementAndGet();
            return orderedSet(PAPER);
        }, Map.of());

        assertEquals(List.of(PAPER), new FastCraftingPlanner.PrimaryIdentityCraftables(service1, null)
                .get(PAPER.dropSecondary()));
        assertEquals(List.of(), new FastCraftingPlanner.PrimaryIdentityCraftables(service2, null)
                .get(PAPER.dropSecondary()));
        assertEquals(List.of(IRON), new FastCraftingPlanner.PrimaryIdentityCraftables(service2, null)
                .get(IRON.dropSecondary()));
        assertEquals(1, scansRevisioned.get());
        assertEquals(1, scansOther.get());

        // Plain ICraftingService without CraftingProviderRevision scans every time.
        assertEquals(List.of(PAPER), new FastCraftingPlanner.PrimaryIdentityCraftables(plainService, null)
                .get(PAPER.dropSecondary()));
        assertEquals(List.of(PAPER), new FastCraftingPlanner.PrimaryIdentityCraftables(plainService, null)
                .get(PAPER.dropSecondary()));
        assertEquals(2, scansPlain.get());
    }

    @Test
    void seventyThousandUnrelatedEntriesSucceedWhileSameIdentityFamilyStillHitsExportBudget() {
        AEKey target = new TestKey("budget-target", "");
        AEKey raw = new TestKey("budget-raw", "");
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(new GenericStack(raw, 2))});

        // 70,000 unrelated craftables > MAX_GRAPH_EXPORT_WORK (65,536) must still plan cleanly.
        Set<AEKey> unrelatedCatalog = new LinkedHashSet<>(70_004);
        unrelatedCatalog.add(target);
        for (int i = 0; i < 70_000; i++) {
            unrelatedCatalog.add(new TestKey("unrelated-" + i, ""));
        }
        var scans = new AtomicInteger();
        var service = revisionedService(() -> 1L, () -> {
            scans.incrementAndGet();
            return unrelatedCatalog;
        }, Map.of(target, List.of(pattern)));

        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(raw, 16, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);

        var firstAttempt = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
        assertTrue(firstAttempt.handled());
        assertNotNull(firstAttempt.plan());
        assertFalse(firstAttempt.plan().simulation());
        assertEquals(2L, firstAttempt.plan().usedItems().get(raw));

        var secondAttempt = FastCraftingPlanner.tryAttempt(service, network, null, target, 2, false);
        assertTrue(secondAttempt.handled());
        assertNotNull(secondAttempt.plan());
        assertEquals(4L, secondAttempt.plan().usedItems().get(raw));
        assertEquals(1, scans.get());

        // 70,000 variants matching the queried input identity must still hit exportBudget and decline.
        Set<AEKey> denseSameFamily = new LinkedHashSet<>(70_004);
        denseSameFamily.add(target);
        for (int i = 0; i < 70_000; i++) {
            denseSameFamily.add(new TestKey("budget-raw", "v" + i));
        }
        var denseService = revisionedService(() -> 1L, () -> denseSameFamily, Map.of(target, List.of(pattern)));
        var denseAttempt = FastCraftingPlanner.tryAttempt(denseService, network, null, target, 1, false);
        assertTrue(denseAttempt.handled());
        assertNull(denseAttempt.plan());
        assertNotNull(denseAttempt.simulationFallback());
        assertEquals(1L, denseAttempt.simulationFallback().missingItems().get(target));
    }

    private static Set<AEKey> orderedSet(AEKey... keys) {
        return new LinkedHashSet<>(List.of(keys));
    }

    private static ICraftingService revisionedService(
            Supplier<Long> revision,
            Supplier<Set<AEKey>> craftables,
            Map<AEKey, List<IPatternDetails>> patterns) {
        return (ICraftingService) Proxy.newProxyInstance(
                FastCraftingPlannerCatalogCacheTest.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "thunderbolt$getCraftingProviderRevision" -> revision.get();
                    case "getCraftables" -> craftables.get();
                    case "getCraftingFor" -> patterns.getOrDefault(args[0], List.of());
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ICraftingService unrevisionedService(
            Supplier<Set<AEKey>> craftables,
            Map<AEKey, List<IPatternDetails>> patterns) {
        return (ICraftingService) Proxy.newProxyInstance(
                FastCraftingPlannerCatalogCacheTest.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getCraftables" -> craftables.get();
                    case "getCraftingFor" -> patterns.getOrDefault(args[0], List.of());
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private record FakePattern(AEKey output, IInput[] inputs) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public List<GenericStack> getOutputs() { return List.of(new GenericStack(output, 1)); }
    }

    private record FakeInput(GenericStack... possible) implements IPatternDetails.IInput {
        @Override public GenericStack[] getPossibleInputs() { return possible; }
        @Override public long getMultiplier() { return 1; }
        @Override public boolean isValid(AEKey key, Level level) {
            return possible.length > 0 && possible[0].what().dropSecondary().equals(key.dropSecondary());
        }
        @Override public AEKey getRemainingKey(AEKey template) { return null; }
    }

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;
        private final String variant;

        private TestKey(String id, String variant) {
            this.id = id;
            this.variant = variant;
        }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return variant.isEmpty() ? this : new TestKey(id, ""); }
        @Override public CompoundTag toTag(net.minecraft.core.HolderLookup.Provider registries) {
            var tag = new CompoundTag();
            tag.putString("id", id);
            return tag;
        }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() {
            return ResourceLocation.fromNamespaceAndPath("thunderbolt_test", id);
        }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id + "#" + variant); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean hasComponents() { return !variant.isEmpty(); }
        @Override public boolean equals(Object obj) {
            return obj instanceof TestKey other && id.equals(other.id) && Objects.equals(variant, other.variant);
        }
        @Override public int hashCode() { return Objects.hash(id, variant); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(ResourceLocation.fromNamespaceAndPath("thunderbolt_test", "catalog_cache_key"),
                    TestKey.class, Component.literal("catalog cache key"));
        }
        @Override public MapCodec<? extends AEKey> codec() { return null; }
        @Override public AEKey readFromPacket(RegistryFriendlyByteBuf input) { return null; }
    }
}
