package local.tbprobe;

import static appeng.api.config.Actionable.MODULATE;
import static appeng.api.config.Actionable.SIMULATE;
import static appeng.api.networking.crafting.CalculationStrategy.CRAFT_LESS;
import static appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS;
import static local.tbprobe.Probe.check;
import static local.tbprobe.Probe.processing;
import static local.tbprobe.Probe.proxy;
import static local.tbprobe.SlotOrder.EMPTY;
import static local.tbprobe.SlotOrder.FILLED;
import static local.tbprobe.SlotOrder.PLAIN;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.CraftingSubmitErrorCode;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.crafting.ICraftingSimulationRequester;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.IStorageProvider;
import appeng.api.storage.MEStorage;
import appeng.block.crafting.CraftingUnitBlock;
import appeng.blockentity.crafting.CraftingBlockEntity;
import appeng.core.definitions.AEBlockEntities;
import appeng.core.definitions.AEBlocks;
import appeng.hooks.ticking.TickHandler;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.service.CraftingService;
import com.google.common.collect.ImmutableSet;
import com.moakiee.thunderbolt.api.crafting.CraftingAlgorithmProvider;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;
import com.moakiee.thunderbolt.api.crafting.ICraftingPlanningService;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuClusterProvider;
import com.moakiee.thunderbolt.core.crafting.algorithm.CraftingAlgorithmCalculationStatus;
import com.moakiee.thunderbolt.core.crafting.algorithm.CraftingPlanningService;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltV2PlanningEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;

/** Run the plans through an AE2 CPU in a memory-only grid. The provider stands in for a processing machine. */
final class CpuProbe implements ICraftingProvider, ICraftingRequester, ICraftingSimulationRequester,
        CraftingAlgorithmProvider, MEStorage {
    private static final AEItemKey RAW = AEItemKey.of(Items.RAW_IRON);
    private static final AEItemKey A = AEItemKey.of(Items.IRON_INGOT);
    private static final AEItemKey C = AEItemKey.of(Items.COPPER_INGOT);
    private static final AEItemKey TARGET = AEItemKey.of(Items.COMPASS);

    private enum Order {
        LINEAR, JOINT, FILLED_FIRST, SLOTS, MATRIX
    }

    private MixedPool mixed;
    private final SharedOrder shared;
    private final StringBuilder trace = new StringBuilder();
    private int withdrawals;
    private final SlotOrder slots;
    private final KeyCounter consumed = new KeyCounter();
    private ResourceLocation selected;
    private final Order order;
    private final boolean v3;
    private final KeyCounter stock = new KeyCounter();
    private final ArrayDeque<GenericStack> pending = new ArrayDeque<>();
    private final CraftingCPUCluster cpu = new CraftingCPUCluster(BlockPos.ZERO, BlockPos.ZERO);
    private final ProbeLevel level;
    private final IGridNode node;
    private final Core core;
    private final CraftingPlanningService policy;
    private final CraftingService service;
    private final ResourceLocation route;
    private final List<IPatternDetails> patterns;
    private final Field tick;
    private MEStorage returns;
    private ICraftingLink link;
    private int callbacks, received, producers, assemblies, containers;
    private double energy;

    private final class Core extends CraftingBlockEntity {
        Core(ProbeLevel level) {
            super(AEBlockEntities.CRAFTING_STORAGE.get(), BlockPos.ZERO,
                    AEBlocks.CRAFTING_STORAGE_1K.block().defaultBlockState());
            setLevel(level);
        }
        @Override public CraftingUnitBlock getUnitBlock() { return AEBlocks.CRAFTING_STORAGE_1K.block(); }
        @Override public IGridNode getActionableNode() { return node; }
        @Override public CraftingCPUCluster getCluster() { return mixed == null || mixed.nativeVisible ? cpu : null; }
        @Override public void saveChanges() {}
    }

    static void run(ProbeLevel level, boolean v3, ResourceLocation nativeId, ResourceLocation tbId) {
        try {
            var tick = TickHandler.class.getDeclaredField("tickCounter");
            tick.setAccessible(true);
            long previous = tick.getLong(TickHandler.instance());
            try {
                for (var route : List.of(nativeId, tbId)) {
                    boolean trial = v3 && route.equals(tbId);
                    new CpuProbe(level, route, tick, Order.LINEAR, trial, null).execute();
                    new CpuProbe(level, route, tick, Order.JOINT, trial, null).execute();
                    if (route.equals(tbId)) {
                        new CpuProbe(level, route, tick, Order.FILLED_FIRST, trial,
                                new SlotOrder("FP", "PF", 1, 1, 1, true)).execute();
                        new CpuProbe(level, route, tick, Order.SLOTS, trial,
                                new SlotOrder("PF", "PF", 1, 2, 1, true)).execute();
                    }
                    if (Boolean.getBoolean("tbprobe.shared")) {
                        for (var shared : SharedOrder.matrix()) {
                            new CpuProbe(level, route, tick, Order.MATRIX, trial, null, shared).execute();
                        }
                    }
                    if (Boolean.getBoolean("tbprobe.gates")) {
                        for (var gated : SharedOrder.gates()) {
                            new CpuProbe(level, route, tick, Order.MATRIX, trial, null, gated).execute();
                        }
                    }
                    if (Boolean.getBoolean("tbprobe.slots")) {
                        for (var slots : SlotOrder.matrix()) {
                            new CpuProbe(level, route, tick, Order.MATRIX, trial, slots).execute();
                        }
                    }
                }
                if (Boolean.getBoolean("tbprobe.mixed")) {
                    for (var scenario : MixedPool.Scenario.values()) {
                        for (boolean bucket : List.of(false, true)) {
                            var first = switch (scenario) {
                                case ADDED_SAFE, FOREIGN_SAFE -> "FP";
                                default -> "PF";
                            };
                            var fixture = new CpuProbe(level, tbId, tick, Order.MATRIX, v3,
                                    new SlotOrder(first, "P", 33, 33, 33, bucket));
                            fixture.mixed = new MixedPool(scenario);
                            fixture.execute();
                        }
                    }
                }
            } finally {
                tick.setLong(TickHandler.instance(), previous);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("CPU probe failed", ex);
        }
    }

    private CpuProbe(ProbeLevel level, ResourceLocation route, Field tick, Order order, boolean v3,
            SlotOrder slots) throws Exception {
        this(level, route, tick, order, v3, slots, null);
    }

    private CpuProbe(ProbeLevel level, ResourceLocation route, Field tick, Order order, boolean v3,
            SlotOrder slots, SharedOrder shared) throws Exception {
        this.slots = slots;
        this.shared = shared;
        this.level = level;
        this.route = route;
        this.tick = tick;
        this.order = order;
        this.v3 = v3;
        stock.add(TARGET, 50);
        var raw = List.of(new GenericStack(RAW, 1));
        var target = List.of(new GenericStack(TARGET, 1));
        patterns = switch (order) {
            case LINEAR -> {
                stock.add(RAW, 4);
                yield List.of(processing(raw, target));
            }
            case JOINT -> {
                stock.add(RAW, 2);
                yield List.of(processing(raw, List.of(new GenericStack(A, 4), new GenericStack(C, 3))),
                        processing(List.of(new GenericStack(A, 1), new GenericStack(C, 1)), target));
            }
            case SLOTS, FILLED_FIRST, MATRIX -> {
                if (shared != null) {
                    if (shared.shape() == SharedOrder.Shape.GATE) stock.add(C, shared.request());
                    if (shared.competing() && shared.extra() > 0) stock.add(SharedOrder.EXTRA, shared.extra());
                    stock.add(PLAIN, shared.plain());
                    stock.add(FILLED, shared.request());
                    yield shared.patterns(A, C, TARGET);
                }
                stock.add(PLAIN, slots.plain());
                if (slots.filled() > 0) stock.add(FILLED, slots.filled());
                if (!slots.bucket()) yield List.of(slots.producer(TARGET));
                yield List.of(slots.producer(A),
                        processing(List.of(new GenericStack(A, 1), new GenericStack(EMPTY, 1)), target));
            }
        };
        var storage = proxy(IStorageService.class, (p, m, a) -> switch (m.getName()) {
            case "getCachedInventory" -> stock;
            case "getInventory" -> this;
            case "addGlobalStorageProvider" -> {
                ((IStorageProvider) a[0]).mountInventories((inv, priority) -> {
                    check(returns == null && priority == Integer.MAX_VALUE, "unexpected storage mount");
                    returns = inv;
                });
                yield null;
            }
            default -> throw new UnsupportedOperationException(m.toString());
        });
        var power = proxy(IEnergyService.class, (p, m, a) -> switch (m.getName()) {
            case "extractAEPower" -> {
                if (a[1] == MODULATE) energy += (double) a[0];
                yield a[0];
            }
            default -> throw new UnsupportedOperationException(m.toString());
        });
        var grid = proxy(IGrid.class, (p, m, a) -> switch (m.getName()) {
            case "getCraftingService" -> this.crafting();
            case "getStorageService" -> storage;
            case "getEnergyService" -> power;
            case "getMachines" -> a[0] == CraftingBlockEntity.class ? Set.of(this.machine()) : Set.of();
            case "getMachineClasses" -> List.of(CraftingBlockEntity.class);
            case "getMachineNodes" -> a[0] == CraftingBlockEntity.class ? List.of(getGridNode()) : List.of();
            case "getNodes" -> List.of(getGridNode());
            case "getPivot" -> getGridNode();
            case "isEmpty" -> false;
            case "size" -> 1;
            case "postEvent" -> a[0];
            case "getService" -> {
                check(a[0] == ICraftingPlanningService.class, "unexpected grid service " + a[0]);
                yield this.planning();
            }
            default -> throw new UnsupportedOperationException(m.toString());
        });
        node = proxy(IGridNode.class, (p, m, a) -> switch (m.getName()) {
            case "getGrid" -> grid;
            case "getOwner" -> this.machine();
            case "getService" -> a[0] == CraftingAlgorithmProvider.class ? this
                    : a[0] == ExtendedCraftingCpuClusterProvider.class ? mixed : null;
            case "isActive", "isOnline" -> true;
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            case "toString" -> "CPU node";
            default -> throw new UnsupportedOperationException(m.toString());
        });
        core = new Core(level);
        var add = CraftingCPUCluster.class.getDeclaredMethod("addBlockEntity", CraftingBlockEntity.class);
        var done = CraftingCPUCluster.class.getDeclaredMethod("done");
        add.setAccessible(true);
        done.setAccessible(true);
        add.invoke(cpu, core);
        done.invoke(cpu);
        policy = new CraftingPlanningService(grid);
        if (route.equals(ThunderboltV2PlanningEngine.ID)) policy.addNode(node, new CompoundTag());
        service = new CraftingService(grid, storage, power);
    }

    private Core machine() { return core; }
    private CraftingService crafting() { return service; }
    private CraftingPlanningService planning() { return policy; }
    @Override public ResourceLocation getProvidedAlgorithm() { return ThunderboltV2PlanningEngine.ID; }
    @Override public ResourceLocation getSelectedAlgorithm() { return getProvidedAlgorithm(); }
    @Override public int getPriority() { return 10; }
    @Override public IGridNode getGridNode() { return node; }
    @Override public IGridNode getActionableNode() { return node; }
    @Override public IActionSource getActionSource() { return IActionSource.ofMachine(this); }
    @Override public List<IPatternDetails> getAvailablePatterns() { return patterns; }
    @Override public boolean isBusy() { return false; }
    @Override public boolean pushPattern(IPatternDetails pattern, KeyCounter[] input) {
        check(input.length == pattern.getInputs().length, "wrong slot count");
        if (shared != null) {
            shared.record(pattern, input, consumed, trace);
        } else if (pattern == patterns.getFirst()) {
            if (slots != null) {
                slots.recordInputs(input, consumed);
                if (slots.bucket() && input[0].get(FILLED) > 0) {
                    pending.add(new GenericStack(EMPTY, 1));
                }
            } else {
                check(input.length == 1 && input[0].get(RAW) == 1, "bad input");
            }
            producers++;
        } else {
            check(pattern == patterns.getLast() && input.length == 2, "unexpected assembly");
            check(input[0].get(A) == 1 && input[1].get(slots != null ? EMPTY : C) == 1, "bad assembly");
            assemblies++;
        }
        pending.addAll(pattern.getOutputs());
        return true;
    }
    @Override public ImmutableSet<ICraftingLink> getRequestedJobs() {
        return link == null ? ImmutableSet.of() : ImmutableSet.of(link);
    }
    @Override public long insertCraftedItems(ICraftingLink submitted, AEKey key, long amount, Actionable mode) {
        check(submitted == link && key.equals(TARGET), "bad delivery");
        if (mode == MODULATE) received += amount;
        return amount;
    }
    @Override public void jobStateChange(ICraftingLink submitted) {
        check(submitted == link, "wrong link");
        callbacks++;
    }
    @Override public Component getDescription() { return Component.literal("probe"); }
    @Override public long insert(AEKey key, long amount, Actionable mode, IActionSource src) {
        if (mode == MODULATE) stock.add(key, amount);
        return amount;
    }
    @Override public long extract(AEKey key, long amount, Actionable mode, IActionSource src) {
        long count = Math.min(stock.get(key), amount);
        if (mode == MODULATE) {
            if (count > 0) withdrawals++;
            stock.remove(key, count);
        }
        return count;
    }
    private void advance() throws Exception {
        tick.setLong(TickHandler.instance(), TickHandler.instance().getCurrentTick() + 1);
        service.onServerEndTick();
        while (!pending.isEmpty()) {
            var out = pending.remove();
            for (var action : List.of(SIMULATE, MODULATE)) {
                long accepted = returns.insert(out.what(), out.amount(), action, getActionSource());
                check(accepted == out.amount(), "failed insertion of " + out);
                if (action == MODULATE && out.what().equals(EMPTY)) containers += Math.toIntExact(accepted);
            }
        }
    }

    private ICraftingPlan calculate(CalculationStrategy strategy, ResourceLocation expectedRoute) throws Exception {
        var driver = new Probe.Driver(level);
        int request = shared != null ? shared.request() : slots == null ? 8 : slots.request();
        var future = CraftingAlgorithmCalculationStatus.track(this,
                () -> service.beginCraftingCalculation(level, this, TARGET, request, strategy));
        try {
            var plan = driver.await(future);
            selected = CraftingAlgorithmCalculationStatus.selected(future);
            if (expectedRoute != null) check(expectedRoute.equals(selected), order + " unexpected route " + selected);
            return plan;
        } finally {
            if (!future.isDone()) future.cancel(true);
            CraftingAlgorithmCalculationStatus.forget(future);
        }
    }

    private void reject(ICraftingPlan plan, CraftingSubmitErrorCode error) {
        var result = service.submitJob(plan, this, cpu, true, getActionSource());
        check(!result.successful() && result.errorCode() == error, "expected " + error + ", got " + result.errorCode());
        if (error != CraftingSubmitErrorCode.CPU_BUSY) {
            check(!cpu.isBusy() && cpu.craftingLogic.getInventory().list.isEmpty(), "failed submit left inventory");
        }
        check(callbacks == 0 && producers == 0 && assemblies == 0 && energy == 0, "unexpected work");
    }

    private void submit(ICraftingPlan plan) {
        check(plan.patternTimes().size() == patterns.size(), "unexpected pattern count");
        for (var pattern : patterns) {
            check(plan.patternTimes().keySet().stream().anyMatch(p -> p == pattern), "pattern identity changed");
        }
        var result = service.submitJob(plan, this, null, true, getActionSource());
        check(result.successful(), "submission failed " + result.errorCode());
        link = result.link();
        check(link != null && cpu.isBusy(), "job not active");
        reject(plan, CraftingSubmitErrorCode.CPU_BUSY);
    }

    private int runUntilIdle(int limit) throws Exception {
        int ticks = 0;
        while (cpu.isBusy() && ticks < limit) {
            advance();
            ticks++;
        }
        return ticks;
    }

    private void executeSlotOrder() throws Exception {
        var plan = calculate(CRAFT_LESS, route.equals(CraftingPlanningEngines.VANILLA_ID) ? route : null);
        long plain = plan.usedItems().get(PLAIN);
        long filled = plan.usedItems().get(FILLED);
        long amount = plan.finalOutput().amount();
        int request = shared == null ? slots.request() : shared.request();
        int plainStock = shared == null ? slots.plain() : shared.plain();
        int filledStock = shared == null ? slots.filled() : shared.request();
        String label = shared == null ? slots.label() : shared.label();
        check(plan.finalOutput().what().equals(TARGET) && amount > 0 && amount <= request, "bad output");
        boolean independent = shared != null && shared.shape() == SharedOrder.Shape.GATE;
        var inputs = independent ? Set.of(PLAIN, FILLED, C) : shared != null && shared.competing()
                ? Set.of(PLAIN, FILLED, SharedOrder.EXTRA) : Set.of(PLAIN, FILLED);
        check(inputs.containsAll(plan.usedItems().keySet()), "unknown charge " + label);
        int ticks = 0;
        String status;
        if (plan.simulation()) {
            reject(plan, CraftingSubmitErrorCode.INCOMPLETE_PLAN);
            check(withdrawals == 0, "simulation withdrew stock");
            status = "sim";
        } else {
            submit(plan);
            check(stock.get(PLAIN) == plainStock - plain && stock.get(FILLED) == filledStock - filled,
                    "incorrect withdrawal " + label);
            if (shared != null && shared.competing()) {
                check(stock.get(SharedOrder.EXTRA) == shared.extra() - plan.usedItems().get(SharedOrder.EXTRA),
                        "incorrect second branch withdrawal " + label);
            }
            if (independent) check(plan.usedItems().get(C) == amount && stock.get(C) == request - amount,
                    "incorrect gate charge " + label);
            for (var pattern : patterns) check(plan.patternTimes().get(pattern) == amount, "bad task count");
            // The two-slot and shared-input matrices need at most 100 dispatches per order.
            ticks = runUntilIdle(512);
            if (cpu.isBusy()) {
                check(!link.isDone() && !link.isCanceled() && callbacks == 0 && received < amount, "bad stalled job");
                cpu.cancelJob();
                check(link.isCanceled() && !link.isDone(), "failed cancellation");
                status = "blocked";
            } else {
                check(link.isDone() && !link.isCanceled() && received == amount && (shared != null || producers == amount),
                        "incomplete delivery " + label);
                status = "done";
            }
            check(!cpu.isBusy() && callbacks == 1 && cpu.craftingLogic.getInventory().list.isEmpty(), "cleanup");
        }
        check(stock.get(TARGET) == 50 && plainStock == stock.get(PLAIN) + consumed.get(PLAIN)
                && filledStock == stock.get(FILLED) + consumed.get(FILLED), "raw imbalance " + label);
        if (shared != null) {
            long first = trace.chars().filter(x -> x == 'p' || x == 'f').count();
            if (shared.competing()) {
                long second = trace.chars().filter(x -> x == 'P' || x == 'z').count();
                check(stock.get(A) == first - received && stock.get(C) == second - received,
                        "competing output imbalance " + label);
                check(stock.get(SharedOrder.EXTRA) + consumed.get(SharedOrder.EXTRA) == shared.extra(),
                        "second branch raw imbalance " + label);
                System.out.printf("TBOPTIONS %s %s %s %s %d %d %d %d %d %d %s%n", route, selected, label, status,
                        amount, plain, filled, plan.usedItems().get(SharedOrder.EXTRA), received, ticks,
                        trace.isEmpty() ? "-" : trace);
                return;
            }
            long strict = trace.chars().filter(x -> x == 'S').count();
            boolean usesGate = shared.gated() || shared.shape() == SharedOrder.Shape.REVERSE;
            long copper = independent ? request - strict : shared.shape() == SharedOrder.Shape.FORK ? strict - received : 0;
            check(stock.get(A) == (usesGate ? strict : first) - received && stock.get(C) == copper,
                    "shared output imbalance " + label);
            if (shared.gated()) {
                check(consumed.get(A) == received && first == received && consumed.get(C) == (independent ? strict : 0),
                        "incorrect gate consumption " + label);
            }
            System.out.printf("%s %s %s %s %s %d %d %d %d %d %s%n", shared.gated() ? "TBGATES" : "TBSHARED",
                    route, selected, label, status, amount, plain, filled, received, ticks, trace.isEmpty() ? "-" : trace);
            return;
        }
        check(received == (slots.bucket() ? assemblies : producers) && stock.get(EMPTY) == containers - assemblies
                && stock.get(A) == (slots.bucket() ? producers - assemblies : 0), "output imbalance " + label);
        System.out.printf("TBSLOTS %s %s %s %s %d %d %d %d %d %d %d %d %d%n", route, selected, slots.label(), status,
                amount, plain, filled, producers, containers, received, ticks,
                consumed.get(PLAIN), consumed.get(FILLED));
    }

    private void executeMixed() throws Exception {
        mixed.checkVisible(service.getCpus(), cpu);
        var plan = calculate(CRAFT_LESS, null);
        check(plan.finalOutput().what().equals(TARGET), "wrong mixed target");
        if (v3 && mixed.scenario.initiallyNative() && slots.bucket()) {
            // A strict suffix forces the first slot to spend P. It therefore cannot
            // return any of the empty buckets the assembly would need.
            check(plan.simulation() && plan.missingItems().get(PLAIN) == 33
                    && plan.missingItems().get(EMPTY) == 33 && plan.missingItems().size() == 2,
                    "unexpected forced-slot shortage " + plan.missingItems());
        }
        mixed.afterPlanning();
        if (mixed.scenario.addNative()) {
            // AE2 marks its CPU index dirty on a crafting node change, then updates it on the next tick.
            service.removeNode(node);
            service.addNode(node, new CompoundTag());
            advance();
        }
        mixed.checkVisible(service.getCpus(), cpu);
        var target = mixed.target(cpu);
        var result = service.submitJob(plan, this, target, true, getActionSource());
        if (target instanceof MixedPool.ForeignCpu) {
            check(mixed.offered == plan && mixed.submitted == null, "foreign request intercepted or rerouted");
        }
        String destination;
        if (result.successful() && result.link() != mixed.link) {
            link = result.link();
            check(mixed.submitted == null && cpu.isBusy() && link != null, "expected AE2 CPU");
            check(stock.get(PLAIN) == slots.plain() - plan.usedItems().get(PLAIN)
                    && stock.get(FILLED) == slots.filled() - plan.usedItems().get(FILLED),
                    "incorrect mixed withdrawal");
            runUntilIdle(512);
            if (cpu.isBusy()) {
                check(!link.isDone() && !link.isCanceled() && callbacks == 0, "bad mixed stall");
                cpu.cancelJob();
                check(link.isCanceled(), "mixed cancellation failed");
                destination = "blocked";
            } else {
                check(link.isDone() && !link.isCanceled() && received == plan.finalOutput().amount(), "bad delivery");
                destination = "native";
            }
            check(callbacks == 1 && !cpu.isBusy() && cpu.craftingLogic.getInventory().list.isEmpty(), "CPU cleanup");
            check(stock.get(TARGET) == 50 && stock.get(PLAIN) + consumed.get(PLAIN) == 33
                    && stock.get(FILLED) + consumed.get(FILLED) == 33, "mixed inventory imbalance");
            check(received == (slots.bucket() ? assemblies : producers) && stock.get(EMPTY) == containers - assemblies
                    && stock.get(A) == (slots.bucket() ? producers - assemblies : 0), "mixed output imbalance");
        } else {
            check(!cpu.isBusy() && cpu.craftingLogic.getInventory().list.isEmpty(), "unexpected AE2 submission");
            check(withdrawals == 0 && callbacks == 0 && producers == 0 && assemblies == 0 && energy == 0
                    && stock.get(TARGET) == 50 && stock.get(PLAIN) == 33 && stock.get(FILLED) == 33,
                    "rejected or routed plan consumed items");
            if (result.successful() && mixed.scenario == MixedPool.Scenario.FOREIGN_HANDLED) {
                check(result.link() == mixed.link, "wrong foreign CPU link");
                destination = "foreign";
            } else if (result.successful()) {
                check(mixed.submitted == plan, "wrong pool plan");
                destination = "pool";
            } else {
                check(mixed.submitted == (mixed.scenario == MixedPool.Scenario.POOL_FAILURE ? plan : null),
                        "unexpected failure route");
                destination = result.errorCode().name();
            }
        }
        System.out.printf("TBMIXED %s %b %s %b %d %d %d %s %d%n", mixed.scenario, slots.bucket(),
                selected, plan.simulation(), plan.finalOutput().amount(), plan.usedItems().get(PLAIN),
                plan.usedItems().get(FILLED), destination, received);
    }

    private void execute() throws Exception {
        service.addNode(node, new CompoundTag());
        service.addGlobalCraftingProvider(this);
        try {
            advance();
            if (mixed != null) {
                executeMixed();
                return;
            }
            var cpus = service.getCpus();
            check(cpu.isActive() && cpus.size() == 1 && cpus.iterator().next() == cpu
                    && cpu.getClass() == CraftingCPUCluster.class, "expected a single unwrapped AE2 CPU");
            if (order == Order.MATRIX) {
                executeSlotOrder();
                return;
            }
            if (order == Order.JOINT) {
                var simulation = calculate(REPORT_MISSING_ITEMS, route);
                check(simulation.simulation() && simulation.missingItems().get(C) == 2, "shortage simulation");
                reject(simulation, CraftingSubmitErrorCode.INCOMPLETE_PLAN);
                check(stock.get(RAW) == 2, "simulation took items");
            }
            if (order == Order.SLOTS && v3) {
                // Without a spare bucket there is no safe native withdrawal for this option order.
                stock.remove(FILLED, 1);
                var simulation = calculate(CRAFT_LESS, CraftingPlanningEngines.VANILLA_ID);
                check(simulation.simulation() && simulation.missingItems().get(EMPTY) == 1, "missing bucket fallback");
                reject(simulation, CraftingSubmitErrorCode.INCOMPLETE_PLAN);
                check(stock.get(PLAIN) == 1 && stock.get(FILLED) == 1, "fallback took items");
                stock.add(FILLED, 1);
            }
            var plan = calculate(CRAFT_LESS, route);
            int expected = switch (order) {
                case LINEAR -> 4;
                case JOINT -> v3 ? 6 : 3;
                case SLOTS, FILLED_FIRST -> 1;
                case MATRIX -> throw new AssertionError();
            };
            check(!plan.simulation() && plan.finalOutput().equals(new GenericStack(TARGET, expected)), "unexpected plan");
            if (patterns.size() > 1) check(plan.patternTimes().get(patterns.getLast()) == expected, "assembly count");
            if (order == Order.LINEAR) {
                stock.remove(RAW, 1);
                reject(plan, CraftingSubmitErrorCode.MISSING_INGREDIENT);
                check(stock.get(RAW) == 3, "missing ingredient was not rolled back");
                stock.add(RAW, 1);
            }
            submit(plan);
            if (slots != null) {
                boolean repair = order == Order.SLOTS && v3;
                check(stock.get(PLAIN) == (repair ? 1 : 0) && stock.get(FILLED) == (order == Order.SLOTS && !v3 ? 1 : 0),
                        "wrong slot charge");
            } else {
                check(stock.get(RAW) == (order == Order.JOINT && !v3 ? 1 : 0), "wrong raw charge");
            }
            int ticks = runUntilIdle(64);
            boolean stalled = order == Order.SLOTS && !v3;
            if (stalled) {
                check(cpu.isBusy() && !link.isDone() && !link.isCanceled() && callbacks == 0 && containers == 0
                        && producers == 1 && assemblies == 0 && received == 0, "expected blocked assembly");
                check(cpu.craftingLogic.getInventory().list.get(A) == 1, "missing stranded intermediate");
                cpu.cancelJob();
                check(link.isCanceled() && !link.isDone(), "cancellation failed");
            } else {
                check(!cpu.isBusy() && link.isDone() && !link.isCanceled(), "not complete");
                check(producers == plan.patternTimes().get(patterns.getFirst()) && received == expected, "bad completion");
                check(assemblies == (patterns.size() == 1 ? 0 : expected), "bad assembly count");
                check(containers == (slots != null ? 1 : 0), "bad container count");
            }
            check(callbacks == 1 && energy > 0 && !cpu.isBusy(), "bad terminal state, callbacks=" + callbacks);
            check(stock.get(TARGET) == 50 && cpu.craftingLogic.getInventory().list.isEmpty(), "bad residual");
            check(Set.of(TARGET, RAW, A, PLAIN, FILLED).containsAll(stock.keySet()), "unexpected item returned");
            check(stock.get(A) == (stalled ? 1 : order == Order.JOINT ? expected / 3 : 0)
                    && stock.get(C) == 0 && stock.get(EMPTY) == 0, "bad leftovers");
            System.out.printf("TBCPU %s %s %d %d %d %d %d %d %d %d %d %s%n", route, order,
                    producers, assemblies, containers, received, stock.get(RAW), stock.get(A), stock.get(PLAIN),
                    stock.get(FILLED), ticks, stalled ? "cancelled" : "completed");
        } finally {
            if (cpu.isBusy()) cpu.cancelJob();
            service.removeGlobalCraftingProvider(this);
            service.removeNode(node);
        }
    }
}
