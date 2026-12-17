package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;

/** Exact two-resource reference for wide orders whose attainable quantities can have gaps. */
public final class AssemblyQuantityOracle {
    private static final int COUNT = Integer.getInteger("assembly.samples", 100);
    private static final int N = Integer.getInteger("assembly.parts", 12);
    private static final int CAP = Integer.getInteger("assembly.limit", 12);
    private static final long SEED = Long.getLong("assembly.seed", 20261216L);
    private static final int WORK = Integer.getInteger("assembly.work", CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET);
    private static final String ONLY_FAMILY = System.getProperty("assembly.family", "");
    private static final int FIRST_SAMPLE = Integer.getInteger("assembly.first", 0);
    private static final int LAST_SAMPLE = Integer.getInteger("assembly.last", COUNT);
    private static final String DEBUG_CASE = System.getProperty("assembly.debugCase", "");
    private enum Family { DIRECT, STOCKED, EXTRA, REPEATED }

    private record Part(int primary, int side, int perPart, int yield, int ready,
            int onHand, int credit, int r, int s, int qr, int qs, int yr, int ys, int backup) {}

    private final CraftGraph.Builder<String> builder = CraftGraph.builder();
    private final Map<String, Long> stock = new HashMap<>();
    private final List<CraftPattern<String>> recipes = new ArrayList<>();
    private final List<Part> parts = new ArrayList<>();
    private final List<CraftInput<String>> slots = new ArrayList<>();
    private final Family family;
    private final Random random;
    private final int request, rootYield, direct, rStock, sStock;
    private final String id;
    private final CraftGraph<String> graph;
    private int work, replays, peak;

    private boolean debug() { return id.equals(DEBUG_CASE); }

    private String describe(CraftPattern<String> recipe) {
        return recipe.inputs() + " -> " + recipe.outputAmount() + " " + recipe.output()
                + (recipe.byproducts().isEmpty() ? "" : " + " + recipe.byproducts())
                + " [" + recipe.executionCost() + "]";
    }

    private void dumpCase() {
        if (!debug()) return;
        System.err.printf("CASE %s seed=%d request=%d rootYield=%d direct=%d stock=%s parts=%s%n",
                id, SEED, request, rootYield, direct, stock, parts);
        for (var recipe : recipes) System.err.println("RECIPE " + describe(recipe));
    }

    private AssemblyQuantityOracle(Family family, int sample) {
        this.family = family;
        id = family + "/" + sample;
        random = new Random(SEED * 1_000_003L + sample * 131L + family.ordinal() * 709L);
        rootYield = family == Family.REPEATED ? 1 + random.nextInt(4) : 1;
        int batches = 4 + random.nextInt(CAP - 3);
        request = batches * rootYield - random.nextInt(rootYield);
        rStock = N + random.nextInt(Math.ceilDiv(batches * N, 2));
        sStock = 1 + random.nextInt(Math.ceilDiv(batches * N, 3));
        direct = family == Family.REPEATED ? random.nextInt(3) : 0;
        for (int i = 0; i < direct; i++) slots.add(of("R", 1));
        stock.put("R", (long) rStock);
        stock.put("S", (long) sStock);
        for (int i = 0; i < N; i++) add(i);
        register(new CraftPattern<>("X", rootYield, slots, "X"));
        stock.forEach(builder::stock);
        graph = builder.build();
    }

    private void register(CraftPattern<String> pattern) {
        recipes.add(pattern);
        builder.pattern(pattern);
        if (family == Family.REPEATED && !pattern.output().equals("X") && random.nextBoolean())
            builder.pattern(pattern);
    }

    private void add(int i) {
        String a = "A" + i, b = "B" + i, part = "P" + i;
        boolean directPart = family == Family.DIRECT;
        int qr = 2 + random.nextInt(5), qs = 1 + random.nextInt(5);
        var p = new Part(1 + random.nextInt(2), 1 + random.nextInt(2),
                directPart ? 1 : 1 + random.nextInt(2), directPart ? 1 : 1 + random.nextInt(3),
                directPart ? 0 : random.nextInt(4), random.nextInt(4), random.nextInt(4),
                1 + random.nextInt(2), 1 + random.nextInt(2), qr, qs,
                1 + random.nextInt(qr + 1), 1 + random.nextInt(qs + 1),
                family == Family.EXTRA || family == Family.REPEATED ? 1 + random.nextInt(4) : 0);
        parts.add(p);
        stock.put(a, (long) p.onHand);
        stock.put(b, (long) p.credit);
        register(new CraftPattern<>(a, p.qr, List.of(of("R", p.r)), List.of(CraftOutput.of(b, p.yr)), "r" + i));
        register(new CraftPattern<>(a, p.qs, List.of(of("S", p.s)), List.of(CraftOutput.of(b, p.ys)), "s" + i));
        if (p.backup > 0) register(new CraftPattern<>(b, p.backup, List.of(of("S", 1)), "b" + i));
        var needs = List.of(of(a, p.primary), of(b, p.side));
        if (directPart) slots.addAll(needs);
        else {
            stock.put(part, (long) p.ready);
            register(new CraftPattern<>(part, p.yield, needs, part));
            for (int count = 0; count < p.perPart; count++) slots.add(of(part, 1));
        }
    }

    private static int minimum(int count, int yield) {
        return count == 0 ? 0 : (count - 1) * yield + 1;
    }

    private static int[] empty(int limit) {
        int[] values = new int[limit + 1];
        Arrays.fill(values, Integer.MAX_VALUE);
        return values;
    }

    // Store the smallest S cost per exact R draw. No planner or flow code participates.
    private boolean feasible(int batches) {
        if (batches * direct > rStock) return false;
        int[] prefix = empty(rStock);
        prefix[batches * direct] = 0;
        for (var p : parts) {
            int[] local = empty(rStock);
            int d = p.perPart * batches;
            for (int crafts = Math.max(0, Math.ceilDiv(d - p.ready, p.yield)); crafts <= Math.ceilDiv(d, p.yield); crafts++) {
                int a = crafts * p.primary, b = crafts * p.side;
                for (int x = 0; x * p.r <= rStock && x <= Math.ceilDiv(a, p.qr); x++) {
                    for (int y = 0; y * p.s <= sStock && y <= Math.ceilDiv(a, p.qs); y++) {
                        if (minimum(x, p.qr) + minimum(y, p.qs) > a || p.onHand + x * p.qr + y * p.qs < a)
                            continue;
                        int extra = Math.max(0, b - p.credit - x * p.yr - y * p.ys);
                        if (extra > 0 && p.backup == 0) continue;
                        int used = y * p.s + (extra == 0 ? 0 : Math.ceilDiv(extra, p.backup));
                        if (used <= sStock) local[x * p.r] = Math.min(local[x * p.r], used);
                    }
                }
            }
            int[] next = empty(rStock);
            boolean any = false;
            for (int x = 0; x <= rStock; x++) if (local[x] <= sStock)
                for (int i = 0; x + i <= rStock; i++) if (prefix[i] <= sStock - local[x]) {
                    next[x + i] = Math.min(next[x + i], prefix[i] + local[x]);
                    any = true;
                }
            if (!any) return false;
            prefix = next;
        }
        return true;
    }

    private void replay(CraftPlan<String> plan, int quantity) {
        replays++;
        var balances = new HashMap<>(plan.usedStock());
        balances.forEach((k, v) -> {
            if (v <= 0 || v > stock.getOrDefault(k, 0L)) throw new AssertionError(id + " stock " + k);
        });
        var support = new HashMap<String, Long>();
        var demand = new HashMap<String, Long>();
        demand.put("X", (long) quantity);
        int seen = 0;
        long price = 0;
        for (var p : recipes) {
            Long times = plan.firings().get(p);
            if (times == null) continue;
            if (times <= 0 || times > 1_000_000L) throw new AssertionError(id + " count");
            price += times;
            seen++;
            for (var input : p.inputs()) {
                long n = input.amount() * times;
                demand.merge(input.key(), n, Long::sum);
                if (balances.merge(input.key(), -n, Long::sum) < 0) throw new AssertionError(id + " overdraft");
            }
            support.merge(p.output(), (times - 1) * p.outputAmount() + 1, Long::sum);
            balances.merge(p.output(), p.outputAmount() * times, Long::sum);
            for (var side : p.byproducts()) balances.merge(side.key(), times * side.amount(), Long::sum);
        }
        support.forEach((k, n) -> {
            if (n > demand.getOrDefault(k, 0L)) throw new AssertionError(id + " unjustified batch " + k);
        });
        if (!plan.missing().isEmpty() || seen != plan.firings().size() || balances.getOrDefault("X", 0L) < quantity
                || !BigInteger.valueOf(price).equals(plan.executionCount())) throw new AssertionError(id + " invalid");
    }

    private boolean probe(CraftPlannerV3.Session<String> session, int quantity, boolean[] truth) {
        var r = CraftPlannerV3.solve(graph, "X", quantity, session);
        work += r.searchWork();
        peak = Math.max(peak, work);
        if (r.searchWork() < 0 || work > WORK)
            throw new AssertionError(id + " work " + work);
        boolean can = truth[Math.ceilDiv(quantity, rootYield)];
        boolean ok = r.planning().plan().feasible();
        if (debug()) {
            var plan = r.planning().plan();
            System.err.printf("PROBE q=%d oracle=%s status=%s path=%s delta=%d total=%d feasible=%s maximum=%d cached=%d%n",
                    quantity, can, r.status(), r.path(), r.searchWork(), work, ok,
                    session.maximumBelow(request), session.certifiedAmountBelow(request));
            if (ok) {
                System.err.println("PLAN used=" + plan.usedStock() + " execution=" + plan.executionCount());
                plan.firings().forEach((recipe, count) -> System.err.println("FIRE " + count + " x " + describe(recipe)));
            }
        }
        if (!can && ok || can && r.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE)
            throw new AssertionError(id + " false verdict for " + quantity);
        if (ok) replay(r.planning().plan(), quantity);
        return ok;
    }

    private record Result(boolean gap, boolean walkMissed, boolean missed, boolean freshLost, int peak, int replayed) {}

    private Result run() {
        dumpCase();
        int batches = Math.ceilDiv(request, rootYield);
        boolean[] truth = new boolean[batches + 1];
        int maximum = 0;
        boolean gap = false;
        for (int n = 1; n <= batches; n++) if (truth[n] = feasible(n)) {
            maximum = Math.min(request, n * rootYield);
            if (n > 1 && !truth[n - 1]) gap = true;
        }
        var session = new CraftPlannerV3.Session<String>(WORK);
        session.preparePartial(request);
        int walk = probe(session, request, truth) ? request : 0;
        for (int bit = Integer.highestOneBit(request); walk < request && bit > 0; bit >>= 1) {
            int next = walk + bit;
            if (next < request && probe(session, next, truth)) walk = next;
        }
        int hit = Math.toIntExact(session.certifiedAmountBelow(request));
        long proved = session.maximumBelow(request);
        if (proved > 0 && proved != maximum) throw new AssertionError(id + " false maximum");
        if (hit > walk && !probe(session, hit, truth)) throw new AssertionError(id + " lost cached result");
        work = 0;
        boolean lost = maximum > 0 && !probe(new CraftPlannerV3.Session<>(WORK), maximum, truth);
        if (Math.max(walk, hit) != maximum || lost)
            System.err.printf("%s request=%d max=%d walk=%d hit=%d lost=%s peak=%d%n", id, request, maximum, walk, hit, lost, peak);
        return new Result(gap, walk != maximum, Math.max(walk, hit) != maximum, lost, peak, replays);
    }

    public static void main(String[] args) {
        if (COUNT < 1 || N < 1 || N > 256 || CAP < 4 || CAP > 1024) throw new IllegalArgumentException();
        int fail = 0;
        for (var family : Family.values()) {
            if (!ONLY_FAMILY.isEmpty() && !family.name().equalsIgnoreCase(ONLY_FAMILY)) continue;
            int gaps = 0, walk = 0, missed = 0, lost = 0, peak = 0, replays = 0;
            int cases = Math.max(0, Math.min(COUNT, LAST_SAMPLE) - Math.max(0, FIRST_SAMPLE));
            for (int i = Math.max(0, FIRST_SAMPLE); i < Math.min(COUNT, LAST_SAMPLE); i++) {
                var result = new AssemblyQuantityOracle(family, i).run();
                if (result.gap) gaps++;
                if (result.walkMissed) walk++;
                if (result.missed) missed++;
                if (result.freshLost) lost++;
                peak = Math.max(peak, result.peak);
                replays += result.replayed;
            }
            System.out.printf("%s parts=%d cases=%d start=%d gaps=%d walkMissed=%d missed=%d freshLost=%d peak=%d replays=%d%n",
                    family, N, cases, Math.max(0, FIRST_SAMPLE), gaps, walk, missed, lost, peak, replays);
            fail += missed + lost;
        }
        if (fail > 0 && Boolean.getBoolean("assembly.strict")) throw new AssertionError(fail + " quantity mismatches");
    }
}
