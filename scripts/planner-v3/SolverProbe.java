package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

/** Offline numeric-model sampling. Numeric witnesses never claim original-graph execution. */
public final class SolverProbe {
    record Sample(String graphId, String request, String dataset, String modelId, int width,
            int patterns, V3IntegerDictionary.Mode mode, int allocation, long[] root) {}

    private static final class Captured extends RuntimeException {
        Captured() { super(null, null, false, false); }
    }

    private final BufferedWriter output;
    private final Set<String> seen = new HashSet<>();
    private String graphId, request, dataset;
    private int written;

    private SolverProbe(BufferedWriter output) { this.output = output; }

    private void capture(V3SolverStatistics.Model model) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var bytes = ByteBuffer.allocate(12 + 8 * model.root().length);
            bytes.putInt(model.width()).putInt(model.patterns()).putInt(model.mode().ordinal());
            for (long value : model.root()) bytes.putLong(value);
            String id = HexFormat.of().formatHex(digest.digest(bytes.array()));
            if (!seen.add(graphId + "/" + id)) return;
            output.write(AwrBench.JSON.toJson(new Sample(graphId, request, dataset, id, model.width(),
                    model.patterns(), model.mode(), model.workLimit(), model.root())));
            output.newLine();
            written++;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void generate() {
        long seed = Long.getLong("bench.seed", 20261217L);
        int samples = Integer.getInteger("bench.samples", 100);
        for (String family : List.of("ordinary", "joint", "tag", "shared-tags", "tag-only", "tag-chain")) {
            var random = new Random(seed ^ family.hashCode());
            for (int sample = 0; sample < samples; sample++) {
                dataset = "generated-" + family;
                graphId = dataset + "/" + seed + "/" + sample;
                var builder = CraftGraph.<String>builder();
                long amount;
                if (family.equals("ordinary")) {
                    int materials = 2 + random.nextInt(5), routes = 2 + random.nextInt(11);
                    long[] stock = new long[materials];
                    amount = 0;
                    long factor = sample % 5 == 0 ? 1_000_000 : 1;
                    for (int r = 0; r < routes; r++) {
                        int times = 1 + random.nextInt(5), out = 1 + random.nextInt(9);
                        var inputs = new ArrayList<CraftInput<String>>();
                        for (int m = 0; m < materials; m++) {
                            int cost = random.nextInt(6);
                            if (cost == 0 && (m + 1 < materials || !inputs.isEmpty())) continue;
                            cost = Math.max(1, cost);
                            inputs.add(CraftInput.of("R" + m, cost));
                            stock[m] += (long) times * cost * factor;
                        }
                        builder.pattern(CraftPattern.weighted("X", out, inputs, List.of(), r, 1 + random.nextInt(8)));
                        amount += (long) times * out * factor;
                    }
                    for (int m = 0; m < materials; m++) if (stock[m] > 0) builder.stock("R" + m, stock[m]);
                } else if (family.equals("tag-chain")) {
                    int depth = 2 + random.nextInt(12);
                    amount = 1 + random.nextInt(20);
                    long need = amount;
                    for (int level = 0; level < depth; level++) {
                        int out = 1 + random.nextInt(3), next = 1 + random.nextInt(3), raw = 1 + random.nextInt(3);
                        String key = level == 0 ? "X" : "K" + level;
                        String input = level + 1 == depth ? "T" : "K" + (level + 1);
                        builder.pattern(CraftPattern.weighted(key, out,
                                List.of(CraftInput.of(input, next), CraftInput.of("R" + level, raw)),
                                List.of(), level, 1 + random.nextInt(5)));
                        long times = Math.ceilDiv(need, out);
                        builder.stock("R" + level, times * raw + random.nextInt(3));
                        need = times * next;
                    }
                    for (String member : List.of("A", "B", "C")) {
                        builder.pattern(CraftPattern.tagConversion(member, 1 + random.nextInt(3), "T", null));
                        int raw = 1 + random.nextInt(3), out = 1 + random.nextInt(4);
                        builder.pattern(member, out, List.of(CraftInput.of("raw" + member, raw)));
                        builder.stock("raw" + member, Math.max(1, need * raw / 2));
                    }
                } else {
                    boolean tag = !family.equals("joint");
                    boolean shared = family.equals("shared-tags") || family.equals("tag-only");
                    int directA = 1 + random.nextInt(3), directB = 1 + random.nextInt(3);
                    var demand = new ArrayList<>(List.of(CraftInput.of("A", directA),
                            CraftInput.of(tag ? "T" : "B", directB)));
                    if (shared) {
                        demand.add(CraftInput.of("U", 1 + random.nextInt(3)));
                        demand.add(CraftInput.of("B", 1 + random.nextInt(3)));
                    }
                    builder.pattern("X", 1, demand);
                    for (String key : shared ? List.of("A", "B", "C") : List.of("A", "B")) {
                        int routes = shared ? 2 + random.nextInt(5) : 2 + random.nextInt(3);
                        for (int route = 0; route < routes; route++) {
                            List<CraftOutput<String>> sides = family.equals("tag-only") ? List.of()
                                    : List.of(CraftOutput.of(key.equals("A") ? "B" : "A", 1 + random.nextInt(4)));
                            builder.pattern(CraftPattern.weighted(key, 1 + random.nextInt(5),
                                    List.of(CraftInput.of(route % 2 == 0 ? "R" : "S", 1 + random.nextInt(3))),
                                    sides, key + route, 1 + random.nextInt(5)));
                        }
                    }
                    if (tag) {
                        builder.pattern(CraftPattern.tagConversion("A", 1 + random.nextInt(3), "T", null));
                        builder.pattern(CraftPattern.tagConversion("B", 1 + random.nextInt(3), "T", null));
                        if (shared) {
                            builder.pattern(CraftPattern.tagConversion("C", 1 + random.nextInt(3), "T", null));
                            builder.pattern(CraftPattern.tagConversion("A", 1 + random.nextInt(3), "U", null));
                            builder.pattern(CraftPattern.tagConversion("B", 1 + random.nextInt(3), "U", null));
                            builder.pattern(CraftPattern.tagConversion("C", 1 + random.nextInt(3), "U", null));
                        }
                    }
                    builder.stock("R", 1 + random.nextInt(30)).stock("S", 1 + random.nextInt(30));
                    if (sample % 3 == 0) builder.stock("A", 1 + random.nextInt(4));
                    if (sample % 4 == 0) builder.stock("B", 1 + random.nextInt(4));
                    amount = 1 + random.nextInt(30);
                }
                var graph = builder.build();
                var index = PrimaryInputIndex.build(graph, "X");
                for (int variant = 0; variant < 2; variant++) {
                    long goal = variant == 0 ? amount : amount + 1;
                    request = graphId + "/" + goal;
                    try (var observer = V3SolverStatistics.observeModels(model -> { capture(model); throw new Captured(); })) {
                        if (!graph.hasByproducts())
                            V3MaterialSearch.compileAdmitted(graph, "X", index).bulk(goal, new CraftPlannerV3.Budget(262_144));
                        else V3BulkMix.tryJointResult(graph, "X", goal, index, new CraftPlannerV3.Budget(262_144));
                    } catch (Captured complete) { /* Model construction is the only measured source here. */ }
                    if (!family.equals("ordinary")) {
                        try (var observer = V3SolverStatistics.observeModels(model -> { capture(model); throw new Captured(); })) {
                            V3BulkMix.largest(graph, "X", goal, index, new CraftPlannerV3.Budget(262_144));
                        } catch (Captured complete) { }
                        try (var observer = V3SolverStatistics.observeModels(model -> { capture(model); throw new Captured(); })) {
                            V3BulkMix.exact(graph, "X", goal, index, new CraftPlannerV3.Budget(262_144));
                        } catch (Captured complete) { }
                    }
                }
            }
        }
    }

    private void captureConfigs(String[] files) throws Exception {
        int limit = Integer.getInteger("bench.limit", Integer.MAX_VALUE), count = 0;
        for (String file : files) {
            var config = AwrBench.JSON.fromJson(Files.readString(Path.of(file)), JsonObject.class);
            dataset = config.get("dataset").getAsString();
            boolean all = !config.has("output_anchors") || config.get("output_anchors").getAsString().equals("all");
            var input = AwrBench.readGraph(Path.of(config.get("input_path").getAsString()), all);
            var queries = AwrBench.readQueries(Path.of(config.get("targets_path").getAsString()), input.nItems());
            for (var entry : config.getAsJsonObject("stock_paths").entrySet()) {
                var stock = AwrBench.readStock(Path.of(entry.getValue().getAsString()), input.nItems());
                var builder = CraftGraph.<Integer>builder();
                input.recipes().forEach(builder::pattern);
                stock.forEach(builder::stock);
                var graph = builder.build();
                for (var selection : AwrBench.selectRequests(config, queries)) {
                    if (!selection.stock().equals(entry.getKey())) continue;
                    if (count++ >= limit) return;
                    int target = selection.query().target();
                    long amount = selection.query().amount();
                    if (config.get("target_stock_policy").getAsString().equals("additional"))
                        amount = Math.addExact(amount, graph.stock(target));
                    graphId = dataset + "/" + (all ? "all/" : "first/") + (target + 1);
                    request = graphId + "/" + selection.stock() + "/" + amount;
                    try (var observer = V3SolverStatistics.observeModels(this::capture);
                            var deadline = PlanningCancellation.limitOptionalWork(5_000_000_000L)) {
                        CraftPlannerV3.solve(graph, target, amount);
                    } catch (PlanningCancellation.OptionalWorkLimit cutoff) {
                        System.err.println("CAPTURE_TIME_CUTOFF " + request);
                    }
                }
            }
            System.err.printf("CAPTURED %s models=%d%n", dataset, written);
        }
    }

    private static void evaluate(Path file) throws Exception {
        var methods = Pattern.compile(System.getProperty("bench.methods", "PRIMARY|RETRY|CUTS|REVERSE|FRACTIONAL|DEMAND"));
        int[] budgets = Arrays.stream(System.getProperty("bench.budgets", "1024,4096,16384,65536").split(","))
                .mapToInt(Integer::parseInt).distinct().sorted().toArray();
        if (budgets.length == 0 || budgets[0] < 1 || budgets[budgets.length - 1] > 4_194_304)
            throw new IllegalArgumentException("invalid budgets");
        int limit = Integer.getInteger("bench.limit", Integer.MAX_VALUE), count = 0;
        double seconds = Double.parseDouble(System.getProperty("bench.seconds", "1"));
        if (!Double.isFinite(seconds) || seconds <= 0 || seconds > 60) throw new IllegalArgumentException("invalid timeout");
        System.out.println("graph_id,request,dataset,model_id,family,group,mode,patterns,variables,rows,budget,method,"
                + "status,work,first_vector_work,optimal,optimal_work,cost,lower_bound,ms,allocated_bytes,exhausted,incomplete");
        try (var lines = Files.lines(file)) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (count++ >= limit) break;
                var sample = AwrBench.JSON.fromJson(line, Sample.class);
                var features = V3SolverProfile.features(sample.root(), sample.width(), sample.patterns(), sample.mode());
                for (String method : List.of("LEGACY", "PORTFOLIO", "NEUTRAL", "PRIMARY", "RETRY", "CUTS",
                        "REVERSE", "FRACTIONAL", "DEMAND")) {
                    if (!methods.matcher(method).matches()) continue;
                    for (int allocation : budgets) {
                        var budget = new CraftPlannerV3.Budget(allocation);
                        var observations = new ArrayList<V3SolverStatistics.Observation>();
                        V3IntegerDictionary.Solution answer = null;
                        String status = "cutoff";
                        long bytes = AwrBench.allocatedBytes(), start = System.nanoTime();
                        try (var observer = V3SolverStatistics.observe(observations::add);
                                var deadline = PlanningCancellation.limitOptionalWork((long) (seconds * 1e9))) {
                            System.setProperty("thunderbolt.plannerV3.adaptiveScheduling", Boolean.toString(!method.equals("LEGACY")));
                            System.setProperty("thunderbolt.plannerV3.neutralPriors", Boolean.toString(method.equals("NEUTRAL")));
                            System.setProperty("thunderbolt.plannerV3.dictionaryPass",
                                    method.equals("LEGACY") || method.equals("PORTFOLIO") || method.equals("NEUTRAL") ? "" : method);
                            answer = V3IntegerDictionary.minimize(sample.root().clone(), sample.width(), sample.patterns(),
                                    budget, sample.mode(), allocation, allocation);
                        } catch (PlanningCancellation.OptionalWorkLimit cutoff) {
                            status = "time_cutoff";
                        }
                        double ms = (System.nanoTime() - start) / 1e6;
                        bytes = bytes < 0 ? -1 : AwrBench.allocatedBytes() - bytes;
                        boolean exhausted = observations.stream().anyMatch(o -> o.exhausted() && !o.incomplete());
                        boolean incomplete = observations.stream().anyMatch(V3SolverStatistics.Observation::incomplete);
                        int first = observations.size() == 1 ? observations.getFirst().firstVectorWork() : -1;
                        boolean vector = answer != null && answer.hasVector();
                        if (vector) status = "vector";
                        else if (exhausted) status = "numeric_infeasible";
                        boolean optimal = vector && answer.optimal();
                        System.out.printf(Locale.ROOT, "%s,%s,%s,%s,%s,%s,%s,%d,%d,%d,%d,%s,%s,%d,%d,%s,%d,%s,%s,%.4f,%d,%s,%s%n",
                                csv(sample.graphId()), csv(sample.request()), csv(sample.dataset()), sample.modelId(),
                                features.family(), features.group(), sample.mode(), features.patterns(), features.variables(),
                                features.rows(), allocation, method, status, budget.used, first, optimal,
                                optimal ? budget.used : -1, vector ? answer.cost() : "",
                                answer == null ? "" : answer.lowerBound(), ms, bytes, exhausted, incomplete);
                    }
                }
            }
        }
    }

    private static String csv(String value) { return '"' + value.replace("\"", "\"\"") + '"'; }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("SolverProbe generate|capture|evaluate corpus.jsonl [config ...]");
        if (args[0].equals("evaluate")) { evaluate(Path.of(args[1])); return; }
        try (var output = Files.newBufferedWriter(Path.of(args[1]))) {
            var probe = new SolverProbe(output);
            switch (args[0]) {
                case "generate" -> probe.generate();
                case "capture" -> probe.captureConfigs(Arrays.copyOfRange(args, 2, args.length));
                default -> throw new IllegalArgumentException("unknown operation");
            }
            System.err.println("MODELS " + probe.written);
        }
    }
}
