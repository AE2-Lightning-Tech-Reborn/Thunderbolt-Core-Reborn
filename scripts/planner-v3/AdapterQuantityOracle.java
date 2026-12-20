package com.moakiee.thunderbolt.core.crafting.planner;

import static appeng.api.networking.crafting.CalculationStrategy.CRAFT_LESS;
import static appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.*;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.mixin.ae2.crafting.CraftingCalculationProbe;

/** Replay the AE2 adapter's physical plans against QuantityOracle's original graphs. See adapter-oracle.md. */
public final class AdapterQuantityOracle {
    private record Recipe(List<GenericStack> outputs, IInput[] inputs) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public List<GenericStack> getOutputs() { return outputs; }
    }

    // Family 6 uses consecutive member ids. A fixed physical requirement has binding = -1.
    private record Slot(int first, int end, int bundle, long units, int binding) {}

    private final QuantityOracle order;
    private final int ceiling;
    private final List<CraftPattern<Integer>> recipes;
    private final long[] inventory;
    private final AEKey[] keys;
    private final Map<AEKey, Integer> ids = new HashMap<>();
    private final Map<IPatternDetails, Integer> sources = new IdentityHashMap<>();
    private final Map<AEKey, List<IPatternDetails>> catalog = new LinkedHashMap<>();
    private final Map<Integer, List<Integer>> bindings = new HashMap<>();
    private final List<Slot> slots = new ArrayList<>();

    private AdapterQuantityOracle(QuantityOracle order) {
        this.order = order;
        if (order.ceiling() < 0) throw invalid("uncertified bound");
        recipes = order.recipes();
        inventory = order.stock();
        keys = new AEKey[inventory.length];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = new TestKey("n" + i);
            ids.put(keys[i], i);
        }
        for (int i = 0; i < recipes.size(); i++) {
            var route = recipes.get(i);
            if (route.executionCost() == 0)
                bindings.computeIfAbsent(route.output(), ignored -> new ArrayList<>()).add(i);
        }
        for (int i = 0; i < recipes.size(); i++) {
            var route = recipes.get(i);
            if (route.executionCost() == 0) continue;
            var outputs = new ArrayList<GenericStack>();
            var key = keys[route.output()];
            outputs.add(new GenericStack(key, route.outputAmount()));
            for (var side : route.byproducts()) outputs.add(new GenericStack(keys[side.key()], side.amount()));
            var inputs = route.inputs().stream().map(this::input).toArray(IPatternDetails.IInput[]::new);
            var source = new Recipe(List.copyOf(outputs), inputs);
            sources.put(source, i);
            catalog.computeIfAbsent(key, ignored -> new ArrayList<>()).add(source);
        }
        // An allocation satisfying Hall's condition need not be selected by a native CPU.
        // Compute a separate bound in the exact declared order before sorting for the flow check.
        ceiling = slots.isEmpty() ? order.ceiling() : nativeCeiling(slots, inventory, order.ceiling());
        slots.sort(Comparator.comparingInt(Slot::end));
    }

    // Family 6 lists every slot's members in increasing key order. Process one raw
    // material at a time, in chronological order of copies, slots and slot units.
    // Each slot has a filled prefix. This transposes the CPU loop without changing
    // the order of any two draws competing for a key or for a slot.
    private static int nativeCeiling(List<Slot> slots, long[] stock, int bound) {
        List<int[]> states = List.of(new int[slots.size()]);
        for (int k = 0; k < stock.length; k++) {
            int sizes = 0;
            for (var slot : slots) if (slot.first <= k && k < slot.end) sizes |= slot.bundle;
            if (sizes == 0 || stock[k] == 0) continue;
            var next = new ArrayList<int[]>();
            for (var state : states) {
                // Any shorter withdrawal consumes a prefix, then possibly skips pairs to
                // fill one final single. Full stock or one less can cover that prefix and
                // the single. At a run of pairs one of the two amounts has odd residue.
                choice: for (long take = stock[k]; take >= stock[k] - (sizes == 3 ? 1 : 0); take--) {
                    int[] fill = state.clone();
                    long left = take;
                    for (int copy = 1; copy <= bound && left > 0; copy++) {
                        for (int j = 0; j < slots.size(); j++) {
                            var slot = slots.get(j);
                            if (k < slot.first || k >= slot.end || left < slot.bundle) continue;
                            long need = copy * slot.units - fill[j];
                            if (need <= 0) continue;
                            long units = Math.min(left / slot.bundle, need);
                            left -= units * slot.bundle;
                            fill[j] += Math.toIntExact(units);
                        }
                    }
                    // A longer prefix for every slot can reproduce a shorter one's future
                    // draws by withholding the materials those extra units would have used.
                    for (int[] existing : next) if (covers(existing, fill)) continue choice;
                    next.removeIf(existing -> covers(fill, existing));
                    next.add(fill);
                }
            }
            states = next;
        }
        int maximum = 0;
        for (int[] state : states) {
            int n = bound;
            for (int j = 0; j < state.length; j++) n = Math.min(n, state[j] / (int) slots.get(j).units);
            maximum = Math.max(maximum, n);
        }
        return maximum;
    }

    private static boolean covers(int[] a, int[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] < b[i]) return false;
        return true;
    }

    // Tiny inventories permit enumerating every possible withdrawal. Check the
    // chronological prefix oracle against the opposite loop order, with no pruning.
    private static int enumerate(List<Slot> slots, long[] stock, int bound, int key) {
        if (key == stock.length) {
            long[] left = stock.clone();
            for (int i = 0; i < bound; i++) {
                for (var slot : slots) {
                    long need = slot.units;
                    for (int k = slot.first; k < slot.end; k++) {
                        long used = Math.min(left[k] / slot.bundle, need);
                        need -= used;
                        left[k] -= used * slot.bundle;
                    }
                    if (need > 0) return i;
                }
            }
            return bound;
        }
        long cap = stock[key];
        int best = 0;
        for (long n = cap; n >= 0 && best < bound; n--) {
            stock[key] = n;
            best = Math.max(best, enumerate(slots, stock, bound, key + 1));
        }
        stock[key] = cap;
        return best;
    }

    private static void selfCheck(int trials) {
        var random = new java.util.Random(20261216L);
        for (int i = 0; i < trials; i++) {
            long[] stock = random.longs(random.nextInt(2, 5), 0, 10).toArray();
            var slots = new ArrayList<Slot>();
            int size = random.nextInt(2, 8);
            for (int j = 0; j < size; j++) {
                int first = random.nextInt(stock.length);
                slots.add(new Slot(first, random.nextInt(first + 1, stock.length + 1),
                        random.nextInt(1, 3), random.nextInt(1, 4), -1));
            }
            int bound = random.nextInt(1, 6);
            int exact = enumerate(slots, stock, bound, 0);
            if (nativeCeiling(slots, stock, bound) != exact)
                throw new AssertionError("native bound " + i + " " + Arrays.toString(stock) + " " + slots);
        }
        if (trials > 0) System.out.println("Exhaustive native withdrawal checks " + trials);
    }

    private FakeInput input(CraftInput<Integer> input) {
        var choices = bindings.get(input.key());
        if (choices == null) {
            if (!bindings.isEmpty()) slots.add(new Slot(input.key(), input.key() + 1, 1, input.amount(), -1));
            return new FakeInput(1, new GenericStack(keys[input.key()], input.amount()));
        }
        var template = recipes.get(choices.getFirst()).inputs().getFirst();
        int first = template.key(), bundle = Math.toIntExact(template.amount());
        var options = new GenericStack[choices.size()];
        for (int m = 0; m < options.length; m++) {
            var route = recipes.get(choices.get(m));
            if (choices.get(m) != choices.getFirst() + m || route.inputs().size() != 1
                    || route.inputs().getFirst().key() != first + m || route.inputs().getFirst().amount() != bundle
                    || (bundle != 1 && bundle != 2) || route.outputAmount() != 1 || !route.byproducts().isEmpty())
                throw invalid("unsupported tag layout");
            options[m] = new GenericStack(keys[first + m], bundle);
        }
        slots.add(new Slot(first, first + options.length, bundle, input.amount(), choices.getFirst()));
        return new FakeInput(input.amount(), options);
    }

    private AssertionError invalid(String message) {
        return new AssertionError("family=" + order.family() + " sample=" + order.sample() + " " + message);
    }

    private record Result(int made, long bytes, int calls, String vector, String used, long firings) {}

    private Result run(int amount, CalculationStrategy strategy) {
        var stock = new KeyCounter();
        for (int k = 0; k < inventory.length; k++) if (inventory[k] > 0) stock.add(keys[k], inventory[k]);
        var request = new PlanningRequest(null, service(catalog, Set.of()), network(stock), keys[0], amount, strategy, null);
        var context = new AttemptContext();
        try (var ignored = PlanningCancellation.bind(context)) {
            // No live grid is captured by the fixture. Explicitly model a native CPU for
            // flexible slots. A pool with a different reservation policy has a different bound.
            boolean v3 = CraftPlannerV3.enabled();
            var engine = v3 ? ThunderboltV3PlanningEngine.INSTANCE : ThunderboltV2PlanningEngine.INSTANCE;
            var session = !slots.isEmpty() && v3
                    ? new FastPlannerEngineSession(request, FastCraftingPlanner.CalculationSession.v3(true))
                    : engine.createSession(request, null, context);
            var plan = CraftingCalculationProbe.candidate(request, session, context);
            if (plan == null || context.planningCalls == 0 || plan.bytes() <= 0 || !plan.emittedItems().isEmpty())
                throw invalid("invalid candidate for " + strategy);
            int output = Math.toIntExact(plan.finalOutput().amount());
            if (!plan.finalOutput().what().equals(keys[0]) || output <= 0 || output > amount
                    || (strategy == REPORT_MISSING_ITEMS || plan.simulation()) && output != amount
                    || plan.simulation() == plan.missingItems().isEmpty())
                throw invalid("inconsistent candidate " + strategy + " " + output);
            long[] used = new long[keys.length], vector = new long[recipes.size()];
            for (var entry : plan.usedItems()) {
                var key = ids.get(entry.getKey());
                if (key == null || entry.getLongValue() <= 0 || entry.getLongValue() > inventory[key])
                    throw invalid("invalid withdrawal " + entry);
                used[key] = entry.getLongValue();
            }
            for (var entry : plan.patternTimes().entrySet()) {
                var id = sources.get(entry.getKey());
                if (id == null || entry.getValue() <= 0) throw invalid("invalid physical recipe");
                vector[id] = entry.getValue();
            }
            if (plan.simulation()) return new Result(0, plan.bytes(), context.planningCalls, "-", "-", 0);
            if (output > ceiling) throw invalid("output " + output + " exceeds execution bound " + ceiling);
            long firings = 0;
            for (long n : vector) firings = Math.addExact(firings, n);
            if (!slots.isEmpty()) {
                var cpu = new ListCraftingInventory(key -> {});
                cpu.list.addAll(plan.usedItems());
                var source = sources.keySet().iterator().next();
                for (int copy = 0; copy < output; copy++) {
                    if (CraftingCpuHelper.extractPatternInputs(source, cpu, null,
                            new KeyCounter(), new KeyCounter()) == null)
                        throw invalid("native extraction failed after " + copy + " of " + output);
                }
                cpu.list.removeZeros();
                if (!cpu.list.isEmpty()) throw invalid("unused raw material on native CPU");
                recoverBindings(output, vector, used);
            }
            var gross = order.replay(output, vector, used);
            long bytes = expectedBytes(plan, gross);
            if (plan.bytes() != bytes) throw invalid(strategy + " bytes=" + plan.bytes() + " expected=" + bytes);
            return new Result(output, bytes, context.planningCalls, csv(vector), csv(used), firings);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("candidate failed at " + order.family() + "," + order.sample()
                    + " " + strategy + " " + amount, error);
        }
    }

    // Physical AE2 plans omit the binding recipes. Reconstruct an independent, integral witness.
    // For every member interval [i,j), Hall's condition requires enough single units and pairs
    // to cover all slots wholly contained in it. Every union of slot ranges splits into disjoint
    // intervals, so these checks cover every subset. Let p be the prefix sum of assigned pairs.
    // Then demandPairs <= p[j]-p[i] <= floor((withdrawals - demandSingles) / 2).
    private void recoverBindings(int amount, long[] vector, long[] used) {
        if (sources.size() != 1 || vector[0] != amount) throw invalid("unexpected tag assembly");
        int n = used.length;
        long[][] d = new long[n + 1][n + 1];
        for (int i = 0; i < n; i++) {
            long available = 0;
            for (int j = i + 1; j <= n; j++) {
                available += used[j - 1];
                long singles = 0, pairs = 0;
                for (var slot : slots) {
                    if (slot.first < i || slot.end > j) continue;
                    if (slot.bundle == 1) singles += slot.units * amount;
                    else pairs += slot.units * amount;
                }
                if (available < singles + 2 * pairs) throw invalid("short tag interval");
                d[i][j] = (available - singles) / 2;
                d[j][i] = -pairs;
            }
        }
        // Shortest distances from 0 give integer prefixes satisfying all difference constraints.
        for (int k = 0; k <= n; k++) {
            for (int i = 0; i <= n; i++)
                for (int j = 0; j <= n; j++) d[i][j] = Math.min(d[i][j], d[i][k] + d[k][j]);
            if (d[k][k] < 0) throw invalid("cannot reserve whole pairs");
        }
        long[] singles = used.clone(), pairs = new long[n];
        for (int i = 0; i < n; i++) {
            pairs[i] = d[0][i + 1] - d[0][i];
            singles[i] -= 2 * pairs[i];
            if (pairs[i] < 0 || singles[i] < 0) throw invalid("invalid member split");
        }
        // Earliest finishing intervals take the leftmost eligible units first.
        for (var slot : slots) {
            long need = slot.units * amount;
            var pool = slot.bundle == 1 ? singles : pairs;
            for (int k = slot.first; k < slot.end && need > 0; k++) {
                long take = Math.min(need, pool[k]);
                pool[k] -= take;
                need -= take;
                if (slot.binding >= 0) vector[slot.binding + k - slot.first] += take;
            }
            if (need != 0) throw invalid("unfilled physical slot");
        }
        for (int k = 0; k < n; k++)
            if (pairs[k] != 0 || singles[k] != 0) throw invalid("excess raw withdrawal");
    }

    private long expectedBytes(ICraftingPlan plan, long[] gross) {
        long nodes = 0, executions = 0;
        double stacks = 0;
        for (int k = 0; k < gross.length; k++) {
            if (gross[k] == 0 || bindings.containsKey(k)) continue;
            nodes++;
            stacks += 8.0 * gross[k] / Math.max(1, keys[k].getType().getAmountPerByte());
        }
        var expanded = new HashSet<AEKey>();
        for (var entry : plan.patternTimes().entrySet()) {
            expanded.add(entry.getKey().getPrimaryOutput().what());
            executions = Math.addExact(executions, entry.getValue());
        }
        for (var key : expanded) {
            for (var recipe : catalog.get(key)) {
                if (!plan.patternTimes().containsKey(recipe)) nodes += recipe.getInputs().length;
            }
        }
        if (!slots.isEmpty()) {
            if (CraftPlannerV3.enabled()) {
                // The native tree has one target node and one node per assembly slot.
                nodes = 1L + slots.size();
            } else {
                // V2 discounts every additional physically demanded member of each
                // interval independently, even when two intervals overlap.
                for (var slot : slots) {
                    int present = 0;
                    for (int k = slot.first; k < slot.end; k++) if (gross[k] > 0) present++;
                    nodes -= Math.max(0, present - 1);
                }
            }
        }
        return (long) Math.ceil(stacks + executions + 8 * Math.max(0, nodes));
    }

    private static String csv(long[] values) {
        var text = new StringJoiner(",");
        for (long n : values) text.add(Long.toString(n));
        return text.toString();
    }

    private static final class Summary {
        private int orders, shortOrders, sameLost, ceilingLost, restricted;
        private long gap;
        private final Set<String> seen = new HashSet<>();

        void check(QuantityOracle order, PrintWriter out) {
            if (!seen.add(order.family() + "," + order.sample())) throw new AssertionError("duplicate bound");
            var adapter = new AdapterQuantityOracle(order);
            var selected = adapter.run(order.requested(), CRAFT_LESS);
            var same = selected.made > 0 ? adapter.run(selected.made, REPORT_MISSING_ITEMS) : null;
            var ceiling = adapter.ceiling == selected.made ? same
                    : adapter.run(adapter.ceiling, REPORT_MISSING_ITEMS);
            int lost = adapter.ceiling - selected.made;
            if (adapter.ceiling < order.ceiling()) restricted++;
            orders++;
            gap += lost;
            if (lost > 0) shortOrders++;
            if (same != null && same.made == 0) sameLost++;
            if (ceiling != null && ceiling.made == 0) ceilingLost++;
            var row = new StringJoiner("\t");
            for (var value : List.of(order.family(), order.sample(), order.requested(), adapter.ceiling, lost,
                    selected.made, same == null ? "-" : same.made, ceiling == null ? "-" : ceiling.made,
                    selected.bytes, same == null ? "-" : same.bytes, ceiling == null ? "-" : ceiling.bytes,
                    selected.calls, same == null ? "-" : same.calls, ceiling == null ? "-" : ceiling.calls,
                    selected.vector, selected.used, order.digest(), selected.firings, same == null ? "-" : same.firings,
                    ceiling == null ? "-" : ceiling.firings, order.ceiling())) row.add(value.toString());
            out.println(row);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 && (args.length != 3 || !args[2].equals("--strict")))
            throw new IllegalArgumentException("bounds.tsv orders.tsv [--strict]");
        var bounds = Path.of(args[0]);
        var output = Path.of(args[1]);
        if (Files.exists(output) && Files.isSameFile(bounds, output))
            throw new IllegalArgumentException("reference and output must differ");
        selfCheck(Integer.getInteger("quantity.verifyNative", 0));
        var summary = new Summary();
        try (var out = new PrintWriter(Files.newBufferedWriter(output))) {
            out.println(String.join("\t", "family", "sample", "request", "ceiling", "gap", "selected",
                    "reportSame", "reportCeiling", "bytes", "sameBytes", "ceilingBytes", "calls",
                    "sameCalls", "ceilingCalls", "counts", "used", "digest",
                    "firings", "sameFirings", "ceilingFirings", "materialCeiling"));
            QuantityOracle.forEachReference(bounds, order -> summary.check(order, out));
            if (out.checkError()) throw new java.io.IOException("cannot write " + output);
        }
        System.out.printf("engine=%s orders=%d short=%d gap=%d sameLost=%d ceilingLost=%d restricted=%d%n",
                CraftPlannerV3.enabled() ? "v3" : "v2",
                summary.orders, summary.shortOrders, summary.gap, summary.sameLost, summary.ceilingLost, summary.restricted);
        if (args.length == 3 && (summary.shortOrders + summary.sameLost + summary.ceilingLost != 0))
            throw new AssertionError("adapter quantity loss");
    }
}
