package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Standalone checks for small dye cycles and physical replenishment. See dye.md. */
public final class Dye {
    private enum Stock { EMPTY, DYES, COLOR, PARTIAL, BLANK }
    private record Choice(long quantity, List<CraftPattern<Integer>> members) {
        boolean mixable() {
            return members.size() > 1 && quantity >= members.size();
        }

        void bind(Map<CraftPattern<Integer>, Long> bindings, int digit, boolean mixed) {
            if (!mixed || !mixable()) {
                bindings.put(members.get(mixed ? 0 : digit % members.size()), quantity);
                return;
            }
            // Split evenly or give each member one and put the rest on the last.
            long left = quantity;
            for (int i = 0; i < members.size(); i++) {
                int remaining = members.size() - i;
                long n = digit == 0 ? left / remaining : remaining == 1 ? left : 1;
                bindings.put(members.get(i), n);
                left -= n;
            }
        }
    }

    private static final class Totals {
        int orders, feasible, supplies, fresh, peak;
        long work, cost;
    }

    private final int colors, amount, target, blank, firstTag;
    private final boolean canDyeBlank;
    private final Stock profile;
    private final String id;
    private final List<CraftPattern<Integer>> recipes = new ArrayList<>();
    private final Map<Integer, Long> stock = new HashMap<>();
    private final CraftGraph<Integer> graph;

    private Dye(int colors, int amount, int target, Stock profile, int style, int seed) {
        this.colors = colors;
        this.amount = amount;
        this.target = target;
        this.profile = profile;
        blank = 2 * colors;
        firstTag = blank + 2;
        canDyeBlank = style % 2 == 1;
        id = "n" + colors + "-q" + amount + "-g" + target + "-" + profile + "-t" + style + "-s" + seed;
        var random = new Random(30_031L + seed * 10_337L + colors);
        for (int k = 0; k < colors; k++) {
            int tag = firstTag + k, dye = colors + k;
            var members = new ArrayList<Integer>();
            for (int m = 0; m < colors; m++)
                if (k != m && (style < 2 || m == (k + 1) % colors || m == (k + colors - 1) % colors))
                    members.add(m);
            if (seed != 0) Collections.shuffle(members, random);
            for (int m : members) recipes.add(CraftPattern.tagConversion(m, tag, recipes.size()));
            var inputs = List.of(of(tag, 1), of(dye, 1));
            recipes.add(new CraftPattern<>(k, 1, seed % 2 == 0 ? inputs : inputs.reversed(), recipes.size()));
            if (canDyeBlank) recipes.add(new CraftPattern<>(k, 1, List.of(of(blank, 1), of(dye, 1)), recipes.size()));
            if (profile != Stock.EMPTY) stock.put(dye, (long) amount);
        }
        int other = 1 + seed % (colors - 1);
        if (profile == Stock.COLOR) stock.put(other, (long) amount);
        if (profile == Stock.PARTIAL && amount > 1) stock.put(other, amount / 2L);
        if (profile == Stock.BLANK) stock.put(blank, (long) amount);
        recipes.add(new CraftPattern<>(blank + 1, 1, List.of(of(0, 1)), recipes.size()));
        var builder = CraftGraph.<Integer>builder();
        recipes.forEach(builder::pattern);
        stock.forEach(builder::stock);
        graph = builder.build();
    }

    private AssertionError invalid(String message) {
        return new AssertionError(id + " " + message);
    }

    private CraftPlan<Integer> solve(CraftGraph<Integer> input, boolean possible, Totals totals) {
        var result = CraftPlannerV3.solve(input, target, amount);
        var plan = result.planning().plan();
        int work = result.searchWork();
        if (work < 0 || work > CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET
                || work != result.planning().diagnostics().consumedSearchBudget()) throw invalid("work " + work);
        if (!plan.supported() || !plan.usedReusableStock().isEmpty() || plan.feasible() != possible
                || (result.status() == CraftPlannerV3.Status.FEASIBLE) != possible
                || plan.missing().isEmpty() != possible) throw invalid(result.status() + " " + plan.missing());
        for (var entry : plan.usedStock().entrySet()) {
            int key = entry.getKey();
            if (key < 0 || key >= firstTag || entry.getValue() <= 0 || entry.getValue() > input.stock(key))
                throw invalid("withdrawal " + entry);
        }
        if (totals != null) {
            totals.orders++;
            if (possible) totals.feasible++;
            totals.work += work;
            totals.peak = Math.max(totals.peak, work);
            totals.cost += plan.executionCount().longValueExact();
        }
        return plan;
    }

    private void check(Totals totals, boolean mixed) {
        // Recoloring preserves one item. With all dyes available a path in the color
        // ring suffices. Every profiled color is different from the requested one.
        int deficit = switch (profile) {
            case COLOR -> 0;
            case BLANK -> canDyeBlank ? 0 : amount;
            case PARTIAL -> amount - amount / 2;
            default -> amount;
        };
        var plan = solve(graph, deficit == 0, totals);
        if (plan.feasible()) {
            replay(plan, Map.of(), Map.of(), 0);
            return;
        }

        var direct = new TreeMap<Integer, Long>();
        var choices = new ArrayList<Choice>();
        int combinations = 1;
        long material = 0, dyes = 0;
        for (var entry : new TreeMap<>(plan.missing()).entrySet()) {
            int key = entry.getKey();
            long n = entry.getValue();
            if (key == target || key < 0 || key >= firstTag + colors || n <= 0)
                throw invalid("invalid supply " + entry);
            if (key >= colors && key < blank) dyes = Math.addExact(dyes, n);
            else material = Math.addExact(material, n);
            if (key < firstTag) direct.put(key, n);
            else {
                var members = graph.patternsFor(key).stream()
                        .filter(p -> p.inputs().getFirst().key() != target).toList();
                if (members.isEmpty() || !mixed && combinations > 4096 / members.size())
                    throw invalid("unavailable or excessive choices " + entry);
                choices.add(new Choice(n, members));
                if (!mixed) combinations *= members.size();
            }
        }
        if (material != deficit || dyes != (profile == Stock.EMPTY ? amount : 0))
            throw invalid("unexpected supply " + plan.missing());

        if (mixed) {
            if (choices.stream().noneMatch(Choice::mixable)) return;
            combinations = 2;
        }

        for (int i = 0; i < combinations; i++) {
            var supplied = new HashMap<>(direct);
            var bindings = new HashMap<CraftPattern<Integer>, Long>();
            int digit = i;
            for (var choice : choices) {
                choice.bind(bindings, digit, mixed);
                if (!mixed) digit /= choice.members().size();
            }
            bindings.forEach((route, n) -> supplied.merge(route.inputs().getFirst().key(), n, Math::addExact));
            replay(plan, supplied, bindings, i);
            totals.supplies++;
            var fresh = solve(graph.withAdditionalStock(supplied), true, null);
            replay(fresh, Map.of(), Map.of(), i);
            totals.fresh++;
        }
    }

    // The generated slots are distinct unit inputs. Execute in registration order
    // using only reported withdrawals and the selected physical supplies.
    private void replay(CraftPlan<Integer> plan, Map<Integer, Long> supplied,
            Map<CraftPattern<Integer>, Long> bindings, int index) {
        var counts = new HashMap<>(plan.firings());
        bindings.forEach((route, n) -> counts.merge(route, n, Math::addExact));
        long[] pool = new long[firstTag + colors];
        plan.usedStock().forEach((k, n) -> pool[k] = n);
        supplied.forEach((k, n) -> pool[k] = Math.addExact(pool[k], n));
        int visits = 0;
        while (!counts.isEmpty()) {
            boolean progress = false;
            for (var p : recipes) {
                if (++visits > 1_000_000) throw invalid("replay limit at choice " + index);
                var pending = counts.get(p);
                if (pending == null) continue;
                if (pending <= 0) throw invalid("count " + pending);
                long active = pending;
                for (var slot : p.inputs()) active = Math.min(active, pool[slot.key()]);
                if (active == 0) continue;
                for (var slot : p.inputs()) pool[slot.key()] -= active;
                pool[p.output()] = Math.addExact(pool[p.output()], active);
                if (pending == active) counts.remove(p);
                else counts.put(p, pending - active);
                progress = true;
            }
            if (!progress) throw invalid("stalled at choice " + index + " with " + supplied);
        }
        if (pool[target] < amount) throw invalid("output " + pool[target]);
    }

    public static void main(String[] args) {
        boolean quick = args.length == 1 && args[0].equals("quick");
        boolean mixed = args.length == 1 && args[0].equals("mixed");
        if (!quick && !mixed && args.length != 0) throw new IllegalArgumentException("usage: Dye [quick|mixed]");
        var totals = new Totals();
        for (int colors = 2; colors <= (quick ? 4 : 16); colors++)
            for (int amount : new int[]{1, quick ? 7 : 65_536})
                for (int goal : new int[]{0, 2 * colors + 1})
                    for (var profile : Stock.values())
                        for (int style = 0; style < 4; style++)
                            for (int seed = 0; seed < (quick ? 3 : 9); seed++)
                                new Dye(colors, amount, goal, profile, style, seed).check(totals, mixed);
        System.out.println("orders,feasible,missing,physicalReplays,freshReplays,initialWork,peakWork,initialCost");
        System.out.printf("%d,%d,%d,%d,%d,%d,%d,%d%n", totals.orders, totals.feasible, totals.orders - totals.feasible,
                totals.supplies, totals.fresh, totals.work, totals.peak, totals.cost);
    }
}
