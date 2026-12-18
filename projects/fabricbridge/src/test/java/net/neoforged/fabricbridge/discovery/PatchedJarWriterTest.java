package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PatchedJarWriterTest {
    @TempDir
    Path tempDir;

    private static byte[] zipBytes(Map<String, byte[]> entries, String storedName) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                var zipEntry = new ZipEntry(entry.getKey());
                if (entry.getKey().equals(storedName)) {
                    zipEntry.setMethod(ZipEntry.STORED);
                    zipEntry.setSize(entry.getValue().length);
                    zipEntry.setCompressedSize(entry.getValue().length);
                    var crc = new CRC32();
                    crc.update(entry.getValue());
                    zipEntry.setCrc(crc.getValue());
                }
                out.putNextEntry(zipEntry);
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static Map<String, byte[]> readAll(Path jar) throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        try (var zip = new ZipFile(jar.toFile())) {
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                var entry = e.nextElement();
                if (!entry.isDirectory()) {
                    try (var in = zip.getInputStream(entry)) {
                        entries.put(entry.getName(), in.readAllBytes());
                    }
                }
            }
        }
        return entries;
    }

    @Test
    void writesReplacementAndStripsStaleSignaturesAndManifestDigests() throws IOException {
        var source = tempDir.resolve("mods/source.jar");
        Files.createDirectories(source.getParent());
        var storedContent = "stored-content".getBytes(StandardCharsets.UTF_8);
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/MANIFEST.MF",
                ("Manifest-Version: 1.0\r\nName: demo/Data.class\r\nSHA-256-Digest: AAAA\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/TEST.SF", "signature".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/TEST.RSA", "block".getBytes(StandardCharsets.UTF_8));
        entries.put("demo/Data.class", new byte[] {1, 2, 3});
        entries.put("demo/stored.bin", storedContent);
        Files.write(source, zipBytes(entries, "demo/stored.bin"));

        var target = tempDir.resolve("cache/realigned.jar");
        var patched = Map.<String, byte[]>of("demo/Data.class", new byte[] {9, 8, 7});
        var result = PatchedJarWriter.writeRealignedCopy(source, target,
                List.copyOf(entries.keySet()), patched);

        assertEquals(target, result);
        assertTrue(Files.isRegularFile(target));
        try (var files = Files.list(target.getParent())) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "temporary copy must be moved into place, not left behind");
        }
        var out = readAll(target);
        assertArrayEquals(new byte[] {9, 8, 7}, out.get("demo/Data.class"));
        assertArrayEquals(storedContent, out.get("demo/stored.bin"));
        assertFalse(out.containsKey("META-INF/TEST.SF"));
        assertFalse(out.containsKey("META-INF/TEST.RSA"));
        var manifest = new String(out.get("META-INF/MANIFEST.MF"), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("Manifest-Version: 1.0"));
        assertFalse(manifest.contains("SHA-256-Digest"));
        try (var zip = new ZipFile(target.toFile())) {
            assertEquals(ZipEntry.STORED, zip.getEntry("demo/stored.bin").getMethod());
        }
    }

    @Test
    void keepsSignaturesAndManifestWhenNothingWasPatched() throws IOException {
        var source = tempDir.resolve("mods/unchanged.jar");
        Files.createDirectories(source.getParent());
        var manifest = "Manifest-Version: 1.0\r\nName: demo/Data.class\r\nSHA-256-Digest: AAAA\r\n\r\n";
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/MANIFEST.MF", manifest.getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/TEST.SF", "signature".getBytes(StandardCharsets.UTF_8));
        entries.put("demo/Data.class", new byte[] {1, 2, 3});
        Files.write(source, zipBytes(entries, null));

        var target = tempDir.resolve("cache/unchanged.jar");
        PatchedJarWriter.writeRealignedCopy(source, target, List.copyOf(entries.keySet()), Map.of());

        var out = readAll(target);
        assertTrue(out.containsKey("META-INF/TEST.SF"));
        assertEquals(manifest, new String(out.get("META-INF/MANIFEST.MF"), StandardCharsets.UTF_8));
    }

    @Test
    void failedWriteCleansUpTemporaryFile() throws IOException {
        var source = tempDir.resolve("broken.jar");
        Files.writeString(source, "not a zip");
        var target = tempDir.resolve("cache/new/realigned.jar");

        assertThrows(java.io.UncheckedIOException.class,
                () -> PatchedJarWriter.writeRealignedCopy(source, target, List.of("a.txt"), Map.of()));

        assertFalse(Files.exists(target));
        if (Files.isDirectory(target.getParent())) {
            try (var files = Files.list(target.getParent())) {
                assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
            }
        }
    }

    @Test
    void moveAsideLandsNextToLockedTargetAndKeepsOriginal() throws IOException {
        var temporary = tempDir.resolve("fresh.jar");
        Files.writeString(temporary, "new-copy");
        var target = tempDir.resolve("mod.jar");
        Files.writeString(target, "old-copy");

        var result = MixinJarPatcher.moveAside(temporary, target);

        assertEquals(tempDir.resolve("mod.jar.next"), result);
        assertEquals("new-copy", Files.readString(result));
        assertEquals("old-copy", Files.readString(target));
        assertFalse(Files.exists(temporary));
    }

    @Test
    void moveAsideFallsBackToTimestampedNameWhenNextIsLocked() throws IOException {
        var temporary = tempDir.resolve("fresh.jar");
        Files.writeString(temporary, "new-copy");
        var target = tempDir.resolve("mod.jar");
        var attempts = new ArrayList<Path>();

        var result = MixinJarPatcher.moveAside(temporary, target, (source, destination) -> {
            attempts.add(destination);
            if (attempts.size() == 1) {
                throw new AccessDeniedException(destination.toString());
            }
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        });

        assertEquals(2, attempts.size());
        assertEquals(tempDir.resolve("mod.jar.next"), attempts.get(0));
        assertEquals(tempDir, result.getParent());
        assertTrue(result.getFileName().toString().matches("mod\\.jar\\.\\d+\\.jar"),
                "fallback name must use the nanosecond suffix: " + result.getFileName());
        assertEquals("new-copy", Files.readString(result));
        assertFalse(Files.exists(temporary));
    }
}
