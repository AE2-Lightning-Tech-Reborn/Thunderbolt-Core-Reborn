package local.tbprobe;

import static appeng.api.networking.crafting.CalculationStrategy.CRAFT_LESS;
import static appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import appeng.api.crafting.IPatternDetails;
import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.ICraftingSimulationRequester;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingCalculation;
import appeng.crafting.pattern.AEProcessingPattern;
import appeng.hooks.ticking.TickHandler;
import appeng.me.service.CraftingService;
import com.google.common.collect.Multimap;
import com.moakiee.thunderbolt.ae2.crafting.CraftingPlanningControl;
import com.moakiee.thunderbolt.api.crafting.CraftingAlgorithmProvider;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;
import com.moakiee.thunderbolt.api.crafting.ICraftingPlanningService;
import com.moakiee.thunderbolt.api.crafting.PlanningChoice;
import com.moakiee.thunderbolt.core.crafting.algorithm.CraftingAlgorithmCalculationStatus;
import com.moakiee.thunderbolt.core.crafting.algorithm.CraftingPlanningService;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltPlanningEngine;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltV2PlanningEngine;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltV3PlanningEngine;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LevelAccessor;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.data.event.GatherDataEvent;

/** Runs the woven AE2 calculation through CraftingService in an isolated NeoForge data run. */
@Mod("tbprobe")
public final class Probe {
    private static final boolean V3 = Boolean.getBoolean("thunderbolt.experimentalPlannerV3");
    private static final ResourceLocation TB = V3 ? ThunderboltV3PlanningEngine.ID : ThunderboltV2PlanningEngine.ID;
    private static final ResourceLocation NATIVE = CraftingPlanningEngines.VANILLA_ID;

    private static final boolean WIDE = Boolean.getBoolean("tbprobe.wide");
    private static final Recipe LINEAR = new Recipe(1, 0);
    private static final List<Recipe> JOINT = WIDE ? List.of(
            new Recipe(1, 3), new Recipe(2, 1), new Recipe(3, 2), new Recipe(4, 3),
            new Recipe(5, 4), new Recipe(6, 5), new Recipe(7, 6), new Recipe(8, 7),
            new Recipe(8, 3), new Recipe(3, 4), new Recipe(5, 5)) : List.of(new Recipe(4, 3));

    private record Recipe(int primary, int side) {
        String label() {
            if (side == 0) return "linear";
            return WIDE ? primary + "-" + side : "joint";
        }
    }

    public Probe(IEventBus bus) {
        bus.addListener(this::gather);
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private void gather(GatherDataEvent event) {
        check(CraftingPlanningControl.class.isAssignableFrom(CraftingCalculation.class), "missing Mixin interface");
        check(Arrays.stream(CraftingCalculation.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("thunderbolt$craftLess")), "missing quantity hook");
        // Data runs skip common setup.
        ThunderboltPlanningEngine.register();
        check(CraftingPlanningEngines.get(TB) == (V3 ? ThunderboltV3PlanningEngine.INSTANCE
                : ThunderboltV2PlanningEngine.INSTANCE), "unexpected engine");
        var level = new ProbeLevel(event.getLookupProvider().join());
        CpuProbe.run(level, V3, NATIVE, TB);
        for (var route : List.of(NATIVE, TB)) {
            for (int[] order : new int[][] { {1, 1}, {2, 1}, {4, 1}, {8, 1}, {128, 1}, {128, 0}, {15, 11}, {8, 4} }) {
                new Fixture(level, route, LINEAR, order[0], order[1], CRAFT_LESS).run();
            }
            for (var recipe : JOINT) {
                for (int raw = 0; raw <= (WIDE ? 5 : 4); raw++) {
                    for (int amount = 1; amount <= (WIDE ? 32 : 16); amount++) {
                        new Fixture(level, route, recipe, amount, raw, CRAFT_LESS).run();
                        new Fixture(level, route, recipe, amount, raw, REPORT_MISSING_ITEMS).run();
                    }
                }
            }
        }
        System.out.println("TBPROBE SUCCESS v3=" + V3);
    }

    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(Probe.class.getClassLoader(), new Class<?>[] { type }, handler));
    }

    static AEProcessingPattern processing(List<GenericStack> inputs, List<GenericStack> outputs) {
        var item = PatternDetailsHelper.encodeProcessingPattern(inputs, outputs);
        var result = new AEProcessingPattern(AEItemKey.of(item));
        check(result.getOutputs().equals(outputs), "encoded output order changed");
        return result;
    }

    private static final class Fixture implements ICraftingProvider, ICraftingSimulationRequester, CraftingAlgorithmProvider {
        private final AEItemKey raw = AEItemKey.of(Items.RAW_IRON);
        private final AEItemKey primary = AEItemKey.of(Items.IRON_INGOT);
        private final AEItemKey side = AEItemKey.of(Items.COPPER_INGOT);
        private final AEItemKey target = AEItemKey.of(Items.COMPASS);
        private final KeyCounter stock = new KeyCounter();
        private final ProbeLevel level;
        private final ResourceLocation route;
        private final Recipe recipe;
        private final int amount;
        private final int available;
        private final CalculationStrategy mode;
        private final List<IPatternDetails> patterns;
        private final IGridNode node;
        private final CraftingPlanningService policy;
        private final CraftingService service;

        Fixture(ProbeLevel level, ResourceLocation route, Recipe recipe, int amount, int available,
                CalculationStrategy mode) {
            this.level = level;
            this.route = route;
            this.recipe = recipe;
            this.amount = amount;
            this.available = available;
            this.mode = mode;
            stock.add(raw, available);
            stock.add(target, 50);
            var input = List.of(new GenericStack(raw, 1));
            var output = List.of(new GenericStack(target, 1));
            patterns = recipe.side() > 0 ? List.of(
                    processing(input, List.of(new GenericStack(primary, recipe.primary()),
                            new GenericStack(side, recipe.side()))),
                    processing(List.of(new GenericStack(primary, 1), new GenericStack(side, 1)), output))
                    : List.of(processing(input, output));

            var storage = proxy(IStorageService.class, (p, m, a) -> switch (m.getName()) {
                case "getCachedInventory" -> stock;
                case "addGlobalStorageProvider" -> null;
                default -> throw new UnsupportedOperationException(m.toString());
            });
            var grid = proxy(IGrid.class, (p, m, a) -> switch (m.getName()) {
                case "getCraftingService" -> this.crafting();
                case "getStorageService" -> storage;
                case "getService" -> {
                    check(a[0] == ICraftingPlanningService.class, "unexpected grid service " + a[0]);
                    yield this.planning();
                }
                default -> throw new UnsupportedOperationException(m.toString());
            });
            node = proxy(IGridNode.class, (p, m, a) -> switch (m.getName()) {
                case "getGrid" -> grid;
                case "getService" -> a[0] == CraftingAlgorithmProvider.class ? this : null;
                case "isOnline" -> true;
                default -> throw new UnsupportedOperationException(m.toString());
            });
            policy = new CraftingPlanningService(grid);
            if (route.equals(TB)) {
                policy.addNode(node, new CompoundTag());
            }
            var expected = route.equals(TB) ? List.of(PlanningChoice.engine(TB), PlanningChoice.VANILLA)
                    : List.of(PlanningChoice.VANILLA);
            check(policy.resolve().equals(expected), "wrong policy " + policy.resolve());
            service = new CraftingService(grid, storage, null);
        }

        private CraftingService crafting() { return service; }
        private CraftingPlanningService planning() { return policy; }
        @Override public ResourceLocation getProvidedAlgorithm() { return TB; }
        @Override public ResourceLocation getSelectedAlgorithm() { return TB; }
        @Override public int getPriority() { return 10; }
        @Override public IGridNode getGridNode() { return node; }
        @Override public IActionSource getActionSource() { return null; }
        @Override public List<IPatternDetails> getAvailablePatterns() { return patterns; }
        @Override public boolean isBusy() { return false; }
        @Override public boolean pushPattern(IPatternDetails pattern, KeyCounter[] input) {
            throw new AssertionError("unexpected dispatch");
        }

        void run() {
            service.addGlobalCraftingProvider(this);
            try {
                check(service.getCraftingFor(target).size() == 1, "unmounted target");
                check(patterns.size() == 1 || service.getCraftingFor(primary).size() == 1, "unmounted producer");
                var driver = new Driver(level);
                var future = CraftingAlgorithmCalculationStatus.track(this,
                        () -> service.beginCraftingCalculation(level, this, target, amount, mode));
                try {
                    var plan = driver.await(future);
                    check(route.equals(CraftingAlgorithmCalculationStatus.selected(future)), "unexpected fallback");
                    record(plan);
                } finally {
                    if (!future.isDone()) {
                        future.cancel(true);
                    }
                    CraftingAlgorithmCalculationStatus.forget(future);
                }
            } catch (Exception failure) {
                throw new IllegalStateException(route + " " + amount + "/" + available + " " + mode, failure);
            } finally {
                service.removeGlobalCraftingProvider(this);
                check(service.getCraftingFor(target).isEmpty(), "provider removal failed");
            }
        }

        private void record(ICraftingPlan plan) {
            boolean joint = patterns.size() == 2;
            check(stock.get(raw) == available && stock.get(target) == 50, "stock changed");
            check(plan.finalOutput().what().equals(target) && !plan.multiplePaths(), "unexpected target or routes");
            check(plan.emittedItems().isEmpty() && Set.of(raw).containsAll(plan.usedItems().keySet()), "unexpected use");
            check(Set.of(raw, side).containsAll(plan.missingItems().keySet()), "unexpected missing item");
            check(plan.simulation() == !plan.missingItems().isEmpty(), "simulation mismatch");
            check(plan.patternTimes().size() == patterns.size(), "unexpected pattern count");
            for (var pattern : patterns) {
                check(plan.patternTimes().keySet().stream().anyMatch(p -> p == pattern), "pattern identity changed");
            }
            System.out.printf("TBPROBE %s %s %d %d %s %d %b %d %d %d %d %d %d%n",
                    route, recipe.label(), amount, available, mode, plan.finalOutput().amount(),
                    plan.simulation(), plan.bytes(), plan.usedItems().get(raw), plan.missingItems().get(raw),
                    plan.missingItems().get(side), plan.patternTimes().get(patterns.get(0)),
                    joint ? plan.patternTimes().get(patterns.get(1)) : 0L);
        }
    }

    /** AE2 registers its own worker. Only replace the server tick that grants it time slices. */
    static final class Driver {
        private final ProbeLevel level;
        private final Multimap<LevelAccessor, CraftingCalculation> queue;
        private CraftingCalculation active;

        @SuppressWarnings("unchecked")
        Driver(ProbeLevel level) throws ReflectiveOperationException {
            this.level = level;
            var field = TickHandler.class.getDeclaredField("craftingJobs");
            field.setAccessible(true);
            queue = (Multimap<LevelAccessor, CraftingCalculation>) field.get(TickHandler.instance());
            synchronized (queue) {
                check(queue.get(level).isEmpty(), "leftover AE2 jobs");
            }
        }

        ICraftingPlan await(Future<ICraftingPlan> future) throws Exception {
            var driver = new FutureTask<>(() -> {
                int slices = 0;
                while (!future.isDone()) {
                    synchronized (queue) {
                        for (var job : queue.get(level)) {
                            check(active == null || active == job, "multiple AE2 jobs");
                            active = job;
                        }
                    }
                    if (active != null && active.simulateFor(1000)) {
                        slices++;
                    }
                    LockSupport.parkNanos(1_000_000L);
                }
                return slices;
            });
            Thread.ofPlatform().daemon(true).name("probe-simulation-driver").start(driver);
            var plan = future.get(10, TimeUnit.SECONDS);
            check(driver.get(1, TimeUnit.SECONDS) > 0, "no simulation slice");
            check(active.isSimulation() == plan.simulation(), "AE2 simulation flag mismatch");
            check(!active.simulateFor(1000), "job still active");
            synchronized (queue) {
                check(queue.remove(level, active), "missing registered job");
            }
            return plan;
        }
    }
}
