package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FabricModScannerTest {
    @TempDir
    Path tempDir;

    private static byte[] zipBytes(String name, String content) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry(name));
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    void detectsUnfinishedFmlVersions() {
        assertTrue(FabricModScanner.hasUnresolvedFmlVersion(
                "[[mods]]\nversion=\"${version}\"\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FabricModScanner.hasUnresolvedFmlVersion(
                "[[mods]]\nversion=\"1.2.3\"\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FabricModScanner.hasUnresolvedFmlVersion("no versions here".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsEntryTextFromZipBytes() throws IOException {
        var zip = zipBytes("META-INF/neoforge.mods.toml", "hello");
        assertEquals("hello", FabricModScanner.readEntryTextFromZip(zip, "META-INF/neoforge.mods.toml"));
        assertNull(FabricModScanner.readEntryTextFromZip(zip, "missing.txt"));
        assertNull(FabricModScanner.readEntryTextFromZip(new byte[] {1, 2, 3}, "x"));
    }

    @Test
    void readsJarJarPathsAndFmlModTypeManifest() throws IOException {
        var jar = tempDir.resolve("mod.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/jarjar/metadata.json"));
            out.write("{\"jars\":[{\"path\":\"META-INF/jarjar/lib.jar\"},{\"path\":\"META-INF/jars/other.jar\"}]}"
                    .getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\r\nFMLModType: LIBRARY\r\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        try (var zip = new ZipFile(jar.toFile())) {
            assertEquals(Set.of("META-INF/jarjar/lib.jar", "META-INF/jars/other.jar"),
                    FabricModScanner.fmlJarjarPaths(zip));
            assertTrue(FabricModScanner.declaresFmlModType(zip));
        }

        var plain = tempDir.resolve("plain.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(plain))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\r\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        try (var zip = new ZipFile(plain.toFile())) {
            assertTrue(FabricModScanner.fmlJarjarPaths(zip).isEmpty());
            assertFalse(FabricModScanner.declaresFmlModType(zip));
        }
    }
}
