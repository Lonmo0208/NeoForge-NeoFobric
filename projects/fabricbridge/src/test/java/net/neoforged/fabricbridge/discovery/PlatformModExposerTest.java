package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlatformModExposerTest {
    @TempDir
    Path tempDir;

    @Test
    void extractsTopLevelCustomObjectWithoutConfusingValueStrings() {
        assertEquals("\"a\":1,\"nested\":{\"b\":\"} still string\"}",
                PlatformModExposer.extractTopLevelCustomInner(
                        "{\"id\":\"demo\",\"custom\":{\"a\":1,\"nested\":{\"b\":\"} still string\"}},\"x\":2}"));
        assertEquals("\"a\":1",
                PlatformModExposer.extractTopLevelCustomInner(
                        "{\"value\":\"custom\",\"custom\":{\"a\":1}}"));
        assertEquals("\"quoted\":\"a\\\"b\",\"deep\":{\"x\":{\"y\":2}}",
                PlatformModExposer.extractTopLevelCustomInner(
                        "{\"custom\":{\"quoted\":\"a\\\"b\",\"deep\":{\"x\":{\"y\":2}}}}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"value\":\"custom\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"custom\":\"not-an-object\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"custom\": { }}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"id\":\"demo\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"custom\":{\"a\":1"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("not-json"));
    }

    @Test
    void sanitisesFabricVersionsForFml() {
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion(null));
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion("  "));
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion("${file.jarVersion}"));
        assertEquals("1.2.3+abc", PlatformModExposer.sanitizeFabricVersion("1.2.3+abc"));
        assertEquals("1-2", PlatformModExposer.sanitizeFabricVersion("1 2"));
        assertEquals("1-2", PlatformModExposer.sanitizeFabricVersion("1/2"));
    }

    @Test
    void readsCustomObjectFromJar() throws IOException {
        var jar = tempDir.resolve("mod.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("fabric.mod.json"));
            out.write("{\"id\":\"demo\",\"custom\":{\"tapestry\":{\"platform\":true}}}"
                    .getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertEquals("\"tapestry\":{\"platform\":true}", PlatformModExposer.readTopLevelCustomInner(jar));

        var noEntry = tempDir.resolve("other.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(noEntry))) {
            out.putNextEntry(new ZipEntry("fabric.mod.json"));
            out.write("{\"id\":\"other\"}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertNull(PlatformModExposer.readTopLevelCustomInner(noEntry));
        assertNull(PlatformModExposer.readTopLevelCustomInner(tempDir.resolve("missing.jar")));
    }

    @Test
    void writesMetadataOnlyPlatformJarWithCustomBlock() throws IOException {
        var target = tempDir.resolve("meta.jar");
        var exposed = new ArrayList<String>();
        PlatformModExposer.writePlatformModJar(target, "demo", "1.2.3", "Demo \"Mod\"",
                "\"tapestry\":{\"id\":\"demo\"}", null, exposed);

        assertEquals(1, exposed.size());
        assertEquals("demo 1.2.3", exposed.getFirst());
        try (var zip = new ZipFile(target.toFile())) {
            var names = zip.stream().map(ZipEntry::getName).toList();
            assertEquals(1, names.size());
            assertTrue(names.contains("fabric.mod.json"));
            var json = new String(BridgeFabricModLocator.readEntry(zip, zip.getEntry("fabric.mod.json")),
                    StandardCharsets.UTF_8);
            assertTrue(json.contains("\"id\":\"demo\""));
            assertTrue(json.contains("\"version\":\"1.2.3\""));
            assertTrue(json.contains("\"name\":\"Demo \\\"Mod\\\"\""));
            assertTrue(json.contains("\"custom\":{\"neofobric\":\"platform-mod\",\"tapestry\":{\"id\":\"demo\"}}"));
        }
    }

    @Test
    void copiesPlatformResourcesButDropsClassesMetaAndFabricMetadata() throws IOException {
        var source = tempDir.resolve("source.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(source))) {
            out.putNextEntry(new ZipEntry("assets/demo/lang/en_us.json"));
            out.write("{}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("demo/Class.class"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("fabric.mod.json"));
            out.write("{\"id\":\"source\"}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        var target = tempDir.resolve("copy.jar");
        var exposed = new ArrayList<String>();
        PlatformModExposer.writePlatformModJar(target, "demo", "2.0.0", "Demo", null, source, exposed);

        assertEquals("demo 2.0.0", exposed.getFirst());
        try (var zip = new ZipFile(target.toFile())) {
            var names = zip.stream().map(ZipEntry::getName).toList();
            assertTrue(names.contains("assets/demo/lang/en_us.json"));
            assertTrue(names.contains("fabric.mod.json"));
            assertFalse(names.contains("demo/Class.class"));
            assertFalse(names.contains("META-INF/MANIFEST.MF"));
            var json = new String(BridgeFabricModLocator.readEntry(zip, zip.getEntry("fabric.mod.json")),
                    StandardCharsets.UTF_8);
            assertTrue(json.contains("\"custom\":{\"neofobric\":\"platform-mod\"}"));
        }
    }
}
