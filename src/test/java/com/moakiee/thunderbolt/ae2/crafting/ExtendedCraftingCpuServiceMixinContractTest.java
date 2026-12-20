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
        String source = Files.readString(MIXIN);
        int call = source.indexOf("Lappeng/me/cluster/implementations/CraftingCPUCluster;submitJob");
        assertTrue(call >= 0, "unclaimed explicit targets can reach the native submit call");
        int start = source.lastIndexOf("@Inject(", call);
        int end = source.indexOf("@Inject(", call);
        String guard = source.substring(start, end);
        assertTrue(guard.contains("method = \"submitJob\"") && guard.contains("order = 1500"),
                "allow the owning add-on to claim its target before checking AE2's fallback");
        assertTrue(guard.contains("@Local CraftingCPUCluster selected")
                        && guard.contains("selected.getClass() == CraftingCPUCluster.class")
                        && guard.contains("PlanningMetadataStore.blocksNative(job)")
                        && guard.contains("cir.setReturnValue(CraftingSubmitResult.CPU_OFFLINE)"),
                "the actual native destination must refuse a restricted plan before withdrawal");
    }

    @Test
    void cpuAccountingHooksWrapMethodsInsteadOfFragileReturnInjections() throws Exception {
        String source = Files.readString(MIXIN);

        assertTrue(source.contains("@WrapMethod(method = \"insertIntoCpus\")"),
                "insertIntoCpus should wrap the method instead of relying on bytecode shift or local ordinals");
        assertTrue(source.contains("@WrapMethod(method = \"getRequestedAmount\")"),
                "getRequestedAmount must wrap so cancellable RETURN injectors from other CPU addons cannot skip it");
        assertTrue(source.contains("@WrapMethod(method = \"hasCpu\")"),
                "hasCpu should compose through WrapMethod");
    }
}
