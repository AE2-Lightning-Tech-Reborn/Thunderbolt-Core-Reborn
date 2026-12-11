package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import com.moakiee.thunderbolt.core.crafting.big.BigCraftingPlanner;
import com.moakiee.thunderbolt.core.crafting.big.BigExecutionProgram;
import java.io.IOException;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Independent offline BigInteger AWR runner for {@link BigCraftingPlanner#plan}.
 * Reuses normalized AWR binaries while reading exact decimal amounts and inventories,
 * checking repeated-witness certificates, and independently replaying returned programs.
 */
public final class AwrBigBench {
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final BigInteger ONE = BigInteger.ONE;
    private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);

    record WitnessStep(int recipeId, BigInteger count) {}
    record WitnessBlock(BigInteger repeat, List<WitnessStep> steps) {}
    record WitnessSpec(
            List<WitnessBlock> blocks,
            Map<Integer, BigInteger> checks,
            Integer expectedExceedsLongItems,
            BigInteger expectedCost,
            boolean exactTotal) {
        WitnessSpec(
                List<WitnessBlock> blocks,
                Map<Integer, BigInteger> checks,
                Integer expectedExceedsLongItems,
                BigInteger expectedCost) {
            this(blocks, checks, expectedExceedsLongItems, expectedCost, false);
        }
    }
    record BigRequest(
            String key,
            String stockName,
            Path stockPath,
            int target,
            String name,
            BigInteger amount,
            String witnessRef,
            WitnessSpec witness) {}
    record ReplayOutcome(
            String status,
            BigInteger cost,
            BigInteger recipeExec,
            BigInteger tagExec,
            int blockCount) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("usage: AwrBigBench big-config.json [big-config2.json ...]");
        }
        for (String arg : args) {
            runConfig(Path.of(arg));
        }
    }

    static void runConfig(Path configPath) throws Exception {
        JsonObject config = AwrBench.JSON.fromJson(Files.readString(configPath), JsonObject.class);
        Path output = Path.of(config.get("output_path").getAsString());
        int warmup = config.get("warmup_passes").getAsInt();
        int repeats = config.get("repeats").getAsInt();
        double seconds = config.get("time_limit_seconds").getAsDouble();
        if (warmup < 0 || repeats < 1 || !Double.isFinite(seconds) || seconds <= 0 || seconds > 3600) {
            throw new IllegalArgumentException("invalid benchmark limits");
        }
        long limitNanos = (long) (seconds * 1_000_000_000.0);
        long loadStart = System.nanoTime();
        AwrBench.InputGraph input = AwrBench.readGraph(Path.of(config.get("input_path").getAsString()));
        List<BigRequest> requests = parseRequests(config, input.nItems());
        var stocks = new LinkedHashMap<String, Map<Integer, BigInteger>>();
        var graphs = new LinkedHashMap<String, CraftGraph<Integer>>();
        for (BigRequest request : requests) {
            if (!stocks.containsKey(request.stockName)) {
                var exactStock = readExactStock(request.stockPath, input.nItems());
                var builder = CraftGraph.<Integer>builder();
                input.recipes().forEach(builder::pattern);
                exactStock.forEach(builder::stockExact);
                stocks.put(request.stockName, Map.copyOf(exactStock));
                graphs.put(request.stockName, builder.build());
            }
            if (request.witness != null) {
                verifyWitness(input, request, stocks.get(request.stockName));
            }
        }
        config.addProperty("load_ms", AwrBench.millis(loadStart));
        config.addProperty("java", System.getProperty("java.runtime.version"));
        config.addProperty("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        var properties = new TreeMap<String, String>();
        System.getProperties().forEach((k, v) -> {
            if (k.toString().startsWith("thunderbolt.")) properties.put(k.toString(), v.toString());
        });
        config.add("overrides", AwrBench.JSON.toJsonTree(properties));
        config.addProperty("query_count_per_pass", requests.size());
        config.addProperty("physical_recipe_count", input.originals().size());
        config.addProperty("projected_pattern_count", input.recipes().size());
        Files.createDirectories(output.getParent());
        try (var out = new PrintWriter(Files.newBufferedWriter(output, StandardCharsets.UTF_8))) {
            out.println(AwrBench.JSON.toJson(config));
            for (int pass = -warmup; pass < repeats; pass++) {
                for (BigRequest request : requests) {
                    var row = run(input, graphs.get(request.stockName), stocks.get(request.stockName),
                            request, limitNanos);
                    row.put("type", pass < 0 ? "warmup" : "query");
                    row.put("dataset", config.get("dataset").getAsString());
                    row.put("profile", "tb-v2-big");
                    row.put("config", "tb-v2-big");
                    row.put("stock", request.stockName);
                    row.put("target", request.target + 1);
                    row.put("name", request.name);
                    row.put("target_name", request.name);
                    row.put("amount", request.amount.toString());
                    row.put("witness_ref", request.witnessRef);
                    row.put("repeat", pass);
                    row.put("warmup", pass < 0);
                    out.println(AwrBench.JSON.toJson(row));
                    out.flush();
                    if (out.checkError()) throw new IOException("failed writing " + output);
                }
            }
        }
        System.out.println("DONE " + output);
    }

    static List<BigRequest> parseRequests(JsonObject config, int nItems) {
        var result = new ArrayList<BigRequest>();
        var seen = new HashSet<String>();
        for (JsonElement element : config.getAsJsonArray("big_requests")) {
            JsonObject obj = element.getAsJsonObject();
            String key = obj.get("key").getAsString();
            if (!seen.add(key)) throw new IllegalArgumentException("duplicate big request " + key);
            String stockName = obj.get("stock_name").getAsString();
            Path stockPath = Path.of(obj.get("stock_path").getAsString());
            int target = obj.get("target").getAsInt() - 1;
            if (target < 0 || target >= nItems) throw new IllegalArgumentException("target outside item domain: " + target);
            String name = obj.get("name").getAsString();
            BigInteger amount = parsePositiveDecimal(obj.get("amount").getAsString(), "amount");
            String witnessRef = obj.has("witness_ref") && !obj.get("witness_ref").isJsonNull()
                    ? obj.get("witness_ref").getAsString() : null;
            WitnessSpec witness = null;
            if (obj.has("witness") && !obj.get("witness").isJsonNull()) {
                JsonObject wObj = obj.getAsJsonObject("witness");
                var blocks = new ArrayList<WitnessBlock>();
                for (JsonElement blockEl : wObj.getAsJsonArray("blocks")) {
                    JsonObject bObj = blockEl.getAsJsonObject();
                    BigInteger repeat = parsePositiveDecimal(bObj.get("repeat").getAsString(), "witness repeat");
                    var steps = new ArrayList<WitnessStep>();
                    for (JsonElement stepEl : bObj.getAsJsonArray("steps")) {
                        var arr = stepEl.getAsJsonArray();
                        int rid = arr.get(0).getAsInt();
                        BigInteger count = parsePositiveDecimal(arr.get(1).getAsString(), "witness step count");
                        steps.add(new WitnessStep(rid, count));
                    }
                    blocks.add(new WitnessBlock(repeat, List.copyOf(steps)));
                }
                var checks = new LinkedHashMap<Integer, BigInteger>();
                if (wObj.has("checks") && wObj.get("checks").isJsonObject()) {
                    for (var checkEntry : wObj.getAsJsonObject("checks").entrySet()) {
                        int handle = Integer.parseInt(checkEntry.getKey()) - 1;
                        if (handle < 0 || handle >= nItems) {
                            throw new IllegalArgumentException("witness check handle out of domain: " + checkEntry.getKey());
                        }
                        checks.put(handle, parsePositiveDecimal(checkEntry.getValue().getAsString(), "witness check"));
                    }
                }
                Integer expectedExceeds = wObj.has("expected_exceeds_long_items")
                        && !wObj.get("expected_exceeds_long_items").isJsonNull()
                        ? wObj.get("expected_exceeds_long_items").getAsInt() : null;
                BigInteger expectedCost = wObj.has("expected_cost") && !wObj.get("expected_cost").isJsonNull()
                        ? parsePositiveDecimal(wObj.get("expected_cost").getAsString(), "witness expected_cost") : null;
                boolean exactTotal = wObj.has("exact_total") && !wObj.get("exact_total").isJsonNull()
                        && wObj.get("exact_total").getAsBoolean();
                witness = new WitnessSpec(List.copyOf(blocks), Map.copyOf(checks), expectedExceeds, expectedCost, exactTotal);
            }
            result.add(new BigRequest(key, stockName, stockPath, target, name, amount, witnessRef, witness));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("empty big_requests");
        return List.copyOf(result);
    }

    static BigInteger parsePositiveDecimal(String text, String label) {
        if (text == null || text.isEmpty()) throw new IllegalArgumentException("empty " + label);
        BigInteger value = new BigInteger(text, 10);
        if (value.signum() <= 0 || !value.toString().equals(text)) {
            throw new IllegalArgumentException("invalid positive canonical decimal for " + label + ": " + text);
        }
        return value;
    }

    static Map<Integer, BigInteger> readExactStock(Path path, int nItems) throws IOException {
        var result = new LinkedHashMap<Integer, BigInteger>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length < 2) throw new IOException("invalid exact stock row: " + line);
            int item = Integer.parseInt(fields[0]) - 1;
            BigInteger amount = new BigInteger(fields[1], 10);
            if (item < 0 || item >= nItems || amount.signum() < 0 || !amount.toString().equals(fields[1])) {
                throw new IOException("invalid exact stock entry: " + line);
            }
            if (amount.signum() > 0) {
                result.merge(item, amount, BigInteger::add);
            }
        }
        return result;
    }

    static void verifyWitness(AwrBench.InputGraph input, BigRequest request, Map<Integer, BigInteger> exactStock) {
        if (exactStock.getOrDefault(request.target, ZERO).signum() != 0) {
            throw new IllegalStateException(request.key + ": target stock must be zero");
        }
        WitnessSpec witness = request.witness;
        var singleNeed = new HashMap<Integer, BigInteger>();
        var singleNet = new HashMap<Integer, BigInteger>();
        BigInteger singleCost = ZERO;
        for (WitnessBlock block : witness.blocks) {
            var blockNeed = new HashMap<Integer, BigInteger>();
            var blockDelta = new HashMap<Integer, BigInteger>();
            for (WitnessStep step : block.steps) {
                if (step.recipeId < 0 || step.recipeId >= input.originals().size()) {
                    throw new IllegalStateException(request.key + ": witness recipe id out of range: " + step.recipeId);
                }
                AwrBench.PhysicalRecipe original = input.originals().get(step.recipeId);
                appendRepeatedPhysicalStep(blockNeed, blockDelta, original, step.count);
                singleCost = singleCost.add(
                        block.repeat.multiply(step.count).multiply(BigInteger.valueOf(original.executionCost())));
            }
            BigInteger prevReps = block.repeat.subtract(ONE);
            var repeatedBlockNeed = new HashMap<Integer, BigInteger>();
            var keys = new HashSet<Integer>(blockNeed.keySet());
            keys.addAll(blockDelta.keySet());
            for (int key : keys) {
                BigInteger r = blockNeed.getOrDefault(key, ZERO);
                BigInteger d = blockDelta.getOrDefault(key, ZERO);
                BigInteger req = d.signum() < 0 ? r.add(d.negate().multiply(prevReps)) : r;
                if (req.signum() > 0) repeatedBlockNeed.put(key, req);
            }
            for (var entry : repeatedBlockNeed.entrySet()) {
                BigInteger deficit = entry.getValue().subtract(singleNet.getOrDefault(entry.getKey(), ZERO));
                if (deficit.signum() > 0) {
                    singleNeed.merge(entry.getKey(), deficit, BigInteger::max);
                }
            }
            for (var entry : blockDelta.entrySet()) {
                singleNet.merge(entry.getKey(), entry.getValue().multiply(block.repeat), BigInteger::add);
            }
        }
        BigInteger singleTargetNet = singleNet.getOrDefault(request.target, ZERO);
        BigInteger totalTargetNet = witness.exactTotal ? singleTargetNet : singleTargetNet.multiply(request.amount);
        if (witness.exactTotal ? totalTargetNet.compareTo(request.amount) < 0 : !totalTargetNet.equals(request.amount)) {
            throw new IllegalStateException(
                    request.key + ": expected witness net target " + request.amount + ", got " + totalTargetNet);
        }
        Map<Integer, BigInteger> repeatedNeed;
        if (witness.exactTotal) {
            repeatedNeed = singleNeed;
        } else {
            BigInteger prevOrders = request.amount.subtract(ONE);
            repeatedNeed = new HashMap<Integer, BigInteger>();
            var allKeys = new HashSet<Integer>(singleNeed.keySet());
            allKeys.addAll(singleNet.keySet());
            for (int key : allKeys) {
                BigInteger r = singleNeed.getOrDefault(key, ZERO);
                BigInteger d = singleNet.getOrDefault(key, ZERO);
                BigInteger req = d.signum() < 0 ? r.add(d.negate().multiply(prevOrders)) : r;
                if (req.signum() > 0) repeatedNeed.put(key, req);
            }
        }
        for (var check : witness.checks.entrySet()) {
            BigInteger actualWitness = repeatedNeed.getOrDefault(check.getKey(), ZERO);
            BigInteger actualStock = exactStock.getOrDefault(check.getKey(), ZERO);
            if (!actualWitness.equals(check.getValue()) || !actualStock.equals(check.getValue())) {
                throw new IllegalStateException(request.key + ": witness check failed for handle "
                        + (check.getKey() + 1) + ": expected=" + check.getValue()
                        + ", witness=" + actualWitness + ", stock=" + actualStock);
            }
        }
        for (var entry : repeatedNeed.entrySet()) {
            BigInteger have = exactStock.getOrDefault(entry.getKey(), ZERO);
            if (have.compareTo(entry.getValue()) < 0) {
                throw new IllegalStateException(request.key + ": exact stock insufficient for witness item handle "
                        + (entry.getKey() + 1));
            }
        }
        if (witness.expectedExceedsLongItems != null) {
            int exceeds = 0;
            for (BigInteger value : repeatedNeed.values()) {
                if (value.compareTo(MAX_LONG) > 0) exceeds++;
            }
            if (exceeds != witness.expectedExceedsLongItems) {
                throw new IllegalStateException(request.key + ": expected " + witness.expectedExceedsLongItems
                        + " items exceeding Long.MAX_VALUE, got " + exceeds);
            }
        }
        if (witness.expectedCost != null) {
            BigInteger totalCost = witness.exactTotal ? singleCost : singleCost.multiply(request.amount);
            if (!totalCost.equals(witness.expectedCost)) {
                throw new IllegalStateException(request.key + ": expected witness cost "
                        + witness.expectedCost + ", got " + totalCost);
            }
        }
    }

    static Map<String, Object> run(
            AwrBench.InputGraph input,
            CraftGraph<Integer> graph,
            Map<Integer, BigInteger> exactStock,
            BigRequest request,
            long limitNanos) {
        var row = new LinkedHashMap<String, Object>();
        row.put("timeout", false);
        row.put("target_stock", exactStock.getOrDefault(request.target, ZERO).toString());
        long begin = System.nanoTime();
        long deadline = begin + limitNanos;
        PlanningAttemptContext context = new PlanningAttemptContext() {
            public long deadlineNanos() { return deadline; }
            public void checkpoint() {
                if (System.nanoTime() - deadline >= 0) throw new PlanningExitException("benchmark deadline");
            }
            public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try {
            BigCraftingPlanner.Result<Integer> result;
            long allocationStart = AwrBench.allocatedBytes();
            try (var ignored = PlanningCancellation.bind(context)) {
                result = BigCraftingPlanner.plan(graph, request.target, request.amount, exactStock);
            }
            long allocationEnd = AwrBench.allocatedBytes();
            row.put("plan_ms", AwrBench.millis(begin));
            if (allocationStart >= 0 && allocationEnd >= allocationStart) {
                row.put("allocated_bytes", allocationEnd - allocationStart);
            }
            row.put("verified", result.verified());
            row.put("executable", result.executable());
            row.put("diagnostic_incomplete", result.diagnostic() != null && result.diagnostic().incomplete());
            row.put("missing", decimalHandles(result.missing()));
            row.put("missing_items", result.missing().size());
            if (!result.verified()) {
                row.put("status", "unverified");
                row.put("feasible", false);
                row.put("replay", "unverified");
                row.put("replay_ms", 0.0);
                return row;
            }
            if (!result.executable()) {
                row.put("status", "missing");
                row.put("feasible", false);
                row.put("replay", "not_feasible");
                row.put("replay_ms", 0.0);
                return row;
            }
            var program = result.program();
            if (program == null) {
                row.put("status", "replay-failed");
                row.put("feasible", false);
                row.put("replay", "null_program");
                row.put("replay_ms", 0.0);
                return row;
            }
            var usedStock = program.required();
            boolean inventoryValid = usedStock.entrySet().stream().allMatch(e ->
                    e.getValue().signum() >= 0
                            && e.getKey() != request.target
                            && e.getValue().compareTo(exactStock.getOrDefault(e.getKey(), ZERO)) <= 0);
            boolean firingsValid = validateProgramPatterns(input, graph, program);
            row.put("stock_within_inventory", inventoryValid);
            row.put("firings_valid", firingsValid);
            row.put("used_stock_items", usedStock.size());
            int exceedsLong = 0;
            for (BigInteger value : usedStock.values()) {
                if (value.compareTo(MAX_LONG) > 0) exceedsLong++;
            }
            row.put("exceeds_long_stock_items", exceedsLong);
            long replayStart = System.nanoTime();
            if (!inventoryValid || !firingsValid) {
                row.put("replay", "invalid_plan");
                row.put("replay_ms", AwrBench.millis(replayStart));
                row.put("status", "replay-failed");
                row.put("feasible", false);
                return row;
            }
            ReplayOutcome outcome = replayProgram(input, program, usedStock, request.target, request.amount);
            row.put("replay_ms", AwrBench.millis(replayStart));
            row.put("replay", outcome.status);
            row.put("cost", outcome.cost.toString());
            row.put("recipe_exec", outcome.recipeExec.toString());
            row.put("tag_exec", outcome.tagExec.toString());
            row.put("program_blocks", outcome.blockCount);
            if (outcome.status.equals("pass")) {
                row.put("status", "ok");
                row.put("feasible", true);
            } else {
                row.put("status", "replay-failed");
                row.put("feasible", false);
            }
        } catch (PlanningExitException timeout) {
            row.put("status", "timeout");
            row.put("timeout", true);
            row.put("verified", false);
            row.put("executable", false);
            row.put("feasible", false);
            row.put("replay", "timeout");
            row.put("plan_ms", AwrBench.millis(begin));
            row.put("replay_ms", 0.0);
        } catch (RuntimeException error) {
            row.put("status", "error");
            row.put("verified", false);
            row.put("executable", false);
            row.put("feasible", false);
            row.put("replay", "error");
            row.put("plan_ms", AwrBench.millis(begin));
            row.put("replay_ms", 0.0);
            row.put("error", error.toString());
            error.printStackTrace(System.err);
        }
        return row;
    }

    static boolean validateProgramPatterns(
            AwrBench.InputGraph input, CraftGraph<Integer> graph, BigExecutionProgram<Integer> program) {
        if (program.blocks().isEmpty()) return false;
        for (var block : program.blocks()) {
            if (block.repetitions().signum() <= 0 || block.steps().isEmpty()) return false;
            for (var step : block.steps()) {
                if (step.copies().signum() <= 0) return false;
                var recipe = step.recipe();
                if (graph.patternsFor(recipe.output()).stream().noneMatch(p -> p == recipe)) return false;
                if (!(recipe.source() instanceof AwrBench.PhysicalRecipe original)) return false;
                if (original.id() < 0 || original.id() >= input.originals().size()
                        || input.originals().get(original.id()) != original) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Independent physical block-order batch replay.
     * Restores every projected pattern back to its original physical recipe and verifies
     * prefix feasibility, non-negative balances, and target net output >= amount without
     * trusting block summaries or calling BigExecutionProgram.apply.
     */
    static ReplayOutcome replayProgram(
            AwrBench.InputGraph input,
            BigExecutionProgram<Integer> program,
            Map<Integer, BigInteger> usedStock,
            int target,
            BigInteger amount) {
        var pool = new HashMap<Integer, BigInteger>();
        for (var entry : usedStock.entrySet()) {
            if (entry.getValue().signum() < 0) {
                return new ReplayOutcome("negative_initial_stock", ZERO, ZERO, ZERO, program.blocks().size());
            }
            if (entry.getValue().signum() > 0) {
                pool.put(entry.getKey(), entry.getValue());
            }
        }
        BigInteger cost = ZERO;
        BigInteger recipeExec = ZERO;
        BigInteger tagExec = ZERO;
        for (var block : program.blocks()) {
            BigInteger rep = block.repetitions();
            if (rep.signum() <= 0) {
                return new ReplayOutcome("nonpositive_repetition", cost, recipeExec, tagExec, program.blocks().size());
            }
            var blockNeed = new HashMap<Integer, BigInteger>();
            var blockDelta = new HashMap<Integer, BigInteger>();
            for (var step : block.steps()) {
                BigInteger copies = step.copies();
                if (copies.signum() <= 0) {
                    return new ReplayOutcome("nonpositive_copies", cost, recipeExec, tagExec, program.blocks().size());
                }
                AwrBench.PhysicalRecipe original = (AwrBench.PhysicalRecipe) step.recipe().source();
                appendRepeatedPhysicalStep(blockNeed, blockDelta, original, copies);
                BigInteger totalTimes = rep.multiply(copies);
                if (original.executionCost() == 0) {
                    tagExec = tagExec.add(totalTimes);
                } else {
                    recipeExec = recipeExec.add(totalTimes);
                }
                cost = cost.add(totalTimes.multiply(BigInteger.valueOf(original.executionCost())));
            }
            BigInteger prevReps = rep.subtract(ONE);
            var keys = new HashSet<Integer>(blockNeed.keySet());
            keys.addAll(blockDelta.keySet());
            for (int key : keys) {
                BigInteger r = blockNeed.getOrDefault(key, ZERO);
                BigInteger d = blockDelta.getOrDefault(key, ZERO);
                BigInteger req = d.signum() < 0 ? r.add(d.negate().multiply(prevReps)) : r;
                if (pool.getOrDefault(key, ZERO).compareTo(req) < 0) {
                    return new ReplayOutcome("prefix_underflow", cost, recipeExec, tagExec, program.blocks().size());
                }
            }
            for (var entry : blockDelta.entrySet()) {
                BigInteger next = pool.getOrDefault(entry.getKey(), ZERO).add(entry.getValue().multiply(rep));
                if (next.signum() < 0) {
                    return new ReplayOutcome("negative_balance", cost, recipeExec, tagExec, program.blocks().size());
                }
                if (next.signum() == 0) {
                    pool.remove(entry.getKey());
                } else {
                    pool.put(entry.getKey(), next);
                }
            }
        }
        for (BigInteger remaining : pool.values()) {
            if (remaining.signum() < 0) {
                return new ReplayOutcome("negative_final_balance", cost, recipeExec, tagExec, program.blocks().size());
            }
        }
        BigInteger produced = pool.getOrDefault(target, ZERO);
        if (produced.compareTo(amount) < 0) {
            return new ReplayOutcome("wrong_final_balance", cost, recipeExec, tagExec, program.blocks().size());
        }
        return new ReplayOutcome("pass", cost, recipeExec, tagExec, program.blocks().size());
    }

    static void appendRepeatedPhysicalStep(
            Map<Integer, BigInteger> blockNeed,
            Map<Integer, BigInteger> blockDelta,
            AwrBench.PhysicalRecipe original,
            BigInteger copies) {
        var singleIn = new HashMap<Integer, BigInteger>();
        var singleDelta = new HashMap<Integer, BigInteger>();
        for (var in : original.inputs()) {
            singleIn.merge(in.key(), in.exactAmount(), BigInteger::add);
            singleDelta.merge(in.key(), in.exactAmount().negate(), BigInteger::add);
        }
        for (var out : original.outputs()) {
            singleDelta.merge(out.key(), out.exactAmount(), BigInteger::add);
        }
        BigInteger prevCopies = copies.subtract(ONE);
        var keys = new HashSet<Integer>(singleIn.keySet());
        keys.addAll(singleDelta.keySet());
        for (int key : keys) {
            BigInteger r = singleIn.getOrDefault(key, ZERO);
            BigInteger d = singleDelta.getOrDefault(key, ZERO);
            BigInteger req = d.signum() < 0 ? r.add(d.negate().multiply(prevCopies)) : r;
            BigInteger deficit = req.subtract(blockDelta.getOrDefault(key, ZERO));
            if (deficit.signum() > 0) {
                blockNeed.merge(key, deficit, BigInteger::max);
            }
        }
        for (var entry : singleDelta.entrySet()) {
            BigInteger delta = entry.getValue().multiply(copies);
            if (delta.signum() != 0) {
                blockDelta.merge(entry.getKey(), delta, BigInteger::add);
            }
        }
    }

    static Map<Integer, String> decimalHandles(Map<Integer, BigInteger> values) {
        var result = new TreeMap<Integer, String>();
        values.forEach((key, value) -> result.put(key + 1, value.toString()));
        return result;
    }
}
