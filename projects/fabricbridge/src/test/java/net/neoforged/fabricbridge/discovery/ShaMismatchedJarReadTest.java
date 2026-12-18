package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShaMismatchedJarReadTest {
    @TempDir
    Path tempDir;

    @Test
    void fallsBackToUnverifiedReadWhenSignatureDigestFails() throws IOException {
        Path jar = tempDir.resolve("edited-signed.jar");
        byte[] expected = "{\"id\":\"demo\",\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);
        writeZip(jar, "fabric.mod.json", expected);
        List<String> warnings = new ArrayList<>();

        byte[] read = LenientJarEntryReader.read(jar, "fabric.mod.json",
                entry -> {
                    throw new SecurityException("SHA-256 digest error for " + entry);
                },
                (format, args) -> warnings.add(format));

        assertArrayEquals(expected, read);
        assertEquals(1, warnings.size());
    }

    @Test
    void returnsNullWhenTheEntryIsAbsentAfterSignatureFailure() throws IOException {
        Path jar = tempDir.resolve("empty-signed.jar");
        writeZip(jar, "other.txt", new byte[] {1});

        byte[] read = LenientJarEntryReader.read(jar, "missing.toml",
                entry -> {
                    throw new SecurityException("SHA-256 digest error for " + entry);
                },
                (format, args) -> {});

        assertNull(read);
    }

    @Test
    void doesNotOpenTheZipWhenJarContentsReadsNormally() throws IOException {
        Path jar = tempDir.resolve("does-not-exist.jar");
        byte[] expected = "{\"id\":\"healthy\"}".getBytes(StandardCharsets.UTF_8);
        List<String> warnings = new ArrayList<>();

        byte[] read = LenientJarEntryReader.read(jar, "fabric.mod.json", entry -> expected,
                (format, args) -> warnings.add(format));

        assertArrayEquals(expected, read);
        assertEquals(0, warnings.size());
    }

    private static void writeZip(Path path, String entryName, byte[] data) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new ZipEntry(entryName));
            out.write(data);
            out.closeEntry();
        }
    }
}
