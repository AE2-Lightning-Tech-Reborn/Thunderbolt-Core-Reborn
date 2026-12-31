package com.moakiee.thunderbolt.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltV2PlanningEngine;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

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
    void neoEcoCanTargetCreateSessionDirectlyOnV2() throws NoSuchMethodException {
        // A superclass-only implementation is callable, but not a V2 injection point.
        var method = ThunderboltV2PlanningEngine.class.getDeclaredMethod(
                "createSession", PlanningRequest.class, Object.class, PlanningAttemptContext.class);
        assertEquals(PlanningEngineSession.class, method.getReturnType());
        assertTrue(java.lang.reflect.Modifier.isPublic(method.getModifiers()));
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

    @Test
    void mixinBytecodeDoesNotInvokeMethodsOnArrayOwners() throws Exception {
        String config = Files.readString(CONFIG_PATH);
        Set<String> declared = extractSectionEntries(config, "mixins");
        declared.addAll(extractSectionEntries(config, "client"));

        List<String> violations = new ArrayList<>();
        ClassLoader loader = getClass().getClassLoader();
        for (String relative : declared) {
            String resource = "com/moakiee/thunderbolt/mixin/" + relative.replace('.', '/') + ".class";
            try (InputStream in = loader.getResourceAsStream(resource)) {
                assertNotNull(in, () -> "Missing compiled mixin class resource: " + resource);
                new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(
                            int access, String methodName, String methodDesc, String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(
                                    int opcode, String owner, String name, String descriptor, boolean isInterface) {
                                if (owner.startsWith("[")) {
                                    violations.add(relative + "#" + methodName + " -> " + owner + "::" + name + descriptor);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            }
        }

        assertTrue(
                violations.isEmpty(),
                () -> "Mixin 0.8.5 fails with ClassInfo.forName NPE on array-owner method calls: " + violations);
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
