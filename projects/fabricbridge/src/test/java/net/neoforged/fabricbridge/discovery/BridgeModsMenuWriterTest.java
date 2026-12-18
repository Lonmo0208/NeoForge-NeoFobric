package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Uses JVM system properties, so keep it out of parallel runs with other property users. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BridgeModsMenuWriterTest {
    @TempDir
    Path tempDir;

    private static FabricModInfo mod(String id, String name, String icon) {
        return new FabricModInfo(id, "1.2.3", "*", List.of(), List.of(), List.of(), List.of(), null,
                name, "desc", List.of("Alice", "Bob"), "MIT", "https://example.invalid", null, icon,
                List.of(), "");
    }

    private static Path jarWithIcon(Path jar) throws IOException {
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("icon.png"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
        return jar;
    }

    @Test
    void writesManifestWithEscapedFieldsAndResolvedIcons() throws IOException {
        var originalJar = tempDir.resolve("original.jar");
        var effectiveJar = jarWithIcon(tempDir.resolve("effective.jar"));
        var noIconJar = tempDir.resolve("no-icon.jar");
        Files.writeString(noIconJar, "placeholder");
        var mods = new LinkedHashMap<Path, FabricModInfo>();
        mods.put(originalJar, mod("demo", "Demo \"Quoted\"\\Mod", "icon.png"));
        mods.put(tempDir.resolve("duplicate.jar"), mod("demo", "Duplicate ignored", null));
        mods.put(noIconJar, mod("other", "Other", "missing.png"));
        var realigned = Map.of(originalJar, effectiveJar);

        var previousActive = System.getProperty("neofobric.active");
        var previousForeign = System.getProperty("neofobric.allowForeignEntityData");
        var previousCount = System.getProperty("neofobric.fabricModCount");
        try {
            BridgeModsMenuWriter.writeModsMenuFile(tempDir, mods, realigned);

            var file = tempDir.resolve(".neofobric/mods-menu.json");
            var json = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(json.contains("\"id\":\"demo\""));
            assertTrue(json.contains("\"name\":\"Demo \\\"Quoted\\\"\\\\Mod\""));
            assertTrue(json.contains("\"icon\":\"icon.png\""));
            assertTrue(json.contains("\"root\":\"" + effectiveJar.toString().replace("\\", "\\\\") + "\""));
            assertTrue(json.contains("\"id\":\"other\""));
            assertTrue(json.contains("\"icon\":null"));
            assertFalse(json.contains("Duplicate ignored"));
            assertEquals("true", System.getProperty("neofobric.active"));
            assertEquals("true", System.getProperty("neofobric.allowForeignEntityData"));
            assertEquals("2", System.getProperty("neofobric.fabricModCount"));
        } finally {
            restore("neofobric.active", previousActive);
            restore("neofobric.allowForeignEntityData", previousForeign);
            restore("neofobric.fabricModCount", previousCount);
        }
    }

    @Test
    void jsonStringAndIconLookupCoverEdgeCases() throws IOException {
        assertEquals("null", BridgeModsMenuWriter.jsonString(null));
        assertEquals("\"a\\\"b\\\\c\\n\\r\\t\\u0001\"",
                BridgeModsMenuWriter.jsonString("a\"b\\c\n\r\t\u0001"));

        var jar = jarWithIcon(tempDir.resolve("icon.jar"));
        assertEquals("icon.png", BridgeModsMenuWriter.iconInJar(jar, "icon.png"));
        assertNull(BridgeModsMenuWriter.iconInJar(jar, "missing.png"));
        assertNull(BridgeModsMenuWriter.iconInJar(jar, null));
        assertNull(BridgeModsMenuWriter.iconInJar(jar, ""));
        assertNull(BridgeModsMenuWriter.iconInJar(tempDir.resolve("absent.jar"), "icon.png"));
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
