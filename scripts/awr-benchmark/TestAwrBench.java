package com.moakiee.thunderbolt.core.crafting.planner;

import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/** Standalone small adapter regressions; run with the same classpath as AwrBench. */
public final class TestAwrBench {
    record Recipe(int output, long amount, int cost, long[][] byproducts, long[][] inputs) {}

    public static void main(String[] args) throws Exception {
        var joint = read(false,
                new Recipe(1, 3, 7, new long[][]{{2, 5}}, new long[][]{{0, 2}}),
                new Recipe(3, 1, 1, new long[0][], new long[][]{{1, 3}, {2, 5}}),
                new Recipe(4, 1, 0, new long[0][], new long[][]{{0, 1}}));
        check(joint.originals().size() == 3 && joint.recipes().size() == 4, "physical/projection counts");
        var a = joint.recipes().get(0);
        var b = joint.recipes().get(1);
        check(a.output() == 1 && b.output() == 2 && a.source() == b.source(), "shared source identity");
        check(a.inputs().equals(b.inputs()) && a.executionCost() == 7 && b.executionCost() == 7,
                "full inputs and cost on both anchors");
        check(a.byproducts().equals(List.of(CraftOutput.of(2, 5)))
                && b.byproducts().equals(List.of(CraftOutput.of(1, 3))), "complete alternate outputs");

        var bothAnchors = new CraftPlan<>(true, true, Map.of(a, 1L, b, 2L), Map.of(0, 6L),
                Map.<ReusableStockUsageKey<Integer>, Long>of(), Map.<Integer, Long>of(),
                Map.of(2, 15L), 1, false);
        var aggregated = AwrBench.physicalFirings(bothAnchors);
        check(aggregated.equals(Map.of(0, BigInteger.valueOf(3))), "sum both anchor counts");
        check(bothAnchors.executionCount().equals(BigInteger.valueOf(21)), "one weighted cost per physical execution");
        check(AwrBench.replay(joint, aggregated, Map.of(0, 6L), 2, 15).equals("pass"), "joint-output replay");
        check(AwrBench.replay(joint, aggregated, Map.of(0, 6L), 2, 16).equals("wrong_final_balance"),
                "no duplicate free byproducts");
        checkRow(joint, Map.of(0, 2L), 2, 5, 7, 1, 0); // Only the nonoriginal anchor is requested.
        checkRow(joint, Map.of(0, 2L), 3, 1, 8, 2, 0); // Both outputs fund one downstream recipe.
        checkRow(joint, Map.of(0, 1L), 4, 1, 0, 0, 1); // Explicit tag, no real execution.

        var firstOnly = read(false, false,
                new Recipe(1, 3, 7, new long[][]{{2, 5}}, new long[][]{{0, 2}}),
                new Recipe(3, 1, 1, new long[0][], new long[][]{{1, 3}, {2, 5}}),
                new Recipe(4, 1, 0, new long[0][], new long[][]{{0, 1}}));
        check(firstOnly.originals().size() == 3 && firstOnly.recipes().size() == 3,
                "first-only retains one registered primary per recipe");
        check(firstOnly.recipes().stream().noneMatch(p -> p.output() == 2),
                "first-only does not register secondary-output anchors");
        check(firstOnly.recipes().get(0).byproducts().equals(List.of(CraftOutput.of(2, 5))),
                "first-only retains incidental outputs");
        checkRow(firstOnly, Map.of(0, 2L), 3, 1, 8, 2, 0);
        checkRow(firstOnly, Map.of(0, 1L), 4, 1, 0, 0, 1);
        for (boolean useV3 : List.of(false, true)) {
            var builder = CraftGraph.<Integer>builder().stock(0, 2);
            firstOnly.recipes().forEach(builder::pattern);
            var row = AwrBench.run(firstOnly, builder.build(), Map.of(0, 2L),
                    new AwrBench.Query(2, "secondary-only", 5), "available", 10_000_000_000L, useV3);
            check(Boolean.FALSE.equals(row.get("feasible")),
                    "first-only cannot fire an undemanded primary for its side output: " + row);
        }

        var seed = read(false, new Recipe(1, 2, 4, new long[][]{{2, 1}}, new long[][]{{1, 1}}));
        check(AwrBench.replay(seed, Map.of(0, BigInteger.TWO), Map.of(1, 1L), 2, 2).equals("pass"),
                "returned/growing seed replay includes all outputs");
        check(AwrBench.replay(seed, Map.of(0, BigInteger.TWO), Map.of(), 2, 2).equals("stuck_inconclusive"),
                "a balance-positive cycle cannot start without its seed");
        var loop = read(false,
                new Recipe(1, 1, 1, new long[][]{{2, 1}}, new long[][]{{0, 1}, {3, 1}}),
                new Recipe(3, 1, 1, new long[0][], new long[][]{{2, 1}}));
        var many = BigInteger.valueOf(100_000_000L);
        var counts = Map.of(0, many, 1, many.subtract(BigInteger.ONE));
        check(AwrBench.replay(loop, counts, Map.of(0, many.longValue(), 3, 1L), 1, many.longValue()).equals("pass"),
                "long serial token return with one seed");
        check(AwrBench.replay(loop, counts, Map.of(0, many.longValue() - 1, 3, 1L), 1, many.longValue())
                .equals("stuck_inconclusive"), "repeated block cannot spend one extra feed");
        var loss = read(false, new Recipe(1, 1, 1, new long[][]{{0, 1}}, new long[][]{{0, 2}, {2, 1}}),
                new Recipe(2, 1, 1, new long[0][], new long[][]{{1, 1}}));
        check(AwrBench.replay(loss, counts, Map.of(0, many.longValue(), 2, 1L), 1, 1)
                .equals("stuck_inconclusive"), "nonnegative final balance cannot fund last two-unit prefix");
        // Before the terminal draw, the seed doubles modulo the order's
        // lot size. A fixed-length prefix need not align with that period.
        // The independent replay may defer the sink, but must pay its last lot.
        var competing = read(false,
                new Recipe(1, 1, 1, new long[0][], new long[][]{{0, 11}}),
                new Recipe(0, 2, 1, new long[0][], new long[][]{{0, 1}, {2, 1}}));
        var fuel = many.multiply(BigInteger.valueOf(11));
        var paid = Map.of(0, many, 1, fuel);
        check(AwrBench.replay(competing, paid, Map.of(0, 1L, 2, fuel.longValue()), 1, many.longValue())
                .equals("pass"), "defer a competing downstream withdrawal");
        check(AwrBench.replay(competing, paid, Map.of(0, 1L, 2, fuel.longValue() - 1), 1, many.longValue())
                .equals("stuck_inconclusive"), "deferral never fabricates missing upstream fuel");
        check(AwrBench.replay(competing, Map.of(0, many.add(BigInteger.ONE), 1, fuel),
                Map.of(0, 1L, 2, fuel.longValue()), 1, many.longValue() + 1)
                .equals("stuck_inconclusive"), "a deferred withdrawal is still mandatory");
        var freeInput = read(false, new Recipe(1, 2, 3, new long[][]{{2, 1}}, new long[0][]));
        check(AwrBench.replay(freeInput, Map.of(0, BigInteger.ONE), Map.of(), 2, 1).equals("pass"),
                "zero-input multi-output recipe");
        var legacy = read(true, new Recipe(1, 1, 1, new long[0][], new long[][]{{0, 1}}),
                new Recipe(4, 1, 0, new long[0][], new long[][]{{0, 1}}));
        checkRow(legacy, Map.of(0, 1L), 1, 1, 1, 1, 0);
        check(legacy.recipes().get(0).executionCost() == 1 && legacy.recipes().get(1).executionCost() == 0,
                "legacy binary retains real versus tag cost");
        reject(new Recipe(1, 1, 0, new long[0][], new long[][]{{0, 1}}));
        reject(new Recipe(1, 1, 1, new long[][]{{1, 2}}, new long[][]{{0, 1}}));
        reject(new Recipe(4, 1, 0, new long[][]{{2, 1}}, new long[][]{{0, 1}}));
        checkSelection();
        checkWorkers(joint);
        checkBigBench();
        System.out.println("PASS AWR adapter: legacy, weighted multi-output anchors, summed physical firings, tags, replay, big-bench, malformed input");
    }

    static void checkWorkers(AwrBench.InputGraph input) throws Exception {
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        var recipes = builder.build();
        var stock = Map.of(0, 2L);
        var stocked = AwrBench.stockView(input, recipes, stock);
        var empty = AwrBench.stockView(input, recipes, Map.of());
        var zero = AwrBench.stockView(input, recipes, Map.of(0, 0L));
        check(zero.hasSameOrdinaryStock(Map.of(0, 0L)), "preserve explicit zero entry");
        check(stocked.patternsFor(1) == empty.patternsFor(1) && stocked.patternsFor(1).get(0) == input.recipes().get(0),
                "shared immutable routes and source identity");
        check(stocked.exactStock(0).equals(BigInteger.TWO) && empty.stock(0) == 0, "independent stock views");
        var query = new AwrBench.Query(3, "joint", 1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 12; i++) {
                boolean useV3 = (i & 1) == 0;
                boolean ready = i % 3 != 0;
                tasks.add(pool.submit(() -> {
                    var graph = ready ? stocked : empty;
                    Map<Integer, Long> inventory = ready ? stock : Map.of();
                    var timeout = AwrBench.run(input, graph, inventory, query, "additional", 0, useV3);
                    check(timeout.get("status").equals("timeout"), "worker deadline");
                    PlanningCancellation.check();
                    var row = AwrBench.run(input, graph, inventory, query, "additional", 10_000_000_000L, useV3);
                    check(row.get("feasible").equals(ready), "worker inventory isolation");
                    check(row.get("replay").equals(ready ? "pass" : "not_feasible"), "worker replay");
                    if (ready) check(row.get("cost").equals(BigInteger.valueOf(8)), "worker execution cost");
                    if (AwrBench.ALLOCATION != null) check((long) row.get("allocated_bytes") > 0, "worker allocation");
                }));
            }
            for (var task : tasks) task.get();
        } finally {
            AwrBench.closePool(pool);
        }
    }

    static void checkBigBench() throws Exception {
        BigInteger hugeN = BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE);
        // Recipe 0: 3 raw0 + 1 state3 -> 1 prod1 + 1 state2 (cost 2)
        // Recipe 1: 1 state2 -> 1 state3 (cost 1)
        // Recipe 2: 2 prod1 -> 1 target4 (cost 5)
        var path = Files.createTempFile("awr-big-test-", ".bin");
        AwrBench.InputGraph bigGraph;
        try {
            try (var out = new DataOutputStream(Files.newOutputStream(path))) {
                out.writeInt(AwrBench.NORMALIZED_MAGIC); out.writeInt(AwrBench.NORMALIZED_VERSION);
                out.writeInt(5); out.writeInt(5); out.writeInt(3);
                // r0: out=1 (amt 1, cost 2), byproduct 2 (amt 1), inputs: 0 (amt 3), 3 (amt 1)
                out.writeInt(1); out.writeLong(1); out.writeInt(2); out.writeInt(1);
                out.writeInt(2); out.writeLong(1);
                out.writeInt(2); out.writeInt(0); out.writeLong(3); out.writeInt(3); out.writeLong(1);
                // r1: out=3 (amt 1, cost 1), byproduct 0, inputs: 2 (amt 1)
                out.writeInt(3); out.writeLong(1); out.writeInt(1); out.writeInt(0);
                out.writeInt(1); out.writeInt(2); out.writeLong(1);
                // r2: out=4 (amt 1, cost 5), byproduct 0, inputs: 1 (amt 2)
                out.writeInt(4); out.writeLong(1); out.writeInt(5); out.writeInt(0);
                out.writeInt(1); out.writeInt(1); out.writeLong(2);
            }
            bigGraph = AwrBench.readGraph(path);
        } finally {
            Files.deleteIfExists(path);
        }
        BigInteger rawNeeded = hugeN.multiply(BigInteger.valueOf(6));
        BigInteger expectedCost = hugeN.multiply(BigInteger.valueOf(11));
        var exactStock = Map.of(0, rawNeeded, 3, BigInteger.ONE);
        var stockPath = Files.createTempFile("awr-big-stock-", ".tsv");
        try {
            Files.writeString(stockPath, "# handle\tamount\n1\t" + rawNeeded + "\n4\t1\n");
            var loaded = AwrBigBench.readExactStock(stockPath, bigGraph.nItems());
            check(loaded.equals(exactStock), "exact BigInteger stock round-trip");
            var witness = new AwrBigBench.WitnessSpec(
                    List.of(
                            new AwrBigBench.WitnessBlock(BigInteger.TWO, List.of(
                                    new AwrBigBench.WitnessStep(0, BigInteger.ONE),
                                    new AwrBigBench.WitnessStep(1, BigInteger.ONE))),
                            new AwrBigBench.WitnessBlock(BigInteger.ONE, List.of(
                                    new AwrBigBench.WitnessStep(2, BigInteger.ONE)))),
                    Map.of(0, rawNeeded, 3, BigInteger.ONE),
                    1,
                    expectedCost);
            var req = new AwrBigBench.BigRequest("exact/5/" + hugeN, "exact", stockPath, 4, "target", hugeN, "ref", witness);
            AwrBigBench.verifyWitness(bigGraph, req, loaded);

            var badStock = Map.of(0, rawNeeded.subtract(BigInteger.ONE), 3, BigInteger.ONE);
            boolean rejected = false;
            try { AwrBigBench.verifyWitness(bigGraph, req, badStock); }
            catch (IllegalStateException expected) { rejected = true; }
            check(rejected, "verifyWitness rejects truncated big stock");

            // Test AwrBigBench.run on a DAG with exact stock > Long.MAX_VALUE.
            var dagPath = Files.createTempFile("awr-big-dag-", ".bin");
            AwrBench.InputGraph dag;
            try {
                try (var out = new DataOutputStream(Files.newOutputStream(dagPath))) {
                    out.writeInt(AwrBench.NORMALIZED_MAGIC); out.writeInt(AwrBench.NORMALIZED_VERSION);
                    out.writeInt(3); out.writeInt(3); out.writeInt(2);
                    // r0: out=1 (amt 1, cost 3), inputs: 0 (amt 5)
                    out.writeInt(1); out.writeLong(1); out.writeInt(3); out.writeInt(0);
                    out.writeInt(1); out.writeInt(0); out.writeLong(5);
                    // r1: out=2 (amt 1, cost 7), inputs: 1 (amt 2)
                    out.writeInt(2); out.writeLong(1); out.writeInt(7); out.writeInt(0);
                    out.writeInt(1); out.writeInt(1); out.writeLong(2);
                }
                dag = AwrBench.readGraph(dagPath);
            } finally {
                Files.deleteIfExists(dagPath);
            }
            BigInteger dagRaw = hugeN.multiply(BigInteger.TEN);
            var dagStock = Map.of(0, dagRaw);
            var builder = CraftGraph.<Integer>builder();
            dag.recipes().forEach(builder::pattern);
            dagStock.forEach(builder::stockExact);
            var dagReq = new AwrBigBench.BigRequest("exact/3/" + hugeN, "exact", stockPath, 2, "dag-target", hugeN, "ref", null);
            var okRow = AwrBigBench.run(dag, builder.build(), dagStock, dagReq, 10_000_000_000L);
            check("ok".equals(okRow.get("status")) && Boolean.TRUE.equals(okRow.get("feasible"))
                    && "pass".equals(okRow.get("replay"))
                    && Integer.valueOf(1).equals(okRow.get("exceeds_long_stock_items"))
                    && hugeN.multiply(BigInteger.valueOf(13)).toString().equals(okRow.get("cost")),
                    "big DAG exact run & replay: " + okRow);

            var shortStock = Map.of(0, dagRaw.subtract(BigInteger.ONE));
            var shortBuilder = CraftGraph.<Integer>builder();
            dag.recipes().forEach(shortBuilder::pattern);
            shortStock.forEach(shortBuilder::stockExact);
            var shortRow = AwrBigBench.run(dag, shortBuilder.build(), shortStock, dagReq, 10_000_000_000L);
            check("missing".equals(shortRow.get("status")) && Boolean.FALSE.equals(shortRow.get("feasible"))
                    && Boolean.TRUE.equals(shortRow.get("verified")) && Boolean.FALSE.equals(shortRow.get("executable")),
                    "big DAG shortage classification: " + shortRow);
        } finally {
            Files.deleteIfExists(stockPath);
        }
    }

    static void checkSelection() {
        var config = AwrBench.JSON.fromJson("""
                {"stock_paths":{"empty":"unused","rich":"unused"},
                 "query_selection":["rich/2/1000000","empty/1/1"]}
                """, com.google.gson.JsonObject.class);
        var queries = List.of(new AwrBench.Query(0, "first", 1), new AwrBench.Query(1, "second", 1000000));
        var selected = AwrBench.selectRequests(config, queries);
        check(selected.equals(List.of(new AwrBench.Request("rich", queries.get(1)),
                new AwrBench.Request("empty", queries.get(0)))), "exact sparse selection and order");
        config.remove("query_selection");
        check(AwrBench.selectRequests(config, queries).size() == 4, "full Cartesian selection retained");
        for (String invalid : List.of("[]", "[\"rich/2/1\"]", "[\"absent/1/1\"]",
                "[\"rich/2/1000000\",\"rich/2/1000000\"]")) {
            config.add("query_selection", AwrBench.JSON.fromJson(invalid, com.google.gson.JsonArray.class));
            try { AwrBench.selectRequests(config, queries); }
            catch (IllegalArgumentException expected) { continue; }
            throw new AssertionError("invalid selection accepted: " + invalid);
        }
    }

    static void checkRow(AwrBench.InputGraph input, Map<Integer, Long> stock, int target, long amount,
                         long cost, long executions, long tags) {
        checkRow(input, stock, target, amount, cost, executions, tags, false);
        checkRow(input, stock, target, amount, cost, executions, tags, true);
    }

    static void checkRow(AwrBench.InputGraph input, Map<Integer, Long> stock, int target, long amount,
                         long cost, long executions, long tags, boolean useV3) {
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        stock.forEach(builder::stock);
        var row = AwrBench.run(input, builder.build(), stock,
                new AwrBench.Query(target, "fixture", amount), "additional", 10_000_000_000L, useV3);
        check(row.containsKey("v3_path") == useV3 && row.containsKey("v3_status") == useV3
                        && row.containsKey("v3_attempts") == useV3 && !row.containsKey("v2_incumbent_feasible"),
                "planner path and status: " + row);
        check(row.get("status").equals("ok") && Boolean.TRUE.equals(row.get("balance_ok"))
                && row.get("replay").equals("pass") && Boolean.TRUE.equals(row.get("cost_consistent")),
                "certified fixture target " + target + ": " + row);
        check(row.get("cost").equals(BigInteger.valueOf(cost))
                && row.get("recipe_exec").equals(BigInteger.valueOf(executions))
                && row.get("tag_exec").equals(BigInteger.valueOf(tags)), "cost breakdown: " + row);
    }

    static AwrBench.InputGraph read(boolean legacy, Recipe... recipes) throws IOException {
        return read(legacy, true, recipes);
    }

    static AwrBench.InputGraph read(boolean legacy, boolean allAnchors, Recipe... recipes) throws IOException {
        var path = Files.createTempFile("awr-adapter-test-", ".bin");
        try {
            try (var out = new DataOutputStream(Files.newOutputStream(path))) {
                if (!legacy) { out.writeInt(AwrBench.NORMALIZED_MAGIC); out.writeInt(AwrBench.NORMALIZED_VERSION); }
                out.writeInt(4); out.writeInt(5); out.writeInt(recipes.length);
                for (var recipe : recipes) {
                    out.writeInt(recipe.output); out.writeLong(recipe.amount);
                    if (!legacy) {
                        out.writeInt(recipe.cost); out.writeInt(recipe.byproducts.length);
                        for (var extra : recipe.byproducts) { out.writeInt((int) extra[0]); out.writeLong(extra[1]); }
                    }
                    out.writeInt(recipe.inputs.length);
                    for (var item : recipe.inputs) { out.writeInt((int) item[0]); out.writeLong(item[1]); }
                }
            }
            return AwrBench.readGraph(path, allAnchors);
        } finally {
            Files.deleteIfExists(path);
        }
    }

    static void reject(Recipe recipe) throws IOException {
        try { read(false, recipe); }
        catch (IOException expected) { return; }
        throw new AssertionError("malformed recipe accepted: " + recipe);
    }

    static void check(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }
}
