package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.network;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.service;
import static org.junit.jupiter.api.Assertions.*;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Exercise the adapter's declared-primary restriction and AE2's actual input extractor. */
class FastPlannerTokenCyclesTest {
    private static final AEKey RAW = new FastPlannerFixtures.TestKey("seed_raw");
    private static final AEKey FEED = new FastPlannerFixtures.TestKey("feed");
    private static final AEKey TARGET = new FastPlannerFixtures.TestKey("target");
    private static final List<AEKey> STATES = List.of(new FastPlannerFixtures.TestKey("seed"),
            new FastPlannerFixtures.TestKey("excited"), new FastPlannerFixtures.TestKey("shining"));
    private static final List<AEKey> PRODUCTS = List.of(new FastPlannerFixtures.TestKey("gas"),
            new FastPlannerFixtures.TestKey("sunlight"), new FastPlannerFixtures.TestKey("energy"));

    private static final class Pattern implements IPatternDetails {
        private final IInput[] inputs;
        private final List<GenericStack> outputs;

        Pattern(List<AEKey> inputs, AEKey... outputs) {
            this(inputs.stream().map(key -> new GenericStack(key, 1)).toList(),
                    java.util.Arrays.stream(outputs).map(key -> new GenericStack(key, 1)).toList());
        }

        Pattern(List<GenericStack> inputs, List<GenericStack> outputs) {
            this.inputs = inputs.stream().map(stack -> new FastPlannerFixtures.FakeInput(1, stack))
                    .toArray(IInput[]::new);
            this.outputs = List.copyOf(outputs);
        }

        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public List<GenericStack> getOutputs() { return outputs; }
    }

    @ParameterizedTest
    @CsvSource({"false,1", "false,33", "false,1000000", "true,1", "true,33", "true,1000000"})
    void wormgateReactionRatiosKeepTheGlowstoneSeedSeparateFromRepeatedFeed(boolean stocked, int amount) {
        // Quantities from Wormgate Homeward 1.1.0. Keys are test AEKeys and the final
        // three-product assembly is synthetic. This exercises the native planner adapter
        // and extractor, independently of Mekanism's optional chemical-key implementation.
        AEKey essence = key("item:mysticalagriculture:glowstone_essence");
        AEKey dust = key("item:minecraft:glowstone_dust");
        AEKey block = key("item:minecraft:glowstone");
        AEKey quartz = key("item:create:polished_rose_quartz");
        AEKey flux = key("item:fluxnetworks:flux_dust");
        AEKey compound = key("item:create:chromatic_compound");
        AEKey torch = key("item:minecraft:torch");
        var states = List.of(key("item:create:refined_radiance"),
                key("item:kubejs:shining_refined_radiance"), key("item:kubejs:excited_refined_radiance"));
        var products = List.of(key("chem:kubejs:lightless_gas"), key("chem:kubejs:unstable_sunlight"),
                key("chem:kubejs:light_energy_liquid"));
        var chemicals = List.of(key("chem:mekanismelements:nitric_acid"),
                key("chem:mekanismelements:ammonium_nitrate"), key("chem:mekanism:hydrogen"));
        var fluids = List.of(key("fluid:kubejs:sunflower_oil"),
                key("fluid:kubejs:advanced_crystallized_oil"), key("fluid:minecraft:water"));
        long[] fluidUnits = {100, 150, 500}, productUnits = {150, 150, 200};
        var patterns = new ArrayList<IPatternDetails>();
        var glowstone = new Pattern(List.of(stack(essence, 8)), List.of(stack(dust, 12)));
        var chromatic = new Pattern(List.of(stack(quartz, 1), stack(flux, 2), stack(dust, 3)),
                List.of(stack(compound, 1)));
        var seed = new Pattern(List.of(stack(compound, 1), stack(torch, 12)), List.of(stack(states.getFirst(), 1)));
        patterns.add(glowstone);
        patterns.add(chromatic);
        patterns.add(seed);
        // Include the actual reversible block/dust alternatives which can distract the
        // seed search. Essence is the only external source of glowstone material.
        patterns.add(new Pattern(List.of(stack(dust, 4)), List.of(stack(block, 1))));
        patterns.add(new Pattern(List.of(stack(block, 1)), List.of(stack(dust, 4))));
        for (int i = 0; i < 3; i++) patterns.add(new Pattern(
                List.of(stack(states.get(i), 1), stack(chemicals.get(i), 250), stack(fluids.get(i), fluidUnits[i])),
                List.of(stack(products.get(i), productUnits[i]), stack(states.get((i + 1) % 3), 1))));
        var assembly = new Pattern(List.of(stack(products.get(0), 150), stack(products.get(1), 150),
                stack(products.get(2), 200)), List.of(stack(TARGET, 1)));
        patterns.add(assembly);
        var catalog = new HashMap<AEKey, List<IPatternDetails>>();
        for (var pattern : patterns) for (var output : pattern.getOutputs())
            catalog.computeIfAbsent(output.what(), ignored -> new ArrayList<>()).add(pattern);
        var stock = new KeyCounter();
        if (stocked) stock.add(states.getFirst(), 1);
        else {
            stock.add(essence, 8);
            stock.add(quartz, 1);
            stock.add(flux, 2);
            stock.add(torch, 12);
        }
        for (int i = 0; i < 3; i++) {
            stock.add(chemicals.get(i), 250L * amount);
            stock.add(fluids.get(i), fluidUnits[i] * amount);
        }
        var result = FastCraftingPlanner.tryAttempt(service(catalog, Set.of()), network(stock), null,
                TARGET, amount, false, null, FastCraftingPlanner.CalculationSession.v3(true));
        var plan = result.plan();
        assertNotNull(plan);
        assertFalse(plan.simulation());
        assertEquals(amount, plan.finalOutput().amount());
        assertTrue(plan.missingItems().isEmpty());
        assertEquals(stocked ? null : 1L, plan.patternTimes().get(seed));
        assertEquals(stocked ? null : 1L, plan.patternTimes().get(glowstone));
        assertEquals(stocked ? null : 1L, plan.patternTimes().get(chromatic));
        assertEquals(stocked ? 4 : 7, plan.patternTimes().size());
        for (int i = 0; i < 3; i++) {
            assertEquals(250L * amount, plan.usedItems().get(chemicals.get(i)));
            assertEquals(fluidUnits[i] * amount, plan.usedItems().get(fluids.get(i)));
        }
        assertEquals(stocked ? 0 : 8, plan.usedItems().get(essence));
        assertEquals(0, plan.usedItems().get(dust));
        assertEquals(0, plan.usedItems().get(compound));
        if (amount > 33) return;
        for (boolean reverse : List.of(false, true)) {
            var cpu = new ListCraftingInventory(key -> {});
            cpu.list.addAll(plan.usedItems());
            var remaining = new IdentityHashMap<>(plan.patternTimes());
            var order = new ArrayList<>(patterns);
            if (reverse) java.util.Collections.reverse(order);
            int fired = 0;
            while (!remaining.isEmpty()) {
                boolean progress = false;
                for (var pattern : order) {
                    Long count = remaining.get(pattern);
                    if (count == null || !enabled(pattern, cpu.list)) continue;
                    var outputs = new KeyCounter();
                    var returns = new KeyCounter();
                    assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, cpu, null, outputs, returns));
                    cpu.list.addAll(outputs);
                    cpu.list.addAll(returns);
                    if (count == 1) remaining.remove(pattern);
                    else remaining.put(pattern, count - 1);
                    progress = true;
                    assertTrue(++fired <= 4 * amount + 3);
                }
                assertTrue(progress, "native wormgate-ratio extraction stalled");
            }
            assertEquals(amount, cpu.list.get(TARGET));
            assertEquals(1, cpu.list.get(states.getFirst()));
            assertEquals(stocked ? 0 : 9, cpu.list.get(dust));
            for (AEKey feed : chemicals) assertEquals(0, cpu.list.get(feed));
            for (AEKey feed : fluids) assertEquals(0, cpu.list.get(feed));
            for (AEKey product : products) assertEquals(0, cpu.list.get(product));
        }
    }

    private static AEKey key(String id) { return new FastPlannerFixtures.TestKey(id); }
    private static GenericStack stack(AEKey key, long amount) { return new GenericStack(key, amount); }

    @ParameterizedTest
    @CsvSource({"0,false,1", "0,false,2", "0,false,33", "0,false,1000000",
            "1,true,2", "2,true,2", "3,true,2", "4,true,2", "5,true,2", "6,true,2"})
    void declaredPatternsRetainIdentityAndExecuteWithOneSeed(int statePrimaries, boolean stocked, int amount) {
        var seed = new Pattern(List.of(RAW), STATES.getFirst());
        var patterns = new ArrayList<IPatternDetails>();
        patterns.add(seed);
        for (int i = 0; i < 3; i++) {
            AEKey state = STATES.get((i + 1) % 3);
            AEKey product = PRODUCTS.get(i);
            boolean statePrimary = (statePrimaries & 1 << i) != 0;
            patterns.add(new Pattern(List.of(STATES.get(i), FEED),
                    statePrimary ? state : product, statePrimary ? product : state));
        }
        var assembly = new Pattern(PRODUCTS, TARGET);
        patterns.add(assembly);
        var catalog = new HashMap<AEKey, List<IPatternDetails>>();
        // AE2 indexes secondary outputs too. Only the declared primary may become a craft node.
        for (var pattern : patterns) for (var output : pattern.getOutputs())
            catalog.computeIfAbsent(output.what(), ignored -> new ArrayList<>()).add(pattern);
        var stock = new KeyCounter();
        stock.add(stocked ? STATES.getFirst() : RAW, 1);
        stock.add(FEED, 3L * amount);
        stock.add(TARGET, 50);
        var result = FastCraftingPlanner.tryAttempt(service(catalog, Set.of()), network(stock), null,
                TARGET, amount, false, null, FastCraftingPlanner.CalculationSession.v3(true));
        var plan = result.plan();
        assertNotNull(plan);
        assertFalse(plan.simulation());
        assertEquals(amount, plan.finalOutput().amount());
        assertTrue(plan.missingItems().isEmpty());
        assertEquals(3L * amount, plan.usedItems().get(FEED));
        assertEquals(1, plan.usedItems().get(stocked ? STATES.getFirst() : RAW));
        assertEquals(0, plan.usedItems().get(TARGET));
        assertEquals(stocked ? 4 : 5, plan.patternTimes().size());
        for (var entry : plan.patternTimes().entrySet()) {
            assertTrue(patterns.stream().anyMatch(pattern -> pattern == entry.getKey()));
            assertEquals(entry.getKey() == seed ? 1L : amount, entry.getValue());
        }
        assertEquals(stocked ? null : 1L, plan.patternTimes().get(seed));
        assertEquals(50, stock.get(TARGET));
        if (amount > 33) return;
        for (boolean reverse : List.of(false, true)) {
            var cpu = new ListCraftingInventory(key -> {});
            cpu.list.addAll(plan.usedItems());
            var remaining = new IdentityHashMap<>(plan.patternTimes());
            var order = new ArrayList<>(patterns);
            if (reverse) java.util.Collections.reverse(order);
            int fired = 0;
            while (!remaining.isEmpty()) {
                boolean progress = false;
                for (var pattern : order) {
                    Long count = remaining.get(pattern);
                    if (count == null || !enabled(pattern, cpu.list)) continue;
                    var outputs = new KeyCounter();
                    var returns = new KeyCounter();
                    assertNotNull(CraftingCpuHelper.extractPatternInputs(pattern, cpu, null, outputs, returns));
                    cpu.list.addAll(outputs);
                    cpu.list.addAll(returns);
                    if (count == 1) remaining.remove(pattern);
                    else remaining.put(pattern, count - 1);
                    progress = true;
                    fired++;
                }
                assertTrue(progress, "native extraction stalled");
                assertTrue(fired <= 4 * amount + 1);
            }
            assertEquals(amount, cpu.list.get(TARGET));
            assertEquals(1, cpu.list.get(STATES.getFirst()));
            assertEquals(0, cpu.list.get(FEED));
            for (AEKey product : PRODUCTS) assertEquals(0, cpu.list.get(product));
            for (AEKey state : STATES.subList(1, 3)) assertEquals(0, cpu.list.get(state));
        }
    }

    private static boolean enabled(IPatternDetails pattern, KeyCounter inventory) {
        var needed = new KeyCounter();
        for (var slot : pattern.getInputs()) {
            var input = slot.getPossibleInputs()[0];
            needed.add(input.what(), input.amount() * slot.getMultiplier());
        }
        for (var entry : needed) if (inventory.get(entry.getKey()) < entry.getLongValue()) return false;
        return true;
    }
}
