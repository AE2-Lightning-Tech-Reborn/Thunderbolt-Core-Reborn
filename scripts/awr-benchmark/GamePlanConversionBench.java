package com.moakiee.thunderbolt.core.crafting.planner;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.crafting.inv.ChildCraftingSimulationState;
import appeng.crafting.inv.ListCraftingInventory;
import com.moakiee.thunderbolt.core.crafting.pattern.CraftingStockPolicy;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraftforge.fml.loading.EarlyLoadingException;
import net.minecraftforge.fml.loading.LoadingModList;

/** Game-object fixtures matching FastCraftingPlannerPlanConversionTest, without game startup. */
public final class GamePlanConversionBench {
    private static volatile Object sink;
    private static String scenarioPrefix = "";
    private static final com.sun.management.ThreadMXBean ALLOCATION =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private GamePlanConversionBench() {}

    public static void main(String[] args) throws Throwable {
        LoadingModList.of(List.of(), List.of(), new EarlyLoadingException("benchmark bootstrap", null, List.of()));
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // Real AE2 always loads multiple AEKey subclasses (AEItemKey, AEFluidKey, ...); load a
        // second bench subclass before timing so A/B do not diverge on single-subclass CHA.
        sink = new AuxiliaryKey("aux");
        boolean skipProjection = args.length > 0 && args[0].equals("skip-projection");
        if (args.length > 0 && !skipProjection) scenarioPrefix = args[0];
        for (int depth : new int[] {1, 8}) {
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            var graphBuilder = CraftGraph.<AEKey>builder();
            var sources = new HashMap<AEKey, Set<IPatternDetails>>();
            AEKey[] keys = new AEKey[depth + 1];
            for (int i = 0; i <= depth; i++) keys[i] = new TestKey("l" + i);
            for (int i = 0; i < depth; i++) {
                var source = new FakePattern(keys[i], new IPatternDetails.IInput[] {
                        new FakeInput(new GenericStack(keys[i + 1], 2))});
                patterns.put(keys[i], List.of(source));
                sources.put(keys[i], Set.of(source));
                graphBuilder.pattern(new CraftPattern<>(keys[i], 1,
                        List.of(CraftInput.of(keys[i + 1], 2)), source));
            }
            long stock = (1L << depth) * 16;
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(keys[depth], stock, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                    GamePlanConversionBench.class.getClassLoader(),
                    new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "getCraftingFor" -> patterns.getOrDefault(arguments[0], List.of());
                        case "getCraftables" -> patterns.keySet();
                        case "canEmitFor" -> false;
                        case "getFuzzyCraftable" -> null;
                        case "thunderbolt$getCraftingProviderRevision" -> 1L;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            var session = new FastCraftingPlanner.CalculationSession();
            run("game-chain" + depth + "-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], 1, false), 1);
            run("game-chain" + depth + "-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], 1, false, null, session), 1);
            for (int count : new int[] {4, 8}) run("game-chain" + depth + "-probes" + count, () -> {
                var series = new FastCraftingPlanner.CalculationSession();
                for (int i = 1; i <= count; i++) sink = FastCraftingPlanner.tryAttempt(
                        service, network, null, keys[0], i, false, null, series);
            }, count);
            var internal = CraftPlannerV2.plan(graphBuilder.stock(keys[depth], stock).build(), keys[0], 1);
            var lookup = MethodHandles.privateLookupIn(FastCraftingPlanner.class, MethodHandles.lookup());
            MethodHandle byteCalculator;
            try {
                byteCalculator = MethodHandles.insertArguments(lookup.findStatic(
                        FastCraftingPlanner.class, "computeBytes", MethodType.methodType(
                                long.class, CraftPlan.class, Map.class, Map.class,
                                boolean.class, boolean.class)), 3, false, false);
            } catch (NoSuchMethodException baseline) {
                try {
                    byteCalculator = MethodHandles.insertArguments(lookup.findStatic(
                            FastCraftingPlanner.class, "computeBytes", MethodType.methodType(
                                    long.class, CraftPlan.class, Map.class, Map.class, boolean.class)), 3, false);
                } catch (NoSuchMethodException earlierBaseline) {
                    byteCalculator = lookup.findStatic(FastCraftingPlanner.class, "computeBytes",
                            MethodType.methodType(long.class, CraftPlan.class, Map.class, Map.class));
                }
            }
            var computeBytes = byteCalculator;
            boolean byteCountPrecomputed;
            MethodHandle converter;
            try {
                converter = lookup.findStatic(FastCraftingPlanner.class, "toAe2Plan",
                        MethodType.methodType(appeng.crafting.CraftingPlan.class, AEKey.class, long.class,
                                CraftPlan.class, boolean.class, boolean.class, Map.class, long.class,
                                Set.class, ChildCraftingSimulationState.class, CraftingStockPolicy.class));
                byteCountPrecomputed = true;
            } catch (NoSuchMethodException forgeBaseline) {
                converter = lookup.findStatic(FastCraftingPlanner.class, "toAe2Plan",
                        MethodType.methodType(appeng.crafting.CraftingPlan.class, AEKey.class, long.class,
                                CraftPlan.class, boolean.class, boolean.class, Map.class, Map.class,
                                Set.class, ChildCraftingSimulationState.class, CraftingStockPolicy.class));
                byteCountPrecomputed = false;
            }
            var convert = converter;
            boolean precomputeBytes = byteCountPrecomputed;
            run("game-chain" + depth + "-conversion", () -> {
                // Same post-core pipeline, using the fixture's known absence of tag conversions.
                if (ExactPlanPreview.needsExact(internal)) throw new AssertionError("ordinary fixture overflow");
                var projected = skipProjection ? internal : IdOnlyInputGroups.project(internal);
                var conversionStock = new ChildCraftingSimulationState(network);
                if (precomputeBytes) {
                    long bytes = (long) computeBytes.invoke(projected, Map.of(), sources);
                    sink = convert.invoke(keys[0], 1L, projected, false, false, Map.of(), bytes,
                            Set.of(), conversionStock, null);
                } else {
                    sink = convert.invoke(keys[0], 1L, projected, false, false, Map.of(), sources,
                            Set.of(), conversionStock, null);
                }
            }, 1);
        }
        runAlternatives();
        runFuzzy();
        runMidStock();
        runCombos();
        runByproducts();
        runScaledInputs();
        runCatalog(args);
        runPlayerInteractive();
    }

    private static void runScaledInputs() throws Throwable {
        if (!"game-scaled-".startsWith(scenarioPrefix) && !scenarioPrefix.startsWith("game-scaled-")) return;
        for (String mode : new String[] {"ordinary", "returned", "container", "all-multiplied"}) {
            for (long multiplier : new long[] {1, 3}) {
                if (mode.equals("all-multiplied") && multiplier == 1) continue;
                String name = "game-scaled-" + mode + "-m" + multiplier + "-first";
                AEKey target = new TestKey(name + "-target");
                AEKey raw = new TestKey(name + "-raw");
                AEKey side = new TestKey(name + "-side");
                AEKey fuel = new TestKey(name + "-fuel");
                var slot = new IPatternDetails.IInput() {
                    private final GenericStack[] possible = {new GenericStack(raw, 2)};
                    @Override public GenericStack[] getPossibleInputs() { return possible; }
                    @Override public long getMultiplier() { return multiplier; }
                    @Override public boolean isValid(AEKey key, Level level) { return raw.equals(key); }
                    @Override public AEKey getRemainingKey(AEKey template) {
                        return switch (mode) {
                            case "returned" -> raw;
                            case "container" -> side;
                            default -> null;
                        };
                    }
                };
                long fuelMultiplier = mode.equals("all-multiplied") ? multiplier : 1;
                var fuelSlot = new IPatternDetails.IInput() {
                    private final GenericStack[] possible = {new GenericStack(fuel, 1)};
                    @Override public GenericStack[] getPossibleInputs() { return possible; }
                    @Override public long getMultiplier() { return fuelMultiplier; }
                    @Override public boolean isValid(AEKey key, Level level) { return fuel.equals(key); }
                    @Override public AEKey getRemainingKey(AEKey template) { return null; }
                };
                var source = new FakePattern(target, new IPatternDetails.IInput[] {slot, fuelSlot});
                var inventory = new ListCraftingInventory(key -> {});
                inventory.insert(raw, 100, Actionable.MODULATE);
                inventory.insert(fuel, 100, Actionable.MODULATE);
                var network = new ChildCraftingSimulationState(inventory);
                var service = singlePatternService(target, source, Set.of(target));
                var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 4, false);
                long expectedRaw = mode.equals("returned") ? multiplier * 5 : 2 * multiplier * 4;
                if (!check.handled() || check.plan() == null || check.plan().simulation()
                        || !check.plan().missingItems().isEmpty()
                        || check.plan().usedItems().get(raw) != expectedRaw
                        || check.plan().usedItems().get(fuel) != 4 * fuelMultiplier
                        || check.plan().patternTimes().get(source) != 4L) {
                    throw new AssertionError("unexpected scaled input fixture for " + name);
                }
                runBatched(name, () -> sink = FastCraftingPlanner.tryAttempt(
                        service, network, null, target, 4, false), 1, 2_000);
            }
        }
    }

    private static void runByproducts() throws Throwable {
        if (!"game-byproducts-first".startsWith(scenarioPrefix)
                && !"game-byproducts-probe".startsWith(scenarioPrefix)) return;
        AEKey target = new TestKey("byproduct-target");
        AEKey raw = new TestKey("byproduct-raw");
        AEKey side = new TestKey("byproduct-side");
        var inputs = new IPatternDetails.IInput[] {new FakeInput(new GenericStack(raw, 1))};
        var outputs = new GenericStack[] {new GenericStack(target, 1), new GenericStack(side, 1)};
        var source = new IPatternDetails() {
            @Override public AEItemKey getDefinition() { return null; }
            @Override public IInput[] getInputs() { return inputs; }
            @Override public GenericStack[] getOutputs() { return outputs; }
        };
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(raw, 100, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);
        var service = singlePatternService(target, source, Set.of(target, side));
        var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
        if (!check.handled() || check.plan() == null || check.plan().simulation()
                || !check.plan().missingItems().isEmpty()
                || check.plan().usedItems().get(raw) != 1L
                || check.plan().patternTimes().get(source) != 1L) {
            throw new AssertionError("unexpected byproduct fixture plan");
        }
        var session = new FastCraftingPlanner.CalculationSession();
        runBatched("game-byproducts-first", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, target, 1, false), 1, 2_000);
        runBatched("game-byproducts-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, target, 1, false, null, session), 1, 2_000);
    }

    private static void runCombos() throws Throwable {
        if (!"game-combos-".startsWith(scenarioPrefix) && !scenarioPrefix.startsWith("game-combos-")) {
            return;
        }
        // 1. Nine distinct single-choice input slots
        {
            AEKey target = new TestKey("nine-target");
            var slots = new IPatternDetails.IInput[9];
            var inventory = new ListCraftingInventory(key -> {});
            for (int i = 0; i < 9; i++) {
                AEKey in = new TestKey("nine-in-" + i);
                slots[i] = new FakeInput(new GenericStack(in, 1));
                inventory.insert(in, 16, Actionable.MODULATE);
            }
            var source = new FakePattern(target, slots);
            var network = new ChildCraftingSimulationState(inventory);
            var service = singlePatternService(target, source, Set.of(target));
            var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().patternTimes().get(source) != 1L) {
                throw new AssertionError("unexpected nine-single fixture plan");
            }
            run("game-combos-nine-single-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, target, 1, false), 1);
        }
        // 2. Eight single-choice slots + last slot with two candidates
        {
            AEKey target = new TestKey("last2-target");
            var slots = new IPatternDetails.IInput[9];
            var inventory = new ListCraftingInventory(key -> {});
            for (int i = 0; i < 8; i++) {
                AEKey in = new TestKey("last2-in-" + i);
                slots[i] = new FakeInput(new GenericStack(in, 1));
                inventory.insert(in, 16, Actionable.MODULATE);
            }
            AEKey optA = new TestKey("last2-opt-a");
            AEKey optB = new TestKey("last2-opt-b");
            slots[8] = new FakeInput(new GenericStack(optA, 1), new GenericStack(optB, 1));
            inventory.insert(optA, 1, Actionable.MODULATE);
            inventory.insert(optB, 1, Actionable.MODULATE);
            var source = new FakePattern(target, slots);
            var network = new ChildCraftingSimulationState(inventory);
            var service = singlePatternService(target, source, Set.of(target));
            var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 2, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().patternTimes().get(source) != 2L) {
                throw new AssertionError("unexpected last-two fixture plan");
            }
            run("game-combos-last-two-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, target, 2, false), 1);
        }
        // 3. Four 4-candidate slots (256 combinations truncated at FUZZY_NONCYCLE_STEPS = 64 with ties)
        {
            AEKey target = new TestKey("tietrunc-target");
            var slots = new IPatternDetails.IInput[4];
            var inventory = new ListCraftingInventory(key -> {});
            for (int s = 0; s < 4; s++) {
                var cands = new GenericStack[4];
                for (int c = 0; c < 4; c++) {
                    AEKey k = new TestKey("tietrunc-s" + s + "-c" + c);
                    cands[c] = new GenericStack(k, 1);
                    inventory.insert(k, 10 - c, Actionable.MODULATE);
                }
                slots[s] = new FakeInput(cands);
            }
            var source = new FakePattern(target, slots);
            var network = new ChildCraftingSimulationState(inventory);
            var service = singlePatternService(target, source, Set.of(target));
            var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().patternTimes().get(source) != 1L) {
                throw new AssertionError("unexpected tie-trunc fixture plan");
            }
            runBatched("game-combos-tie-trunc-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, target, 1, false), 1, 1_000);
        }
        // 4. Single declared template expanding to two same-ID craftable variants
        {
            AEKey target = new TestKey("sameid-target");
            AEKey declared = new TestKey("sameid-mat", "v0");
            AEKey variant = new TestKey("sameid-mat", "v1");
            AEKey raw = new TestKey("sameid-raw");
            var slot = new IPatternDetails.IInput() {
                private final GenericStack[] possible = {new GenericStack(declared, 1)};
                @Override public GenericStack[] getPossibleInputs() { return possible; }
                @Override public long getMultiplier() { return 1; }
                @Override public boolean isValid(AEKey key, Level level) {
                    return declared.dropSecondary().equals(key.dropSecondary());
                }
                @Override public AEKey getRemainingKey(AEKey template) { return null; }
            };
            var rootPattern = new FakePattern(target, new IPatternDetails.IInput[] {slot});
            var variantPattern = new FakePattern(variant, new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(raw, 1))});
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            patterns.put(target, List.of(rootPattern));
            patterns.put(variant, List.of(variantPattern));
            var craftables = new LinkedHashSet<AEKey>(List.of(target, variant));
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(raw, 16, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                    GamePlanConversionBench.class.getClassLoader(),
                    new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "getCraftingFor" -> patterns.getOrDefault(arguments[0], List.of());
                        case "getCraftables" -> craftables;
                        case "canEmitFor" -> false;
                        case "getFuzzyCraftable" -> null;
                        case "thunderbolt$getCraftingProviderRevision" -> 1L;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().patternTimes().get(rootPattern) != 1L
                    || check.plan().patternTimes().get(variantPattern) != 1L) {
                throw new AssertionError("unexpected sameid-variant fixture plan");
            }
            run("game-combos-sameid-variant-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, target, 1, false), 1);
        }
    }

    private static ICraftingService singlePatternService(AEKey target, IPatternDetails source, Set<AEKey> craftables) {
        return (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> target.equals(arguments[0]) ? List.of(source) : List.of();
                    case "getCraftables" -> craftables;
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static void runMidStock() throws Throwable {
        if (!"game-midstock-chain8-first".startsWith(scenarioPrefix)
                && !"game-midstock-chain8-probe".startsWith(scenarioPrefix)
                && !"game-midstock-chain8-probes4".startsWith(scenarioPrefix)
                && !"game-midstock-chain8-probes8".startsWith(scenarioPrefix)) {
            return;
        }
        int depth = 8;
        var patterns = new HashMap<AEKey, List<IPatternDetails>>();
        AEKey[] keys = new AEKey[depth + 1];
        for (int i = 0; i <= depth; i++) keys[i] = new TestKey("ms" + i);
        for (int i = 0; i < depth; i++) {
            var source = new FakePattern(keys[i], new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(keys[i + 1], 1))});
            patterns.put(keys[i], List.of(source));
        }
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(keys[1], 4, Actionable.MODULATE);
        inventory.insert(keys[depth], 16, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);
        var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> patterns.getOrDefault(arguments[0], List.of());
                    case "getCraftables" -> patterns.keySet();
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var check = FastCraftingPlanner.tryAttempt(service, network, null, keys[0], 1, false);
        if (!check.handled() || check.plan() == null || check.plan().simulation()
                || !check.plan().missingItems().isEmpty()
                || check.plan().usedItems().get(keys[1]) != 1L
                || check.plan().patternTimes().size() != 1) {
            throw new AssertionError("unexpected mid-stock game fixture plan");
        }
        var session = new FastCraftingPlanner.CalculationSession();
        run("game-midstock-chain8-first", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, keys[0], 1, false), 1);
        run("game-midstock-chain8-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, keys[0], 1, false, null, session), 1);
        for (int count : new int[] {4, 8}) run("game-midstock-chain8-probes" + count, () -> {
            var series = new FastCraftingPlanner.CalculationSession();
            for (int i = 1; i <= count; i++) sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], i, false, null, series);
        }, count);
    }

    private static void runCatalog(String[] args) throws Throwable {
        boolean reverse = args.length > 1 && args[1].equals("desc");
        int[] sizes = reverse ? new int[] {1024, 128, 0} : new int[] {0, 128, 1024};
        for (int unrelated : sizes) {
            var extras = new LinkedHashSet<AEKey>();
            for (int i = 0; i < unrelated; i++) extras.add(new TestKey("unrelated-" + i));
            runCatalogCase("game-catalog-" + unrelated, extras);
        }
        {
            var largeExtras = new LinkedHashSet<AEKey>();
            for (int i = 0; i < 4096; i++) largeExtras.add(new TestKey("unrelated-lg-" + i));
            runCatalogCase("game-catalog-4096", largeExtras);
        }
        var mixedVariants = new LinkedHashSet<AEKey>();
        for (int i = 0; i < 512; i++) mixedVariants.add(new TestKey("unrelated-" + i));
        for (int g = 0; g < 64; g++) {
            for (int v = 0; v < 8; v++) {
                mixedVariants.add(new TestKey("variant-group-" + g, "v" + v));
            }
        }
        runCatalogCase("game-catalog-variants-1024", mixedVariants);

        var allVariants = new LinkedHashSet<AEKey>();
        for (int g = 0; g < 64; g++) {
            for (int v = 0; v < 16; v++) {
                allVariants.add(new TestKey("dense-group-" + g, "v" + v));
            }
        }
        runCatalogCase("game-catalog-allvariants-1024", allVariants);
    }

    private static void runCatalogCase(String prefix, Set<AEKey> extraCraftables) throws Throwable {
        if (!(prefix + "-first").startsWith(scenarioPrefix) && !(prefix + "-probe").startsWith(scenarioPrefix)) {
            return;
        }
        AEKey target = new TestKey("l0");
        AEKey raw = new TestKey("l1");
        var source = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(new GenericStack(raw, 2))});
        var patterns = new HashMap<AEKey, List<IPatternDetails>>();
        patterns.put(target, List.of(source));
        var craftables = new LinkedHashSet<AEKey>(patterns.keySet());
        craftables.addAll(extraCraftables);
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(raw, 32, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);
        var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> patterns.getOrDefault(arguments[0], List.of());
                    case "getCraftables" -> craftables;
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 1, false);
        if (!check.handled() || check.plan() == null || check.plan().simulation()
                || !check.plan().missingItems().isEmpty()
                || check.plan().usedItems().get(raw) != 2L
                || check.plan().patternTimes().get(source) != 1L
                || check.plan().bytes() != 20L) {
            throw new AssertionError("unexpected catalog fixture plan for " + prefix);
        }
        var session = new FastCraftingPlanner.CalculationSession();
        runBatched(prefix + "-first", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, target, 1, false), 1, 512);
        runBatched(prefix + "-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, target, 1, false, null, session), 1, 512);
    }

    private static void runPlayerInteractive() throws Throwable {
        // 1. Missing preview (empty stock / simulate=true)
        if ("game-missing-preview-first".startsWith(scenarioPrefix)
                || "game-missing-preview-probe".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-missing-preview")) {
            int depth = 6;
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            AEKey[] keys = new AEKey[depth + 1];
            for (int i = 0; i <= depth; i++) keys[i] = new TestKey("mp" + i);
            for (int i = 0; i < depth; i++) {
                var src = new FakePattern(keys[i], new IPatternDetails.IInput[] {
                        new FakeInput(new GenericStack(keys[i + 1], 2))});
                patterns.put(keys[i], List.of(src));
            }
            var inventory = new ListCraftingInventory(key -> {});
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, patterns.keySet());
            var check = FastCraftingPlanner.tryAttempt(service, network, null, keys[0], 1, true);
            if (!check.handled() || check.plan() == null || !check.plan().simulation()
                    || check.plan().missingItems().get(keys[depth]) != (1L << depth)) {
                throw new AssertionError("unexpected missing-preview game fixture");
            }
            var session = new FastCraftingPlanner.CalculationSession();
            runBatched("game-missing-preview-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], 1, true), 1, 2_000);
            runBatched("game-missing-preview-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], 1, true, null, session), 1, 4_000);
        }
        // 2. CRAFT_LESS binary-search probe series
        if ("game-craftless-bisect".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-craftless-bisect")) {
            AEKey target = new TestKey("cl-target");
            AEKey mid = new TestKey("cl-mid");
            AEKey raw = new TestKey("cl-raw");
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            patterns.put(target, List.of(new FakePattern(target, new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(mid, 2))})));
            patterns.put(mid, List.of(new FakePattern(mid, new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(raw, 3))})));
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(raw, 37 * 6L, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, patterns.keySet());
            long[] probes = {64L, 32L, 48L, 40L, 36L, 38L, 37L};
            var checkSession = new FastCraftingPlanner.CalculationSession();
            for (long amt : probes) {
                var res = FastCraftingPlanner.tryAttempt(service, network, null, target, amt, false, null, checkSession);
                if (!res.handled() || (res.plan() != null) != (amt <= 37L)) {
                    throw new AssertionError("unexpected craftless-bisect outcome for " + amt);
                }
            }
            runBatched("game-craftless-bisect", () -> {
                var series = new FastCraftingPlanner.CalculationSession();
                for (long amt : probes) {
                    sink = FastCraftingPlanner.tryAttempt(service, network, null, target, amt, false, null, series);
                }
            }, probes.length, 1_000);
        }
        // 3. Container return & refill cycle via getRemainingKey (1 filled bucket reused across 12 crafts)
        if ("game-container-cycle-first".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-container-cycle")) {
            AEKey target = new TestKey("cc-plate");
            AEKey raw = new TestKey("cc-dust");
            AEKey filled = new TestKey("cc-water-bucket");
            AEKey empty = new TestKey("cc-empty-bucket");
            AEKey waterCell = new TestKey("cc-water-cell");
            var bucketSlot = new IPatternDetails.IInput() {
                private final GenericStack[] possible = {new GenericStack(filled, 1)};
                @Override public GenericStack[] getPossibleInputs() { return possible; }
                @Override public long getMultiplier() { return 1; }
                @Override public boolean isValid(AEKey key, Level level) { return filled.equals(key); }
                @Override public AEKey getRemainingKey(AEKey template) { return filled.equals(template) ? empty : null; }
            };
            var craftPlate = new FakePattern(target, new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(raw, 2)), bucketSlot});
            var refillBucket = new FakePattern(filled, new IPatternDetails.IInput[] {
                    new FakeInput(new GenericStack(empty, 1)),
                    new FakeInput(new GenericStack(waterCell, 1))});
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            patterns.put(target, List.of(craftPlate));
            patterns.put(filled, List.of(refillBucket));
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(raw, 64, Actionable.MODULATE);
            inventory.insert(filled, 1, Actionable.MODULATE);
            inventory.insert(waterCell, 32, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, patterns.keySet());
            var check = FastCraftingPlanner.tryAttempt(service, network, null, target, 12, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().usedItems().get(filled) != 1L
                    || check.plan().patternTimes().get(craftPlate) != 12L) {
                throw new AssertionError("unexpected container-cycle game fixture");
            }
            runBatched("game-container-cycle-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, target, 12, false), 1, 1_000);
        }
        // 4. Multi-step chain with isolated unconsumed byproducts
        if ("game-isolated-byproduct-chain-first".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-isolated-byproduct")) {
            int depth = 4;
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            AEKey[] keys = new AEKey[depth + 1];
            for (int i = 0; i <= depth; i++) keys[i] = new TestKey("ib" + i);
            for (int i = 0; i < depth; i++) {
                var in = new IPatternDetails.IInput[] {new FakeInput(new GenericStack(keys[i + 1], 2))};
                var out = new GenericStack[] {new GenericStack(keys[i], 1), new GenericStack(new TestKey("ib-waste-" + i), 1)};
                patterns.put(keys[i], List.of(new IPatternDetails() {
                    @Override public AEItemKey getDefinition() { return null; }
                    @Override public IInput[] getInputs() { return in; }
                    @Override public GenericStack[] getOutputs() { return out; }
                }));
            }
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(keys[depth], 256, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, patterns.keySet());
            var check = FastCraftingPlanner.tryAttempt(service, network, null, keys[0], 2, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()) {
                throw new AssertionError("unexpected isolated-byproduct-chain game fixture");
            }
            runBatched("game-isolated-byproduct-chain-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], 2, false), 1, 1_000);
        }
        // 5. Sequential different orders sharing a 2,048-entry catalog
        if ("game-multi-target-sequential".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-multi-target")) {
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            var craftables = new LinkedHashSet<AEKey>();
            AEKey[] targets = new AEKey[4];
            var inventory = new ListCraftingInventory(key -> {});
            for (int t = 0; t < 4; t++) {
                targets[t] = new TestKey("seq-target-" + t);
                AEKey raw = new TestKey("seq-raw-" + t);
                patterns.put(targets[t], List.of(new FakePattern(targets[t], new IPatternDetails.IInput[] {
                        new FakeInput(new GenericStack(raw, 2))})));
                craftables.add(targets[t]);
                inventory.insert(raw, 64, Actionable.MODULATE);
            }
            for (int i = 0; i < 2048; i++) craftables.add(new TestKey("seq-noise-" + i));
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, craftables);
            for (AEKey t : targets) {
                var check = FastCraftingPlanner.tryAttempt(service, network, null, t, 4, false);
                if (!check.handled() || check.plan() == null || check.plan().simulation()) {
                    throw new AssertionError("unexpected multi-target-sequential fixture for " + t);
                }
            }
            runBatched("game-multi-target-sequential", () -> {
                for (AEKey t : targets) {
                    sink = FastCraftingPlanner.tryAttempt(service, network, null, t, 4, false);
                }
            }, targets.length, 200);
        }
        // 6. Saturated big-amount preview (amount >= Sat.SAT) on a multi-tier chain
        if ("game-exact-big-preview-first".startsWith(scenarioPrefix)
                || "game-exact-big-preview-probe".startsWith(scenarioPrefix)
                || scenarioPrefix.startsWith("game-exact-big-preview")) {
            int depth = 6;
            var patterns = new HashMap<AEKey, List<IPatternDetails>>();
            AEKey[] keys = new AEKey[depth + 1];
            for (int i = 0; i <= depth; i++) keys[i] = new TestKey("eb" + i);
            for (int i = 0; i < depth; i++) {
                var src = new FakePattern(keys[i], new IPatternDetails.IInput[] {
                        new FakeInput(new GenericStack(keys[i + 1], 2))});
                patterns.put(keys[i], List.of(src));
            }
            var inventory = new ListCraftingInventory(key -> {});
            inventory.insert(keys[depth], 1024, Actionable.MODULATE);
            var network = new ChildCraftingSimulationState(inventory);
            var service = mapService(patterns, patterns.keySet());
            var check = FastCraftingPlanner.tryAttempt(service, network, null, keys[0], Sat.SAT, false);
            if (!check.handled() || check.plan() == null || !check.plan().simulation()
                    || com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports.get(check.plan()) == null) {
                throw new AssertionError("unexpected exact-big-preview game fixture");
            }
            var session = new FastCraftingPlanner.CalculationSession();
            runBatched("game-exact-big-preview-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], Sat.SAT, false), 1, 1_000);
            runBatched("game-exact-big-preview-probe", () -> sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, keys[0], Sat.SAT, false, null, session), 1, 2_000);
        }
    }

    private static ICraftingService mapService(Map<AEKey, List<IPatternDetails>> patterns, Set<AEKey> craftables) {
        return (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> patterns.getOrDefault(arguments[0], List.of());
                    case "getCraftables" -> craftables;
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static void runFuzzy() throws Throwable {
        AEKey output = new TestKey("fuzzy-target");
        AEKey raw = new TestKey("fuzzy-raw");
        AEKey other = new TestKey("fuzzy-other");
        var source = new FakePattern(output, new IPatternDetails.IInput[] {
                new FakeInput(new GenericStack(raw, 1), new GenericStack(other, 1))});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(raw, 1, Actionable.MODULATE);
        inventory.insert(other, 1, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);
        var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> output.equals(arguments[0]) ? List.of(source) : List.of();
                    case "getCraftables" -> Set.of(output);
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        run("game-fuzzy-first", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, output, 2, false), 1);
        run("game-fuzzy-probes2", () -> {
            var session = new FastCraftingPlanner.CalculationSession();
            for (int amount = 1; amount <= 2; amount++) sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, output, amount, false, null, session);
        }, 2);
        // Multi-plank chest-like fuzzy slot (4 substitutes, multiplier=8) satisfied by a 4-way mix
        {
            AEKey chest = new TestKey("fuzzy-chest");
            AEKey[] planks = {
                    new TestKey("fuzzy-oak"), new TestKey("fuzzy-spruce"),
                    new TestKey("fuzzy-birch"), new TestKey("fuzzy-acacia")};
            var chestSlot = new IPatternDetails.IInput() {
                private final GenericStack[] possible = {
                        new GenericStack(planks[0], 1), new GenericStack(planks[1], 1),
                        new GenericStack(planks[2], 1), new GenericStack(planks[3], 1)};
                @Override public GenericStack[] getPossibleInputs() { return possible; }
                @Override public long getMultiplier() { return 8; }
                @Override public boolean isValid(AEKey key, Level level) {
                    for (AEKey p : planks) if (p.equals(key)) return true;
                    return false;
                }
                @Override public AEKey getRemainingKey(AEKey template) { return null; }
            };
            var chestPattern = new FakePattern(chest, new IPatternDetails.IInput[] {chestSlot});
            var chestInv = new ListCraftingInventory(key -> {});
            for (AEKey p : planks) chestInv.insert(p, 24, Actionable.MODULATE);
            var chestNet = new ChildCraftingSimulationState(chestInv);
            var chestSvc = singlePatternService(chest, chestPattern, Set.of(chest));
            var check = FastCraftingPlanner.tryAttempt(chestSvc, chestNet, null, chest, 8, false);
            if (!check.handled() || check.plan() == null || check.plan().simulation()
                    || !check.plan().missingItems().isEmpty()
                    || check.plan().patternTimes().get(chestPattern) != 8L) {
                throw new AssertionError("unexpected fuzzy-multi-plank fixture plan");
            }
            runBatched("game-fuzzy-multi-plank-first", () -> sink = FastCraftingPlanner.tryAttempt(
                    chestSvc, chestNet, null, chest, 8, false), 1, 1_000);
        }
    }

    private static void runAlternatives() throws Throwable {
        AEKey output = new TestKey("alternative-target");
        AEKey raw = new TestKey("alternative-raw");
        AEKey other = new TestKey("alternative-other");
        var first = new FakePattern(output, new IPatternDetails.IInput[] {
                new FakeInput(new GenericStack(raw, 1))});
        var second = new FakePattern(output, new IPatternDetails.IInput[] {
                new FakeInput(new GenericStack(other, 2))});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(raw, 100, Actionable.MODULATE);
        inventory.insert(other, 100, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);
        var service = (ICraftingService) java.lang.reflect.Proxy.newProxyInstance(
                GamePlanConversionBench.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getCraftingFor" -> output.equals(arguments[0]) ? List.of(first, second) : List.of();
                    case "getCraftables" -> Set.of(output);
                    case "canEmitFor" -> false;
                    case "getFuzzyCraftable" -> null;
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        run("game-alternatives-first", () -> sink = FastCraftingPlanner.tryAttempt(
                service, network, null, output, 1, false), 1);
        run("game-alternatives-probes2", () -> {
            var session = new FastCraftingPlanner.CalculationSession();
            for (int amount = 1; amount <= 2; amount++) sink = FastCraftingPlanner.tryAttempt(
                    service, network, null, output, amount, false, null, session);
        }, 2);
    }

    @FunctionalInterface private interface Operation { void run() throws Throwable; }

    private static void run(String name, Operation operation, int probes) throws Throwable {
        runBatched(name, operation, probes, 10_000);
    }

    private static void runBatched(String name, Operation operation, int probes, int batch) throws Throwable {
        if (!name.startsWith(scenarioPrefix)) return;
        long thread = Thread.currentThread().getId();
        long warmupStarted = System.nanoTime();
        for (int group = 0; group < 12 || System.nanoTime() - warmupStarted < 500_000_000L; group++)
            for (int i = 0; i < batch; i++) operation.run();
        for (int group = -12; group < 15; group++) {
            long bytes = ALLOCATION.getThreadAllocatedBytes(thread);
            long started = System.nanoTime();
            for (int i = 0; i < batch; i++) operation.run();
            long nanos = System.nanoTime() - started;
            bytes = ALLOCATION.getThreadAllocatedBytes(thread) - bytes;
            if (group >= 0) System.out.printf(java.util.Locale.ROOT,
                    "{\"scenario\":\"%s\",\"batch\":%d,\"operations\":%d,\"probes\":%d,\"ns\":%.3f,\"bytes\":%.3f}%n",
                    name, group, batch, probes, nanos / (double) batch, bytes / (double) batch);
        }
    }

    private record FakePattern(AEKey output, IInput[] inputs) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public GenericStack[] getOutputs() { return new GenericStack[] {new GenericStack(output, 1)}; }
    }
    private record FakeInput(GenericStack... possible) implements IPatternDetails.IInput {
        @Override public GenericStack[] getPossibleInputs() { return possible; }
        @Override public long getMultiplier() { return 1; }
        @Override public boolean isValid(AEKey key, Level level) { return true; }
        @Override public AEKey getRemainingKey(AEKey key) { return null; }
    }
    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;
        private final String variant;
        private TestKey(String id) { this(id, null); }
        private TestKey(String id, String variant) { this.id = id; this.variant = variant; }
        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return variant == null ? this : new TestKey(id, null); }
        @Override public CompoundTag toTag() {
            var tag = new CompoundTag(); tag.putString("id", id); return tag;
        }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() { return new ResourceLocation("thunderbolt_test", id); }
        @Override public void writeToPacket(FriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(variant == null ? id : id + "#" + variant); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean equals(Object obj) {
            return obj instanceof TestKey other && id.equals(other.id) && Objects.equals(variant, other.variant);
        }
        @Override public int hashCode() { return variant == null ? id.hashCode() : 31 * id.hashCode() + variant.hashCode(); }
    }
    private static final class AuxiliaryKey extends AEKey {
        private final String id;
        private AuxiliaryKey(String id) { this.id = id; }
        @Override public AEKeyType getType() { return TestKey.TYPE; }
        @Override public AEKey dropSecondary() { return this; }
        @Override public CompoundTag toTag() { return new CompoundTag(); }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() { return new ResourceLocation("thunderbolt_test", id); }
        @Override public void writeToPacket(FriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean equals(Object obj) { return obj instanceof AuxiliaryKey other && id.equals(other.id); }
        @Override public int hashCode() { return id.hashCode(); }
    }
    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() { super(new ResourceLocation("thunderbolt_test", "simulation_key"),
                TestKey.class, Component.literal("simulation key")); }
        @Override public AEKey loadKeyFromTag(CompoundTag tag) { return null; }
        @Override public AEKey readFromPacket(FriendlyByteBuf input) { return null; }
    }
}
