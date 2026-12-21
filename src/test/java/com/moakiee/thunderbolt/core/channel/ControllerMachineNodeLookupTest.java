package com.moakiee.thunderbolt.core.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class ControllerMachineNodeLookupTest {
    private static final class BaseController {
    }

    private static final class HighCapController {
    }

    private static final class OtherMachine {
    }

    private static final class AddonExtraMachine {
    }

    @Test
    void normalizedMachineClassesPreservesUpstreamAdditions() {
        List<Class<?>> upstream = List.of(
                OtherMachine.class,
                HighCapController.class,
                AddonExtraMachine.class);

        Set<Class<?>> normalized = ControllerMachineNodeLookup.normalizedMachineClasses(
                upstream,
                HighCapController.class::equals,
                BaseController.class);

        assertEquals(Set.of(OtherMachine.class, AddonExtraMachine.class, BaseController.class), normalized);
    }

    @Test
    void appendControllerNodesPreservesUpstreamNodesAndDeduplicates() {
        Map<Class<?>, List<String>> machines = Map.of(
                BaseController.class, List.of("vanilla"),
                HighCapController.class, List.of("hc-1", "shared"));

        List<String> combined = ControllerMachineNodeLookup.appendControllerNodes(
                List.of("vanilla", "addon-extra", "shared"),
                machines,
                HighCapController.class::equals);

        assertEquals(List.of("vanilla", "addon-extra", "shared", "hc-1"), combined);
    }
}
