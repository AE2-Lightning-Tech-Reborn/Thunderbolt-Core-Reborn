package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Exhaustive integer assignments on small layered graphs with competing physical tag members.
 * The reference uses recipe arrays and stock alone. See tag-oracle.md for the scope and bounds.
 */
public final class TagOracle {
    static final int X = 0, P = 1, T = 2, U = 3, V = 4, A = 5, B = 6, C = 7, D = 8, R = 9, S = 10;
    private static final String[] NAMES = {"X", "P", "T", "U", "V", "A", "B", "C", "D", "R", "S"};
    private static final int KEYS = NAMES.length;
    private static final int MAX_GOAL = 4;
    private static final long SEED = Long.parseLong(System.getProperty("oracle.seed", "20261219"));

    enum Family { SHARED, BUNDLE, PART, SOURCE, SIDE, COMPLEX, WIDE }
    enum Verdict {
        OK, PROOF_CONFIRMED, UNRESOLVED_IMPOSSIBLE, MISS, FALSE_PROOF, INVALID_PLAN, ORACLE_DISAGREEMENT;

        boolean noteworthy() {
            return this != OK && this != PROOF_CONFIRMED && this != UNRESOLVED_IMPOSSIBLE;
        }
    }

    record Finding(Verdict verdict, String detail) {
        Finding(Verdict verdict) { this(verdict, ""); }
    }

    private static int[] amounts(int... pairs) {
        int[] result = new int[KEYS];
        for (int i = 0; i < pairs.length; i += 2) result[pairs[i]] += pairs[i + 1];
        return result;
    }

    private static String format(int[] values) {
        var parts = new StringJoiner("+");
        for (int k = 0; k < KEYS; k++) {
            if (values[k] != 0) parts.add((values[k] == 1 ? "" : Integer.toString(values[k])) + NAMES[k]);
        }
        return parts.length() == 0 ? "-" : parts.toString();
    }

    record Recipe(int key, int units, int[] in, int[] side) {
        boolean binding() { return key >= T && key <= V; }

        Recipe {
            int inputs = 0;
            for (int k = 0; k < KEYS; k++) {
                if (in[k] > 0) {
                    inputs++;
                    if (k <= key || key >= A && k < R) throw new IllegalArgumentException("wrong layer");
                }
                if (side[k] != 0 && (key < A || k < A || k > D))
                    throw new IllegalArgumentException("unexpected co-product");
            }
            if (inputs == 0 || key >= T && key <= V && (inputs != 1 || units != 1))
                throw new IllegalArgumentException("invalid input or binding");
        }

        CraftPattern<Integer> pattern(int id, boolean split) {
            var inputs = new ArrayList<CraftInput<Integer>>();
            var by = new ArrayList<CraftOutput<Integer>>();
            for (int k = 0; k < KEYS; k++) {
                if (in[k] > 0) {
                    if (binding()) return CraftPattern.tagConversion(k, in[k], key, id);
                    if (split && in[k] > 1) {
                        inputs.add(CraftInput.of(k, 1));
                        inputs.add(CraftInput.of(k, in[k] - 1));
                    } else inputs.add(CraftInput.of(k, in[k]));
                }
                if (side[k] > 0) by.add(CraftOutput.of(k, side[k]));
            }
            return new CraftPattern<>(key, units, inputs, by, id);
        }

        @Override public String toString() {
            String extra = format(side);
            return format(in) + (binding() ? "=>" : "->") + (units == 1 ? "" : units) + NAMES[key]
                    + (extra.equals("-") ? "" : "+" + extra);
        }
    }

    record Request(int[] stock, List<Recipe> recipes, boolean split) {
        Request {
            for (int i = 1; i < recipes.size(); i++)
                if (recipes.get(i - 1).key > recipes.get(i).key)
                    throw new IllegalArgumentException("recipes must be in consumer-first order");
        }

        CraftGraph<Integer> graph(Map<CraftPattern<Integer>, Integer> ids) {
            var builder = CraftGraph.<Integer>builder();
            for (int i = 0; i < recipes.size(); i++) {
                var pattern = recipes.get(i).pattern(i, split);
                builder.pattern(pattern);
                ids.put(pattern, i);
            }
            for (int k = 0; k < KEYS; k++) if (stock[k] > 0) builder.stock(k, stock[k]);
            return builder.build();
        }

        // Every supplier at the same layer uses only raw inputs. In reverse order all
        // producers of a required key finish before any consumer attempts to spend it.
        boolean executes(int[] counts, int[] draw, int goal) {
            int[] inventory = draw.clone();
            for (int i = recipes.size() - 1; i >= 0; i--) {
                var recipe = recipes.get(i);
                for (int n = 0; n < counts[i]; n++) {
                    for (int k = 0; k < KEYS; k++) if (inventory[k] < recipe.in[k]) return false;
                    for (int k = 0; k < KEYS; k++) inventory[k] += recipe.side[k] - recipe.in[k];
                    inventory[recipe.key] += recipe.units;
                }
            }
            return inventory[X] >= goal;
        }
    }

    private static final class Search {
        final Request request;
        final int[] demand, counts;
        final int[] produced = new int[KEYS], minimum = new int[KEYS];
        final int[][] byR, byS;
        final Set<Long> seen = new HashSet<>();
        int startMembers;

        Search(Request request, int goal) {
            this.request = request;
            demand = amounts(X, goal);
            counts = new int[request.recipes.size()];
            startMembers = counts.length;
            byR = new int[counts.length + 1][KEYS];
            byS = new int[counts.length + 1][KEYS];
            // Each remaining raw unit can fund at most one firing. Overestimate supply by
            // allowing any batch for one unit, regardless of its price or primary demand.
            for (int i = counts.length - 1; i >= 0; i--) {
                var recipe = request.recipes.get(i);
                if (recipe.key >= A) startMembers = i;
                int sum = 0;
                for (int k = A; k <= D; k++) {
                    int add = recipe.side[k] + (k == recipe.key ? recipe.units : 0);
                    sum += add;
                    byR[i][k] = Math.max(byR[i + 1][k], recipe.in[R] > 0 ? add : 0);
                    byS[i][k] = Math.max(byS[i + 1][k], recipe.in[S] > 0 ? add : 0);
                }
                byR[i][0] = Math.max(byR[i + 1][0], recipe.in[R] > 0 ? sum : 0);
                byS[i][0] = Math.max(byS[i + 1][0], recipe.in[S] > 0 ? sum : 0);
            }
        }

        void apply(Recipe recipe, int n, int sign) {
            if (n == 0) return;
            minimum[recipe.key] += sign * ((n - 1) * recipe.units + 1);
            produced[recipe.key] += sign * n * recipe.units;
            for (int k = 0; k < KEYS; k++) {
                demand[k] += sign * n * recipe.in[k];
                produced[k] += sign * n * recipe.side[k];
            }
        }

        int deficit(int k) { return demand[k] - request.stock[k] - produced[k]; }

        boolean exists(int index) {
            int leftR = -deficit(R), leftS = -deficit(S), total = 0;
            if (leftR < 0 || leftS < 0) return false;
            for (int k = A; k <= D; k++) {
                int shortfall = deficit(k);
                if (shortfall > byR[index][k] * leftR + byS[index][k] * leftS) return false;
                total += Math.max(0, shortfall);
            }
            if (total > byR[index][0] * leftR + byS[index][0] * leftS) return false;
            if (index == counts.length) {
                for (int k = 0; k < KEYS; k++) if (deficit(k) > 0) return false;
                return true;
            }
            Recipe recipe = request.recipes.get(index);
            // Earlier layers have no remaining producer. Members may still get co-products.
            if (index == 0 || request.recipes.get(index - 1).key != recipe.key)
                for (int k = 0; k < Math.min(A, recipe.key); k++) if (deficit(k) > 0) return false;
            if (index == startMembers) {
                // All tags and parts have been assigned. The raw stock remains untouched.
                long packed = 0;
                for (int k = A; k <= D; k++) {
                    if (demand[k] >= 4096) throw new AssertionError("member quantity");
                    packed = (packed << 12) | demand[k];
                }
                if (!seen.add(packed)) return false;
            }
            int key = recipe.key;
            // Competing suppliers must divide primary demand between their batches.
            int max = Math.ceilDiv(demand[key] - minimum[key], recipe.units);
            if (recipe.in[R] > 0) max = Math.min(max, leftR / recipe.in[R]);
            if (recipe.in[S] > 0) max = Math.min(max, leftS / recipe.in[S]);
            int min = 0;
            if (key < A && (index + 1 == counts.length || request.recipes.get(index + 1).key != key))
                min = Math.max(0, Math.ceilDiv(deficit(key), recipe.units));
            for (int n = min; n <= max; n++) {
                counts[index] = n;
                apply(recipe, n, 1);
                if (exists(index + 1)) return true;
                apply(recipe, n, -1);
            }
            return false;
        }
    }

    static Request generate(Family family, Random random, boolean targetStock) {
        int members = family == Family.WIDE || family == Family.COMPLEX ? 4 : 3;
        int tags = members - 1;
        boolean part = family == Family.PART || members == 4;
        boolean producers = family == Family.SOURCE || family == Family.SIDE || members == 4;
        boolean sides = family == Family.SIDE || family == Family.COMPLEX;
        boolean bundles = family != Family.SHARED;
        int[] stock = amounts(R, random.nextInt(5), S, random.nextInt(5), P, part ? random.nextInt(2) : 0);
        for (int k = A; k < A + members; k++) stock[k] = random.nextInt(producers ? 4 : 7);
        for (int k = T; k < T + tags; k++) stock[k] = random.nextInt(4) == 0 ? 1 : 0;
        if (!producers) stock[R] = stock[S] = 0;

        var recipes = new ArrayList<Recipe>();
        int[] product = amounts(A + random.nextInt(members), 1 + random.nextInt(2), P, part ? 1 + random.nextInt(2) : 0);
        for (int k = T; k < T + tags; k++) product[k] = 1 + random.nextInt(2);
        recipes.add(new Recipe(X, 1 + random.nextInt(2), product, amounts()));
        if (part) {
            recipes.add(new Recipe(P, 1 + random.nextInt(2),
                    amounts(T + random.nextInt(tags), 1, A + random.nextInt(members), 1), amounts()));
            recipes.add(new Recipe(P, 1 + random.nextInt(3), amounts(A + random.nextInt(members), 2), amounts()));
        }
        for (int tag = T; tag < T + tags; tag++) {
            var choices = new ArrayList<Integer>();
            for (int k = A; k < A + members; k++) choices.add(k);
            Collections.shuffle(choices, random);
            int bindings = members - 1 + random.nextInt(2);
            for (int i = 0; i < bindings; i++) {
                int units = bundles ? 1 + random.nextInt(3) : 1;
                recipes.add(new Recipe(tag, 1, amounts(choices.get(i), units), amounts()));
            }
        }
        if (producers) {
            for (int k = A; k < A + members; k++) {
                int choices = members == 4 ? 2 : 1 + random.nextInt(2);
                for (int j = 0; j < choices; j++) {
                    int[] side = amounts();
                    if (sides && random.nextInt(4) > 0)
                        side[A + (k - A + 1 + random.nextInt(members - 1)) % members] = 1 + random.nextInt(2);
                    recipes.add(new Recipe(k, 1 + random.nextInt(3),
                            amounts(random.nextBoolean() ? R : S, 1 + random.nextInt(2)), side));
                }
            }
        }
        if (targetStock) stock[X] = random.nextInt(3);
        return new Request(stock, recipes, random.nextBoolean());
    }

    static Finding checkPlan(Request request, int goal, CraftPlan<Integer> plan,
            Map<CraftPattern<Integer>, Integer> ids) {
        if (!plan.supported() || !plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty())
            return new Finding(Verdict.INVALID_PLAN, "unsupported or incomplete ordinary plan");
        int[] draw = new int[KEYS];
        for (var entry : plan.usedStock().entrySet()) {
            int k = entry.getKey();
            long n = entry.getValue();
            if (k < 0 || k >= KEYS || n <= 0 || n > request.stock[k])
                return new Finding(Verdict.INVALID_PLAN, "invalid withdrawal " + entry);
            draw[k] = (int) n;
        }
        var check = new Search(request, goal);
        for (var entry : plan.firings().entrySet()) {
            var id = ids.get(entry.getKey());
            long n = entry.getValue();
            if (id == null || n <= 0 || n > 100_000)
                return new Finding(Verdict.INVALID_PLAN, "unknown pattern or invalid count");
            check.counts[id] = (int) n;
            check.apply(request.recipes.get(id), (int) n, 1);
        }
        for (int k = 0; k < KEYS; k++) {
            if (check.minimum[k] > check.demand[k])
                return new Finding(Verdict.INVALID_PLAN, "unsupported primary " + NAMES[k]);
            if (plan.grossDemand().getOrDefault(k, 0L) != check.demand[k])
                return new Finding(Verdict.INVALID_PLAN, "gross mismatch at " + NAMES[k]);
        }
        if (!request.executes(check.counts, draw, goal))
            return new Finding(Verdict.INVALID_PLAN, "cannot execute from " + format(draw));
        return new Finding(Verdict.OK);
    }

    static int[] witness(Request request, int goal) {
        var search = new Search(request, goal);
        int[] witness = search.exists(0) ? search.counts : null;
        if (witness != null && !request.executes(witness, request.stock, goal))
            throw new AssertionError("reference produced a non-executable witness");
        return witness;
    }

    static Finding classify(Request request, int goal, CraftPlannerV3.Result<Integer> result,
            Map<CraftPattern<Integer>, Integer> ids, Map<Integer, int[]> solutions) {
        var plan = result.planning().plan();
        if (!solutions.containsKey(goal)) solutions.put(goal, witness(request, goal));
        int[] witness = solutions.get(goal);
        if (plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
            return new Finding(Verdict.INVALID_PLAN, "inconsistent feasible status");
        if (plan.feasible()) {
            var checked = checkPlan(request, goal, plan, ids);
            if (checked.verdict != Verdict.OK || witness != null) return checked;
            return new Finding(Verdict.ORACLE_DISAGREEMENT, "valid plan outside the enumerated set");
        }
        boolean negative = result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE;
        if (witness == null) return new Finding(negative ? Verdict.PROOF_CONFIRMED : Verdict.UNRESOLVED_IMPOSSIBLE);
        return new Finding(negative ? Verdict.FALSE_PROOF : Verdict.MISS, "witness=" + Arrays.toString(witness));
    }

    private static void audit(Family family, int index, Request request, int[] goals, int examples,
            Map<Verdict, Integer> stats) {
        var ids = new IdentityHashMap<CraftPattern<Integer>, Integer>();
        var graph = request.graph(ids);
        var session = new CraftPlannerV3.Session<Integer>();
        var solutions = new HashMap<Integer, int[]>();
        for (int probe = 0; probe < goals.length; probe++) {
            int goal = goals[probe];
            var result = CraftPlannerV3.solve(graph, X, goal, session);
            var finding = classify(request, goal, result, ids, solutions);
            int seen = stats.merge(finding.verdict, 1, Integer::sum);
            if (examples >= 0 && (!finding.verdict.noteworthy() || seen > examples)) continue;
            var plan = result.planning().plan();
            long[] counts = new long[request.recipes.size()];
            plan.firings().forEach((pattern, n) -> {
                Integer id = ids.get(pattern);
                if (id != null) counts[id] = n;
            });
            System.out.printf("family=%s seed=%d index=%d probe=%d goal=%d verdict=%s status=%s path=%s work=%d "
                            + "stock=%s split=%s recipes=%s counts=%s draw=%s gross=%s missing=%s%s%n",
                    family, SEED, index, probe, goal, finding.verdict, result.status(), result.path(), result.searchWork(),
                    format(request.stock), request.split, request.recipes, Arrays.toString(counts), plan.usedStock(),
                    plan.grossDemand(), plan.missing(), finding.detail.isEmpty() ? "" : " " + finding.detail);
        }
    }

    public static void main(String[] args) {
        int limit = Integer.parseInt(System.getProperty("oracle.limit", "64"));
        int examples = Integer.parseInt(System.getProperty("oracle.examples", "1"));
        int only = Integer.parseInt(System.getProperty("oracle.case", "-1"));
        int[] goals = Arrays.stream(System.getProperty("oracle.goals", "2,3,1,2").split(",", -1))
                .mapToInt(Integer::parseInt).toArray();
        if (only < -1 || only == Integer.MAX_VALUE || limit <= 0 || examples < 0
                || Arrays.stream(goals).anyMatch(n -> n <= 0 || n > MAX_GOAL))
            throw new IllegalArgumentException("invalid sample count, case or goals");
        var selected = args.length == 0 ? EnumSet.allOf(Family.class) : EnumSet.noneOf(Family.class);
        for (String arg : args) selected.add(Family.valueOf(arg.toUpperCase(Locale.ROOT)));
        if (only >= 0 && selected.size() != 1)
            throw new IllegalArgumentException("oracle.case requires exactly one family");

        var total = new EnumMap<Verdict, Integer>(Verdict.class);
        for (var family : selected) {
            var random = new Random(SEED);
            var stats = new EnumMap<Verdict, Integer>(Verdict.class);
            int end = only >= 0 ? only + 1 : limit;
            for (int i = 0; i < end; i++) {
                var request = generate(family, random, false);
                if (only < 0 || i == only) audit(family, i, request, goals, only >= 0 ? -1 : examples, stats);
            }
            stats.forEach((v, n) -> total.merge(v, n, Integer::sum));
            System.out.printf("family=%s seed=%d graphs=%d goals=%s %s%n",
                    family, SEED, only >= 0 ? 1 : limit, Arrays.toString(goals), stats);
        }
        System.out.printf("total requests=%d %s%n", total.values().stream().mapToInt(Integer::intValue).sum(), total);
        for (var verdict : total.keySet())
            if (verdict.noteworthy() && (verdict != Verdict.MISS || Boolean.getBoolean("oracle.failOnMiss")))
                throw new AssertionError("tag oracle found " + verdict);
    }
}
