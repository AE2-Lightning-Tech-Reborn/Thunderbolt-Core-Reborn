package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Indexed material equivalence with ordinary and excluded byproduct/container routes. */
public final class MaterialFootprintBench {
    private static volatile Object sink;
    private static final com.sun.management.ThreadMXBean ALLOCATION =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private MaterialFootprintBench() {}

    public static void main(String[] args) {
        String prefix = args.length == 0 ? "" : args[0];
        int hintMultiplier = args.length < 2 ? 1 : Integer.parseInt(args[1]);
        if (hintMultiplier <= 0) throw new IllegalArgumentException("hint multiplier must be positive");
        for (int outputs : new int[] {1, 8, 1_024, 8_192}) {
            for (int excluded : new int[] {0, 2, 4}) {
                String name = "footprint-" + outputs + "-excluded" + excluded;
                if (!name.startsWith(prefix)) continue;
                Fixture fixture = fixture(outputs, excluded, hintMultiplier);
                verify(fixture, outputs * (4 - excluded));
                // Give each reused graph a collected layout before timing. Low-allocation
                // cases otherwise retain young objects that the baseline has already moved.
                System.gc();
                int batch = switch (outputs) {
                    case 1 -> 100_000;
                    case 8 -> 50_000;
                    case 1_024 -> 500;
                    default -> 100;
                };
                long started = System.nanoTime();
                for (int group = 0; group < 12 || System.nanoTime() - started < 500_000_000L; group++) {
                    for (int i = 0; i < batch; i++) sink = fixture.build();
                }
                long thread = Thread.currentThread().getId();
                for (int group = -12; group < 15; group++) {
                    long bytes = ALLOCATION.getThreadAllocatedBytes(thread);
                    started = System.nanoTime();
                    for (int i = 0; i < batch; i++) sink = fixture.build();
                    long nanos = System.nanoTime() - started;
                    bytes = ALLOCATION.getThreadAllocatedBytes(thread) - bytes;
                    if (group >= 0) System.out.printf(java.util.Locale.ROOT,
                            "{\"scenario\":\"%s\",\"batch\":%d,\"operations\":%d,\"probes\":1,\"ns\":%.3f,\"bytes\":%.3f}%n",
                            name, group, batch, nanos / (double) batch, bytes / (double) batch);
                }
            }
        }
    }

    private static void verify(Fixture fixture, int expected) {
        var result = fixture.build();
        if (result.size() != expected) throw new AssertionError("unexpected classified route count");
        Integer common = null;
        for (var routes : fixture.patternsById) {
            for (var pattern : routes) {
                boolean ordinary = pattern.byproducts().isEmpty();
                if (result.containsKey(pattern) != ordinary) {
                    throw new AssertionError("unexpected route classification");
                }
                if (ordinary) {
                    Integer id = result.get(pattern);
                    if (common == null) common = id;
                    else if (!common.equals(id)) throw new AssertionError("equal routes differ");
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Fixture fixture(int outputs, int excluded, int hintMultiplier) {
        var builder = CraftGraph.<Integer>builder();
        var order = new ArrayList<Integer>(outputs + 2);
        var ids = Maps.<Integer, Integer>newHashMapWithExpectedSize(outputs + 2);
        var selected = Maps.<Integer, List<CraftPattern<Integer>>>newHashMapWithExpectedSize(outputs);
        List<CraftPattern<Integer>>[] patternsById = new List[outputs + 2];
        for (int key = 0; key < outputs + 2; key++) {
            order.add(key);
            ids.put(key, key);
            patternsById[key] = List.of();
        }
        for (int key = 0; key < outputs; key++) {
            var routes = new ArrayList<CraftPattern<Integer>>(4);
            for (int route = 0; route < 4; route++) {
                List<CraftInput<Integer>> inputs = List.of(CraftInput.of(outputs, 1));
                List<CraftOutput<Integer>> byproducts = List.of();
                if (route < excluded) {
                    if ((route & 1) == 0) byproducts = List.of(CraftOutput.of(outputs + 1, 1));
                    else inputs = List.of(CraftInput.consumedReturning(outputs, 1, outputs + 1));
                }
                var pattern = new CraftPattern<>(key, 1, inputs, byproducts, null);
                routes.add(pattern);
                builder.pattern(pattern);
            }
            patternsById[key] = List.copyOf(routes);
            selected.put(key, patternsById[key]);
        }
        return new Fixture(builder.build(), order, selected, ids, patternsById,
                Math.multiplyExact(outputs * 4, hintMultiplier));
    }

    private record Fixture(CraftGraph<Integer> graph, List<Integer> order,
            Map<Integer, List<CraftPattern<Integer>>> selected, Map<Integer, Integer> ids,
            List<CraftPattern<Integer>>[] patternsById, int patternCount) {
        Map<CraftPattern<Integer>, Integer> build() {
            return MaterialFootprintIndex.build(graph, order, selected, ids, patternsById, patternCount);
        }
    }
}
