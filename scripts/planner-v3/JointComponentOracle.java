package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Dynamic programming reference for layered assemblies with three shared raw materials.
 * Every generated order has a physical witness. See joint-components.md for the model.
 */
public final class JointComponentOracle {
    private static final long SEED = Long.getLong("component.seed", 20261222L);
    private static final String ENGINE = System.getProperty("component.engine", "components");
    private static final int WORK = Integer.getInteger("component.work",
            ENGINE.equals("v3") ? CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET : 131_072);
    private static final int PARTS = Integer.getInteger("component.parts", 0);
    private static final int MAX_YIELD = Integer.getInteger("component.partYield", 1);

    private enum Family { EQUAL, BUNDLES, MIXED }
    private record Step(CraftPattern<String> route, long count) {}
    private record Draw(int r, int s, int t) {
        Draw plus(Draw other) { return new Draw(r + other.r, s + other.s, t + other.t); }
        boolean fits(Draw stock) { return r <= stock.r && s <= stock.s && t <= stock.t; }
    }
    private record Choice(Draw draw, long cost, List<Step> steps) {}
    private record Node(long cost, Node previous, List<Step> steps) {}
    private record Result(CraftPlan<String> plan, boolean proven, int work) {}

    private final CraftGraph.Builder<String> builder = CraftGraph.builder();
    private final Map<String, Long> stock = new HashMap<>();
    private final List<CraftInput<String>> inputs = new ArrayList<>();
    private final List<List<Choice>> groups = new ArrayList<>();
    private final Random random;
    private final Family family;
    private final int amount, size, extra;
    private final String label;
    private Draw supply = new Draw(0, 0, 0);

    private JointComponentOracle(Family family, boolean wide, int sample) {
        this.family = family;
        label = family + "/" + (wide ? "wide" : "regular") + "/" + sample;
        random = new Random(SEED * 1_000_000_007L + sample * 173L + family.ordinal() * 100_003L);
        int standard = wide ? 6 : 4 + random.nextInt(3);
        size = PARTS == 0 ? standard : PARTS;
        amount = 1 + random.nextInt(4);
        extra = wide ? 7 + random.nextInt(9) : 0;
    }

    private void addPart(int i) {
        String a = "A" + i, b = "B" + i, p = "P" + i;
        int units = 1 + random.nextInt(2), demand = amount * units;
        inputs.add(of(p, units));
        int batch = MAX_YIELD == 1 ? 1 : 1 + random.nextInt(MAX_YIELD);
        int ready = random.nextInt(demand + 1), need = Math.ceilDiv(demand - ready, batch);
        int useA = 1 + random.nextInt(3), useB = 1 + random.nextInt(2);
        int stockA = random.nextInt(useA * need + 1), stockB = random.nextInt(useB * need + 1);
        stock.put(p, (long) ready);
        stock.put(a, (long) stockA);
        stock.put(b, (long) stockB);
        int yieldR = extra == 0 || family == Family.EQUAL ? 1 + random.nextInt(3) : 1;
        int sideR = 1 + random.nextInt(2);
        int rawR = family == Family.EQUAL ? 1 : 1 + random.nextInt(2);
        int rawS = family == Family.EQUAL ? 1 : 1 + random.nextInt(2);
        int yieldS = family == Family.MIXED ? 1 + random.nextInt(3) : yieldR;
        int sideS = family == Family.MIXED ? 1 + random.nextInt(2) : sideR;
        var pack = new CraftPattern<>(p, batch, List.of(of(a, useA), of(b, useB)), p);
        var r = CraftPattern.weighted(a, yieldR, List.of(of("R", rawR)),
                List.of(CraftOutput.of(b, sideR)), "r" + i, 1 + random.nextInt(5));
        var s = CraftPattern.weighted(a, yieldS, List.of(of("S", rawS)),
                List.of(CraftOutput.of(b, sideS)), "s" + i, 1 + random.nextInt(5));
        var t = CraftPattern.weighted(b, 1, List.of(of("T", 1)), List.of(), "t" + i, 1 + random.nextInt(6));
        builder.pattern(pack);
        if (random.nextBoolean()) builder.pattern(r).pattern(s);
        else builder.pattern(s).pattern(r);
        builder.pattern(t);
        if (extra == 0 && random.nextInt(3) == 0) builder.pattern(r);
        for (int j = i; j < extra; j += size) {
            if (family == Family.EQUAL) builder.pattern(r);
            // Unit output gives no rounding benefit. R can replace every more expensive copy.
            else builder.pattern(CraftPattern.weighted(a, 1, r.inputs(), r.byproducts(), "extra" + j, 8 + j / size));
        }

        var choices = new ArrayList<Choice>();
        for (int count = need; count <= Math.ceilDiv(demand, batch); count++) {
            int da = useA * count, db = useB * count;
            for (int x = 0; x <= Math.ceilDiv(da, yieldR); x++) {
                for (int y = 0; y <= Math.ceilDiv(da, yieldS); y++) {
                    if (primary(x, yieldR) + primary(y, yieldS) > da || stockA + x * yieldR + y * yieldS < da) continue;
                    int z = Math.max(0, db - stockB - x * sideR - y * sideS);
                    var steps = new ArrayList<Step>();
                    if (x > 0) steps.add(new Step(r, x));
                    if (y > 0) steps.add(new Step(s, y));
                    if (z > 0) steps.add(new Step(t, z));
                    if (count > 0) steps.add(new Step(pack, count));
                    int cost = count + x * r.executionCost() + y * s.executionCost() + z * t.executionCost();
                    choices.add(new Choice(new Draw(x * rawR, y * rawS, z), cost, steps));
                }
            }
            if (count == need) supply = supply.plus(choices.get(random.nextInt(choices.size())).draw);
        }
        choices.sort(Comparator.comparingLong(Choice::cost));
        groups.add(choices);
    }

    private static long primary(long batches, long yield) {
        return batches == 0 ? 0 : 1 + (batches - 1) * yield;
    }

    private int slack() { return random.nextBoolean() ? random.nextInt(4) : 0; }

    private long optimum(CraftPattern<String> root) {
        var states = new HashMap<Draw, Node>();
        states.put(new Draw(0, 0, 0), new Node(0, null, List.of()));
        for (var choices : groups) {
            var next = new HashMap<Draw, Node>();
            for (var state : states.entrySet()) for (var choice : choices) {
                var draw = state.getKey().plus(choice.draw);
                if (!draw.fits(supply)) continue;
                long cost = state.getValue().cost + choice.cost;
                var incumbent = next.get(draw);
                if (incumbent == null || cost < incumbent.cost)
                    next.put(draw, new Node(cost, state.getValue(), choice.steps));
            }
            states = next;
        }
        var best = states.values().stream().min(Comparator.comparingLong(Node::cost)).orElseThrow();
        var witness = new ArrayList<Step>();
        for (var node = best; node != null; node = node.previous) witness.addAll(node.steps);
        witness.add(new Step(root, amount));
        long cost = replay(witness, stock);
        if (cost != best.cost + amount) throw new AssertionError(label + " inconsistent reference");
        return cost;
    }

    private long replay(List<Step> order, Map<String, Long> supplied) {
        var balance = new HashMap<>(supplied);
        var gross = new HashMap<String, Long>();
        var minimum = new HashMap<String, Long>();
        var firings = new IdentityHashMap<CraftPattern<String>, Long>();
        long cost = 0;
        gross.put("X", (long) amount);
        for (var step : order) {
            var p = step.route;
            long count = step.count;
            if (count <= 0) throw new AssertionError(label + " nonpositive batch");
            firings.merge(p, count, Math::addExact);
            cost = Math.addExact(cost, Math.multiplyExact(count, p.executionCost()));
            for (var input : p.inputs()) {
                long use = Math.multiplyExact(input.amount(), count);
                gross.merge(input.key(), use, Math::addExact);
                if (balance.merge(input.key(), -use, Math::addExact) < 0)
                    throw new AssertionError(label + " overdraw " + input.key());
            }
            balance.merge(p.output(), Math.multiplyExact(count, p.outputAmount()), Math::addExact);
            for (var side : p.byproducts())
                balance.merge(side.key(), Math.multiplyExact(count, side.amount()), Math::addExact);
        }
        firings.forEach((p, count) -> minimum.merge(p.output(), primary(count, p.outputAmount()), Math::addExact));
        minimum.forEach((key, units) -> {
            if (units > gross.getOrDefault(key, 0L)) throw new AssertionError(label + " unjustified " + key);
        });
        if (balance.getOrDefault("X", 0L) < amount) throw new AssertionError(label + " short order");
        return cost;
    }

    private Result solve(CraftGraph<String> graph) {
        if (ENGINE.equals("v3")) {
            var result = CraftPlannerV3.solve(graph, "X", amount, new CraftPlannerV3.Session<>(WORK));
            int limit = Math.min(WORK, CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
            if (result.searchWork() < 0 || result.searchWork() > limit)
                throw new AssertionError(label + " exceeded shared search limit");
            if (result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE)
                throw new AssertionError(label + " rejected a witnessed order");
            var plan = result.planning().plan();
            return new Result(plan.feasible() ? plan : null, result.path() == CraftPlannerV3.Path.BULK, result.searchWork());
        }
        var index = PrimaryInputIndex.build(graph, "X");
        var budget = new CraftPlannerV3.Budget(WORK);
        var result = switch (ENGINE) {
            case "components" -> V3JointComponents.solve(graph, "X", amount, index, budget);
            case "joint" -> V3BulkMix.tryJointResult(graph, "X", amount, index, budget);
            default -> throw new IllegalArgumentException(ENGINE);
        };
        if (budget.used < 0 || budget.used > WORK) throw new AssertionError(label + " over budget");
        return result == null ? new Result(null, false, budget.used)
                : new Result(result.plan(), result.optimal(), budget.used);
    }

    private record Check(int work, long expected, long actual, boolean proven) {}

    private Check check() {
        for (int i = 0; i < size; i++) addPart(i);
        supply = supply.plus(new Draw(slack(), slack(), slack()));
        stock.put("R", (long) supply.r);
        stock.put("S", (long) supply.s);
        stock.put("T", (long) supply.t);
        var root = new CraftPattern<>("X", 1, inputs, "X");
        builder.pattern(root);
        stock.forEach(builder::stock);
        var graph = builder.build();
        long expected = optimum(root);
        var result = solve(graph);
        var plan = result.plan;
        if (plan == null) return new Check(result.work, expected, 0, false);
        if (!plan.feasible() || !plan.missing().isEmpty()) throw new AssertionError(label + " missing");
        plan.usedStock().forEach((key, used) -> {
            if (used <= 0 || used > stock.getOrDefault(key, 0L)) throw new AssertionError(label + " invalid " + key);
        });
        var order = new ArrayList<Step>();
        for (var entry : plan.firings().entrySet()) {
            var route = entry.getKey();
            if (graph.patternsFor(route.output()).stream().noneMatch(p -> p == route))
                throw new AssertionError(label + " unknown recipe");
            order.add(new Step(route, entry.getValue()));
        }
        order.sort(Comparator.comparingInt(step -> switch (step.route.output().charAt(0)) {
            case 'X' -> 2;
            case 'P' -> 1;
            default -> 0;
        }));
        long cost = replay(order, plan.usedStock());
        if (!BigInteger.valueOf(cost).equals(plan.executionCount()) || cost < expected || result.proven && cost != expected)
            throw new AssertionError(label + " cost " + cost + " expected " + expected + " proven " + result.proven);
        return new Check(result.work, expected, cost, result.proven);
    }

    public static void main(String[] args) {
        if (WORK <= 0 || PARTS < 0 || MAX_YIELD < 1)
            throw new IllegalArgumentException("invalid work, part count or batch yield");
        int failures = 0;
        System.out.println("engine,family,width,orders,proved,matched,over,miss,workPeak");
        for (boolean wide : List.of(false, true)) for (Family family : Family.values()) {
            int limit = wide ? Integer.getInteger("component.wide", 1_200) : Integer.getInteger("component.limit", 4_000);
            int matched = 0, proved = 0, over = 0, miss = 0, peak = 0;
            for (int i = 0; i < limit; i++) {
                var sample = new JointComponentOracle(family, wide, i);
                var check = sample.check();
                peak = Math.max(peak, check.work);
                if (check.proven) proved++;
                if (check.actual == check.expected) matched++;
                else {
                    if (check.actual == 0) miss++;
                    else over++;
                    if (failures++ < 5) System.err.println(sample.label + " " + check);
                }
            }
            System.out.printf("%s,%s,%s,%d,%d,%d,%d,%d,%d%n", ENGINE, family, wide ? "wide" : "regular",
                    limit, proved, matched, over, miss, peak);
        }
        if (failures > 0 && Boolean.getBoolean("component.strict")) throw new AssertionError(failures + " misses or excess costs");
    }
}
