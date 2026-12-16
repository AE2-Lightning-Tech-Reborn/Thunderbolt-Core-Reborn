package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonObject;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/** Replan each missing ordinary request with physical supplies, never with virtual tag stock. */
public final class ReplenishmentProbe {
    public static void main(String[] configs) throws Exception {
        for (String file : configs) {
            var config = AwrBench.JSON.fromJson(Files.readString(Path.of(file)), JsonObject.class);
            if (!config.get("config").getAsString().equals("tb-v3"))
                throw new IllegalArgumentException("expected an ordinary V3 run");
            var input = AwrBench.readGraph(Path.of(config.get("input_path").getAsString()));
            var builder = CraftGraph.<Integer>builder();
            input.recipes().forEach(builder::pattern);
            var recipes = builder.build();
            try (var rows = Files.newBufferedReader(Path.of(config.get("output_path").getAsString()))) {
                for (String line; (line = rows.readLine()) != null;) {
                    var row = AwrBench.JSON.fromJson(line, JsonObject.class);
                    if (!row.get("type").getAsString().equals("query") || row.get("warmup").getAsBoolean()
                            || !row.get("status").getAsString().equals("missing")) continue;
                    String stockName = row.get("stock").getAsString();
                    var stockFile = config.getAsJsonObject("stock_paths").get(stockName).getAsString();
                    var stock = AwrBench.readStock(Path.of(stockFile), input.nItems());
                    int target = row.get("target").getAsInt() - 1;
                    long amount = row.get("amount").getAsLong();
                    var query = new AwrBench.Query(target, row.get("name").getAsString(), amount);
                    var missing = row.getAsJsonObject("missing");
                    boolean tags = missing.keySet().stream().anyMatch(k -> Integer.parseInt(k) > input.nReal());
                    String id = config.get("dataset").getAsString() + "/" + stockName + "/" + (target + 1) + "/" + amount;
                    for (int pass = 0; pass < (tags ? 2 : 1); pass++) {
                        var firings = new TreeMap<Integer, BigInteger>();
                        for (var pair : row.getAsJsonArray("firings")) {
                            var firing = pair.getAsJsonArray();
                            firings.merge(firing.get(0).getAsInt(), firing.get(1).getAsBigInteger(), BigInteger::add);
                        }
                        var filled = replenish(input, recipes, stock, missing, target, pass == 1, firings);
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
                        String mode = !tags ? "direct" : pass == 0 ? "first" : "last";
                        System.out.println(id + "," + mode + "," + witness + "," + status);
                    }
                }
            }
        }
    }

    private static Map<Integer, Long> replenish(AwrBench.InputGraph input, CraftGraph<Integer> recipes,
            Map<Integer, Long> stock, JsonObject missing, int target, boolean last, Map<Integer, BigInteger> firings) {
        if (missing.isEmpty()) return null;
        var filled = new HashMap<>(stock);
        for (var entry : missing.entrySet()) {
            int key = Integer.parseInt(entry.getKey()) - 1;
            long quantity = entry.getValue().getAsLong();
            if (key >= input.nReal()) {
                // AwrBench checks each tag conversion is exactly one real item for one tag.
                AwrBench.PhysicalRecipe selected = null;
                for (var edge : recipes.patternsFor(key)) {
                    int item = edge.inputs().getFirst().key();
                    if (item == target) continue;
                    selected = (AwrBench.PhysicalRecipe) edge.source();
                    if (!last) break;
                }
                if (selected == null) return null;
                key = selected.inputs().getFirst().key();
                firings.merge(selected.id(), BigInteger.valueOf(quantity), BigInteger::add);
            }
            if (key < 0 || key == target || quantity <= 0) return null;
            filled.merge(key, quantity, Math::addExact);
        }
        return filled;
    }
}
