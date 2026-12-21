package com.moakiee.thunderbolt.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

final class MixinConfigIntegrityTest {
    private static final Path CONFIG_PATH = Path.of("src/main/resources/thunderbolt.mixins.json");
    private static final Path MIXIN_ROOT = Path.of("src/main/java/com/moakiee/thunderbolt/mixin");
    private static final Pattern STRING_ENTRY = Pattern.compile("\"([a-zA-Z0-9_.$]+)\"");

    @Test
    void everyDeclaredMixinExistsAndEveryMixinClassIsRegistered() throws Exception {
        String config = Files.readString(CONFIG_PATH);
        Set<String> declared = extractSectionEntries(config, "mixins");
        declared.addAll(extractSectionEntries(config, "client"));

        Set<String> discovered = new LinkedHashSet<>();
        try (var stream = Files.walk(MIXIN_ROOT)) {
            for (Path file : stream.filter(p -> p.toString().endsWith(".java")).toList()) {
                String name = file.getFileName().toString();
                if (name.equals("OptionalMixinSelector.java")
                        || name.equals("ThunderboltMixinConfigPlugin.java")) {
                    continue;
                }
                String relative = MIXIN_ROOT.relativize(file).toString()
                        .replace('\\', '.')
                        .replace('/', '.')
                        .replaceAll("\\.java$", "");
                discovered.add(relative);
                assertTrue(Files.readString(file).contains("@Mixin"),
                        () -> "Mixin source lacks @Mixin annotation: " + relative);
            }
        }

        assertEquals(discovered, declared,
                "thunderbolt.mixins.json entries must exactly match @Mixin classes under mixin package");

        for (String relative : declared) {
            Class<?> clazz = Class.forName(
                    "com.moakiee.thunderbolt.mixin." + relative,
                    false,
                    getClass().getClassLoader());
            assertNotNull(clazz, () -> "Declared mixin class could not be loaded: " + relative);
        }
    }

    @Test
    void optionalMixinSelectorOnlyReferencesRegisteredMixins() throws Exception {
        String config = Files.readString(CONFIG_PATH);
        Set<String> declaredSimpleNames = new LinkedHashSet<>();
        for (String entry : extractSectionEntries(config, "mixins")) {
            declaredSimpleNames.add(entry.substring(entry.lastIndexOf('.') + 1));
        }
        for (String entry : extractSectionEntries(config, "client")) {
            declaredSimpleNames.add(entry.substring(entry.lastIndexOf('.') + 1));
        }

        String selectorSource = Files.readString(MIXIN_ROOT.resolve("OptionalMixinSelector.java"));
        var entryPattern = Pattern.compile("Map\\.entry\\(\"([^\"]+)\",\\s*\"([^\"]+)\"\\)");
        var matcher = entryPattern.matcher(selectorSource);
        int count = 0;
        while (matcher.find()) {
            count++;
            String simpleName = matcher.group(1);
            assertTrue(declaredSimpleNames.contains(simpleName),
                    () -> "OptionalMixinSelector references unregistered mixin: " + simpleName);
        }
        assertTrue(count > 0, "Expected at least one optional mixin mapping");
    }

    private static Set<String> extractSectionEntries(String json, String section) {
        int key = json.indexOf("\"" + section + "\"");
        assertTrue(key >= 0, () -> "Missing section in thunderbolt.mixins.json: " + section);
        int start = json.indexOf('[', key);
        int end = json.indexOf(']', start);
        String body = json.substring(start + 1, end);
        Set<String> entries = new LinkedHashSet<>();
        var matcher = STRING_ENTRY.matcher(body);
        while (matcher.find()) {
            entries.add(matcher.group(1));
        }
        return entries;
    }
}
