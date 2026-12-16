package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.function.Consumer;

/** Fixed-seed ordinary and CRAFT_LESS probes on the same concrete DAGs. See quantity-oracle.md. */
public final class QuantityOracle {
    private static final int BUDGET = CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET;
    private final int family, sample, requested;
    private final long[] stock;
    private final List<CraftPattern<Integer>> recipes = new ArrayList<>();
    private final Map<CraftPattern<Integer>, Integer> ids = new IdentityHashMap<>();
    private final CraftGraph<Integer> graph;

    private QuantityOracle(int family, int sample) {
        this.family = family;
        this.sample = sample;
        var random = new Random(0x3ad1191L + family * 100_007L + sample * 997L);
        requested = family == 7 ? 65_536 : 1 << random.nextInt(7, 13);
        int scale = requested / 15;
        stock = switch (family) {
            case 4, 7 -> chain(random, scale);
            case 5 -> joint(random, scale);
            case 6 -> tags(random, scale);
            default -> throw new IllegalArgumentException("family " + family);
        };
        var builder = CraftGraph.<Integer>builder();
        for (int k = 0; k < stock.length; k++) builder.stock(k, stock[k]);
        for (int i = 0; i < recipes.size(); i++) {
            var route = recipes.get(i);
            builder.pattern(route);
            if (ids.put(route, i) != null) throw new AssertionError("duplicate registration");
        }
        graph = builder.build();
    }

    private long[] chain(Random random, int scale) {
        int levels = random.nextInt(4, 9), sources = random.nextInt(4, 9);
        var inventory = new long[levels + sources];
        for (int k = 0; k < levels; k++) {
            if (k > 0) inventory[k] = scale * random.nextInt(3);
            int alternatives = random.nextInt(2, 6);
            for (int j = 0; j < alternatives; j++) {
                var next = of(k + 1, random.nextInt(1, 4));
                var raw = of(levels + random.nextInt(sources), random.nextInt(1, 4));
                recipes.add(new CraftPattern<>(k, random.nextInt(1, 5), List.of(next, raw), recipes.size()));
            }
        }
        for (int k = levels; k < inventory.length; k++) inventory[k] = scale * random.nextInt(1, 18);
        return inventory;
    }

    private long[] joint(Random random, int scale) {
        int alternatives = random.nextInt(4, 12), sources = random.nextInt(4, 9);
        var inventory = new long[4 + sources];
        recipes.add(new CraftPattern<>(0, 1, List.of(of(1, random.nextInt(1, 3)),
                of(2, random.nextInt(1, 3)), of(3, 1)), 0));
        for (int j = 0; j < alternatives; j++) {
            int batch = random.nextInt(1, 7), side = random.nextInt(1, 5);
            var raw = of(4 + random.nextInt(sources), random.nextInt(1, 5));
            recipes.add(new CraftPattern<>(1, batch, List.of(raw), List.of(CraftOutput.of(2, side)), recipes.size()));
            int other = random.nextInt(1, 4);
            recipes.add(new CraftPattern<>(3, other, List.of(of(4 + random.nextInt(sources),
                    random.nextInt(1, 4))), recipes.size()));
            if (random.nextInt(4) == 0) recipes.add(new CraftPattern<>(2, 1, List.of(
                    of(4 + random.nextInt(sources), random.nextInt(1, 5))), recipes.size()));
        }
        inventory[2] = scale * random.nextInt(6);
        for (int k = 4; k < inventory.length; k++) inventory[k] = scale * random.nextInt(1, 15);
        return inventory;
    }

    private long[] tags(Random random, int scale) {
        int members = random.nextInt(10, 28), groups = random.nextInt(4, 9), firstRaw = groups + 1;
        var inventory = new long[firstRaw + members];
        var inputs = new ArrayList<CraftInput<Integer>>();
        for (int tag = 1; tag <= groups; tag++) {
            int first = random.nextInt(members / 2), length = random.nextInt(2, members - first + 1);
            int units = random.nextInt(1, 4), bundle = random.nextInt(1, 3);
            inputs.add(of(tag, units));
            for (int m = first; m < first + length; m++)
                recipes.add(CraftPattern.tagConversion(firstRaw + m, bundle, tag, recipes.size() + 1));
        }
        inputs.add(of(firstRaw + random.nextInt(members), 1));
        recipes.addFirst(new CraftPattern<>(0, 1, inputs, 0));
        for (int k = firstRaw; k < inventory.length; k++) inventory[k] = scale * random.nextInt(1, 18);
        return inventory;
    }

    private String encode() {
        var text = new StringBuilder("G ").append(family).append(' ').append(sample).append(' ').append(requested).append(' ');
        for (long n : stock) text.append(n).append(',');
        text.append(';');
        for (var p : recipes) {
            text.append(p.output()).append('*').append(p.outputAmount()).append('=').append(p.executionCost()).append(':');
            for (var slot : p.inputs()) text.append(slot.key()).append('*').append(slot.amount()).append(',');
            text.append('/');
            for (var side : p.byproducts()) text.append(side.key()).append('*').append(side.amount()).append(',');
            text.append(';');
        }
        return text.toString();
    }

    private final TreeSet<Integer> claims = new TreeSet<>();
    private int ceiling;
    private String digest;

    private AssertionError invalid(String message) {
        return new AssertionError("family=" + family + " sample=" + sample + " " + message);
    }

    private void validateReference(String[] fields, MessageDigest sha) {
        digest = HexFormat.of().formatHex(sha.digest(encode().getBytes(StandardCharsets.UTF_8)));
        if (!digest.equals(fields[3])) throw invalid("stale reference");
        if (fields[2].equals("?")) {
            ceiling = -1;
            if (!fields[4].equals("-")) throw invalid("unexpected counts for unknown reference");
            return;
        }
        ceiling = Integer.parseInt(fields[2]);
        if (ceiling < 0 || ceiling > requested) throw invalid("out-of-range reference " + ceiling);
        long[] vector = Arrays.stream(fields[4].split(",")).mapToLong(Long::parseLong).toArray();
        replay(ceiling, vector, stock.clone(), null);
    }

    private void validatePlan(int amount, CraftPlan<Integer> plan) {
        if (!plan.supported() || !plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty())
            throw invalid("unsupported witness at " + amount);
        var vector = new long[recipes.size()];
        for (var entry : plan.firings().entrySet()) {
            var id = ids.get(entry.getKey());
            if (id == null || entry.getValue() <= 0) throw invalid("invalid recipe at " + amount);
            vector[id] = entry.getValue();
        }
        var balance = new long[stock.length];
        for (var entry : plan.usedStock().entrySet()) {
            int key = entry.getKey();
            long used = entry.getValue();
            if (key < 0 || key >= stock.length || used <= 0 || used > stock[key])
                throw invalid("invalid withdrawal " + entry + " at " + amount);
            balance[key] = used;
        }
        replay(amount, vector, balance, plan);
    }

    // All inputs have higher key ids than the outputs they supply. Execute paid recipes
    // and zero-cost physical tag bindings with the same original stock and integer counts.
    private long[] replay(int amount, long[] vector, long[] balance, CraftPlan<Integer> plan) {
        if (vector.length != recipes.size()) throw invalid("wrong vector length");
        var gross = new long[stock.length];
        var primary = new long[stock.length];
        gross[0] = amount;
        long cost = 0;
        for (int k = stock.length - 1; k >= 0; k--) {
            for (var route : graph.patternsFor(k)) {
                long count = vector[ids.get(route)];
                if (count < 0) throw invalid("negative count");
                if (count == 0) continue;
                cost = Math.addExact(cost, Math.multiplyExact(count, route.executionCost()));
                primary[k] = Math.addExact(primary[k], Math.addExact(1, Math.multiplyExact(count - 1, route.outputAmount())));
                for (var input : route.inputs()) {
                    int key = input.key();
                    long used = Math.multiplyExact(count, input.amount());
                    gross[key] = Math.addExact(gross[key], used);
                    if (used > balance[key]) throw invalid("overdraw item " + key + " at " + amount);
                    balance[key] -= used;
                }
                balance[k] = Math.addExact(balance[k], Math.multiplyExact(count, route.outputAmount()));
                for (var side : route.byproducts()) {
                    int key = side.key();
                    balance[key] = Math.addExact(balance[key], Math.multiplyExact(count, side.amount()));
                }
            }
        }
        if (balance[0] < amount) throw invalid("insufficient output for " + amount);
        for (int key = 0; key < stock.length; key++) {
            if (primary[key] > gross[key]) throw invalid("unjustified batch of " + key + " at " + amount);
            if (plan != null && gross[key] != plan.grossDemand().getOrDefault(key, 0L))
                throw invalid("gross demand mismatch for " + key + " at " + amount);
        }
        if (plan != null && !BigInteger.valueOf(cost).equals(plan.executionCount()))
            throw invalid("execution cost mismatch at " + amount);
        return gross;
    }

    // The adapter sees the same first-class recipes and reference, with no planner state.
    int family() { return family; }
    int sample() { return sample; }
    int requested() { return requested; }
    int ceiling() { return ceiling; }
    String digest() { return digest; }
    long[] stock() { return stock.clone(); }
    List<CraftPattern<Integer>> recipes() { return List.copyOf(recipes); }

    long[] replay(int amount, long[] vector, long[] used) {
        return replay(amount, vector, used.clone(), null);
    }

    private final class Trial {
        private final CraftPlannerV3.Session<Integer> session = new CraftPlannerV3.Session<>();
        private final StringJoiner trace = new StringJoiner(",");
        private int probes, successes, work;
        private int walked, remembered;

        private boolean probe(int amount) {
            if (amount <= 0 || amount > requested) throw invalid("out-of-range probe " + amount);
            var result = CraftPlannerV3.solve(graph, 0, amount, session);
            probes++;
            int charged = result.searchWork();
            work = Math.addExact(work, charged);
            if (charged < 0 || charged != result.planning().diagnostics().consumedSearchBudget() || work > BUDGET)
                throw invalid("incorrect work accounting " + work + " at " + amount);
            var plan = result.planning().plan();
            if (plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
                throw invalid("inconsistent status at " + amount);
            if (plan.feasible()) {
                if (ceiling >= 0 && amount > ceiling) throw invalid("exceeds " + ceiling + " at " + amount);
                validatePlan(amount, plan);
                successes++;
            } else if (result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE) {
                if (amount == ceiling) throw invalid("rejected witnessed amount " + amount);
                claims.add(amount);
            }
            String status = plan.feasible() ? "+" : result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE ? "-" : "?";
            trace.add(amount + status + result.path() + ":" + charged);
            return plan.feasible();
        }

        private int walk(boolean partial) {
            if (partial) session.preparePartial(requested);
            if (probe(requested)) {
                walked = requested;
                return requested;
            }
            // The adapter may skip all smaller probes only for a witnessed global maximum.
            // Keep doing the independent control walk here, even if the shortcut is available.
            long maximum = session.maximumBelow(requested);
            if (maximum > 0 && ceiling >= 0 && maximum != ceiling)
                throw invalid("incorrect early maximum " + maximum + " instead of " + ceiling);
            for (int bit = Integer.highestOneBit(requested); bit > 0; bit /= 2) {
                int amount = walked + bit;
                if (amount < requested && probe(amount)) walked = amount;
            }
            if (!partial) return walked;
            remembered = Math.toIntExact(session.certifiedAmountBelow(requested));
            if (remembered < 0 || remembered >= requested) throw invalid("out-of-range witness " + remembered);
            if (remembered <= walked) return walked;
            int before = work;
            if (!probe(remembered) || work != before) throw invalid("lost cached witness " + remembered);
            return remembered;
        }
    }

    private static final String HEADER = String.join("\t", "family", "sample", "request", "ceiling", "control",
            "walk", "remembered", "selected", "freshCeiling", "freshSelected", "budget", "controlWork", "partialWork",
            "controlProbes", "partialProbes", "controlPass", "partialPass", "freshProbes", "freshPass", "claims",
            "controlTrace", "partialTrace", "freshCeilingTrace", "freshSelectedTrace", "digest");

    private void report() {
        var control = new Trial();
        int ordinary = control.walk(false);
        var partial = new Trial();
        int selected = partial.walk(true);
        var exact = new Trial();
        var same = new Trial();
        String freshCeiling = ceiling > 0 ? exact.probe(ceiling) ? "yes" : "no" : "-";
        String freshSelected = selected > 0 ? same.probe(selected) ? "yes" : "no" : "-";
        var proofs = new StringJoiner(",");
        for (var n : claims) proofs.add(n.toString());
        var row = new StringJoiner("\t");
        for (Object field : List.of(family, sample, requested, ceiling < 0 ? "?" : ceiling, ordinary, partial.walked,
                partial.remembered, selected, freshCeiling, freshSelected, BUDGET, control.work, partial.work,
                control.probes, partial.probes, control.successes, partial.successes, exact.probes + same.probes,
                exact.successes + same.successes, proofs, control.trace, partial.trace, exact.trace, same.trace, digest))
            row.add(field.toString());
        System.out.println(row);
    }

    static void forEachReference(Path path, Consumer<QuantityOracle> check)
            throws IOException, NoSuchAlgorithmException {
        var sha = MessageDigest.getInstance("SHA-256");
        var filter = java.util.regex.Pattern.compile(System.getProperty("quantity.filter", ".*"));
        boolean any = false;
        try (var rows = Files.newBufferedReader(path)) {
            String row;
            while ((row = rows.readLine()) != null) {
                var fields = row.split("\t", -1);
                if (fields.length != 5) throw new IllegalArgumentException("invalid reference row");
                if (!filter.matcher(fields[0] + "," + fields[1]).matches()) continue;
                var test = new QuantityOracle(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]));
                test.validateReference(fields, sha);
                check.accept(test);
                any = true;
            }
        }
        if (!any) throw new IllegalArgumentException("no matching orders");
    }

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        if (args.length == 3 && args[0].equals("emit")) {
            int start = Integer.parseInt(args[1]), count = Integer.parseInt(args[2]);
            int end = Math.addExact(start, count);
            if (start < 0 || count <= 0) throw new IllegalArgumentException("expected nonnegative start and positive count");
            for (int f = 4; f <= 7; f++) for (int i = start; i < end; i++)
                System.out.println(new QuantityOracle(f, i).encode());
        } else if (args.length == 2 && args[0].equals("check")) {
            System.out.println(HEADER);
            forEachReference(Path.of(args[1]), QuantityOracle::report);
        } else throw new IllegalArgumentException("emit START COUNT | check bounds.tsv");
    }
}
