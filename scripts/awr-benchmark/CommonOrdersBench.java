package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.big.BigCraftingPlanner;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Batched ordinary-order & player-scenario core measurements; each invocation is an independent JVM. */
public final class CommonOrdersBench {
    private static volatile Object sink;
    private static String scenario;
    private static final com.sun.management.ThreadMXBean ALLOCATION =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private CommonOrdersBench() {}

    private static final boolean V3 = CraftPlannerV3.enabled();

    @FunctionalInterface
    private interface Session {
        CraftPlan<String> plan(CraftGraph<String> graph, String target, long amount);
    }

    private static Session newSession() {
        if (V3) return new CraftPlannerV3.Session<String>()::gamePlan;
        var session = new CraftPlannerV2.PlanningSession<String>();
        return (graph, target, amount) -> CraftPlannerV2.planDetailed(graph, target, amount, session).plan();
    }

    public static void main(String[] args) {
        System.err.println("Core planner: " + (V3 ? "v3" : "v2"));
        scenario = args.length == 0 ? null : args[0];
        // Original 13 scenarios (names preserved for historical comparability)
        measure("chain8-stock-first", chain(256), "L0", 1, false);
        measure("chain8-missing-first", chain(255), "L0", 1, false);
        measure("chain8-stock-probe", chain(4096), "L0", 1, true);
        measure("chain8-missing-probe", chain(255), "L0", 1, true);
        measureSeries("chain8-probes4", chain(1024), 4);
        measureSeries("chain8-probes8", chain(1024), 8);
        var andesite = CraftGraph.<String>builder()
                .pattern("andesite", 2, List.of(CraftInput.of("cobblestone", 1), CraftInput.of("diorite", 1)))
                .pattern("diorite", 2, List.of(CraftInput.of("cobblestone", 2), CraftInput.of("quartz", 2)))
                .pattern("quartz", 1, List.of(CraftInput.of("quartz-ore", 1)))
                .stock("cobblestone", 2).stock("quartz-ore", 2).build();
        measure("andesite-missing-first", andesite, "andesite", 1, false);
        boolean reverse = args.length > 1 && args[1].equals("desc");
        int[] depths = reverse ? new int[] {256, 64, 8} : new int[] {8, 64, 256};
        for (int depth : depths) {
            var midGraph = unitMidStockChain(depth, 1);
            var verify = newSession().plan(midGraph, "L0", 1);
            if (!verify.feasible() || verify.itemsProcessed() != 2
                    || verify.firings().size() != 1
                    || !verify.grossDemand().equals(Map.of("L0", 1L, "L1", 1L))) {
                throw new AssertionError("unexpected mid-stock plan at depth " + depth);
            }
            measure("midstock-chain" + depth + "-probe", midGraph, "L0", 1, true);
        }
        measure("midstock-chain8-first", unitMidStockChain(8, 1), "L0", 1, false);
        measureSeries("midstock-chain8-probes4", unitMidStockChain(8, 4), 4);
        measureSeries("midstock-chain8-probes8", unitMidStockChainWithLeaf(8, 4, 4), 8);

        // Player-scenario core benchmarks aligned with tbv2-optimization-roadmap-and-acceptance.zh-CN.md
        var diamond = diamondSharedBatchGraph();
        var diamondCheck = newSession().plan(diamond, "machine", 65);
        if (!diamondCheck.feasible()) {
            throw new AssertionError("unexpected infeasible diamond-shared-batch fixture");
        }
        measure("diamond-shared-batch-first", diamond, "machine", 65, false);
        measure("diamond-shared-batch-probe", diamond, "machine", 65, true);

        var isoByproduct = isolatedByproductChainGraph();
        var isoCheck = newSession().plan(isoByproduct, "B0", 16);
        if (!isoCheck.feasible()) {
            throw new AssertionError("unexpected infeasible isolated-byproduct-chain fixture");
        }
        measure("isolated-byproduct-chain-first", isoByproduct, "B0", 16, false);

        var reusableTool = reusableToolChainGraph();
        var toolCheck = newSession().plan(reusableTool, "T0", 32);
        if (!toolCheck.feasible()) {
            throw new AssertionError("unexpected infeasible reusable-tool-chain fixture");
        }
        measure("reusable-tool-chain-first", reusableTool, "T0", 32, false);

        var durabilityContainer = durabilityContainerChainGraph();
        var dcCheck = newSession().plan(durabilityContainer, "D0", 20);
        if (!dcCheck.feasible()) {
            throw new AssertionError("unexpected infeasible durability-container-chain fixture");
        }
        measure("durability-container-chain-first", durabilityContainer, "D0", 20, false);

        var largeCatalog = largeCatalogLocalGraph(2000);
        var catCheck = newSession().plan(largeCatalog, "L0", 16);
        if (!catCheck.feasible()) {
            throw new AssertionError("unexpected infeasible large-catalog-local fixture");
        }
        measure("large-catalog-local-first", largeCatalog, "L0", 16, false);
        measure("large-catalog-local-probe", largeCatalog, "L0", 16, true);

        measureCraftLessBisect("craftless-bisect-series", diamondWithRawLimit(37));
        measureBigOrdinaryDag("big-ordinary-dag-first");
    }

    private static CraftGraph<String> diamondSharedBatchGraph() {
        // Cross-tier shared steel plates & basic circuits with batch rounding (4/8) and partial mid-tier stock.
        return CraftGraph.<String>builder()
                .pattern("machine", 1, List.of(
                        CraftInput.of("adv_circuit", 2),
                        CraftInput.of("frame", 1),
                        CraftInput.of("steel_plate", 4)))
                .pattern("adv_circuit", 2, List.of(
                        CraftInput.of("basic_circuit", 4),
                        CraftInput.of("steel_plate", 2),
                        CraftInput.of("gold_wire", 4)))
                .pattern("frame", 1, List.of(
                        CraftInput.of("steel_plate", 6),
                        CraftInput.of("iron_gear", 2)))
                .pattern("basic_circuit", 4, List.of(
                        CraftInput.of("steel_plate", 2),
                        CraftInput.of("copper_wire", 4),
                        CraftInput.of("redstone", 4)))
                .pattern("steel_plate", 4, List.of(CraftInput.of("steel_ingot", 4)))
                .pattern("iron_gear", 2, List.of(CraftInput.of("iron_ingot", 8)))
                .pattern("copper_wire", 8, List.of(CraftInput.of("copper_ingot", 4)))
                .pattern("gold_wire", 8, List.of(CraftInput.of("gold_ingot", 4)))
                .stock("adv_circuit", 20)
                .stock("basic_circuit", 32)
                .stock("steel_plate", 100)
                .stock("steel_ingot", 10_000)
                .stock("iron_ingot", 10_000)
                .stock("copper_ingot", 10_000)
                .stock("gold_ingot", 10_000)
                .stock("redstone", 10_000)
                .build();
    }

    private static CraftGraph<String> diamondWithRawLimit(long maxMachines) {
        return CraftGraph.<String>builder()
                .pattern("L0", 1, List.of(CraftInput.of("L1", 2), CraftInput.of("L2", 1)))
                .pattern("L1", 1, List.of(CraftInput.of("L2", 1), CraftInput.of("raw", 2)))
                .pattern("L2", 1, List.of(CraftInput.of("raw", 3)))
                .stock("raw", maxMachines * 13L)
                .build();
    }

    private static CraftGraph<String> isolatedByproductChainGraph() {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 6; i++) {
            builder.pattern(new CraftPattern<>(
                    "B" + i,
                    1,
                    List.of(CraftInput.of("B" + (i + 1), 2)),
                    List.of(CraftOutput.of("waste_" + i, 1)),
                    null));
        }
        return builder.stock("B6", 4096).build();
    }

    private static CraftGraph<String> reusableToolChainGraph() {
        return CraftGraph.<String>builder()
                .pattern("T0", 1, List.of(CraftInput.of("T1", 2), CraftInput.returned("press_mold", 1)))
                .pattern("T1", 2, List.of(CraftInput.of("T2", 2), CraftInput.returned("wire_die", 1)))
                .pattern("T2", 4, List.of(CraftInput.of("raw_ingot", 4)))
                .stock("press_mold", 1)
                .stock("wire_die", 1)
                .stock("raw_ingot", 1024)
                .build();
    }

    private static CraftGraph<String> durabilityContainerChainGraph() {
        return CraftGraph.<String>builder()
                .pattern("D0", 1, List.of(
                        CraftInput.of("D1", 1),
                        CraftInput.finiteUse("hammer", 1, 8)))
                .pattern("D1", 1, List.of(
                        CraftInput.of("raw_dust", 2),
                        CraftInput.consumedReturning("water_bucket", 1, "empty_bucket")))
                .pattern("water_bucket", 1, List.of(
                        CraftInput.of("empty_bucket", 1),
                        CraftInput.of("water_cell", 1)))
                .stock("hammer", 4)
                .stock("water_bucket", 1)
                .stock("water_cell", 64)
                .stock("raw_dust", 128)
                .build();
    }

    private static CraftGraph<String> largeCatalogLocalGraph(int unrelatedCount) {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 4; i++) {
            builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 2)));
        }
        for (int i = 0; i < unrelatedCount; i++) {
            builder.pattern("noise_" + i, 1, List.of(CraftInput.of("noise_raw_" + (i & 255), 2)));
        }
        return builder.stock("L4", 4096).build();
    }

    private static void measureCraftLessBisect(String name, CraftGraph<String> graph) {
        long[] probes = {64L, 32L, 48L, 40L, 36L, 38L, 37L};
        var verifySession = newSession();
        for (long amt : probes) {
            var res = verifySession.plan(graph, "L0", amt);
            boolean expected = amt <= 37L;
            if (res.feasible() != expected) {
                throw new AssertionError("unexpected craftless bisect result for " + amt);
            }
        }
        run(name, () -> {
            var session = newSession();
            for (long amt : probes) {
                sink = session.plan(graph, "L0", amt);
            }
        }, probes.length);
    }

    private static void measureBigOrdinaryDag(String name) {
        BigInteger amount = BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(17));
        BigInteger stockAmt = amount.multiply(BigInteger.valueOf(32));
        var graph = CraftGraph.<String>builder()
                .pattern("B0", 1, List.of(CraftInput.of("B1", 2), CraftInput.of("B2", 1)))
                .pattern("B1", 2, List.of(CraftInput.of("B2", 2), CraftInput.of("B3", 2)))
                .pattern("B2", 4, List.of(CraftInput.of("B3", 4), CraftInput.of("raw", 4)))
                .pattern("B3", 2, List.of(CraftInput.of("raw", 2)))
                .stockExact("raw", stockAmt)
                .build();
        Map<String, BigInteger> exactStock = Map.of("raw", stockAmt);
        var check = BigCraftingPlanner.plan(graph, "B0", amount, exactStock);
        if (!check.executable()) {
            throw new AssertionError("unexpected non-executable big-ordinary-dag fixture");
        }
        run(name, () -> sink = BigCraftingPlanner.plan(graph, "B0", amount, exactStock), 1);
    }

    private static CraftGraph<String> unitMidStockChain(int depth, long l1Stock) {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < depth; i++)
            builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 1)));
        return builder.stock("L1", l1Stock).build();
    }

    private static CraftGraph<String> unitMidStockChainWithLeaf(int depth, long l1Stock, long leafStock) {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < depth; i++)
            builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 1)));
        return builder.stock("L1", l1Stock).stock("L" + depth, leafStock).build();
    }

    private static CraftGraph<String> chain(long stock) {
        var builder = CraftGraph.<String>builder();
        for (int i = 0; i < 8; i++)
            builder.pattern("L" + i, 1, List.of(CraftInput.of("L" + (i + 1), 2)));
        return builder.stock("L8", stock).build();
    }

    private static void measure(String name, CraftGraph<String> graph, String target,
            long amount, boolean reuse) {
        var session = reuse ? newSession() : null;
        run(name, () -> {
            sink = (reuse ? session : newSession()).plan(graph, target, amount);
        }, 1);
    }

    private static void measureSeries(String name, CraftGraph<String> graph, int probes) {
        run(name, () -> {
            var session = newSession();
            for (int i = 1; i <= probes; i++)
                sink = session.plan(graph, "L0", i);
        }, probes);
    }

    private static void run(String name, Runnable operation, int probes) {
        if (scenario != null && !name.startsWith(scenario)) return;
        int batch = switch (name) {
            case "chain8-stock-first", "chain8-stock-probe" -> 200_000;
            case "chain8-probes4" -> 100_000;
            case "chain8-missing-probe", "diamond-shared-batch-probe", "large-catalog-local-probe" -> 20_000;
            case "chain8-probes8", "diamond-shared-batch-first", "large-catalog-local-first",
                    "craftless-bisect-series" -> 5_000;
            case "midstock-chain8-probe", "midstock-chain64-probe", "midstock-chain256-probe",
                    "midstock-chain8-first", "midstock-chain8-probes4", "midstock-chain8-probes8" -> 4_096;
            case "big-ordinary-dag-first", "durability-container-chain-first",
                    "isolated-byproduct-chain-first", "reusable-tool-chain-first" -> 1_000;
            default -> 2_000;
        };
        boolean quick = Boolean.getBoolean("thunderbolt.bench.quick");
        if (quick) batch = Math.min(batch, 5_000);
        long thread = Thread.currentThread().threadId();
        long warmupStarted = System.nanoTime();
        for (int group = 0; group < 10 || System.nanoTime() - warmupStarted < 500_000_000L; group++)
            for (int i = 0; i < batch; i++) operation.run();
        for (int group = quick ? 0 : -10; group < 15; group++) {
            long bytes = ALLOCATION.getThreadAllocatedBytes(thread);
            long started = System.nanoTime();
            for (int i = 0; i < batch; i++) operation.run();
            long nanos = System.nanoTime() - started;
            bytes = ALLOCATION.getThreadAllocatedBytes(thread) - bytes;
            if (group >= 0) System.out.printf(java.util.Locale.ROOT,
                    "{\"scenario\":\"%s\",\"batch\":%d,\"operations\":%d,\"probes\":%d,\"ns\":%.3f,\"bytes\":%.3f}%n",
                    name, group, batch, probes, nanos / (double) batch, bytes / (double) batch);
        }
    }
}
