package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Independent small-inventory checker for ordinary V3 requests. No planner replay, flow solver
 * or infeasibility test supplies the oracle's answers. See execution-oracle.md for the model.
 */
public final class ExecutionOracle {
    private static final int X = 0, A = 1, B = 2, C = 3, R = 4, S = 5, U = 6, V = 7, W = 8;
    private static final String[] NAMES = {"X", "A", "B", "C", "R", "S", "U", "V", "W"};
    private static final int KEYS = NAMES.length;
    private static final int MAX_DEPTH = 31;
    private static final int MAX_REPLAY = 100;
    private static final int BITS = 6;
    private static final int MAX_STATES = Integer.parseInt(System.getProperty("oracle.states", "40000"));

    private enum Suite {
        DAG, JOINT, NESTED, LOOP, RETURN, UNSEEDED, SPLIT,
        DRAIN, SEEDMIX, ZEROSEED, PAY, TARGETSIDE, SELFSIDE, CO2, CHAIN,
        REPEAT_DAG, REPEAT_JOINT, REPEAT_NESTED, REPEAT_LOOP, RADIANCE, IDENTITY;

        static final Set<Suite> BASIC = EnumSet.range(DAG, SPLIT);
        static final Set<Suite> EXTENDED = EnumSet.range(DRAIN, CHAIN);
        static final Set<Suite> REPEATED = EnumSet.range(REPEAT_DAG, REPEAT_LOOP);

        long seed() {
            long defaultSeed = BASIC.contains(this) ? 20261216 : EXTENDED.contains(this) ? 20261217 : 20261218;
            return Long.parseLong(System.getProperty("oracle.seed", Long.toString(defaultSeed)));
        }
    }

    private enum Verdict {
        OK, MISS, UNKNOWN, PROOF_UNCHALLENGED, SEARCH_LIMIT, REPLAY_LIMIT,
        TOKEN_ACCOUNTING, TOKEN_PRIMARY,
        INVALID_PLAN, STALLED, BAD_PRIMARY, BAD_GROSS, FALSE_PROOF;

        boolean error() {
            return switch (this) {
                case INVALID_PLAN, STALLED, BAD_PRIMARY, BAD_GROSS, FALSE_PROOF -> true;
                default -> false;
            };
        }
    }

    private record Finding(Verdict verdict, String detail) {
        Finding(Verdict verdict) { this(verdict, ""); }
    }

    private static int[] amounts(int... pairs) {
        int[] values = new int[KEYS];
        for (int i = 0; i < pairs.length; i += 2) values[pairs[i]] += pairs[i + 1];
        return values;
    }

    private static String format(int[] values) {
        var parts = new StringJoiner("+");
        for (int k = 0; k < KEYS; k++) {
            if (values[k] != 0) parts.add((values[k] == 1 ? "" : Integer.toString(values[k])) + NAMES[k]);
        }
        return parts.length() == 0 ? "-" : parts.toString();
    }

    private static String format(Map<Integer, Long> values) {
        var parts = new StringJoiner("+");
        for (int k = 0; k < KEYS; k++) {
            long n = values.getOrDefault(k, 0L);
            if (n != 0) parts.add((n == 1 ? "" : Long.toString(n)) + NAMES[k]);
        }
        return parts.length() == 0 ? "-" : parts.toString();
    }

    // Arrays are the physical model. Only the adapter below constructs planner objects.
    private record Recipe(int output, int yield, int[] inputs, int[] sides) {
        boolean enabled(int[] inventory) {
            for (int k = 0; k < KEYS; k++) if (inventory[k] < inputs[k]) return false;
            return true;
        }

        void apply(int[] inventory, int direction) {
            for (int k = 0; k < KEYS; k++) inventory[k] += direction * (sides[k] - inputs[k]);
            inventory[output] += direction * yield;
        }

        CraftPattern<Integer> pattern(Object source) {
            var in = new ArrayList<CraftInput<Integer>>();
            var by = new ArrayList<CraftOutput<Integer>>();
            for (int k = 0; k < KEYS; k++) {
                if (inputs[k] > 0) in.add(CraftInput.of(k, inputs[k]));
                if (sides[k] > 0) by.add(CraftOutput.of(k, sides[k]));
            }
            return new CraftPattern<>(output, yield, in, by, source);
        }

        @Override public String toString() {
            String side = format(sides);
            return format(inputs) + "->" + (yield == 1 ? "" : yield) + NAMES[output]
                    + (side.equals("-") ? "" : "+" + side);
        }
    }

    private record Request(int goal, int[] stock, List<Recipe> recipes, int repeated, boolean sharedSource) {
        Request {
            if (recipes.size() > Long.SIZE / BITS) throw new IllegalArgumentException("too many recipes");
        }

        CraftGraph<Integer> graph(Map<CraftPattern<Integer>, Integer> ids) {
            var builder = CraftGraph.<Integer>builder();
            for (int i = 0; i < recipes.size(); i++) {
                var pattern = recipes.get(i).pattern(sharedSource && i == 2 ? 1 : i);
                ids.put(pattern, i);
                builder.pattern(pattern);
                if ((repeated & (1 << i)) != 0) builder.pattern(pattern);
            }
            for (int k = 0; k < KEYS; k++) if (stock[k] > 0) builder.stock(k, stock[k]);
            return builder.build();
        }

        int[] physicalDemand(int[] counts) {
            int[] demand = amounts(X, goal);
            for (int i = 0; i < counts.length; i++) {
                int[] inputs = recipes.get(i).inputs;
                for (int k = 0; k < KEYS; k++) demand[k] += counts[i] * inputs[k];
            }
            return demand;
        }

        // Each original pattern needs all its batches except the last, plus at least one
        // primary unit of the last. Distinct variants with a common source stay distinct.
        boolean supportsPrimary(int[] counts, int[] demand) {
            int[] minimum = new int[KEYS];
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] == 0) continue;
                var recipe = recipes.get(i);
                minimum[recipe.output] += (counts[i] - 1) * recipe.yield + 1;
            }
            for (int k = 0; k < KEYS; k++) if (minimum[k] > demand[k]) return false;
            return true;
        }

        // Do not plant a disconnected subgraph whose only relation to X is a side output.
        boolean connected(int[] counts) {
            boolean[] needed = new boolean[KEYS];
            needed[X] = true;
            for (int round = 0; round < KEYS; round++) {
                for (int i = 0; i < counts.length; i++) {
                    var recipe = recipes.get(i);
                    if (counts[i] == 0 || !needed[recipe.output]) continue;
                    for (int k = 0; k < KEYS; k++) if (recipe.inputs[k] > 0) needed[k] = true;
                }
            }
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] > 0 && !needed[recipes.get(i).output]) return false;
            }
            return true;
        }
    }

    // Each original recipe owns six bits. The generator and the replay checks bound the
    // number of recipes and per-recipe counts before any addition can carry into a neighbor.
    private static long bit(int recipe) { return 1L << (BITS * recipe); }

    private enum Replay { SAFE, STALLED, LIMIT }

    private static final class Oracle {
        final Request request;
        final boolean radiance;
        int remaining = MAX_STATES;
        boolean depthLimit;
        final Set<Long> visited = new HashSet<>();
        final List<Integer> order = new ArrayList<>();

        Oracle(Request request, boolean radiance) {
            this.request = request;
            this.radiance = radiance;
        }

        // This suite has exactly one token, three unit transfers, and a finite feed stock.
        // Its transfer order is forced by the current token state. X consumes only external
        // products and cannot enable a transfer, so every valid count vector is a prefix
        // of this walk followed by exactly goal assemblies. Check every prefix independently.
        // Guard the complete shape here so future generator changes cannot weaken the oracle.
        String radianceWitness() {
            if (request.recipes.size() != 5 || request.repeated != 0 || request.sharedSource)
                throw new AssertionError("unexpected radiance shape");
            var assembly = request.recipes.getFirst();
            if (assembly.output != X || assembly.yield != 1 || !Arrays.equals(assembly.sides, amounts())
                    || !Arrays.equals(assembly.inputs, amounts(A, assembly.inputs[A],
                            B, assembly.inputs[B], C, assembly.inputs[C]))
                    || assembly.inputs[A] <= 0 || assembly.inputs[B] <= 0 || assembly.inputs[C] <= 0)
                throw new AssertionError("unexpected radiance assembly");
            var seed = request.recipes.get(1);
            if (seed.output != U || seed.yield != 1 || !Arrays.equals(seed.inputs, amounts(R, 1))
                    || !Arrays.equals(seed.sides, amounts()))
                throw new AssertionError("unexpected radiance seed");
            int position = -1;
            int tokens = 0;
            for (int key = 0; key < KEYS; key++) {
                int n = request.stock[key];
                if (key == S) {
                    if (n < 0 || n > MAX_DEPTH - request.goal - 1)
                        throw new AssertionError("unexpected radiance feed stock");
                } else if (key == R || key >= U) {
                    if (n < 0 || n > 1) throw new AssertionError("unexpected radiance token stock");
                    tokens += n;
                    if (n == 1) position = key == R ? 0 : key - U;
                } else if (n != 0) throw new AssertionError("unexpected radiance external stock");
            }
            if (tokens != 1) throw new AssertionError("radiance requires exactly one token");
            for (int step = 0; step < 3; step++) {
                var recipe = request.recipes.get(step + 2);
                int state = U + (step + 1) % 3;
                int product = A + step;
                int units = recipe.output == product ? recipe.yield : recipe.sides[product];
                if (units <= 0 || recipe.inputs[S] <= 0
                        || !Arrays.equals(recipe.inputs, amounts(U + step, 1, S, recipe.inputs[S]))
                        || !(recipe.output == product && recipe.yield == units
                                && Arrays.equals(recipe.sides, amounts(state, 1))
                            || recipe.output == state && recipe.yield == 1
                                && Arrays.equals(recipe.sides, amounts(product, units))))
                    throw new AssertionError("unexpected radiance transfer");
            }
            int[] inventory = request.stock.clone();
            int[] counts = new int[request.recipes.size()];
            counts[0] = request.goal;
            long code = request.goal * bit(0);
            if (inventory[R] == 1) {
                seed.apply(inventory, 1);
                counts[1] = 1;
                code += bit(1);
                order.add(1);
            }
            while (remaining > 0) {
                remaining--;
                int[] demand = request.physicalDemand(counts);
                boolean enough = true;
                for (int key = A; key <= C; key++)
                    enough &= inventory[key] >= assembly.inputs[key] * request.goal;
                if (enough && request.supportsPrimary(counts, demand) && request.connected(counts)) {
                    for (int key = 0; key < KEYS; key++) demand[key] = Math.min(demand[key], request.stock[key]);
                    if (allOrders(counts, demand, code, new HashSet<>()) == Replay.SAFE) {
                        var complete = new ArrayList<>(order);
                        for (int i = 0; i < request.goal; i++) complete.add(0);
                        return "witness=" + Arrays.toString(counts) + " witnessDraw=" + format(demand)
                                + " order=" + complete;
                    }
                }
                int id = 2 + position;
                var transfer = request.recipes.get(id);
                if (!transfer.enabled(inventory)) return null;
                transfer.apply(inventory, 1);
                counts[id]++;
                code += bit(id);
                order.add(id);
                position = (position + 1) % 3;
            }
            remaining = -1;
            return null;
        }

        // For a fixed withdrawal and count vector, equal remainders imply equal inventory.
        // A state is safe only after every enabled successor has been discharged.
        Replay allOrders(int[] counts, int[] inventory, long code, Set<Long> safe) {
            if (code == 0) return inventory[X] >= request.goal ? Replay.SAFE : Replay.STALLED;
            if (safe.contains(code)) return Replay.SAFE;
            if (remaining-- <= 0) return Replay.LIMIT;
            boolean enabled = false;
            for (int i = 0; i < counts.length; i++) {
                var recipe = request.recipes.get(i);
                if (counts[i] == 0 || !recipe.enabled(inventory)) continue;
                enabled = true;
                counts[i]--;
                recipe.apply(inventory, 1);
                Replay branch = allOrders(counts, inventory, code - bit(i), safe);
                recipe.apply(inventory, -1);
                counts[i]++;
                if (branch != Replay.SAFE) return branch;
            }
            if (!enabled) return Replay.STALLED;
            safe.add(code);
            return Replay.SAFE;
        }

        // A sequential prefix finds a candidate only. Prove its primary support and every
        // enabled order from actual inventory before it can contradict a planner result.
        String witness(int[] counts, int[] inventory, long code) {
            if (!visited.add(code) || remaining-- <= 0) return null;
            if (inventory[X] >= request.goal) {
                int[] used = request.physicalDemand(counts);
                if (request.supportsPrimary(counts, used) && request.connected(counts)) {
                    for (int k = 0; k < KEYS; k++) used[k] = Math.min(used[k], request.stock[k]);
                    if (allOrders(counts, used, code, new HashSet<>()) == Replay.SAFE)
                        return "witness=" + Arrays.toString(counts) + " witnessDraw=" + format(used) + " order=" + order;
                }
                // An early side output may cover X before its primary has any consumer.
                // Subsequent firings can justify that primary, so this prefix stays open.
            }
            if (order.size() == MAX_DEPTH) {
                depthLimit = true;
                return null;
            }
            for (int i = 0; i < counts.length && remaining >= 0; i++) {
                var recipe = request.recipes.get(i);
                if (!recipe.enabled(inventory)) continue;
                counts[i]++;
                recipe.apply(inventory, 1);
                order.add(i);
                String result = witness(counts, inventory, code + bit(i));
                order.removeLast();
                recipe.apply(inventory, -1);
                counts[i]--;
                if (result != null) return result;
            }
            return null;
        }

        Finding audit(CraftPlannerV3.Result<Integer> result, Map<CraftPattern<Integer>, Integer> ids) {
            var plan = result.planning().plan();
            if (plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
                return new Finding(Verdict.INVALID_PLAN, "inconsistent feasible status");
            int[] counts = new int[request.recipes.size()];
            if (!plan.feasible()) {
                String proof = radiance ? radianceWitness() : witness(counts, request.stock.clone(), 0);
                boolean negative = result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE;
                if (proof != null) return new Finding(negative ? Verdict.FALSE_PROOF : Verdict.MISS, proof);
                if (remaining < 0 || depthLimit) return new Finding(Verdict.SEARCH_LIMIT);
                return new Finding(negative ? Verdict.PROOF_UNCHALLENGED : Verdict.UNKNOWN);
            }
            if (!plan.supported() || !plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty())
                return new Finding(Verdict.INVALID_PLAN, "invalid ordinary plan");
            int[] draw = new int[KEYS];
            for (var entry : plan.usedStock().entrySet()) {
                int k = entry.getKey();
                long n = entry.getValue();
                if (k < 0 || k >= KEYS || n <= 0 || n > request.stock[k])
                    return new Finding(Verdict.INVALID_PLAN, "invalid withdrawal " + entry);
                draw[k] = (int) n;
            }
            int total = 0;
            long code = 0;
            for (var entry : plan.firings().entrySet()) {
                Integer id = ids.get(entry.getKey());
                long n = entry.getValue();
                if (id == null || n <= 0) return new Finding(Verdict.INVALID_PLAN, "invalid pattern or count");
                if (n >= (1 << BITS) || n > MAX_REPLAY - total) return new Finding(Verdict.REPLAY_LIMIT);
                counts[id] = (int) n;
                total += counts[id];
                code += bit(id) * n;
            }
            var replay = allOrders(counts, draw, code, new HashSet<>());
            if (replay == Replay.LIMIT) return new Finding(Verdict.REPLAY_LIMIT);
            if (replay == Replay.STALLED) return new Finding(Verdict.STALLED);
            if (!request.connected(counts))
                return new Finding(Verdict.BAD_PRIMARY, "primary disconnected from X");
            int[] physical = request.physicalDemand(counts);
            int[] gross = new int[KEYS];
            for (var entry : plan.grossDemand().entrySet()) {
                int k = entry.getKey();
                long n = entry.getValue();
                if (k < 0 || k >= KEYS || n < 0 || n > Integer.MAX_VALUE)
                    return new Finding(Verdict.BAD_GROSS, "invalid gross entry " + entry);
                gross[k] = (int) n;
            }
            // U/V/W are exclusively feedback-state keys. Reservations can change byte
            // accounting independently of the physical inventory consumed on each firing.
            boolean tokenDifference = !Arrays.equals(physical, gross)
                    && Arrays.equals(physical, 0, U, gross, 0, U);
            if (!request.supportsPrimary(counts, physical)) {
                return new Finding(tokenDifference && request.supportsPrimary(counts, gross)
                        ? Verdict.TOKEN_PRIMARY : Verdict.BAD_PRIMARY, "physical=" + format(physical));
            }
            if (!Arrays.equals(physical, gross))
                return new Finding(tokenDifference ? Verdict.TOKEN_ACCOUNTING : Verdict.BAD_GROSS,
                        "physical=" + format(physical));
            return new Finding(Verdict.OK);
        }
    }

    private static int positive(Random random, int bound) { return 1 + random.nextInt(bound); }

    private static Request identity(int index) {
        var assembly = new Recipe(X, 1, amounts(A, 1, C, 1), amounts());
        var supplier = new Recipe(A, 2, amounts(R, 1), amounts(C, 1));
        var recipes = index < 2 ? List.of(assembly, supplier) : List.of(assembly, supplier, supplier);
        return new Request(2, amounts(R, 2), recipes, index == 1 ? 1 << 1 : 0, index == 2);
    }

    // Keep each suite's draw order stable, including registration choices for repeated suites.
    private static Request generate(Suite suite, Random random, int index) {
        if (suite == Suite.IDENTITY) return identity(index);
        if (suite == Suite.RADIANCE) return radiance(random);
        boolean repeat = Suite.REPEATED.contains(suite);
        Suite shape = repeat ? Suite.valueOf(suite.name().substring("REPEAT_".length())) : suite;
        int goal = positive(random, 4);
        int[] stock = amounts(R, random.nextInt(5), S, random.nextInt(4), A, random.nextInt(2), B, random.nextInt(2));
        var recipes = new ArrayList<Recipe>();
        switch (shape) {
            case DAG, JOINT, NESTED -> assembly(shape, recipes, random);
            case LOOP, RETURN, UNSEEDED, SPLIT -> loop(shape, recipes, stock, random);
            case DRAIN, SEEDMIX, ZEROSEED, PAY -> tokens(shape, recipes, stock, random);
            case TARGETSIDE, SELFSIDE, CO2, CHAIN -> coProducts(shape, recipes, stock, random);
            default -> throw new AssertionError(shape);
        }
        int mask = 0;
        if (repeat) {
            for (int i = 0; i < recipes.size(); i++) if (random.nextInt(3) != 0) mask |= 1 << i;
        }
        return new Request(goal, stock, recipes, mask, false);
    }

    private static Request radiance(Random random) {
        int goal = positive(random, 3);
        int[] stock = amounts(S, random.nextInt(25));
        int seed = random.nextInt(4);
        stock[seed == 3 ? R : U + seed] = 1;
        int primaries = random.nextInt(8);
        var recipes = new ArrayList<Recipe>();
        recipes.add(new Recipe(X, 1,
                amounts(A, positive(random, 3), B, positive(random, 3), C, positive(random, 3)), amounts()));
        recipes.add(new Recipe(U, 1, amounts(R, 1), amounts()));
        for (int step = 0; step < 3; step++) {
            int next = U + (step + 1) % 3;
            int product = A + step;
            int units = positive(random, 3);
            boolean statePrimary = (primaries & 1 << step) != 0;
            recipes.add(new Recipe(statePrimary ? next : product, statePrimary ? 1 : units,
                    amounts(U + step, 1, S, positive(random, 2)),
                    amounts(statePrimary ? product : next, statePrimary ? units : 1)));
        }
        return new Request(goal, stock, recipes, 0, false);
    }

    private static void assembly(Suite suite, List<Recipe> recipes, Random r) {
        recipes.add(new Recipe(X, positive(r, 2), amounts(A, positive(r, 2), B, positive(r, 2), C, r.nextInt(2)), amounts()));
        if (r.nextBoolean()) recipes.add(new Recipe(X, positive(r, 3), amounts(A, positive(r, 2), C, positive(r, 2)), amounts()));
        for (int out = A; out <= C; out++) {
            int choices = positive(r, 2);
            for (int j = 0; j < choices; j++) {
                int[] in = amounts(r.nextBoolean() ? R : S, positive(r, 2));
                if (out == A && suite != Suite.JOINT) in[r.nextBoolean() ? B : C] += positive(r, 2);
                if (out == B && suite == Suite.NESTED && r.nextBoolean()) in[C] += positive(r, 2);
                if (r.nextInt(4) == 0) in[r.nextBoolean() ? R : S]++;
                int[] side = amounts();
                if ((suite == Suite.JOINT || suite == Suite.NESTED && out == C) && r.nextInt(3) > 0) {
                    int other = out == C ? B : C;
                    if (out == B && r.nextBoolean()) other = A;
                    side[other] = positive(r, 2);
                }
                recipes.add(new Recipe(out, positive(r, 3), in, side));
            }
        }
    }

    private static void loop(Suite suite, List<Recipe> recipes, int[] stock, Random r) {
        if (suite != Suite.UNSEEDED) stock[U] = positive(r, 2);
        if (suite == Suite.SPLIT) stock[V] = r.nextInt(2);
        recipes.add(new Recipe(X, positive(r, 2), amounts(A, positive(r, 2), B, r.nextInt(3)), amounts()));
        boolean viaW = r.nextBoolean();
        recipes.add(new Recipe(A, positive(r, 2), amounts(U, 1, R, positive(r, 2)),
                amounts(suite == Suite.RETURN ? U : V, 1)));
        if (suite != Suite.RETURN) {
            recipes.add(new Recipe(U, 1, amounts(viaW ? W : V, 1), amounts()));
            if (viaW) recipes.add(new Recipe(W, 1, amounts(V, 1), amounts()));
        }
        if (suite == Suite.SPLIT)
            recipes.add(new Recipe(B, positive(r, 2), amounts(V, 1, S, positive(r, 2)), amounts(U, 1)));
        else recipes.add(new Recipe(B, positive(r, 2), amounts(S, positive(r, 2)), amounts()));
        if (r.nextBoolean()) recipes.add(new Recipe(A, positive(r, 2), amounts(S, positive(r, 2)), amounts()));
        if (r.nextBoolean()) recipes.add(new Recipe(B, positive(r, 2), amounts(R, positive(r, 2)), amounts()));
    }

    private static void tokens(Suite suite, List<Recipe> recipes, int[] stock, Random r) {
        if (suite != Suite.ZEROSEED) {
            stock[U] = r.nextInt(3);
            stock[V] = r.nextInt(3);
            stock[W] = r.nextInt(2);
        }
        int[] target = amounts(A, positive(r, 2), B, r.nextInt(3));
        if (suite == Suite.DRAIN) target[U + r.nextInt(3)]++;
        recipes.add(new Recipe(X, positive(r, 2), target, amounts()));
        if (r.nextBoolean()) recipes.add(new Recipe(X, positive(r, 2), amounts(A, 1, B, 1), amounts()));
        int producers = positive(r, 3) + 1;
        for (int i = 0; i < producers; i++) {
            int from = U + r.nextInt(3), to = U + r.nextInt(3);
            int[] in = amounts(from, 1, r.nextBoolean() ? R : S, positive(r, 2));
            recipes.add(new Recipe(i % 2 == 0 ? A : B, positive(r, 2), in, amounts(to, 1)));
        }
        recipes.add(new Recipe(U, 1, amounts(V, 1), amounts()));
        if (r.nextBoolean()) recipes.add(new Recipe(V, 1, amounts(W, 1), amounts()));
        if (suite == Suite.PAY) recipes.add(new Recipe(U, 1, amounts(S, 1), amounts()));
    }

    private static void coProducts(Suite suite, List<Recipe> recipes, int[] stock, Random r) {
        if (suite == Suite.CHAIN) stock[C] = r.nextInt(2);
        int assemblies = positive(r, 2);
        for (int i = 0; i < assemblies; i++) {
            int[] inputs = amounts(A, positive(r, 2), B, r.nextInt(3), C, r.nextInt(2));
            int[] sides = suite == Suite.SELFSIDE && r.nextBoolean() ? amounts(X, positive(r, 2)) : amounts();
            recipes.add(new Recipe(X, positive(r, 2), inputs, sides));
        }
        for (int out = A; out <= C; out++) {
            int choices = positive(r, 2);
            for (int i = 0; i < choices; i++) {
                int[] in = amounts(r.nextBoolean() ? R : S, positive(r, 2));
                if (suite == Suite.CHAIN && out < C && r.nextBoolean()) in[out + 1]++;
                int[] side = amounts();
                if (suite == Suite.TARGETSIDE && r.nextBoolean()) side[X] = positive(r, 2);
                if (suite == Suite.SELFSIDE && r.nextBoolean()) side[out] = positive(r, 2);
                if (suite == Suite.CO2) {
                    side[out % 3 + 1] = positive(r, 2);
                    if (r.nextBoolean()) side[(out + 1) % 3 + 1] = positive(r, 2);
                }
                if (suite == Suite.CHAIN && out > A && r.nextBoolean()) side[out - 1] = positive(r, 2);
                recipes.add(new Recipe(out, positive(r, 3), in, side));
            }
        }
    }

    private static Set<Suite> suites(String[] args) {
        if (args.length == 0) return EnumSet.allOf(Suite.class);
        var selected = EnumSet.noneOf(Suite.class);
        for (String name : args) {
            String upper = name.toUpperCase(Locale.ROOT);
            switch (upper) {
                case "BASIC" -> selected.addAll(Suite.BASIC);
                case "EXTENDED" -> selected.addAll(Suite.EXTENDED);
                case "REPEATED" -> selected.addAll(Suite.REPEATED);
                default -> selected.add(Suite.valueOf(upper));
            }
        }
        return selected;
    }

    private static void printCase(Suite suite, int index, Request request, Finding finding,
            CraftPlannerV3.Result<Integer> result, Map<CraftPattern<Integer>, Integer> ids) {
        var plan = result.planning().plan();
        long[] counts = new long[request.recipes.size()];
        plan.firings().forEach((pattern, n) -> {
            Integer id = ids.get(pattern);
            if (id != null) counts[id] = n;
        });
        System.out.printf("case suite=%s seed=%d index=%d verdict=%s status=%s path=%s goal=%d stock=%s "
                        + "recipes=%s repeatedMask=%d sharedSource=%s counts=%s draw=%s gross=%s missing=%s%s%n",
                suite, suite.seed(), index, finding.verdict, result.status(), result.path(), request.goal,
                format(request.stock), request.recipes, request.repeated, request.sharedSource, Arrays.toString(counts),
                format(plan.usedStock()), format(plan.grossDemand()), format(plan.missing()),
                finding.detail.isEmpty() ? "" : " " + finding.detail);
    }

    public static void main(String[] args) {
        var selected = suites(args);
        boolean failOnMiss = Boolean.getBoolean("oracle.failOnMiss");
        int limit = Integer.parseInt(System.getProperty("oracle.limit", "64"));
        int examples = Integer.parseInt(System.getProperty("oracle.examples", "1"));
        int only = Integer.parseInt(System.getProperty("oracle.case", "-1"));
        if (limit <= 0 || examples < 0 || MAX_STATES <= 0 || only < -1 || only == Integer.MAX_VALUE)
            throw new IllegalArgumentException("invalid oracle limits");
        if (only >= 0 && (selected.size() != 1 || selected.contains(Suite.IDENTITY) && only >= 4))
            throw new IllegalArgumentException("oracle.case needs one suite and a valid zero-based index");

        var total = new EnumMap<Verdict, Integer>(Verdict.class);
        for (var suite : selected) {
            var random = new Random(suite.seed());
            var stats = new EnumMap<Verdict, Integer>(Verdict.class);
            int end = only >= 0 ? only + 1 : suite == Suite.IDENTITY ? 4 : limit;
            for (int index = 0; index < end; index++) {
                var request = generate(suite, random, index);
                if (only >= 0 && index != only) continue;
                var ids = new IdentityHashMap<CraftPattern<Integer>, Integer>();
                var result = CraftPlannerV3.solve(request.graph(ids), X, request.goal);
                var finding = new Oracle(request, suite == Suite.RADIANCE).audit(result, ids);
                int seen = stats.merge(finding.verdict, 1, Integer::sum);
                total.merge(finding.verdict, 1, Integer::sum);
                boolean noteworthy = switch (finding.verdict) {
                    case OK, UNKNOWN, PROOF_UNCHALLENGED -> false;
                    default -> true;
                };
                if (only >= 0 || seen <= examples && noteworthy)
                    printCase(suite, index, request, finding, result, ids);
            }
            System.out.printf("suite=%s seed=%d n=%d %s%n", suite, suite.seed(), only >= 0 ? 1 : end, stats);
        }
        System.out.printf("total n=%d %s%n", total.values().stream().mapToInt(Integer::intValue).sum(), total);
        if (total.keySet().stream().anyMatch(Verdict::error))
            throw new AssertionError("execution oracle found a counterexample");
        if (failOnMiss && total.containsKey(Verdict.MISS))
            throw new AssertionError("V3 missed an independently verified plan");
    }
}
