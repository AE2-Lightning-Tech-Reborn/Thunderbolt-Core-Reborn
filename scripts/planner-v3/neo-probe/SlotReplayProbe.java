package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakeInput;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakePattern;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.TestKey;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.network;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;
import net.minecraft.world.level.Level;

import com.moakiee.ae2lt.crafting.timewheel.allocation.ExecutionInputAllocator;
import com.moakiee.ae2lt.crafting.timewheel.allocation.TimeWheelBatchInputAllocation;
import com.moakiee.ae2lt.crafting.timewheel.allocation.TimeWheelInputExtractor;
import com.moakiee.thunderbolt.api.crafting.batch.BatchJobView;
import com.moakiee.thunderbolt.api.crafting.batch.BatchTaskHandle;
import com.moakiee.thunderbolt.core.crafting.batch.ParallelBatchCpuHelper;

/** Optional cross-project check. Only this standalone program needs the LT allocation sources. */
public final class SlotReplayProbe {
    private static final AEKey A = new TestKey("a"), B = new TestKey("b"), C = new TestKey("c"), D = new TestKey("d");
    private static final AEKey R = new TestKey("r"), S = new TestKey("s"), M = new TestKey("m"), T = new TestKey("t");
    private static final AEKey[] RETURNS = {null, R, S};
    private static final CraftPlan<AEKey> NO_REPAIR =
            new CraftPlan<>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);

    private record Slot(GenericStack[] options, long multiplier, AEKey forA, AEKey forOthers)
            implements IPatternDetails.IInput {
        @Override public GenericStack[] getPossibleInputs() { return options; }
        @Override public long getMultiplier() { return multiplier; }
        @Override public AEKey getRemainingKey(AEKey key) { return A.equals(key) ? forA : forOthers; }
        @Override public boolean isValid(AEKey key, Level level) {
            for (var option : options) if (option.what().equals(key)) return true;
            return false;
        }
    }

    private static final class Job implements BatchJobView {
        private final ListCraftingInventory queue = new ListCraftingInventory(key -> {});
        @Override public Level level() { return null; }
        @Override public Iterator<BatchTaskHandle> taskIterator() { return Collections.emptyIterator(); }
        @Override public ListCraftingInventory waitingFor() { return queue; }
        @Override public UUID craftingId() { return null; }
        @Override public void addContainerMaxItems(long count, AEKeyType type) {}
    }

    private record Fixture(FakePattern stage, FakePattern pack, int copies) {
        boolean execute(KeyCounter stock, boolean lt, boolean batch) {
            return execute(stock, lt, batch, false);
        }

        boolean execute(KeyCounter stock, boolean lt, boolean batch, boolean notify) {
            var tasks = new LinkedHashMap<IPatternDetails, Long>();
            tasks.put(stage, (long) copies);
            if (pack != null) tasks.put(pack, (long) copies);
            var allocator = new ExecutionInputAllocator(tasks, Long::longValue, notify, notify);
            var inv = new ListCraftingInventory(key -> {
                if (notify) allocator.onInventoryChange(key);
            });
            inv.list.addAll(stock);
            for (var task : List.copyOf(tasks.keySet())) {
                long remaining = copies;
                while (remaining > 0) {
                    if (batch) {
                        long requested = remaining;
                        var x = lt ? TimeWheelBatchInputAllocation.withAllocator(task, inv, allocator,
                                () -> TimeWheelBatchInputAllocation.extract(task, inv, requested, true, Map.of(), null,
                                        () -> { throw new AssertionError("lost LT allocation scope"); }))
                                : ParallelBatchCpuHelper.bulkExtract(task, inv, requested, true, Map.of(), null);
                        if (x == null) return false;
                        if (x.actualCopies <= 0 || x.actualCopies > remaining) throw new AssertionError("batch size");
                        var job = new Job();
                        ParallelBatchCpuHelper.registerExpectedOutputs(job, task, x, x.actualCopies);
                        deliver(inv, job.queue.list);
                        remaining -= x.actualCopies;
                    } else {
                        var out = new KeyCounter();
                        var left = new KeyCounter();
                        var x = lt ? TimeWheelInputExtractor.extractPatternInputs(task, inv, null, out, left,
                                allocator.allocate(task, inv, null, 1))
                                : CraftingCpuHelper.extractPatternInputs(task, inv, null, out, left);
                        if (x == null) return false;
                        deliver(inv, out);
                        deliver(inv, left);
                        remaining--;
                    }
                    tasks.put(task, remaining);
                    if (notify) allocator.onTaskChange(task);
                }
            }
            return inv.list.get(T) == copies;
        }

        private static void deliver(ListCraftingInventory inv, KeyCounter outputs) {
            for (var output : outputs) {
                if (output.getLongValue() > 0)
                    inv.insert(output.getKey(), output.getLongValue(), appeng.api.config.Actionable.MODULATE);
            }
        }

        int hosts(KeyCounter stock) {
            return (execute(stock, false, false) ? 1 : 0) | (execute(stock, false, true) ? 2 : 0)
                    | (execute(stock, true, false) ? 4 : 0) | (execute(stock, true, true) ? 8 : 0);
        }

        CraftingPlan plan(KeyCounter stock, boolean v3) {
            var patterns = service(Map.of(M, List.of(stage), T, List.of(pack)), Set.of());
            var session = v3 ? FastCraftingPlanner.CalculationSession.v3() : new FastCraftingPlanner.CalculationSession();
            var plan = FastCraftingPlanner.tryAttempt(patterns, network(stock), null, T, copies, false, null, session).plan();
            if (plan != null) {
                if (plan.simulation() || !plan.patternTimes().equals(Map.of(stage, (long) copies, pack, (long) copies)))
                    throw new AssertionError("unexpected plan");
                for (var item : plan.usedItems()) {
                    if (item.getLongValue() <= 0 || item.getLongValue() > stock.get(item.getKey()))
                        throw new AssertionError("bad withdrawal");
                }
            }
            return plan;
        }
    }

    private static FakePattern pack(AEKey required, int count) {
        var mid = new FakeInput(1, new GenericStack(M, 1));
        return new FakePattern(T, required == null ? new IPatternDetails.IInput[] {mid}
                : new IPatternDetails.IInput[] {mid, new FakeInput(1, new GenericStack(required, count))});
    }

    private static GenericStack[] options(int order, int first, int second) {
        var a = new GenericStack(A, first);
        var b = new GenericStack(B, second);
        return switch (order) {
            case 0 -> new GenericStack[] {a};
            case 1 -> new GenericStack[] {b};
            case 2 -> new GenericStack[] {a, b};
            default -> new GenericStack[] {b, a};
        };
    }

    private int tested, blocked, unreachable, singleVsBatch;

    // Challenge the rejection rule directly with arbitrary withdrawals, including undersupplied jobs.
    private void check(Fixture fixture, KeyCounter stock) {
        var tasks = Map.<IPatternDetails, Long>of(fixture.stage, (long) fixture.copies, fixture.pack, (long) fixture.copies);
        var export = new CraftingPlan(new GenericStack(T, fixture.copies), 1, false, true, stock,
                new KeyCounter(), new KeyCounter(), tasks);
        boolean declined = NativeSlotReplay.check(NO_REPAIR, export, null, key -> 0) == null;
        int hosts = fixture.hosts(stock);
        if (declined && hosts != 0) throw new AssertionError("false rejection at " + tested + " hosts=" + hosts);
        if (declined) blocked++;
        if (hosts == 0) unreachable++;
        if ((hosts & 4) != (hosts & 8) / 2) singleVsBatch++;
        tested++;
    }

    private void twoSlots() {
        var random = new Random(54188L);
        for (int first : List.of(2, 3)) for (int second = 0; second < 4; second++)
        for (int bundle : List.of(1, 3)) for (int multiplier : List.of(1, 2))
        for (int copies : List.of(1, 2, 3, 5)) for (var a : RETURNS) for (var b : RETURNS) if (a != b)
        for (int other = 0; other < 4; other++) for (int i = 0; i < 50; i++) {
            var stage = new FakePattern(M, new IPatternDetails.IInput[] {
                    new Slot(options(first, 1, bundle), multiplier, a, b),
                    new Slot(options(second, i % 3 == 0 ? 2 : 1, bundle), 1,
                            (other & 1) == 1 ? R : null, (other & 2) == 2 ? S : null)});
            int limit = copies * (multiplier + 1);
            var stock = new KeyCounter();
            stock.add(A, random.nextInt(limit + 2));
            stock.add(B, random.nextInt((limit + 2) * bundle));
            stock.add(R, random.nextInt(copies + 1));
            stock.add(S, random.nextInt(copies + 1));
            check(new Fixture(stage, pack((i & 1) == 0 ? R : S, 1), copies), stock);
        }
    }

    private void manySlots() {
        var random = new Random(20261216L);
        for (int i = 0; i < 48_000; i++) {
            int n = 3 + random.nextInt(4);
            int copies = 1 + random.nextInt(5);
            int bundle = 1 + random.nextInt(2);
            var slots = new IPatternDetails.IInput[n];
            boolean same = i % 2 == 0;
            for (int j = 0; j < n; j++) {
                var options = new ArrayList<GenericStack>();
                if (same || random.nextBoolean()) options.add(new GenericStack(A, 1));
                if (same || random.nextBoolean()) options.add(new GenericStack(B, bundle));
                if (same || random.nextBoolean()) options.add(new GenericStack(C, bundle));
                if (options.isEmpty() || !same && random.nextBoolean())
                    options.add(new GenericStack(D, 1 + random.nextInt(2)));
                if (!same) Collections.shuffle(options, random);
                slots[j] = new Slot(options.toArray(GenericStack[]::new), 1 + random.nextInt(3),
                        RETURNS[random.nextInt(3)], RETURNS[random.nextInt(3)]);
            }
            var fixture = new Fixture(new FakePattern(M, slots), pack(same ? R : S, 1 + random.nextInt(n)), copies);
            var stock = new KeyCounter();
            for (var key : List.of(A, B, C, D)) stock.add(key, random.nextInt(copies * n * 2));
            stock.add(R, random.nextInt(copies + 1));
            stock.add(S, random.nextInt(copies + 1));
            check(fixture, stock);
        }
    }

    // Real adapter calls on both solver versions. The V3 export must keep every working V2
    // withdrawal executable on some host, or decline only when the V2 withdrawal fails all four.
    private static void adapter() {
        int orders = 0, rescued = 0, declined = 0, hostDependent = 0;
        for (boolean returns : List.of(false, true)) for (int bundle : List.of(1, 3))
        for (int first : List.of(2, 3)) for (int second : List.of(0, 2))
        for (int a : List.of(1, 2)) for (int b : List.of(1, 2)) {
            var stage = new FakePattern(M, new IPatternDetails.IInput[] {
                    new Slot(options(first, 1, bundle), 1, null, returns ? R : null),
                    new FakeInput(1, options(second, 1, bundle))});
            var fixture = new Fixture(stage, pack(returns ? R : null, 1), 1);
            var stock = new KeyCounter();
            stock.add(A, a);
            stock.add(B, (long) b * bundle);
            var v2 = fixture.plan(stock, false);
            var v3 = fixture.plan(stock, true);
            int before = v2 == null ? 0 : fixture.hosts(v2.usedItems());
            int after = v3 == null ? 0 : fixture.hosts(v3.usedItems());
            if (v3 != null && after == 0 || before != 0 && after == 0)
                throw new AssertionError("bad adapter selection at " + orders + " before=" + before);
            if (before == 0 && after != 0) rescued++;
            if (v3 == null) declined++;
            if (after != 0 && after != 15) hostDependent++;
            orders++;
        }
        System.out.printf("orders=%d rescued=%d declined=%d hostDependent=%d%n", orders, rescued, declined, hostDependent);
    }

    // Equal exchange rates permit LT to reserve A for the strict slot. Native order consumes
    // it in the first slot and cannot finish the same concrete withdrawal.
    private static void strictSlot() {
        int blocked = 0, tested = 0;
        for (int copies : List.of(1, 2, 32, 33, 50)) for (int units : List.of(1, 2))
        for (boolean bucket : List.of(false, true)) for (int spare : List.of(0, 1)) {
            if (bucket && spare != 0) continue;
            // Mirror the concrete withdrawals from the 200-order CPU run. With spare plain
            // stock one flexible slot uses A instead of B. Spare B stays on the network.
            tested++;
            int extra = units == 2 ? spare : 0;
            var stock = new KeyCounter();
            stock.add(A, (long) copies * units + extra);
            if (copies > extra) stock.add(B, copies - extra);
            for (int order : List.of(2, 3)) {
                var stage = new FakePattern(bucket ? M : T, new IPatternDetails.IInput[] {
                        new Slot(options(order, 1, 1), 1, null, bucket ? R : null),
                        new FakeInput(1, new GenericStack(A, units))});
                var fixture = new Fixture(stage, bucket ? pack(R, 1) : null, copies);
                int hosts = fixture.hosts(stock);
                boolean strict = order == 2 && copies > extra;
                if (hosts != (strict ? 12 : 15))
                    throw new AssertionError("strict slot hosts=" + hosts + " copies=" + copies
                            + " units=" + units + " bucket=" + bucket + " spare=" + spare + " order=" + order);
                if (strict) blocked++;
            }
        }
        if (tested != 30 || blocked != 29) throw new AssertionError("incomplete strict controls");
        System.out.printf("strict=%d nativeAndTbBlocked=%d ltSingleAndBatchCompleted=%d reversedAll=%d%n",
                tested, blocked, tested, tested);
    }

    // Two patterns compete for A. The A/B slot must spend B because the assembly can only spend A.
    private static void sharedAcrossPatterns() {
        int checks = 0;
        for (int n : List.of(1, 2, 3, 4, 10, 33)) for (int bundle : List.of(1, 2))
        for (int order : List.of(2, 3)) for (boolean extra : List.of(false, true)) {
            var stage = new FakePattern(M, new IPatternDetails.IInput[] {
                    new Slot(options(order, 1, bundle), 1, null, null)});
            var stock = new KeyCounter();
            stock.add(A, extra ? n * 2L : n);
            stock.add(B, (long) n * bundle);
            var fixture = new Fixture(stage, pack(A, 1), n);
            int hosts = fixture.hosts(stock);
            int expected = extra || order == 3 ? 15 : bundle == 1 ? 12 : 0;
            for (boolean batch : List.of(false, true)) {
                boolean notified = fixture.execute(stock, true, batch, true);
                if (notified != ((expected & (batch ? 8 : 4)) != 0))
                    throw new AssertionError("notification mismatch " + checks + " batch=" + batch);
            }
            if (hosts != expected) throw new AssertionError("shared " + n + "x" + bundle + " order=" + order
                    + " extra=" + extra + " expected=" + expected + " actual=" + hosts);
            checks++;
        }
        System.out.printf("sharedAcrossPatterns=%d%n", checks);
    }

    public static void main(String[] args) {
        sharedAcrossPatterns();
        strictSlot();
        adapter();
        var matrix = new SlotReplayProbe();
        matrix.twoSlots();
        matrix.manySlots();
        System.out.printf("withdrawals=%d failedAll=%d blocked=%d ltSingleVsBatch=%d%n",
                matrix.tested, matrix.unreachable, matrix.blocked, matrix.singleVsBatch);
        if (matrix.tested != 201_600 || matrix.blocked == 0) throw new AssertionError("empty or incomplete check");
    }
}
