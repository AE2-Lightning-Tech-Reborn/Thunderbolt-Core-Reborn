package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.LowWidthPartition.MAX_LOW_WIDTH_VARIABLES;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import com.moakiee.thunderbolt.core.crafting.planner.LowWidthPartition.LowWidthComponent;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;
import com.moakiee.thunderbolt.core.crafting.planner.flow.IntegerResourceCuts;
import com.moakiee.thunderbolt.core.crafting.planner.flow.RawResourcePotential;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Builds and solves the integer balance model for a single material conflict component. */
final class LowWidthSolver<K> {
    private static final int MAX_LOW_WIDTH_INTEGER_NODES = 64;

    private final PreparedGraph<K> preparedGraph;
    private final BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget;

    LowWidthSolver(PreparedGraph<K> preparedGraph, BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget) {
        this.preparedGraph = preparedGraph;
        this.lowWidthWorkBudget = lowWidthWorkBudget;
    }

    record LowWidthSolve<K>(
            BoundedIntegerLinearSolver.Status status,
            Map<CraftPattern<K>, Long> firings,
            Set<CraftPattern<K>> decisionSupport,
            int integerNodes) {

        private static <K> LowWidthSolve<K> unsupported() {
            return unsupported(0);
        }

        private static <K> LowWidthSolve<K> unsupported(int nodes) {
            return new LowWidthSolve<>(
                    BoundedIntegerLinearSolver.Status.INVALID_INPUT, null, Set.of(), nodes);
        }
    }

    LowWidthSolve<K> solve(
            LowWidthComponent<K> model,
            List<Set<CraftPattern<K>>> noGoodSupports) {
        return solve(model, noGoodSupports, null);
    }

    LowWidthSolve<K> solve(LowWidthComponent<K> model,
            List<Set<CraftPattern<K>>> noGoodSupports, IntegerWitnessCache witnesses) {
        return solve(model, noGoodSupports, witnesses, false);
    }

    LowWidthSolve<K> solve(LowWidthComponent<K> model, List<Set<CraftPattern<K>>> noGoodSupports,
            IntegerWitnessCache witnesses, boolean propagationOnly) {
        int patternVariableCount = model.patterns().size();
        IdentityHashMap<CraftPattern<K>, Integer> patternVariable = new IdentityHashMap<>();
        Set<CraftPattern<K>> decisionPatterns =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (int variable = 0; variable < patternVariableCount; variable++) {
            CraftPattern<K> pattern = model.patterns().get(variable);
            patternVariable.put(pattern, variable);
            if (model.requiresOrderedValidation() && preparedGraph.isContendedOutput(pattern.output())) {
                decisionPatterns.add(pattern);
            }
        }
        Map<K, Integer> rowByItem = new HashMap<>(model.items().size() * 2);
        for (int row = 0; row < model.items().size(); row++) {
            rowByItem.put(model.items().get(row), row);
        }

        // Returned inputs are activation costs, not per-firing material coefficients. One binary z_p
        // says whether pattern p fires at all; one reserve per logical pool/key then represents the
        // largest reusable state that must exist before any member of that pool starts. Host-private
        // supply gets a separate variable so it can never leak into an ordinary material row.
        IdentityHashMap<CraftPattern<K>, Integer> activationByPattern = new IdentityHashMap<>();
        LinkedHashMap<SeedReserveKey<K>, SeedGroupModel<K>> seedGroups = new LinkedHashMap<>();
        int variableCount = patternVariableCount;
        boolean pureByproductMaterialComponent =
                isPureByproductMaterialComponent(model);
        boolean compactByproductFirstPass =
                pureByproductMaterialComponent && noGoodSupports.isEmpty();
        if (!compactByproductFirstPass) {
            for (CraftPattern<K> pattern : model.patterns()) {
                if (!decisionPatterns.contains(pattern)) continue;
                activationByPattern.put(pattern, variableCount++);
            }
        } else {
            // Batch primary support needs z_p even on the compact first solve:
            // minimumOwn(p) = outputAmount * x_p - (outputAmount - 1) * z_p.
            for (CraftPattern<K> pattern : model.patterns()) {
                if (!decisionPatterns.contains(pattern)) continue;
                if (pattern.outputAmount() != 1L) {
                    activationByPattern.put(pattern, variableCount++);
                }
            }
        }
        if (pureByproductMaterialComponent) {
            // Stock substitution is a decision even when an item has only one producer. Its
            // batch support must be constrained just like a contended route's primary demand.
            for (CraftPattern<K> pattern : model.patterns()) {
                if (pattern.outputAmount() > 1L && !activationByPattern.containsKey(pattern))
                    activationByPattern.put(pattern, variableCount++);
            }
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            for (CraftInput<K> input : pattern.inputs()) {
                if (!input.returned()) continue;
                if (input.uses() != CraftInput.INFINITE_USES) {
                    return LowWidthSolve.unsupported();
                }
                if (!activationByPattern.containsKey(pattern)) {
                    activationByPattern.put(pattern, variableCount++);
                }
            }
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            Integer activation = activationByPattern.get(pattern);
            if (activation == null) continue;
            for (CraftInput<K> input : pattern.inputs()) {
                if (!input.returned() || input.uses() != CraftInput.INFINITE_USES) continue;
                ReusableStockSource source = input.reusableStockSource();
                SeedReserveKey<K> key = source == null
                        ? new SeedReserveKey<>(input.key(), null, null)
                        : new SeedReserveKey<>(
                                input.key(), source.storageScope(), source.poolScope());
                SeedGroupModel<K> group = seedGroups.computeIfAbsent(
                        key, ignored -> new SeedGroupModel<>(key));
                group.requirements.add(new SeedActivation<>(pattern, input, activation));
                if (source != null) {
                    for (K actual : preparedGraph.graph.reusableStockCandidates(source, input.key())) {
                        group.acceptedHostKeys.add(actual);
                    }
                }
            }
        }
        for (SeedGroupModel<K> group : seedGroups.values()) {
            group.ordinaryReserveVariable = variableCount++;
            if (group.key.storageScope() != null) {
                group.hostReserveVariable = variableCount++;
            }
        }
        if (variableCount > MAX_LOW_WIDTH_VARIABLES) {
            return LowWidthSolve.unsupported();
        }

        List<BoundedIntegerLinearSolver.Constraint> constraints =
                new ArrayList<>(model.items().size() + 4 * variableCount);
        boolean sparseBalances = pureByproductMaterialComponent && variableCount >= 96;
        int rowCount = model.items().size();
        var coefficients = new LowWidthRows(rowCount, variableCount, sparseBalances);
        for (int row = 0; row < rowCount; row++) coefficients.allocate(row);
        var primaryDemandRows = pureByproductMaterialComponent
                ? new LowWidthRows(rowCount, variableCount, sparseBalances) : null;
        try {
            if (primaryDemandRows != null) {
                for (CraftPattern<K> pattern : model.patterns()) {
                    Integer row = rowByItem.get(pattern.output());
                    if (row == null) return LowWidthSolve.unsupported();
                    if (!primaryDemandRows.hasRow(row)) primaryDemandRows.allocate(row);
                }
            }
            for (int variable = 0; variable < patternVariableCount; variable++) {
                CraftPattern<K> pattern = model.patterns().get(variable);
                Integer outputRow = rowByItem.get(pattern.output());
                if (outputRow == null) {
                    return LowWidthSolve.unsupported();
                }
                coefficients.add(outputRow, variable, pattern.outputAmount());
                if (primaryDemandRows != null) {
                    primaryDemandRows.set(outputRow, variable, -pattern.outputAmount());
                    if (pattern.outputAmount() != 1L) {
                        Integer activation = activationByPattern.get(pattern);
                        if (activation == null) return LowWidthSolve.unsupported();
                        primaryDemandRows.add(outputRow, activation, pattern.outputAmount() - 1L);
                    }
                }
                for (CraftInput<K> input : pattern.inputs()) {
                    if (input.returned()) {
                        if (input.uses() != CraftInput.INFINITE_USES) {
                            return LowWidthSolve.unsupported();
                        }
                        continue;
                    }
                    Integer inputRow = rowByItem.get(input.key());
                    if (inputRow == null) {
                        return LowWidthSolve.unsupported();
                    }
                    long balance = coefficients.add(inputRow, variable, -input.amount());
                    if (primaryDemandRows != null) {
                        // The ordinary balance has the opposite sign before any byproduct credit.
                        // Check the sign change even for a row without a primary producer.
                        long demand = Math.negateExact(balance);
                        if (primaryDemandRows.hasRow(inputRow)) primaryDemandRows.set(inputRow, variable, demand);
                    }
                }
                for (CraftOutput<K> byproduct : pattern.byproducts()) {
                    if (!model.reusesByproduct(pattern, byproduct.key())) {
                        continue;
                    }
                    Integer byproductRow = rowByItem.get(byproduct.key());
                    if (byproductRow == null) {
                        return LowWidthSolve.unsupported();
                    }
                    coefficients.add(byproductRow, variable, byproduct.amount());
                }
            }

            // Before charging startup reserves, require enough net new material for the order.
            // The full balance below can also draw on hidden network seeds for startup.
            for (K key : preparedGraph.graph.seedOnlyKeys()) {
                Integer row = rowByItem.get(key);
                if (row == null) continue;
                long available = Sat.add(preparedGraph.graph.ordinaryStock(key),
                        model.externalSupply().getOrDefault(key, 0L));
                constraints.add(coefficients.constraint(row, model.externalDemand().getOrDefault(key, 0L) - available));
            }

            for (SeedGroupModel<K> group : seedGroups.values()) {
                Integer row = rowByItem.get(group.key.key());
                if (row != null) {
                    // Host-private seeds are intentionally absent from the ordinary reachable-item
                    // order when nothing can consume or produce their key on the network. In that
                    // case the startup constraint below still caps the ordinary reserve by physical
                    // stock, but no material-balance row needs to reserve it from another demand.
                    coefficients.add(row, group.ordinaryReserveVariable, -1L);
                }
            }
        } catch (ArithmeticException ignored) {
            return LowWidthSolve.unsupported();
        }

        for (int row = 0; row < model.items().size(); row++) {
            K item = model.items().get(row);
            long external = model.externalDemand().getOrDefault(item, 0L);
            long available = Sat.add(
                    preparedGraph.graph.stock(item), model.externalSupply().getOrDefault(item, 0L));
            long minimum;
            try {
                minimum = Math.subtractExact(external, available);
            } catch (ArithmeticException ignored) {
                return LowWidthSolve.unsupported();
            }
            constraints.add(coefficients.constraint(row, minimum));
        }

        addRawResourceCut(model, constraints, variableCount);

        // A route may not fire solely to manufacture a byproduct: each selected route receives at
        // least (times - 1) * outputAmount + 1 units of real primary demand. The activation term is
        // zero for unit recipes and accounts exactly for permitted batch-rounding surplus otherwise.
        if (primaryDemandRows != null) {
            for (int row = 0; row < rowCount; row++) {
                if (!primaryDemandRows.hasRow(row)) continue;
                K output = model.items().get(row);
                constraints.add(primaryDemandRows.constraint(row, -model.externalDemand().getOrDefault(output, 0L)));
            }
        }

        try {
            // Identity maps preserve recipe identity, not iteration order. Stable row order keeps
            // a bounded simplex search independent of JVM object allocation and identity hashes.
            for (CraftPattern<K> pattern : model.patterns()) {
                Integer activationVariable = activationByPattern.get(pattern);
                if (activationVariable == null) continue;
                Integer patternIndex = patternVariable.get(pattern);
                if (patternIndex == null) return LowWidthSolve.unsupported();

                int[] link = {patternIndex, activationVariable};
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, link, new long[] {-1L, Sat.SAT}, 0L));
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, link, new long[] {1L, -1L}, 0L));
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, new int[] {activationVariable}, new long[] {-1L}, -1L));
            }

            for (Set<CraftPattern<K>> rejectedSupport : noGoodSupports) {
                long[] noGood = new long[variableCount];
                int selected = 0;
                for (CraftPattern<K> pattern : model.patterns()) {
                    if (!decisionPatterns.contains(pattern)) continue;
                    Integer activation = activationByPattern.get(pattern);
                    if (activation == null) return LowWidthSolve.unsupported();
                    if (rejectedSupport.contains(pattern)) {
                        noGood[activation] = -1L;
                        selected++;
                    } else {
                        noGood[activation] = 1L;
                    }
                }
                // At least one decision bit must differ from the rejected execution vector.
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        noGood, 1L - selected));
            }

            Map<Object, List<Integer>> hostVariablesByStorage = new LinkedHashMap<>();
            for (SeedGroupModel<K> group : seedGroups.values()) {
                Set<CraftPattern<K>> consumers =
                        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                for (SeedActivation<K> requirement : group.requirements) {
                    consumers.add(requirement.pattern());
                    long activation = -requirement.input().amount();
                    if (group.hostReserveVariable >= 0) {
                        constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                                new int[] {requirement.activationVariable(), group.ordinaryReserveVariable,
                                        group.hostReserveVariable}, new long[] {activation, 1L, 1L}, 0L));
                    } else {
                        constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                                new int[] {requirement.activationVariable(), group.ordinaryReserveVariable},
                                new long[] {activation, 1L}, 0L));
                    }
                }

                // A seed may be made by an acyclic alternative or an already-safe byproduct producer,
                // but never by a pattern that itself needs this same seed pool. This is the startup
                // barrier that rejects `seed -> net +seed` with no physical initial state.
                long[] startup = new long[variableCount];
                startup[group.ordinaryReserveVariable] = -1L;
                for (int variable = 0; variable < patternVariableCount; variable++) {
                    CraftPattern<K> producer = model.patterns().get(variable);
                    if (consumers.contains(producer)) continue;
                    if (group.key.key().equals(producer.output())) {
                        startup[variable] = Math.addExact(
                                startup[variable], producer.outputAmount());
                    }
                    for (CraftOutput<K> byproduct : producer.byproducts()) {
                        if (group.key.key().equals(byproduct.key())
                                && model.reusesByproduct(producer, byproduct.key())) {
                            startup[variable] = Math.addExact(
                                    startup[variable], byproduct.amount());
                        }
                    }
                }
                long startupStock = Sat.add(
                        preparedGraph.graph.stock(group.key.key()),
                        model.externalSupply().getOrDefault(group.key.key(), 0L));
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        startup, -startupStock));

                if (group.hostReserveVariable >= 0) {
                    long hostCapacity = 0L;
                    for (K actual : group.acceptedHostKeys) {
                        hostCapacity = Sat.add(
                                hostCapacity,
                                preparedGraph.graph.reusableStock(group.key.storageScope(), actual));
                    }
                    constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                            new int[] {group.hostReserveVariable}, new long[] {-1L}, -hostCapacity));
                    hostVariablesByStorage
                            .computeIfAbsent(
                                    group.key.storageScope(), ignored -> new ArrayList<>())
                            .add(group.hostReserveVariable);
                }
            }

            // Different logical loop pools still compete for one physical host inventory. Per-route
            // accepted-key caps above plus this storage-wide cap are a cheap relaxation of fuzzy
            // matching; the existing exact max-flow and ordered validation remain final authority.
            for (Map.Entry<Object, List<Integer>> entry : hostVariablesByStorage.entrySet()) {
                long total = 0L;
                for (Map.Entry<ReusableStockKey<K>, Long> stock : preparedGraph.graph.reusableStock().entrySet()) {
                    if (entry.getKey().equals(stock.getKey().scope())) {
                        total = Sat.add(total, stock.getValue());
                    }
                }
                long[] storageCapacity = new long[variableCount];
                for (int variable : entry.getValue()) {
                    storageCapacity[variable] = -1L;
                }
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        storageCapacity, -total));
            }
        } catch (ArithmeticException ignored) {
            return LowWidthSolve.unsupported();
        }

        int nodeBudget = Math.min(
                MAX_LOW_WIDTH_INTEGER_NODES,
                Math.max(16, 2 * variableCount + 4 * model.separatorWidth()));
        BoundedIntegerLinearSolver.Result result;
        if (witnesses == null) {
            result = BoundedIntegerLinearSolver.solve(variableCount, constraints, Sat.SAT, nodeBudget, lowWidthWorkBudget);
        } else if (propagationOnly) {
            result = witnesses.tryPropagate(variableCount, constraints, Sat.SAT, nodeBudget, lowWidthWorkBudget);
            if (result == null) return LowWidthSolve.unsupported();
        } else {
            result = witnesses.solve(variableCount, constraints, Sat.SAT, nodeBudget, lowWidthWorkBudget);
        }
        if (!result.solved()) {
            return new LowWidthSolve<>(
                    result.status(), null, Set.of(), result.visitedNodes());
        }
        Map<CraftPattern<K>, Long> fired = new IdentityHashMap<>();
        Set<CraftPattern<K>> decisionSupport =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        long[] values = result.values();
        for (int i = 0; i < patternVariableCount; i++) {
            if (values[i] > 0L) {
                CraftPattern<K> pattern = model.patterns().get(i);
                fired.put(pattern, values[i]);
                if (decisionPatterns.contains(pattern)) {
                    decisionSupport.add(pattern);
                }
            }
        }
        return new LowWidthSolve<>(
                result.status(),
                fired,
                java.util.Collections.unmodifiableSet(decisionSupport),
                result.visitedNodes());
    }

    /**
     * A nonnegative weighted sum of material rows cancels economical internal production and exposes
     * the extra raw cost of competing routes. Tight inventories can then fix many route variables
     * before a dense LP is considered. Weights are merely a heuristic for a useful redundant row;
     * correctness comes from combining the actual balance rows, including their stock offsets.
     */
    private void addRawResourceCut(LowWidthComponent<K> model,
            List<BoundedIntegerLinearSolver.Constraint> balances, int variableCount) {
        Map<K, List<CraftPattern<K>>> producers = new HashMap<>();
        for (CraftPattern<K> pattern : model.patterns()) {
            if (!pattern.byproducts().isEmpty()) return;
            for (CraftInput<K> input : pattern.inputs()) {
                if (input.returned() || input.remainder() != null || input.reusableStockSource() != null) return;
            }
            producers.computeIfAbsent(pattern.output(), ignored -> new ArrayList<>()).add(pattern);
        }
        var costs = RawResourcePotential.weights(model.items(), producers);
        if (costs.isEmpty()) return;
        BigInteger[] weights = model.items().stream().map(costs::get).toArray(BigInteger[]::new);
        if (!lowWidthWorkBudget.tryConsume((long) weights.length * variableCount)) return;
        var cut = IntegerResourceCuts.weightedSum(balances, weights);
        if (cut != null) balances.add(cut);
    }

    /**
     * True for an exact component whose state is ordinary consumed material plus side outputs. Catalysts, returned containers, fuzzy reusable hosts and feedback
     * macros keep their established ordered-validation/replay semantics.
     */
    boolean isPureByproductMaterialComponent(LowWidthComponent<K> model) {
        if (!model.reusesByproducts()) {
            return false;
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            if (preparedGraph.suppressedPositiveFeedbackOutputs.containsKey(pattern)
                    || preparedGraph.feedbackSeedBootstraps.containsKey(pattern)
                    || preparedGraph.feedbackSeedConverters.containsKey(pattern)) {
                return false;
            }
            for (CraftInput<K> input : pattern.inputs()) {
                if (input.returned()
                        || input.remainder() != null
                        || input.reusableStockSource() != null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static final class LowWidthRows {
        private final long[][] dense;
        private final SparseCoefficientRow[] sparse;
        private final int variableCount;

        LowWidthRows(int rowCount, int variableCount, boolean sparse) {
            this.variableCount = variableCount;
            this.dense = sparse ? null : new long[rowCount][];
            this.sparse = sparse ? new SparseCoefficientRow[rowCount] : null;
        }

        void allocate(int row) {
            if (dense != null) dense[row] = new long[variableCount];
            else sparse[row] = new SparseCoefficientRow();
        }

        boolean hasRow(int row) {
            return dense != null ? dense[row] != null : sparse[row] != null;
        }

        long add(int row, int column, long delta) {
            if (dense == null) return sparse[row].update(column, delta, false);
            return dense[row][column] = Math.addExact(dense[row][column], delta);
        }

        void set(int row, int column, long value) {
            if (dense != null) dense[row][column] = value;
            else sparse[row].update(column, value, true);
        }

        BoundedIntegerLinearSolver.Constraint constraint(int row, long minimum) {
            return dense != null ? new BoundedIntegerLinearSolver.Constraint(dense[row], minimum)
                    : sparse[row].constraint(variableCount, minimum);
        }
    }

    private static final class SparseCoefficientRow {
        private int[] columns = new int[4];
        private long[] values = new long[4];
        private int size;

        long update(int column, long value, boolean replace) {
            int at;
            if (size == 0 || column > columns[size - 1]) at = -size - 1;
            else if (column == columns[size - 1]) at = size - 1;
            else at = Arrays.binarySearch(columns, 0, size, column);
            if (at >= 0) return values[at] = replace ? value : Math.addExact(values[at], value);
            if (value == 0) return 0;
            at = -at - 1;
            if (size == columns.length) {
                columns = Arrays.copyOf(columns, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            System.arraycopy(columns, at, columns, at + 1, size - at);
            System.arraycopy(values, at, values, at + 1, size - at);
            columns[at] = column;
            values[at] = value;
            size++;
            return value;
        }

        BoundedIntegerLinearSolver.Constraint constraint(int variables, long minimum) {
            int count = 0;
            for (int i = 0; i < size; i++) {
                if (values[i] == 0) continue;
                columns[count] = columns[i];
                values[count] = values[i];
                count++;
            }
            return BoundedIntegerLinearSolver.Constraint.sparse(variables,
                    Arrays.copyOf(columns, count), Arrays.copyOf(values, count), minimum);
        }
    }

    /** One reusable startup reserve in either ordinary network stock or a host-private loop pool. */
    private record SeedReserveKey<K>(K key, Object storageScope, Object poolScope) {
    }

    private record SeedActivation<K>(
            CraftPattern<K> pattern, CraftInput<K> input, int activationVariable) {
    }

    /** Mutable only while one low-width matrix is being compiled. */
    private static final class SeedGroupModel<K> {
        private final SeedReserveKey<K> key;
        private final List<SeedActivation<K>> requirements = new ArrayList<>();
        private final Set<K> acceptedHostKeys = new LinkedHashSet<>();
        private int ordinaryReserveVariable = -1;
        private int hostReserveVariable = -1;

        private SeedGroupModel(SeedReserveKey<K> key) {
            this.key = key;
        }
    }
}
