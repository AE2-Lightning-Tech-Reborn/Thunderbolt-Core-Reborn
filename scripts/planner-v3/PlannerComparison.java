package com.moakiee.thunderbolt.core.crafting.planner;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Standalone paired benchmark for ordinary material DAGs. See README.md for the workload definitions. */
public final class PlannerComparison {
    private static final ThreadMXBean MEMORY = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final long SEED = Long.getLong("bench.seed", 20261215L);

    enum Suite {
        MIXED(0, 5000), FIVE(5, 1000), MAXIMUM(5, 1000), IMPOSSIBLE(5, 1000),
        EIGHT(8, 500), TWELVE(12, 200), MILLION(5, 500), SPLIT(6, 500), CHAIN(128, 1000);

        final int size;
        final int samples;

        Suite(int size, int samples) {
            this.size = size;
            this.samples = samples;
        }
    }

    private record Request(CraftGraph<String> graph, long amount, boolean possible) {}
    private record Measurement(CraftPlan<String> plan, String path, String status, long nanos, long bytes) {}

    private static Request generate(Suite suite, Random random) {
        var builder = CraftGraph.<String>builder();
        if (suite == Suite.CHAIN) {
            long amount = 1 + random.nextInt(100_000);
            for (int i = 0; i < suite.size; i++) {
                builder.pattern(i == 0 ? "X" : "M" + i, 1, List.of(CraftInput.of("M" + (i + 1), 1)));
            }
            return new Request(builder.stock("M" + suite.size, amount).build(), amount, true);
        }

        // Keep Dag.java's random stream exactly. Fixed sizes skip both dimension draws.
        int mats = suite == Suite.MIXED ? 2 + random.nextInt(3) : suite.size;
        int routes = suite == Suite.MIXED ? 2 + random.nextInt(3) : suite.size;
        int times = 1 + random.nextInt(10);
        int[][] costs = new int[routes][mats];
        int[] outputs = new int[routes];
        int[] stock = new int[mats];
        int first = 0;
        int second = 0;
        for (int i = 0; i < routes; i++) {
            int count = 1 + random.nextInt(times);
            outputs[i] = 1 + random.nextInt(6);
            var inputs = new ArrayList<CraftInput<String>>();
            for (int k = 0; k < mats; k++) {
                int n = random.nextInt(6);
                if (n == 0 && (k < mats - 1 || !inputs.isEmpty())) continue;
                n = Math.max(1, n);
                inputs.add(CraftInput.of("M" + k, n));
                stock[k] += count * n;
                costs[i][k] = n;
            }
            boolean left = suite != Suite.SPLIT || i < routes / 2;
            if (left) first += count * outputs[i];
            else second += count * outputs[i];
            builder.pattern(suite == Suite.SPLIT ? (left ? "P" : "Q") : "X", outputs[i], inputs);
        }
        long factor = suite == Suite.MILLION ? 1_000_000L : 1L;
        for (int k = 0; k < mats; k++) {
            if (stock[k] > 0) builder.stock("M" + k, stock[k] * factor);
        }
        long amount = first * factor;
        if (suite == Suite.SPLIT) {
            builder.pattern("X", 1, List.of(CraftInput.of("P", first), CraftInput.of("Q", second)));
            amount = 1;
        } else if (suite == Suite.MAXIMUM || suite == Suite.IMPOSSIBLE) {
            amount = maximum(costs, outputs, 0, stock);
            if (suite == Suite.IMPOSSIBLE) amount++;
        }
        return new Request(builder.build(), amount, suite != Suite.IMPOSSIBLE);
    }

    // Exhaust all integral mixes. The last route is monotone, so only its largest count is needed.
    private static int maximum(int[][] costs, int[] outputs, int index, int[] stock) {
        var row = costs[index];
        int limit = Integer.MAX_VALUE;
        for (int i = 0; i < stock.length; i++) {
            if (row[i] != 0) limit = Math.min(limit, stock[i] / row[i]);
        }
        if (index == costs.length - 1) return limit * outputs[index];
        int best = 0;
        int[] next = new int[stock.length];
        for (int count = 0; count <= limit; count++) {
            for (int i = 0; i < stock.length; i++) next[i] = stock[i] - count * row[i];
            best = Math.max(best, count * outputs[index] + maximum(costs, outputs, index + 1, next));
        }
        return best;
    }

    private static Measurement measure(Request request, boolean v3) {
        long before = MEMORY.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        if (v3) {
            var result = CraftPlannerV3.solve(request.graph, "X", request.amount);
            long nanos = System.nanoTime() - start;
            long bytes = MEMORY.getCurrentThreadAllocatedBytes() - before;
            return new Measurement(result.planning().plan(), result.path().name(), result.status().name(), nanos, bytes);
        }
        var result = CraftPlannerV2.planDetailed(request.graph, "X", request.amount);
        long nanos = System.nanoTime() - start;
        long bytes = MEMORY.getCurrentThreadAllocatedBytes() - before;
        return new Measurement(result.plan(), "V2", result.plan().feasible() ? "FEASIBLE" : "NO_PLAN", nanos, bytes);
    }

    // The generated graphs are acyclic with no side outputs. Exact balances suffice for execution.
    // Check them independently of both planners, using only the original graph and submitted draws.
    private static void validate(Request request, Measurement sample, String id) {
        var plan = sample.plan;
        if (!plan.supported() || plan.feasible() != sample.status.equals("FEASIBLE")
                || (request.possible && sample.status.equals("PROVEN_INFEASIBLE"))) {
            throw new AssertionError(id + " invalid status " + sample);
        }
        if (!plan.feasible()) return;
        if (!request.possible || !plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty()) {
            throw new AssertionError(id + " false feasible " + sample);
        }
        var demand = new HashMap<>(Map.of("X", request.amount));
        var supplied = new HashMap<>(plan.usedStock());
        var minimumDemand = new HashMap<String, Long>();
        supplied.forEach((key, count) -> {
            if (count <= 0 || count > request.graph.stock(key)) throw new AssertionError(id + " bad draw " + key);
        });
        plan.firings().forEach((pattern, count) -> {
            var key = pattern.output();
            if (count <= 0 || !request.graph.patternsFor(key).contains(pattern)) {
                throw new AssertionError(id + " invalid firing " + pattern);
            }
            long output = pattern.outputAmount();
            supplied.merge(key, Math.multiplyExact(count, output), Math::addExact);
            minimumDemand.merge(key, Math.addExact(Math.multiplyExact(count - 1, output), 1), Math::addExact);
            for (var input : pattern.inputs()) {
                demand.merge(input.key(), Math.multiplyExact(count, input.amount()), Math::addExact);
            }
        });
        if (!demand.equals(plan.grossDemand())) throw new AssertionError(id + " gross demand " + sample);
        demand.forEach((key, count) -> {
            if (supplied.getOrDefault(key, 0L) < count) throw new AssertionError(id + " shortage " + key);
        });
        minimumDemand.forEach((key, count) -> {
            if (demand.getOrDefault(key, 0L) < count) throw new AssertionError(id + " extra firings " + key);
        });
        long cost = plan.firings().values().stream().reduce(0L, Math::addExact); // All fixture weights are one.
        if (cost != plan.executionCount().longValueExact()) throw new AssertionError(id + " wrong cost " + sample);
    }

    private static final class Stats {
        private final long[] nanos;
        private final long[] bytes;
        private final Map<String, Integer> paths = new TreeMap<>();
        private final Map<String, Integer> statuses = new TreeMap<>();
        private int exhausted;
        private int missed;
        private final List<Integer> examples = new ArrayList<>();

        Stats(int count) {
            nanos = new long[count];
            bytes = new long[count];
        }

        void add(int index, Request request, Measurement sample) {
            nanos[index] = sample.nanos;
            bytes[index] = sample.bytes;
            paths.merge(sample.path, 1, Integer::sum);
            statuses.merge(sample.status, 1, Integer::sum);
            if (sample.plan.budgetExhausted()) exhausted++;
            if (request.possible && !sample.plan.feasible()) {
                missed++;
                if (examples.size() < 10) examples.add(index);
            }
        }

        void print(String engine) {
            Arrays.sort(nanos);
            Arrays.sort(bytes);
            System.out.printf(Locale.ROOT,
                    "%s misses=%d examples=%s budget=%d statuses=%s paths=%s%n"
                    + "   us p50=%.3f p95=%.3f p99=%.3f max=%.3f | bytes p50=%d p95=%d p99=%d mean=%.0f%n",
                    engine, missed, examples, exhausted, statuses, paths,
                    percentile(nanos, 50) / 1e3, percentile(nanos, 95) / 1e3, percentile(nanos, 99) / 1e3,
                    nanos[nanos.length - 1] / 1e3, percentile(bytes, 50), percentile(bytes, 95), percentile(bytes, 99),
                    Arrays.stream(bytes).average().orElseThrow());
        }

        private static long percentile(long[] sorted, int p) {
            return sorted[(int) Math.ceil((double) sorted.length * p / 100) - 1];
        }
    }

    private static void run(Suite suite) {
        int count = Math.min(suite.samples, Integer.getInteger("bench.limit", Integer.MAX_VALUE));
        int warmup = Integer.getInteger("bench.warmup", Math.min(500, count));
        if (count <= 0 || warmup < 0) throw new IllegalArgumentException("Require limit > 0 and warmup >= 0");
        boolean reverse = Boolean.getBoolean("bench.reverse");
        System.out.printf("%n%s n=%d warmup=%d reverse=%s%n", suite, count, warmup, reverse);
        var requests = new Request[count];
        var random = new Random(SEED);
        for (int i = 0; i < count; i++) requests[i] = generate(suite, random);
        var v2 = new Stats(count);
        var v3 = new Stats(count);
        int gained = 0;
        int lost = 0;
        int fewer = 0;
        int more = 0;
        int equal = 0;
        int sameCostDifferentDraw = 0;
        for (int i = -warmup; i < count; i++) {
            var request = requests[Math.floorMod(i, count)];
            boolean firstIsV3 = ((i & 1) != 0) ^ reverse;
            var first = measure(request, firstIsV3);
            var second = measure(request, !firstIsV3);
            var old = firstIsV3 ? second : first;
            var next = firstIsV3 ? first : second;
            var id = suite + "/" + Math.floorMod(i, count);
            validate(request, old, id + "/V2");
            validate(request, next, id + "/V3");
            if (i < 0) continue;
            v2.add(i, request, old);
            v3.add(i, request, next);
            if (old.plan.feasible() && next.plan.feasible()) {
                int cmp = next.plan.executionCount().compareTo(old.plan.executionCount());
                if (cmp < 0) fewer++;
                else if (cmp > 0) more++;
                else {
                    equal++;
                    if (!old.plan.usedStock().equals(next.plan.usedStock())) sameCostDifferentDraw++;
                }
            } else if (old.plan.feasible()) lost++;
            else if (next.plan.feasible()) gained++;
        }
        v2.print("V2");
        v3.print("V3");
        System.out.printf("V3 gained=%d lost=%d | shared feasible execution cost lower=%d equal=%d higher=%d"
                + " | same cost but different stock=%d%n", gained, lost, fewer, equal, more, sameCostDifferentDraw);
    }

    public static void main(String[] args) {
        if (!MEMORY.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters unavailable");
        if (!MEMORY.isThreadAllocatedMemoryEnabled()) MEMORY.setThreadAllocatedMemoryEnabled(true);
        System.out.printf("%s %s seed=%d%n", System.getProperty("java.vm.name"), Runtime.version(), SEED);
        if (args.length == 0) {
            for (var suite : Suite.values()) run(suite);
        } else {
            for (String name : args) run(Suite.valueOf(name));
        }
    }
}
