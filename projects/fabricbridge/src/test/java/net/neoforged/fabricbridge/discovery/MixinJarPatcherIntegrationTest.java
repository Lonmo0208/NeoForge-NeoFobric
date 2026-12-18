package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class MixinJarPatcherIntegrationTest {
    @TempDir
    Path tempDir;

    private static byte[] callerClass() {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/example/Caller", null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "target/Old", "old", "()V", false);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] plainClass(String internalName) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] nestedJar() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("nested.txt"));
            zip.write("nested-content".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static byte[] zipBytes(Map<String, byte[]> entries) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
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

    private static void writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jar.getParent());
        Files.write(jar, zipBytes(entries));
    }

    private static byte[] readEntry(Path jar, String name) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry(name);
            if (entry == null) {
                return null;
            }
            try (var in = zip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    private static Path stampFile(Path patchedPath) {
        return patchedPath.resolveSibling(patchedPath.getFileName() + ".neofobric-stamp");
    }

    private static MixinJarPatcher.TargetResolver resolver(Path gameContent, Path... extraJars) {
        return new MixinJarPatcher.TargetResolver(List.of(gameContent), List.of(extraJars));
    }

    @Test
    void patchesClassesDropsPartialFontStripsSignaturesAndKeepsNestedJar() throws IOException {
        var modsDir = tempDir.resolve("mods");
        var jar = modsDir.resolve("demo.jar");
        var gameContent = Files.createDirectories(tempDir.resolve("game-content"));
        var caller = callerClass();
        var untouched = plainClass("net/example/Untouched");
        var nested = nestedJar();
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/MANIFEST.MF",
                ("Manifest-Version: 1.0\r\nName: net/example/Caller.class\r\nSHA-256-Digest: AAAA\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/TEST.SF", "signature".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/TEST.RSA", "block".getBytes(StandardCharsets.UTF_8));
        entries.put("fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"demo\",\"version\":\"1.0\"}"
                .getBytes(StandardCharsets.UTF_8));
        entries.put("assets/minecraft/font/default.json", "{\"providers\":[]}".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/jars/nested.jar", nested);
        entries.put("net/example/Caller.class", caller);
        entries.put("net/example/Untouched.class", untouched);
        writeJar(jar, entries);

        var renames = Map.of("target/Old", Map.of("old()V", "neofobric$old"));
        Path result;
        try (var targetResolver = resolver(gameContent)) {
            result = MixinJarPatcher.patchJar(jar, targetResolver, renames);
        }

        assertEquals(MixinJarPatcher.realignedPath(jar), result);
        assertNotEquals(jar, result);
        assertTrue(Files.isRegularFile(result));
        var stamp = stampFile(result);
        assertTrue(Files.isRegularFile(stamp), "patch cache stamp should be written");
        assertTrue(Files.readString(stamp).startsWith("patched:v1/"));

        var out = readAll(result);
        assertFalse(out.containsKey("META-INF/TEST.SF"), "stale signature file must be stripped");
        assertFalse(out.containsKey("META-INF/TEST.RSA"), "stale signature block must be stripped");
        assertFalse(out.containsKey("assets/minecraft/font/default.json"), "partial default font must be dropped");
        assertTrue(out.containsKey("fabric.mod.json"));
        assertArrayEquals(nested, out.get("META-INF/jars/nested.jar"), "nested jar bytes must be preserved");
        assertArrayEquals(untouched, out.get("net/example/Untouched.class"), "untouched class bytes must be preserved");
        assertFalse(new String(out.get("META-INF/MANIFEST.MF"), StandardCharsets.UTF_8).contains("SHA-256-Digest"),
                "stale manifest digests must be stripped");
        var patchedCaller = out.get("net/example/Caller.class");
        assertNotNull(patchedCaller);
        assertFalse(java.util.Arrays.equals(caller, patchedCaller));
        assertTrue(new String(patchedCaller, StandardCharsets.ISO_8859_1).contains("neofobric$old"),
                "renamed accessor call site should be present in patched class");
    }

    @Test
    void reusesCachedCopyAndInvalidatesWhenGameContentChanges() throws IOException {
        var jar = tempDir.resolve("mods/cachetest.jar");
        var gameContent = Files.createDirectories(tempDir.resolve("game"));
        Files.writeString(gameContent.resolve("marker.txt"), "v1");
        writeJar(jar, Map.of(
                "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"cachetest\",\"version\":\"1.0\"}"
                        .getBytes(StandardCharsets.UTF_8),
                "net/example/Caller.class", callerClass()));
        var renames = Map.of("target/Old", Map.of("old()V", "neofobric$old"));

        Path first;
        try (var r1 = resolver(gameContent)) {
            first = MixinJarPatcher.patchJar(jar, r1, renames);
        }
        var firstStamp = Files.readString(stampFile(first));
        var firstBytes = Files.readAllBytes(first);

        Path second;
        try (var r2 = resolver(gameContent)) {
            second = MixinJarPatcher.patchJar(jar, r2, renames);
        }
        assertEquals(first, second);
        assertEquals(firstStamp, Files.readString(stampFile(second)));
        assertArrayEquals(firstBytes, Files.readAllBytes(second));

        // Changing the game-content stamp must force a fresh patch and update the stamp.
        Files.writeString(gameContent.resolve("marker.txt"), "v2-longer");
        Path third;
        try (var r3 = resolver(gameContent)) {
            third = MixinJarPatcher.patchJar(jar, r3, renames);
        }
        assertEquals(first, third);
        assertNotEquals(firstStamp, Files.readString(stampFile(third)));

        MixinJarPatcher.invalidatePatchCache(jar);
        assertFalse(Files.exists(stampFile(first)));
    }

    @Test
    void unchangedJarReturnsOriginalAndRecordsUnchangedStamp() throws IOException {
        var jar = tempDir.resolve("mods/unchanged.jar");
        var gameContent = Files.createDirectories(tempDir.resolve("game"));
        writeJar(jar, Map.of("net/example/Untouched.class", plainClass("net/example/Untouched")));

        Path result;
        try (var targetResolver = resolver(gameContent)) {
            result = MixinJarPatcher.patchJar(jar, targetResolver, Map.of());
        }

        assertEquals(jar, result);
        var patchedCopy = MixinJarPatcher.realignedPath(jar);
        assertFalse(Files.exists(patchedCopy));
        assertTrue(Files.readString(stampFile(patchedCopy)).startsWith("unchanged:v1/"));
    }
    @Test
    void multipleMixinClassesAndNestedJarSurviveTheFullPipeline() throws IOException {
        var jar = tempDir.resolve("mods/multimixin.jar");
        var gameContent = Files.createDirectories(tempDir.resolve("game"));
        var caller = callerClass();
        var alpha = plainClass("net/example/mixin/AlphaMixin");
        var beta = plainClass("net/example/mixin/BetaMixin");
        var nested = nestedJar();
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"multimixin\",\"version\":\"1.0\"}"
                .getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/jars/nested.jar", nested);
        entries.put("net/example/mixin/AlphaMixin.class", alpha);
        entries.put("net/example/mixin/BetaMixin.class", beta);
        entries.put("net/example/Caller.class", caller);
        writeJar(jar, entries);

        var renames = Map.of("target/Old", Map.of("old()V", "neofobric$old"));
        Path result;
        try (var targetResolver = resolver(gameContent)) {
            result = MixinJarPatcher.patchJar(jar, targetResolver, renames);
        }
        var out = readAll(result);
        assertArrayEquals(nested, out.get("META-INF/jars/nested.jar"));
        assertArrayEquals(alpha, out.get("net/example/mixin/AlphaMixin.class"));
        assertArrayEquals(beta, out.get("net/example/mixin/BetaMixin.class"));
        assertTrue(new String(out.get("net/example/Caller.class"), StandardCharsets.ISO_8859_1)
                .contains("neofobric$old"));
    }

    @Test
    void corruptJarFailsWithoutLeavingPatchedArtifacts() throws IOException {
        var jar = tempDir.resolve("mods/corrupt.jar");
        Files.createDirectories(jar.getParent());
        Files.write(jar, "this is not a zip archive".getBytes(StandardCharsets.UTF_8));
        var gameContent = Files.createDirectories(tempDir.resolve("game"));

        try (var targetResolver = resolver(gameContent)) {
            assertThrows(java.io.UncheckedIOException.class,
                    () -> MixinJarPatcher.patchJar(jar, targetResolver, Map.of()));
        }
        var patched = MixinJarPatcher.realignedPath(jar);
        assertFalse(Files.exists(patched));
        assertFalse(Files.exists(stampFile(patched)));
    }

    @Test
    void concurrentPatchesShareOneResolverAndProduceIndependentCopies() throws Exception {
        var gameContent = Files.createDirectories(tempDir.resolve("game"));
        var renames = Map.of("target/Old", Map.of("old()V", "neofobric$old"));
        var jars = new java.util.ArrayList<Path>();
        for (int i = 0; i < 4; i++) {
            var jar = tempDir.resolve("mods/concurrent-" + i + ".jar");
            var metadata = ("{\"schemaVersion\":1,\"id\":\"concurrent" + i + "\",\"version\":\"1.0\"}")
                    .getBytes(StandardCharsets.UTF_8);
            var entries = new LinkedHashMap<String, byte[]>();
            entries.put("fabric.mod.json", metadata);
            entries.put("net/example/Caller.class", callerClass());
            writeJar(jar, entries);
            jars.add(jar);
        }
        try (var targetResolver = resolver(gameContent);
                var pool = Executors.newFixedThreadPool(4)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Path>>();
            for (var jar : jars) {
                futures.add(pool.submit(() -> MixinJarPatcher.patchJar(jar, targetResolver, renames)));
            }
            for (int i = 0; i < jars.size(); i++) {
                var result = futures.get(i).get(30, TimeUnit.SECONDS);
                assertTrue(Files.isRegularFile(result));
                var patched = readAll(result);
                assertTrue(new String(patched.get("net/example/Caller.class"), StandardCharsets.ISO_8859_1)
                        .contains("neofobric$old"));
                assertNotEquals(jars.get(i), result);
            }
        }
    }
}
