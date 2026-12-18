package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JarEntryPolicyTest {
    @TempDir
    Path tempDir;

    @Test
    void detectsSignatureAndDigestMetadata() {
        assertTrue(JarEntryPolicy.isSignatureEntry("META-INF/TEST.SF"));
        assertTrue(JarEntryPolicy.isSignatureEntry("META-INF/test.rsa"));
        assertTrue(JarEntryPolicy.isSignatureEntry("META-INF/TEST.EC"));
        assertFalse(JarEntryPolicy.isSignatureEntry("META-INF/MANIFEST.MF"));
        assertFalse(JarEntryPolicy.isSignatureEntry("net/example/Test.SF"));

        assertTrue(JarEntryPolicy.isDigestLine("SHA-256-Digest: AAAA"));
        assertTrue(JarEntryPolicy.isDigestLine("SHA-384-digest: BBBB"));
        assertTrue(JarEntryPolicy.isDigestLine("Signature-Version: 1.0"));
        assertFalse(JarEntryPolicy.isDigestLine("Name: net/example/Foo.class"));
        assertFalse(JarEntryPolicy.isDigestLine(" continuation-of-a-digest"));
    }

    @Test
    void stripsDigestAttributesAndTheirContinuationLinesFromManifest() throws IOException {
        var jar = tempDir.resolve("manifest.jar");
        var manifest = "Manifest-Version: 1.0\r\n"
                + "Name: net/example/Foo.class\r\n"
                + "SHA-256-Digest: AAAA\r\n"
                + " BBBB\r\n"
                + "Main-Class: example.Main\r\n";
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write(manifest.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        try (var zip = new ZipFile(jar.toFile())) {
            var stripped = new String(
                    JarEntryPolicy.stripManifestDigests(zip, zip.getEntry("META-INF/MANIFEST.MF")),
                    StandardCharsets.UTF_8);
            assertFalse(stripped.contains("SHA-256-Digest"));
            assertFalse(stripped.contains(" BBBB"));
            assertTrue(stripped.contains("Manifest-Version: 1.0"));
            assertTrue(stripped.contains("Main-Class: example.Main"));
        }
    }

    @Test
    void dropsPartialDefaultFontAndKeepsFullFontReplacement() throws IOException {
        var partial = tempDir.resolve("partial.jar");
        var full = tempDir.resolve("full.jar");
        writeFontJar(partial, "{\"providers\":[{\"type\":\"bitmap\"}]}");
        writeFontJar(full, "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"minecraft:font/unifont.png\"}]}");
        try (var zip = new ZipFile(partial.toFile())) {
            assertTrue(JarEntryPolicy.shouldDropPartialDefaultFont(partial, zip,
                    zip.getEntry("assets/minecraft/font/default.json")));
        }
        try (var zip = new ZipFile(full.toFile())) {
            assertFalse(JarEntryPolicy.shouldDropPartialDefaultFont(full, zip,
                    zip.getEntry("assets/minecraft/font/default.json")));
        }
    }

    private static void writeFontJar(Path jar, String json) throws IOException {
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("assets/minecraft/font/default.json"));
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }
}
