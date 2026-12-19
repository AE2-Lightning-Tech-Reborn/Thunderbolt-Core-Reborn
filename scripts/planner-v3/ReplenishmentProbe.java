package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonObject;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Replan each missing ordinary request with physical supplies, never with virtual tag stock. */
public final class ReplenishmentProbe {
    public static void main(String[] configs) throws Exception {
        boolean all = Boolean.getBoolean("replenishment.allMembers");
        long limit = all ? Long.parseLong(System.getProperty("replenishment.maxCombinations", "4096")) : 2;
        if (limit < 1) throw new IllegalArgumentException("expected a positive replenishment.maxCombinations");
        int workers = Integer.parseInt(System.getProperty("replenishment.workers", "1"));
        if (workers < 1) throw new IllegalArgumentException("expected positive replenishment.workers");
        try (var pool = workers > 1 ? Executors.newFixedThreadPool(workers) : null) {
            for (String file : configs) {
                checkDataset(Path.of(file), pool, workers, all, limit);
            }
        }
    }

    private static void checkDataset(Path file, ExecutorService pool, int workers, boolean all, long limit)
            throws Exception {
        var config = AwrBench.JSON.fromJson(Files.readString(file), JsonObject.class);
        if (!config.get("config").getAsString().equals("tb-v3"))
            throw new IllegalArgumentException("expected an ordinary V3 run");
        var input = AwrBench.readGraph(Path.of(config.get("input_path").getAsString()));
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        var recipes = builder.build();
        // Bound the output queue and finish this graph before loading the next one.
        var pending = new ArrayDeque<Future<String>>();
        try (var rows = Files.newBufferedReader(Path.of(config.get("output_path").getAsString()))) {
            for (String line; (line = rows.readLine()) != null;) {
                var row = AwrBench.JSON.fromJson(line, JsonObject.class);
                if (!row.get("type").getAsString().equals("query") || row.get("warmup").getAsBoolean()
                        || !row.get("status").getAsString().equals("missing")) continue;
                if (pool == null) {
                    System.out.print(probe(config, input, recipes, row, all, limit));
                } else {
                    pending.add(pool.submit(() -> probe(config, input, recipes, row, all, limit)));
                    if (pending.size() >= 2 * workers) System.out.print(pending.removeFirst().get());
                }
            }
        }
        for (var result : pending) System.out.print(result.get());
    }

    private static String probe(JsonObject config, AwrBench.InputGraph input, CraftGraph<Integer> recipes,
                                JsonObject row, boolean all, long limit) throws Exception {
        var output = new StringBuilder();
        String stockName = row.get("stock").getAsString();
        var stockFile = config.getAsJsonObject("stock_paths").get(stockName).getAsString();
        var stock = AwrBench.readStock(Path.of(stockFile), input.nItems());
        int target = row.get("target").getAsInt() - 1;
        long amount = row.get("amount").getAsLong();
        var query = new AwrBench.Query(target, row.get("name").getAsString(), amount);
        var missing = row.getAsJsonObject("missing");
        var options = new TreeMap<Integer, List<AwrBench.PhysicalRecipe>>();
        for (String handle : missing.keySet()) {
            int key = Integer.parseInt(handle) - 1;
            if (key < input.nReal()) continue;
            options.put(key, recipes.patternsFor(key).stream()
                    .filter(p -> p.inputs().getFirst().key() != target)
                    .map(p -> (AwrBench.PhysicalRecipe) p.source()).toList());
        }
        String id = config.get("dataset").getAsString() + "/" + stockName + "/" + (target + 1) + "/" + amount;
        var base = new TreeMap<Integer, BigInteger>();
        for (var pair : row.getAsJsonArray("firings")) {
            var firing = pair.getAsJsonArray();
            base.merge(firing.get(0).getAsInt(), firing.get(1).getAsBigInteger(), BigInteger::add);
        }
        long samples = all ? combinations(id, options, limit) : options.isEmpty() ? 1 : 2;
        for (long pass = 0; pass < samples; pass++) {
            var firings = new TreeMap<>(base);
            var filled = replenish(stock, missing, target, !all && pass == 1 ? -1 : pass, options, firings);
            String witness = "unavailable";
            String status = "unavailable";
            if (filled != null) {
                // Test the proposed vector separately from rediscovery by a fresh planner.
                witness = AwrBench.replay(input, firings, filled, target, row.get("effective_amount").getAsLong());
                var result = AwrBench.run(input, recipes.withAdditionalStock(filled), filled, query,
                        config.get("target_stock_policy").getAsString(),
                        (long) (config.get("time_limit_seconds").getAsDouble() * 1_000_000_000.0), true);
                status = result.get("status").toString();
                if (status.equals("invalid") || status.equals("ok") && !"pass".equals(result.get("replay")))
                    throw new AssertionError(id + " " + result);
            }
            String mode = options.isEmpty() ? "direct" : all ? "members-" + pass : pass == 0 ? "first" : "last";
            output.append(id).append(',').append(mode).append(',').append(witness).append(',').append(status)
                    .append(System.lineSeparator());
        }
        return output.toString();
    }

    private static long combinations(String id, Map<Integer, List<AwrBench.PhysicalRecipe>> options, long limit) {
        if (options.values().stream().anyMatch(List::isEmpty)) return 1; // one unavailable row
        long product = 1;
        for (var members : options.values()) {
            if (product > limit / members.size())
                throw new IllegalArgumentException(id + " exceeds replenishment.maxCombinations=" + limit);
            product *= members.size();
        }
        return product;
    }

    private static Map<Integer, Long> replenish(Map<Integer, Long> stock, JsonObject missing, int target, long choice,
            Map<Integer, List<AwrBench.PhysicalRecipe>> options, Map<Integer, BigInteger> firings) {
        if (missing.isEmpty()) return null;
        var filled = new HashMap<>(stock);
        for (var entry : missing.entrySet()) {
            int key = Integer.parseInt(entry.getKey()) - 1;
            long quantity = entry.getValue().getAsLong();
            if (key < 0 || key == target || quantity <= 0) return null;
            if (!options.containsKey(key)) filled.merge(key, quantity, Math::addExact);
        }
        // AwrBench checks each conversion consumes one real item for one tag. The smallest
        // tag handle varies fastest. A negative choice picks the last member for every tag.
        for (var entry : options.entrySet()) {
            var members = entry.getValue();
            if (members.isEmpty()) return null;
            var selected = choice < 0 ? members.getLast() : members.get((int) (choice % members.size()));
            if (choice >= 0) choice /= members.size();
            long quantity = missing.get(Integer.toString(entry.getKey() + 1)).getAsLong();
            filled.merge(selected.inputs().getFirst().key(), quantity, Math::addExact);
            firings.merge(selected.id(), BigInteger.valueOf(quantity), BigInteger::add);
        }
        return filled;
    }
}
