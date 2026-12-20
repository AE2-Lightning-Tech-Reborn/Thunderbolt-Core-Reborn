package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.RouteCapacity.hasSelfReturnedSeed;
import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.DiagnosticsCollector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Partitions one prepared replay order and binds its cached topology to the current demand. */
final class LowWidthPartition<K> {
    /** Generic exact-flow gate; ordinary and individually wide components skip dense solving. */
    private static final int MAX_LOW_WIDTH_SEPARATOR = 12;
    /** Unsafe-but-validated byproduct balances may need a wider frontier than ordinary flow. */
    private static final int MAX_VALIDATED_BYPRODUCT_SEPARATOR = 36;
    // Larger sparse components may reduce to tiny exact kernels. The existing tableau/cell-work
    // gates still apply after integer presolve; this does not admit larger dense relaxations.
    private static final int[] EMPTY_COMPONENT_ITEMS = new int[0];
    static final int MAX_LOW_WIDTH_VARIABLES = 384;
    private static final int MAX_LOW_WIDTH_CONSTRAINTS = 512;

    private final PreparedGraph<K> preparedGraph;
    private final boolean materialDagProjection;
    private final DiagnosticsCollector diagnostics;

    LowWidthPartition(PreparedGraph<K> preparedGraph, boolean materialDagProjection,
            DiagnosticsCollector diagnostics) {
        this.preparedGraph = preparedGraph;
        this.materialDagProjection = materialDagProjection;
        this.diagnostics = diagnostics;
    }

    /**
     * Discovers independent ordinary-material conflict components in one topological sweep. A
     * reusable byproduct is another positive coefficient on its concrete item row: it joins decision
     * cones that can exchange that supply, but surplus never creates a demand of its own. Stateful
     * patterns disqualify only their local component; an unrelated byproduct or container no longer
     * disables exact solving for the whole AE2 network.
     */
    LowWidthAnalysis<K> analyze(
            ByproductSchedule<K> byproductSchedule,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> baselineFirings) {
        return analyze(byproductSchedule, target, amount, baselineFirings, -1);
    }

    @SuppressWarnings("unchecked")
    LowWidthAnalysis<K> analyze(
            ByproductSchedule<K> byproductSchedule, K target, long amount,
            Map<CraftPattern<K>, Long> baselineFirings, int coupledComponents) {
        if (preparedGraph.contendedOutputCount < 1 && !byproductSchedule.hasRelevantByproducts()
                && !preparedGraph.seedOrdered) {
            return null;
        }

        List<K> analysisOrder = byproductSchedule.order();
        int orderSize = analysisOrder.size();
        boolean reusePrepared = analysisOrder == preparedGraph.byproductSchedule.order()
                && preparedGraph.itemToId != null;
        Map<K, Integer> itemIdMap;
        boolean primitiveIds;
        List<CraftPattern<K>>[] replayPatterns = null;
        int[] replayToOrder = null;
        if (reusePrepared) {
            itemIdMap = preparedGraph.replayItemToId();
            primitiveIds = preparedGraph.replayItemToIdPrimitive();
            replayPatterns = preparedGraph.replayPatternsById();
            replayToOrder = preparedGraph.replayToOrderId();
            LowWidthTemplate<K> cachedTemplate = coupledComponents < 0
                    ? preparedGraph.coupledLowWidthTemplate
                    : preparedGraph.relaxedLowWidthTemplate;
            if (cachedTemplate != null
                    && cachedTemplate.matches(target, materialDagProjection, coupledComponents)) {
                return materializeLowWidthAnalysis(
                        cachedTemplate, byproductSchedule, itemIdMap, primitiveIds, target, amount, baselineFirings);
            }
        } else {
            primitiveIds = orderSize > PrimitiveMapOps.LARGE_THRESHOLD;
            itemIdMap = primitiveIds ? PrimitiveMapOps.newKeyIdMap(orderSize) : Maps.newHashMapWithExpectedSize(orderSize);
            if (primitiveIds) {
                for (int i = 0; i < orderSize; i++) PrimitiveMapOps.putKeyId(itemIdMap, analysisOrder.get(i), i);
            } else {
                for (int i = 0; i < orderSize; i++) itemIdMap.put(analysisOrder.get(i), i);
            }
        }

        boolean[] relaxedRaw = null;
        boolean hasRelaxedRaw = false;
        if (coupledComponents >= 0) {
            relaxedRaw = new boolean[orderSize];
            // A raw key may have one independent row in each relaxed component. Actual shared
            // extraction is checked later in the full vector; generated material still couples.
            for (int i = 0; i < orderSize; i++) {
                List<CraftPattern<K>> routes = replayPatterns != null
                        ? replayPatterns[i]
                        : preparedGraph.patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
                if (routes.isEmpty()) {
                    relaxedRaw[i] = true;
                    hasRelaxedRaw = true;
                }
            }
            if (hasRelaxedRaw) {
                for (int i = 0; i < orderSize; i++) {
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : preparedGraph.patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        var byproducts = routes.get(p).byproducts();
                        for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                            int sid = lookupId(itemIdMap, primitiveIds, byproducts.get(s).key());
                            if (sid >= 0) relaxedRaw[sid] = false;
                        }
                    }
                }
            }
        }

        int[] decisionById = null;
        int decisionCount = 0;
        LowWidthDecisions<K> cachedDecisions = reusePrepared ? preparedGraph.lowWidthDecisions : null;
        if (cachedDecisions != null && cachedDecisions.matches(target, materialDagProjection)) {
            decisionById = cachedDecisions.decisionById;
            decisionCount = cachedDecisions.decisionCount;
        } else {
            // Stock versus crafting is also a decision when crafting supplies a useful side output.
            // Include its primary consumer ancestors below the target: a stocked wrapper may need to
            // be remade to fund that producer. Independent sibling cones then remain separate exact
            // components instead of being merged merely because each item has only one recipe.
            boolean[] sideOutputChoices = null;
            if (byproductSchedule.hasRelevantByproducts()) {
                sideOutputChoices = new boolean[orderSize];
                for (int i = orderSize - 1; i >= 0; i--) {
                    PlanningCancellation.check();
                    K output = analysisOrder.get(i);
                    if (output.equals(target)) continue;
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : preparedGraph.patternsByOutput.getOrDefault(output, List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        var pattern = routes.get(p);
                        boolean choice = false;
                        var byproducts = pattern.byproducts();
                        for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                            if (byproductSchedule.models(pattern, byproducts.get(s).key())) {
                                choice = true;
                                break;
                            }
                        }
                        if (!choice) {
                            var inputs = pattern.inputs();
                            for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                                int iid = lookupId(itemIdMap, primitiveIds, inputs.get(s).key());
                                if (iid >= 0 && sideOutputChoices[iid]) {
                                    choice = true;
                                    break;
                                }
                            }
                        }
                        if (choice) {
                            sideOutputChoices[i] = true;
                            break;
                        }
                    }
                }
            }
            decisionById = new int[orderSize];
            Arrays.fill(decisionById, -1);
            // A bounded material-DAG candidate may need to remake a stocked ancestor to fund an
            // otherwise unneeded intermediate's useful side output. Include that ancestor's demand
            // in the same model; freezing it at the baseline would rule out a valid allocation.
            if (materialDagProjection) {
                int targetId = lookupId(itemIdMap, primitiveIds, target);
                if (targetId >= 0) decisionById[targetId] = decisionCount++;
            }
            for (int i = 0; i < orderSize; i++) {
                PlanningCancellation.check();
                if (decisionById[i] >= 0) continue;
                K output = analysisOrder.get(i);
                // Stock used as finished output can also be needed to start a self-returning route.
                // Keep that choice with its upstream materials: the stock-first baseline alone cannot
                // freeze their demand before ordered seed acquisition has decided whether to copy it.
                boolean seedStockChoice = false;
                if (preparedGraph.hasSelfReturnedSeeds && preparedGraph.graph.stock(output) > 0L) {
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : preparedGraph.patternsByOutput.getOrDefault(output, List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        if (hasSelfReturnedSeed(routes.get(p))) {
                            seedStockChoice = true;
                            break;
                        }
                    }
                }
                boolean contended = replayPatterns != null
                        ? preparedGraph.isContendedOutputByOrderId(replayToOrder == null ? i : replayToOrder[i], output)
                        : preparedGraph.isContendedOutput(output);
                if (contended || (sideOutputChoices != null && sideOutputChoices[i]) || seedStockChoice) {
                    decisionById[i] = decisionCount++;
                }
            }
            // A single material fork can still constrain another fixed branch through shared stock.
            // Solve it in the same global balance model instead of committing locally and replaying the
            // entire plan after a later sibling exposes the conflict.
            if (decisionCount == 0 && byproductSchedule.hasRelevantByproducts()) {
                // Even one recipe per item has an allocation choice: using stocked primary output can
                // suppress the recipe whose byproduct another branch needs. Model that shared request.
                int targetId = lookupId(itemIdMap, primitiveIds, target);
                if (targetId >= 0) decisionById[targetId] = decisionCount++;
            }
            PlanningCancellation.check();
            if (reusePrepared) {
                preparedGraph.lowWidthDecisions =
                        new LowWidthDecisions<>(target, materialDagProjection, decisionById, decisionCount);
            }
        }
        if (decisionCount == 0 && !byproductSchedule.hasRelevantByproducts()) {
            if (reusePrepared) {
                LowWidthTemplate<K> empty = LowWidthTemplate.empty(target, materialDagProjection, coupledComponents);
                if (coupledComponents < 0) preparedGraph.coupledLowWidthTemplate = empty;
                else preparedGraph.relaxedLowWidthTemplate = empty;
            }
            return null;
        }

        IntDisjointSet unions = new IntDisjointSet(decisionCount);
        int[] ownerById = new int[orderSize];
        Arrays.fill(ownerById, -1);
        Map<K, Integer> extraOwnerByItem = null;
        boolean hasByproducts = byproductSchedule.hasRelevantByproducts();
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            int owner = ownerById[i];
            int decision = decisionById[i];
            if (decision >= 0) {
                if (owner >= 0) {
                    unions.union(owner, decision);
                }
                owner = decision;
                ownerById[i] = decision;
            }
            if (owner < 0) {
                continue;
            }
            var routes = replayPatterns != null
                    ? replayPatterns[i]
                    : preparedGraph.patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
            for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                CraftPattern<K> pattern = routes.get(p);
                var inputs = pattern.inputs();
                for (int slot = 0, sSize = inputs.size(); slot < sSize; slot++) {
                    K key = inputs.get(slot).key();
                    int idx = lookupId(itemIdMap, primitiveIds, key);
                    if (idx >= 0) {
                        if (relaxedRaw == null || !relaxedRaw[idx]) {
                            int prev = ownerById[idx];
                            if (prev < 0) ownerById[idx] = owner;
                            else unions.union(prev, owner);
                        }
                    } else {
                        if (extraOwnerByItem == null) extraOwnerByItem = new HashMap<>();
                        unionItemOwner(extraOwnerByItem, unions, key, owner);
                    }
                }
                if (hasByproducts) {
                    var byproducts = pattern.byproducts();
                    for (int slot = 0, sSize = byproducts.size(); slot < sSize; slot++) {
                        K key = byproducts.get(slot).key();
                        if (byproductSchedule.models(pattern, key)) {
                            int idx = lookupId(itemIdMap, primitiveIds, key);
                            if (idx >= 0) {
                                int prev = ownerById[idx];
                                if (prev < 0) ownerById[idx] = owner;
                                else unions.union(prev, owner);
                            } else {
                                if (extraOwnerByItem == null) extraOwnerByItem = new HashMap<>();
                                unionItemOwner(extraOwnerByItem, unions, key, owner);
                            }
                        }
                    }
                }
            }
        }

        LowWidthTemplate<K> template = buildLowWidthTemplate(
                byproductSchedule,
                analysisOrder,
                orderSize,
                itemIdMap,
                primitiveIds,
                replayPatterns,
                relaxedRaw,
                hasRelaxedRaw,
                hasByproducts,
                decisionCount,
                unions,
                ownerById,
                target,
                coupledComponents);
        PlanningCancellation.check();
        if (reusePrepared) {
            if (coupledComponents < 0) preparedGraph.coupledLowWidthTemplate = template;
            else preparedGraph.relaxedLowWidthTemplate = template;
        }
        return materializeLowWidthAnalysis(
                template, byproductSchedule, itemIdMap, primitiveIds, target, amount, baselineFirings);
    }

    @SuppressWarnings("unchecked")
    private LowWidthTemplate<K> buildLowWidthTemplate(
            ByproductSchedule<K> byproductSchedule,
            List<K> analysisOrder,
            int orderSize,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            List<CraftPattern<K>>[] replayPatterns,
            boolean[] relaxedRaw,
            boolean hasRelaxedRaw,
            boolean hasByproducts,
            int decisionCount,
            IntDisjointSet unions,
            int[] ownerById,
            K target,
            int coupledComponents) {
        int[] rootToComp = new int[decisionCount];
        Arrays.fill(rootToComp, -1);
        int[] componentById = new int[orderSize];
        Arrays.fill(componentById, -1);
        int[] compItemCounts = new int[Math.min(decisionCount, orderSize)];
        int compCount = 0;
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            int owner = ownerById[i];
            if (owner < 0) {
                continue;
            }
            int root = unions.find(owner);
            int comp = rootToComp[root];
            if (comp < 0) {
                comp = compCount++;
                rootToComp[root] = comp;
                if (comp >= compItemCounts.length) {
                    compItemCounts = Arrays.copyOf(compItemCounts, compItemCounts.length * 2 + 1);
                }
            }
            componentById[i] = comp;
            compItemCounts[comp]++;
        }

        int[] routeCounts = null;
        if (coupledComponents >= 0) {
            if (compCount > coupledComponents) {
                routeCounts = countRelaxedRoutes(
                        analysisOrder, replayPatterns, componentById, compItemCounts, compCount);
            }
            if (routeCounts == null) {
                int peak = computeRejectedRelaxedPeakWidth(byproductSchedule, analysisOrder, itemIdMap,
                        primitiveIds, replayPatterns, componentById, compCount);
                return LowWidthTemplate.rejected(target, materialDagProjection, coupledComponents, peak);
            }
        }
        int[][] compItemIds = new int[compCount][];
        List<K>[] itemsByComp = (List<K>[]) new List<?>[compCount];
        int[] compFill = new int[compCount];
        for (int c = 0; c < compCount; c++) {
            compItemIds[c] = new int[compItemCounts[c]];
            itemsByComp[c] = new ArrayList<>(compItemCounts[c]);
        }
        for (int i = 0; i < orderSize; i++) {
            int comp = componentById[i];
            if (comp < 0) continue;
            compItemIds[comp][compFill[comp]++] = i;
            itemsByComp[comp].add(analysisOrder.get(i));
        }

        if (hasRelaxedRaw && !appendRelaxedInputs(
                analysisOrder, itemIdMap, primitiveIds, replayPatterns, relaxedRaw, compItemIds, itemsByComp)) {
            int peak = computeRejectedRelaxedPeakWidth(byproductSchedule, analysisOrder, itemIdMap,
                    primitiveIds, replayPatterns, componentById, compCount);
            return LowWidthTemplate.rejected(target, materialDagProjection, coupledComponents, peak);
        }

        List<CraftPattern<K>>[] patternsByComp = (List<CraftPattern<K>>[]) new List<?>[compCount];
        boolean[] supportedByComp = new boolean[compCount];
        boolean[] orderedValidationByComp = new boolean[compCount];
        boolean[] proofByComp = new boolean[compCount];
        Set<K> unsafeItems = byproductSchedule.unsafeItems();
        boolean hasUnsafe = !unsafeItems.isEmpty();
        boolean hasSuppressed = !preparedGraph.suppressedPositiveFeedbackOutputs.isEmpty();
        boolean hasBootstraps = !preparedGraph.feedbackSeedBootstraps.isEmpty();
        boolean hasConverters = !preparedGraph.feedbackSeedConverters.isEmpty();
        for (int c = 0; c < compCount; c++) {
            PlanningCancellation.check();
            int[] ids = compItemIds[c];
            List<CraftPattern<K>> componentPatterns = routeCounts == null
                    ? new ArrayList<>() : new ArrayList<>(routeCounts[c]);
            boolean supported = true;
            boolean orderedValidation = false;
            boolean exactProof = true;
            for (int idx = 0, idLen = ids.length; idx < idLen; idx++) {
                int itemId = ids[idx];
                K output = analysisOrder.get(itemId);
                if (hasUnsafe && unsafeItems.contains(output)) {
                    // Unsafe byproduct precedences are deliberately not credited. A solved vector is
                    // still sound, but failure of that conservative model is not an infeasibility proof;
                    // only the recursive executor may validate the resulting fixed firing vector.
                    orderedValidation = true;
                    exactProof = false;
                }
                List<CraftPattern<K>> outputPatterns = replayPatterns != null
                        ? replayPatterns[itemId]
                        : preparedGraph.patternsByOutput.getOrDefault(output, List.of());
                // One variable and one last-batch allowance per firing identity.
                outputPatterns = FixedPatternAllocation.distinctRoutes(outputPatterns);
                int pLen = outputPatterns.size();
                if (pLen == 0) continue;
                if (routeCounts == null) componentPatterns.addAll(outputPatterns);
                for (int p = 0; p < pLen; p++) {
                    CraftPattern<K> pattern = outputPatterns.get(p);
                    if (routeCounts != null) componentPatterns.add(pattern);
                    if (hasByproducts && byproductSchedule.hasSpeculativeByproduct(pattern)) {
                        orderedValidation = true;
                        exactProof = false;
                    }
                    if ((hasSuppressed && preparedGraph.suppressedPositiveFeedbackOutputs.containsKey(pattern))
                            || (hasBootstraps && preparedGraph.feedbackSeedBootstraps.containsKey(pattern))
                            || (hasConverters && preparedGraph.feedbackSeedConverters.containsKey(pattern))) {
                        orderedValidation = true;
                        exactProof = false;
                    }
                    if (pattern.hasStatefulInputs()) {
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            CraftInput<K> input = inputs.get(s);
                            if (input.returned()
                                    && input.uses() != CraftInput.INFINITE_USES) {
                                // Production durability chains are normalized to ordinary use-currency
                                // edges by FastCraftingPlanner. Keep the core finite-use fallback outside
                                // this matrix until it has its own ceil(x / uses) auxiliary variable.
                                supported = false;
                            }
                            if (input.returned() || input.remainder() != null
                                    || input.reusableStockSource() != null) {
                                orderedValidation = true;
                                exactProof = false;
                            }
                        }
                    }
                }
            }
            patternsByComp[c] = componentPatterns;
            supportedByComp[c] = supported;
            orderedValidationByComp[c] = orderedValidation;
            proofByComp[c] = exactProof;
        }

        List<K>[] frozenItemsByComp = (List<K>[]) new List<?>[compCount];
        List<CraftPattern<K>>[] frozenPatternsByComp = (List<CraftPattern<K>>[]) new List<?>[compCount];
        boolean[] hasComponentByproductsByComp = new boolean[compCount];
        int[] widths = new int[compCount];
        boolean[] hasSpeculativeByproductByComp = new boolean[compCount];
        boolean[] exactEligibleByComp = new boolean[compCount];
        int[] boundaryStamp = compCount > 0 ? new int[orderSize] : null;
        for (int c = 0; c < compCount; c++) {
            PlanningCancellation.check();
            List<K> items = itemsByComp[c];
            int[] ids = compItemIds[c];
            List<CraftPattern<K>> patterns = patternsByComp[c];
            int curStamp = c + 1;
            int boundarySize = 0;
            int width = 0;
            boolean hasSpeculativeByproduct = false;
            boolean hasComponentByproducts = false;
            for (int idx = 0, idLen = ids.length; idx < idLen; idx++) {
                int outId = ids[idx];
                if (boundaryStamp[outId] == curStamp) {
                    boundaryStamp[outId] = 0;
                    boundarySize--;
                }
                List<CraftPattern<K>> outPatterns = replayPatterns != null
                        ? replayPatterns[outId]
                        : preparedGraph.patternsByOutput.getOrDefault(analysisOrder.get(outId), List.of());
                for (int p = 0, pLen = outPatterns.size(); p < pLen; p++) {
                    CraftPattern<K> pattern = outPatterns.get(p);
                    var inputs = pattern.inputs();
                    for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                        int inId = lookupId(itemIdMap, primitiveIds, inputs.get(s).key());
                        if (inId >= 0) {
                            if (componentById[inId] == c && boundaryStamp[inId] != curStamp) {
                                boundaryStamp[inId] = curStamp;
                                boundarySize++;
                            }
                        }
                    }
                    if (hasByproducts) {
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K bpKey = byproducts.get(b).key();
                            if (byproductSchedule.models(pattern, bpKey)) {
                                int bpId = lookupId(itemIdMap, primitiveIds, bpKey);
                                if (bpId >= 0) {
                                    if (componentById[bpId] == c) {
                                        hasComponentByproducts = true;
                                        if (!hasSpeculativeByproduct
                                                && byproductSchedule.isSpeculative(pattern, bpKey)) {
                                            hasSpeculativeByproduct = true;
                                        }
                                        if (boundaryStamp[bpId] != curStamp) {
                                            boundaryStamp[bpId] = curStamp;
                                            boundarySize++;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (boundarySize > width) width = boundarySize;
            }
            boolean validatedByproductWidth = hasSpeculativeByproduct
                    && width <= MAX_VALIDATED_BYPRODUCT_SEPARATOR;
            // Ordinary balances are bounded by actual post-presolve tableau allocation and work.
            // A wide stock separator alone need not reject a small matrix or a sparse reduction.
            // Components needing ordered validation retain their narrower structural admission.
            boolean exactEligible = !patterns.isEmpty()
                    && supportedByComp[c]
                    && (width <= MAX_LOW_WIDTH_SEPARATOR || validatedByproductWidth
                            || !orderedValidationByComp[c])
                    && patterns.size() <= MAX_LOW_WIDTH_VARIABLES
                    && items.size() <= MAX_LOW_WIDTH_CONSTRAINTS;
            frozenItemsByComp[c] = List.copyOf(items);
            frozenPatternsByComp[c] = List.copyOf(patterns);
            hasComponentByproductsByComp[c] = hasComponentByproducts;
            widths[c] = width;
            hasSpeculativeByproductByComp[c] = hasSpeculativeByproduct;
            exactEligibleByComp[c] = exactEligible;
        }

        long optimisticCapacity = byproductSchedule.hasRelevantByproducts()
                ? Sat.SAT
                : (replayPatterns != null
                        ? optimisticTargetCapacityIndexed(analysisOrder, itemIdMap, primitiveIds, replayPatterns, target)
                        : optimisticTargetCapacity(analysisOrder, target));
        return new LowWidthTemplate<>(
                target,
                materialDagProjection,
                coupledComponents,
                false,
                -1,
                componentById,
                frozenItemsByComp,
                frozenPatternsByComp,
                hasComponentByproductsByComp,
                widths,
                hasSpeculativeByproductByComp,
                exactEligibleByComp,
                orderedValidationByComp,
                proofByComp,
                optimisticCapacity,
                List.copyOf(analysisOrder));
    }

    @SuppressWarnings("unchecked")
    private LowWidthAnalysis<K> materializeLowWidthAnalysis(
            LowWidthTemplate<K> template,
            ByproductSchedule<K> byproductSchedule,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> baselineFirings) {
        if (template.empty) {
            if (template.rejectedPeakWidth >= 0) {
                diagnostics.recordSeparatorWidth(template.rejectedPeakWidth);
            }
            return null;
        }
        int compCount = template.itemsByComp.length;
        int[] componentById = template.componentById;
        boolean hasByproducts = byproductSchedule.hasRelevantByproducts();

        // Firings outside a component are deterministic prefix work. Their consumption is fixed
        // boundary demand; reusable byproducts they emit are fixed boundary supply. Keeping these as
        // separate non-negative maps avoids signed saturation and makes unused excess harmless.
        Map<K, Long>[] externalDemandByComp = (Map<K, Long>[]) new Map<?, ?>[compCount];
        Map<K, Long>[] externalSupplyByComp = (Map<K, Long>[]) new Map<?, ?>[compCount];
        int targetId = lookupId(itemIdMap, primitiveIds, target);
        if (targetId >= 0) {
            int targetComp = componentById[targetId];
            if (targetComp >= 0) {
                Map<K, Long> dm = externalDemandByComp[targetComp];
                if (dm == null) externalDemandByComp[targetComp] = dm = new HashMap<>();
                dm.merge(target, amount, Sat::add);
            }
        }
        for (Map.Entry<CraftPattern<K>, Long> firing : baselineFirings.entrySet()) {
            PlanningCancellation.check();
            long times = firing.getValue();
            if (times <= 0) {
                continue;
            }
            CraftPattern<K> pattern = firing.getKey();
            int outId = lookupId(itemIdMap, primitiveIds, pattern.output());
            int outputComp = outId < 0 ? -1 : componentById[outId];
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                int inId = lookupId(itemIdMap, primitiveIds, input.key());
                if (inId >= 0) {
                    int inputComp = componentById[inId];
                    if (inputComp >= 0 && inputComp != outputComp) {
                        Map<K, Long> dm = externalDemandByComp[inputComp];
                        if (dm == null) externalDemandByComp[inputComp] = dm = new HashMap<>();
                        dm.merge(input.key(), input.unitsFor(times), Sat::add);
                    }
                }
            }
            if (hasByproducts) {
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    CraftOutput<K> byproduct = byproducts.get(b);
                    if (!byproductSchedule.reuses(pattern, byproduct.key())) {
                        continue;
                    }
                    int supId = lookupId(itemIdMap, primitiveIds, byproduct.key());
                    if (supId >= 0) {
                        int suppliedComp = componentById[supId];
                        if (suppliedComp >= 0 && suppliedComp != outputComp) {
                            Map<K, Long> sm = externalSupplyByComp[suppliedComp];
                            if (sm == null) externalSupplyByComp[suppliedComp] = sm = new HashMap<>();
                            sm.merge(byproduct.key(), Sat.mul(times, byproduct.amount()), Sat::add);
                        }
                    }
                }
            }
        }

        List<LowWidthComponent<K>> components = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            diagnostics.recordSeparatorWidth(template.widths[c]);
            Map<K, Long> extDemand = externalDemandByComp[c];
            Map<K, Long> extSupply = externalSupplyByComp[c];
            boolean hasCompByproducts = template.hasComponentByproducts[c];
            components.add(new LowWidthComponent<>(
                    template.itemsByComp[c],
                    template.patternsByComp[c],
                    extDemand == null ? Map.of() : Map.copyOf(extDemand),
                    extSupply == null ? Map.of() : Map.copyOf(extSupply),
                    hasCompByproducts,
                    hasCompByproducts ? byproductSchedule : null,
                    template.widths[c],
                    template.hasSpeculativeByproduct[c],
                    template.exactEligible[c],
                    template.orderedValidation[c],
                    template.exactProof[c]));
        }
        return new LowWidthAnalysis<>(
                List.copyOf(components), template.optimisticCapacity, template.analysisOrder);
    }

    private List<CraftPattern<K>> analysisPatterns(List<K> order, List<CraftPattern<K>>[] replay, int itemId) {
        return replay == null ? preparedGraph.patternsByOutput.getOrDefault(order.get(itemId), List.of()) : replay[itemId];
    }

    private int[] countRelaxedRoutes(List<K> order, List<CraftPattern<K>>[] replay,
            int[] componentById, int[] itemCounts, int componentCount) {
        for (int c = 0; c < componentCount; c++)
            if (itemCounts[c] > MAX_LOW_WIDTH_CONSTRAINTS) return null;
        int[] routeCounts = new int[componentCount];
        for (int item = 0; item < componentById.length; item++) {
            PlanningCancellation.check();
            int c = componentById[item];
            if (c >= 0 && (routeCounts[c] += analysisPatterns(order, replay, item).size()) > MAX_LOW_WIDTH_VARIABLES)
                return null;
        }
        return routeCounts;
    }

    private boolean appendRelaxedInputs(List<K> order, Map<K, Integer> itemIdMap, boolean primitiveIds,
            List<CraftPattern<K>>[] replay, boolean[] relaxedRaw, int[][] compItemIds, List<K>[] itemsByComp) {
        int[] rawStamp = new int[order.size()];
        for (int c = 0; c < compItemIds.length; c++) {
            PlanningCancellation.check();
            int[] ids = compItemIds[c];
            int[] extraIds = collectRelaxedInputs(order, itemIdMap, primitiveIds, replay, relaxedRaw, ids, rawStamp, c + 1);
            if (extraIds == null) return false;
            if (extraIds.length == 0) continue;
            int[] merged = Arrays.copyOf(ids, ids.length + extraIds.length);
            System.arraycopy(extraIds, 0, merged, ids.length, extraIds.length);
            compItemIds[c] = merged;
            for (int id : extraIds) itemsByComp[c].add(order.get(id));
        }
        return true;
    }

    private int[] collectRelaxedInputs(List<K> order, Map<K, Integer> itemIdMap, boolean primitiveIds,
            List<CraftPattern<K>>[] replay, boolean[] relaxedRaw, int[] items, int[] rawStamp, int stamp) {
        int availableRows = MAX_LOW_WIDTH_CONSTRAINTS - items.length;
        int[] extra = EMPTY_COMPONENT_ITEMS;
        int size = 0;
        for (int item : items) {
            PlanningCancellation.check();
            var routes = analysisPatterns(order, replay, item);
            for (int route = 0, routeCount = routes.size(); route < routeCount; route++) {
                var inputs = routes.get(route).inputs();
                for (int slot = 0, inputCount = inputs.size(); slot < inputCount; slot++) {
                    int id = lookupId(itemIdMap, primitiveIds, inputs.get(slot).key());
                    if (id < 0 || !relaxedRaw[id] || rawStamp[id] == stamp) continue;
                    if (size == availableRows) return null;
                    if (size == extra.length) extra = Arrays.copyOf(extra, Math.min(availableRows, size * 2 + 8));
                    extra[size++] = id;
                    rawStamp[id] = stamp;
                }
            }
        }
        return size == extra.length ? extra : Arrays.copyOf(extra, size);
    }

    private int computeRejectedRelaxedPeakWidth(ByproductSchedule<K> schedule, List<K> order,
            Map<K, Integer> itemIdMap, boolean primitiveIds, List<CraftPattern<K>>[] replay,
            int[] componentById, int componentCount) {
        // Filtering the analysis order by component gives the same separator sweep. Relaxed raw
        // leaves have no output routes and never enter the separator.
        int[] boundaryStamp = new int[order.size()];
        int[] boundarySize = new int[componentCount];
        int peak = 0;
        for (int item = 0; item < componentById.length; item++) {
            PlanningCancellation.check();
            int c = componentById[item];
            if (c < 0) continue;
            int stamp = c + 1;
            int width = boundarySize[c];
            if (boundaryStamp[item] == stamp) {
                boundaryStamp[item] = 0;
                width--;
            }
            var routes = analysisPatterns(order, replay, item);
            for (int route = 0, routeCount = routes.size(); route < routeCount; route++) {
                width += markRelaxedSeparator(routes.get(route), schedule, itemIdMap, primitiveIds,
                        componentById, boundaryStamp, stamp);
            }
            boundarySize[c] = width;
            peak = Math.max(peak, width);
        }
        return peak;
    }

    private int markRelaxedSeparator(CraftPattern<K> pattern, ByproductSchedule<K> schedule,
            Map<K, Integer> itemIdMap, boolean primitiveIds, int[] componentById, int[] boundaryStamp, int stamp) {
        int added = 0;
        var inputs = pattern.inputs();
        for (int s = 0, size = inputs.size(); s < size; s++)
            added += markSeparatorKey(inputs.get(s).key(), itemIdMap, primitiveIds, componentById, boundaryStamp, stamp);
        var byproducts = pattern.byproducts();
        for (int s = 0, size = byproducts.size(); s < size; s++) {
            K key = byproducts.get(s).key();
            if (schedule.models(pattern, key))
                added += markSeparatorKey(key, itemIdMap, primitiveIds, componentById, boundaryStamp, stamp);
        }
        return added;
    }

    private int markSeparatorKey(K key, Map<K, Integer> itemIdMap, boolean primitiveIds,
            int[] componentById, int[] boundaryStamp, int stamp) {
        int id = lookupId(itemIdMap, primitiveIds, key);
        if (id < 0 || componentById[id] + 1 != stamp || boundaryStamp[id] == stamp) return 0;
        boundaryStamp[id] = stamp;
        return 1;
    }

    private static <K> void unionItemOwner(
            Map<K, Integer> ownerByItem,
            IntDisjointSet unions,
            K item,
            int owner) {
        Integer existing = ownerByItem.putIfAbsent(item, owner);
        if (existing != null) {
            unions.union(owner, existing);
        }
    }

    /** Safe route-summing upper bound; shared stock is deliberately counted more than once. */
    private long optimisticTargetCapacity(List<K> order, K target) {
        Map<K, Long> optimistic = new HashMap<>(order.size() * 2);
        for (int i = order.size() - 1; i >= 0; i--) {
            K output = order.get(i);
            long total = preparedGraph.graph.stock(output);
            var patterns = preparedGraph.patternsByOutput.getOrDefault(output, List.of());
            for (int p = 0; p < patterns.size(); p++) {
                CraftPattern<K> pattern = patterns.get(p);
                long firings = Sat.SAT;
                var inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    long available = optimistic.getOrDefault(
                            input.key(), preparedGraph.graph.stock(input.key()));
                    firings = Math.min(
                            firings,
                            input.firingsFrom(available));
                    if (firings == 0) {
                        break;
                    }
                }
                total = Sat.add(total, Sat.mul(firings, pattern.outputAmount()));
            }
            optimistic.put(output, total);
        }
        return optimistic.getOrDefault(target, preparedGraph.graph.stock(target));
    }

    private long optimisticTargetCapacityIndexed(
            List<K> order,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            List<CraftPattern<K>>[] replayPatterns,
            K target) {
        int orderSize = order.size();
        long[] optimistic = new long[orderSize];
        boolean[] computed = new boolean[orderSize];
        for (int i = orderSize - 1; i >= 0; i--) {
            K output = order.get(i);
            long total = preparedGraph.graph.stock(output);
            List<CraftPattern<K>> patterns = replayPatterns[i];
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                CraftPattern<K> pattern = patterns.get(p);
                long firings = Sat.SAT;
                var inputs = pattern.inputs();
                for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    int inId = lookupId(itemIdMap, primitiveIds, input.key());
                    long available = (inId >= 0 && computed[inId])
                            ? optimistic[inId]
                            : preparedGraph.graph.stock(input.key());
                    firings = Math.min(firings, input.firingsFrom(available));
                    if (firings == 0) {
                        break;
                    }
                }
                total = Sat.add(total, Sat.mul(firings, pattern.outputAmount()));
            }
            optimistic[i] = total;
            computed[i] = true;
        }
        int tid = lookupId(itemIdMap, primitiveIds, target);
        return (tid >= 0 && computed[tid]) ? optimistic[tid] : preparedGraph.graph.stock(target);
    }

    record LowWidthAnalysis<K>(
            List<LowWidthComponent<K>> components,
            long optimisticTargetCapacity,
            List<K> replayOrder) {
    }

    static final class LowWidthComponent<K> {
        private final List<K> items;
        private final List<CraftPattern<K>> patterns;
        private final Map<K, Long> externalDemand;
        private final Map<K, Long> externalSupply;
        private final boolean hasComponentByproducts;
        private final ByproductSchedule<K> byproductSchedule;
        private Map<CraftPattern<K>, Set<K>> reusableByproducts;
        private final int separatorWidth;
        private final boolean hasSpeculativeByproducts;
        private final boolean exactSolverEligible;
        private final boolean requiresOrderedValidation;
        private final boolean infeasibilityProof;

        private LowWidthComponent(
                List<K> items,
                List<CraftPattern<K>> patterns,
                Map<K, Long> externalDemand,
                Map<K, Long> externalSupply,
                boolean hasComponentByproducts,
                ByproductSchedule<K> byproductSchedule,
                int separatorWidth,
                boolean hasSpeculativeByproducts,
                boolean exactSolverEligible,
                boolean requiresOrderedValidation,
                boolean infeasibilityProof) {
            this.items = items;
            this.patterns = patterns;
            this.externalDemand = externalDemand;
            this.externalSupply = externalSupply;
            this.hasComponentByproducts = hasComponentByproducts;
            this.byproductSchedule = byproductSchedule;
            this.separatorWidth = separatorWidth;
            this.hasSpeculativeByproducts = hasSpeculativeByproducts;
            this.exactSolverEligible = exactSolverEligible;
            this.requiresOrderedValidation = requiresOrderedValidation;
            this.infeasibilityProof = infeasibilityProof;
        }

        List<K> items() { return items; }
        List<CraftPattern<K>> patterns() { return patterns; }
        Map<K, Long> externalDemand() { return externalDemand; }
        Map<K, Long> externalSupply() { return externalSupply; }
        int separatorWidth() { return separatorWidth; }
        boolean hasSpeculativeByproducts() { return hasSpeculativeByproducts; }
        boolean exactSolverEligible() { return exactSolverEligible; }
        boolean requiresOrderedValidation() { return requiresOrderedValidation; }
        boolean infeasibilityProof() { return infeasibilityProof; }

        boolean reusesByproduct(CraftPattern<K> pattern, K key) {
            if (!hasComponentByproducts) return false;
            Map<CraftPattern<K>, Set<K>> map = reusableByproducts;
            if (map == null) {
                map = buildComponentByproducts();
                reusableByproducts = map;
            }
            Set<K> keys = map.get(pattern);
            return keys != null && keys.contains(key);
        }

        private Map<CraftPattern<K>, Set<K>> buildComponentByproducts() {
            Set<K> itemSet = Sets.newHashSetWithExpectedSize(items.size());
            itemSet.addAll(items);
            IdentityHashMap<CraftPattern<K>, Set<K>> map = new IdentityHashMap<>();
            boolean needsFreeze = false;
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                CraftPattern<K> pattern = patterns.get(p);
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    K bpKey = byproducts.get(b).key();
                    if (byproductSchedule.models(pattern, bpKey) && itemSet.contains(bpKey)) {
                        needsFreeze |= ByproductSchedule.addByproductKey(map, pattern, bpKey);
                    }
                }
            }
            return ByproductSchedule.freezeByproductMap(map, needsFreeze);
        }

        boolean reusesByproducts() {
            // Supply emitted by a deterministic pattern just outside this component is still
            // byproduct-sensitive: the fixed vector is valid only if full ordered validation can
            // actually expose that boundary credit before this component consumes it.
            return hasComponentByproducts || !externalSupply.isEmpty();
        }
    }

    /** Cached decision nodes shared by coupled and raw-stock-relaxed low-width passes. */
    static final class LowWidthDecisions<K> {
        final K target;
        final boolean materialDagProjection;
        final int[] decisionById;
        final int decisionCount;

        LowWidthDecisions(K target, boolean materialDagProjection, int[] decisionById, int decisionCount) {
            this.target = target;
            this.materialDagProjection = materialDagProjection;
            this.decisionById = decisionById;
            this.decisionCount = decisionCount;
        }

        boolean matches(K queryTarget, boolean queryProjection) {
            return this.materialDagProjection == queryProjection && this.target.equals(queryTarget);
        }
    }

    /** Static per-(PreparedGraph, target, projection, mode) component partition; reused across amount probes. */
    static final class LowWidthTemplate<K> {
        final K target;
        final boolean materialDagProjection;
        final int coupledComponents;
        final boolean empty;
        final int rejectedPeakWidth;
        final int[] componentById;
        final List<K>[] itemsByComp;
        final List<CraftPattern<K>>[] patternsByComp;
        final boolean[] hasComponentByproducts;
        final int[] widths;
        final boolean[] hasSpeculativeByproduct;
        final boolean[] exactEligible;
        final boolean[] orderedValidation;
        final boolean[] exactProof;
        final long optimisticCapacity;
        final List<K> analysisOrder;

        LowWidthTemplate(
                K target,
                boolean materialDagProjection,
                int coupledComponents,
                boolean empty,
                int rejectedPeakWidth,
                int[] componentById,
                List<K>[] itemsByComp,
                List<CraftPattern<K>>[] patternsByComp,
                boolean[] hasComponentByproducts,
                int[] widths,
                boolean[] hasSpeculativeByproduct,
                boolean[] exactEligible,
                boolean[] orderedValidation,
                boolean[] exactProof,
                long optimisticCapacity,
                List<K> analysisOrder) {
            this.target = target;
            this.materialDagProjection = materialDagProjection;
            this.coupledComponents = coupledComponents;
            this.empty = empty;
            this.rejectedPeakWidth = rejectedPeakWidth;
            this.componentById = componentById;
            this.itemsByComp = itemsByComp;
            this.patternsByComp = patternsByComp;
            this.hasComponentByproducts = hasComponentByproducts;
            this.widths = widths;
            this.hasSpeculativeByproduct = hasSpeculativeByproduct;
            this.exactEligible = exactEligible;
            this.orderedValidation = orderedValidation;
            this.exactProof = exactProof;
            this.optimisticCapacity = optimisticCapacity;
            this.analysisOrder = analysisOrder;
        }

        static <K> LowWidthTemplate<K> empty(K target, boolean materialDagProjection, int coupledComponents) {
            return new LowWidthTemplate<>(target, materialDagProjection, coupledComponents,
                    true, -1, null, null, null, null, null, null, null, null, null, 0L, List.of());
        }

        static <K> LowWidthTemplate<K> rejected(
                K target, boolean materialDagProjection, int coupledComponents, int peakWidth) {
            return new LowWidthTemplate<>(target, materialDagProjection, coupledComponents,
                    true, peakWidth, null, null, null, null, null, null, null, null, null, 0L, List.of());
        }

        boolean matches(K queryTarget, boolean queryProjection, int queryCoupledComponents) {
            return this.coupledComponents == queryCoupledComponents
                    && this.materialDagProjection == queryProjection
                    && this.target.equals(queryTarget);
        }
    }

    /** Tiny union-find used only during the O(V+E) conflict-component discovery pass. */
    private static final class IntDisjointSet {
        private final int[] parent;
        private final byte[] rank;

        private IntDisjointSet(int size) {
            parent = new int[size];
            rank = new byte[size];
            for (int i = 0; i < size; i++) {
                parent[i] = i;
            }
        }

        private int find(int value) {
            int root = value;
            while (parent[root] != root) {
                root = parent[root];
            }
            while (parent[value] != value) {
                int next = parent[value];
                parent[value] = root;
                value = next;
            }
            return root;
        }

        private void union(int left, int right) {
            int leftRoot = find(left);
            int rightRoot = find(right);
            if (leftRoot == rightRoot) {
                return;
            }
            if (rank[leftRoot] < rank[rightRoot]) {
                parent[leftRoot] = rightRoot;
            } else if (rank[leftRoot] > rank[rightRoot]) {
                parent[rightRoot] = leftRoot;
            } else {
                parent[rightRoot] = leftRoot;
                rank[leftRoot]++;
            }
        }
    }
}
