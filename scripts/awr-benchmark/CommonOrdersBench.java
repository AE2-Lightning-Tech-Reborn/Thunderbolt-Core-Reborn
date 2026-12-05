package com.moakiee.thunderbolt.core.crafting.planner;

import java.lang.management.ManagementFactory;
import java.util.List;

/** Batched ordinary-order measurements; each invocation is an independent JVM. */
public final class CommonOrdersBench {
    private static volatile Object sink;
    private static String scenario;
    private static final com.sun.management.ThreadMXBean ALLOCATION =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private CommonOrdersBench() {}

    public static void main(String[] args) {
        scenario = args.length == 0 ? null : args[0];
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
            var verify = CraftPlannerV2.planDetailed(midGraph, "L0", 1, new CraftPlannerV2.PlanningSession<>());
            if (!verify.plan().feasible() || verify.plan().itemsProcessed() != 2
                    || verify.plan().firings().size() != 1
                    || !verify.plan().grossDemand().equals(java.util.Map.of("L0", 1L, "L1", 1L))) {
                throw new AssertionError("unexpected mid-stock plan at depth " + depth);
            }
            measure("midstock-chain" + depth + "-probe", midGraph, "L0", 1, true);
        }
        measure("midstock-chain8-first", unitMidStockChain(8, 1), "L0", 1, false);
        measureSeries("midstock-chain8-probes4", unitMidStockChain(8, 4), 4);
        measureSeries("midstock-chain8-probes8", unitMidStockChainWithLeaf(8, 4, 4), 8);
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
        var session = reuse ? new CraftPlannerV2.PlanningSession<String>() : null;
        run(name, () -> {
            sink = CraftPlannerV2.planDetailed(graph, target, amount,
                    reuse ? session : new CraftPlannerV2.PlanningSession<>());
        }, 1);
    }

    private static void measureSeries(String name, CraftGraph<String> graph, int probes) {
        run(name, () -> {
            var session = new CraftPlannerV2.PlanningSession<String>();
            for (int i = 1; i <= probes; i++)
                sink = CraftPlannerV2.planDetailed(graph, "L0", i, session);
        }, probes);
    }

    private static void run(String name, Runnable operation, int probes) {
        if (scenario != null && !name.startsWith(scenario)) return;
        int batch = switch (name) {
            case "chain8-stock-first", "chain8-stock-probe" -> 200_000;
            case "chain8-probes4" -> 100_000;
            case "chain8-missing-probe" -> 20_000;
            case "chain8-probes8" -> 5_000;
            case "midstock-chain8-probe", "midstock-chain64-probe", "midstock-chain256-probe",
                    "midstock-chain8-first", "midstock-chain8-probes4", "midstock-chain8-probes8" -> 4_096;
            default -> 2_000;
        };
        long thread = Thread.currentThread().threadId();
        long warmupStarted = System.nanoTime();
        for (int group = 0; group < 10 || System.nanoTime() - warmupStarted < 500_000_000L; group++)
            for (int i = 0; i < batch; i++) operation.run();
        for (int group = -10; group < 15; group++) {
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
