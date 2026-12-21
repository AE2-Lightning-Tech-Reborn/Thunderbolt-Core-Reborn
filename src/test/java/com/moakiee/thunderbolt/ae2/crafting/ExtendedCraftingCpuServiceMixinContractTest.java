package com.moakiee.thunderbolt.ae2.crafting;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

final class ExtendedCraftingCpuServiceMixinContractTest {
    private static final Path MIXIN = Path.of("src/main/java/com/moakiee/thunderbolt/mixin/ae2/crafting/"
            + "ExtendedCraftingCpuServiceMixin.java");

    @Test
    void automaticSelectionDoesNotOverrideExplicitThirdPartyCpu() throws Exception {
        String source = Files.readString(MIXIN);

        int automaticHook = source.indexOf(
                "private void thunderbolt$submitToAutomaticExtendedCpuCluster(");
        int nextHook = source.indexOf("    @Inject(", automaticHook);
        String automaticHookSource = source.substring(automaticHook, nextHook);

        var explicitTargetGuardMatcher = Pattern.compile(
                "if\\s*\\(target != null\\)\\s*\\{\\s*return;\\s*\\}")
                .matcher(automaticHookSource);
        int explicitTargetGuard = explicitTargetGuardMatcher.find()
                ? explicitTargetGuardMatcher.start()
                : -1;
        int extendedCpuLookup = automaticHookSource.indexOf(
                "thunderbolt$findSuitableExtendedCpuCluster(");

        assertTrue(automaticHook >= 0, "automatic extended CPU submission hook must exist");
        assertTrue(explicitTargetGuard >= 0, "explicit third-party CPU targets must bypass automatic selection");
        assertTrue(explicitTargetGuard < extendedCpuLookup,
                "the explicit-target guard must run before selecting an extended CPU");
    }

    @Test
    void nativeFallbackChecksTheSelectedCpuAfterThirdPartyHooks() throws Exception {
        Path guardMixin = Path.of("src/main/java/com/moakiee/thunderbolt/mixin/ae2/crafting/"
                + "NativeCraftingSubmitGuardMixin.java");
        String source = Files.readString(guardMixin);
        int call = source.indexOf("Lappeng/me/cluster/implementations/CraftingCPUCluster;submitJob");
        assertTrue(call >= 0, "unclaimed explicit targets can reach the native submit call");
        assertTrue(source.contains("priority = 1500") && source.contains("method = \"submitJob\""),
                "allow the owning add-on to claim its target before checking AE2's fallback");
        assertTrue(source.contains("@Local CraftingCPUCluster selected")
                        && source.contains("selected.getClass() == CraftingCPUCluster.class")
                        && source.contains("PlanningMetadataStore.blocksNative(job)")
                        && source.contains("cir.setReturnValue(CraftingSubmitResult.CPU_OFFLINE)"),
                "the actual native destination must refuse a restricted plan before withdrawal");
    }

    @Test
    void cpuAccountingHooksWrapMethodsInsteadOfFragileReturnInjections() throws Exception {
        String source = Files.readString(MIXIN);
        String insertMixin = Files.readString(Path.of(
                "src/main/java/com/moakiee/thunderbolt/mixin/ae2/crafting/ExtendedCraftingCpuInsertMixin.java"));

        assertTrue(insertMixin.contains("@WrapOperation(") && insertMixin.contains("insertIntoCpus"),
                "1.20.1 must wrap the CraftingServiceStorage caller to compose with AdvancedAE's overwrite");
        assertTrue(source.contains("@WrapMethod(method = \"getRequestedAmount\")"),
                "getRequestedAmount must wrap so cancellable RETURN injectors from other CPU addons cannot skip it");
        assertTrue(source.contains("@WrapMethod(method = \"hasCpu\")"),
                "hasCpu should compose through WrapMethod");
    }
}
