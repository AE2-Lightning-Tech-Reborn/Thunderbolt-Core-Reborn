package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class MaterialDagReplayCancellationTest {
    @Test void directCertificateStopsWithinAWideByproductRow() {
        checkCancellation(false, false);
    }

    @Test void publicPlannerStopsWithinAWideByproductCertificate() {
        checkCancellation(true, false);
    }

    @Test void directCertificateStopsWithinAWideTopologicalFanout() {
        checkCancellation(false, true);
    }

    @Test void publicPlannerStopsWithinAWideTopologicalFanout() {
        checkCancellation(true, true);
    }

    private static void checkCancellation(boolean publicEntry, boolean topology) {
        int width = 4096;
        var probe = new Probe(width);
        var target = new Key(-1, probe);
        var product = new Key(-2, probe);
        var intermediate = new Key(-3, probe);
        var credit = new Key(-4, probe);
        var rawA = new Key(-5, probe);
        var rawB = new Key(-6, probe);
        var sideOutputs = new ArrayList<CraftOutput<Key>>();
        for (int i = 0; i < width; i++) sideOutputs.add(CraftOutput.of(new Key(i, probe), 1));
        // Reduced from material-DAG fixture 4192. The unused reverse route exposes the core
        // certificate path; unused target side outputs preserve its original executable vector.
        var reverse = new CraftPattern<>(intermediate, 1, List.of(CraftInput.of(product, 1)), null);
        var producer = new CraftPattern<>(product, 1, List.of(CraftInput.of(rawA, 1),
                CraftInput.of(rawB, 1), CraftInput.of(intermediate, 1)), List.of(CraftOutput.of(credit, 2)), null);
        var root = new CraftPattern<>(target, 1, List.of(CraftInput.of(credit, 1), CraftInput.of(product, 1)),
                sideOutputs, null);
        var graph = CraftGraph.<Key>builder().stock(rawA, 1).stock(rawB, 2).stock(intermediate, 2).stock(product, 1)
                .pattern(reverse).pattern(producer).pattern(root).build();
        var firings = Map.of(producer, 1L, root, 1L);
        var expectedStock = Map.of(rawA, 1L, rawB, 1L, intermediate, 1L);
        Supplier<CraftPlan<Key>> solve = () -> publicEntry ? CraftPlannerV2.plan(graph, target, 1)
                : MaterialDagReplay.tryPlan(graph, firings, target, 1);
        var fanout = new FanoutProbe();
        CraftPlan<Key> healthy;
        try (var ignored = PlanningCancellation.bind(fanout)) {
            healthy = solve.get();
        }
        assertNotNull(healthy);
        assertTrue(healthy.feasible());
        assertEquals(firings, healthy.firings());
        assertEquals(expectedStock, healthy.usedStock());

        try {
            if (topology) {
                assertTrue(fanout.checks >= width / 128, "a wide node must check throughout its edge list");
                fanout.checks = 0;
                fanout.armed = true;
                try (var ignored = PlanningCancellation.bind(fanout)) {
                    assertThrows(CancellationException.class, solve::get);
                }
                assertEquals(2, fanout.checks, "the next checkpoint must still be inside the fanout");
            } else {
                probe.armed = true;
                assertThrows(CancellationException.class, solve::get);
                assertTrue(probe.triggered, "the public route must actually enter the material certificate");
                assertTrue(probe.distinct > 0 && probe.distinct < 256,
                        () -> "visited " + probe.distinct + " side-output keys after cancellation");
            }
        } finally {
            probe.armed = false;
            Thread.interrupted();
        }
        assertEquals(firings, healthy.firings());
        assertEquals(expectedStock, healthy.usedStock());
    }

    // Topology now follows direct node links and never hashes the item keys.
    private static final class FanoutProbe implements PlanningAttemptContext {
        private final StackWalker walker = StackWalker.getInstance();
        int checks;
        boolean armed;

        public void checkpoint() {
            boolean inFanout = walker.walk(frames -> frames.anyMatch(f ->
                    f.getClassName().endsWith("MaterialDagReplay$Node") && f.getMethodName().equals("releaseSuccessors")));
            if (inFanout) checks++;
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (armed && inFanout) Thread.currentThread().interrupt();
        }

        public long deadlineNanos() { return Long.MAX_VALUE; }
        public void report(PlanningDiagnosticSnapshot snapshot) {}
    }

    private static final class Probe {
        final boolean[] visited;
        boolean armed, triggered;
        int distinct;

        Probe(int width) { visited = new boolean[width]; }

        void observe(int id) {
            if (!armed || id < 0) return;
            if (!triggered && id == 0 && StackWalker.getInstance().walk(frames -> frames.anyMatch(f ->
                    f.getClassName().endsWith("MaterialDagReplay") && f.getMethodName().equals("tryPlan")))) {
                triggered = true;
                Thread.currentThread().interrupt();
            }
            if (triggered && !visited[id]) { visited[id] = true; distinct++; }
        }
    }

    private record Key(int id, Probe probe) {
        @Override public int hashCode() { probe.observe(id); return id; }
    }
}
