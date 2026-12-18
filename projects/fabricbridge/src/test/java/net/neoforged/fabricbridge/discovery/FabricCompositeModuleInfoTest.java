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
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.neoforged.fml.jarcontents.JarContents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FabricCompositeModuleInfoTest {
    @TempDir
    Path tempDir;

    private Path writeJar(String name, Map<String, byte[]> entries) throws IOException {
        var jar = tempDir.resolve(name);
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void registersPackagesAndKeepsOnlyPresentServiceProviders() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("com/example/Alpha.class", new byte[] {1});
        entries.put("com/example/sub/Beta.class", new byte[] {1});
        entries.put("META-INF/versions/17/com/example/Alpha.class", new byte[] {2});
        entries.put("com/example/Impl.class", new byte[] {1});
        entries.put("com/example/OtherImpl.class", new byte[] {1});
        entries.put("META-INF/services/com.example.Service",
                ("# leading comment\n"
                        + "com.example.Impl # trailing comment\n"
                        + "com.example.Missing\n"
                        + "\n"
                        + "com.example.Impl\n"
                        + "com.example.OtherImpl\n"
                        + "com.example.Bad Name\n").getBytes(StandardCharsets.UTF_8));
        var jar = writeJar("composite.jar", entries);

        var info = new FabricCompositeModuleInfo(Set.of());
        try (var contents = JarContents.ofPath(jar)) {
            var descriptor = info.createDescriptor(contents);
            assertEquals(BridgeFabricModLocator.FABRIC_MODULE_NAME, info.name());
            assertNull(info.version());
            assertEquals(Set.of("com.example", "com.example.sub"), descriptor.packages());

            var provided = descriptor.provides().stream()
                    .filter(entry -> entry.service().equals("com.example.Service"))
                    .toList();
            assertEquals(1, provided.size());
            assertEquals(Set.of("com.example.Impl", "com.example.OtherImpl"),
                    Set.copyOf(provided.getFirst().providers()));
            assertTrue(info.strandedClasses.isEmpty());
        }
    }

    @Test
    void keepsPlatformPackagesOutOfTheCompositeAndRecordsStrandedClasses() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("com/example/Alpha.class", new byte[] {1});
        entries.put("net/minecraft/world/Level.class", new byte[] {1});
        entries.put("META-INF/versions/17/net/minecraft/world/LevelMirror.class", new byte[] {1});
        entries.put("net/minecraft/world/sub/Chunk.class", new byte[] {1});
        var jar = writeJar("platform-package.jar", entries);

        var info = new FabricCompositeModuleInfo(Set.of("net.minecraft.world", "net.minecraft.world.sub"));
        try (var contents = JarContents.ofPath(jar)) {
            var descriptor = info.createDescriptor(contents);
            assertEquals(Set.of("com.example"), descriptor.packages());
            assertFalse(descriptor.packages().contains("net.minecraft.world"));
            assertFalse(descriptor.packages().contains("net.minecraft.world.sub"));
            assertEquals(Set.of("net.minecraft.world.Level", "net.minecraft.world.LevelMirror",
                    "net.minecraft.world.sub.Chunk"), info.strandedClasses);
        }
    }

    @Test
    void dropsServiceFilesWhoseProvidersAreAllAbsent() throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/services/com.example.Service",
                "com.example.Missing\n# nothing here\n".getBytes(StandardCharsets.UTF_8));
        var jar = writeJar("stale-service.jar", entries);

        var info = new FabricCompositeModuleInfo(Set.of());
        try (var contents = JarContents.ofPath(jar)) {
            var descriptor = info.createDescriptor(contents);
            assertTrue(descriptor.packages().isEmpty());
            assertTrue(descriptor.provides().isEmpty());
        }
    }
}
