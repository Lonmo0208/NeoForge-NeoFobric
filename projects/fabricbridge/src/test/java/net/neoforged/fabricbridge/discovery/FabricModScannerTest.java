package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FabricModScannerTest {
    @TempDir
    Path tempDir;

    private static byte[] zipBytes(Map<String, byte[]> entries) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] zipBytes(String name, String content) throws IOException {
        return zipBytes(Map.of(name, content.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] zipBytes(String name, byte[] content) throws IOException {
        return zipBytes(Map.of(name, content));
    }

    private static void writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        Files.write(jar, zipBytes(entries));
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
    void leavesFabricJarsWithNeoForgeLoaderServicesToFml() throws IOException {
        assertTrue(FabricModScanner.isNeoForgeLoaderServiceEntry(
                "META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider"));
        assertTrue(FabricModScanner.isNeoForgeLoaderServiceEntry(
                "META-INF/services/cpw.mods.modlauncher.api.ITransformationService"));
        assertFalse(FabricModScanner.isNeoForgeLoaderServiceEntry(
                "META-INF/services/customskinloader.bootstrap.transformer.TransformationRuleProvider"));
        assertFalse(FabricModScanner.isNeoForgeLoaderServiceEntry(
                "META-INF/services/java.nio.file.spi.FileSystemProvider"));

        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("fabric.mod.json",
                "{\"schemaVersion\":1,\"id\":\"demo_bootstrap\",\"version\":\"1.0.0\"}"
                        .getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider",
                "demo.Processor\n".getBytes(StandardCharsets.UTF_8));
        entries.put("demo/Processor.class", new byte[] {1});
        var jar = tempDir.resolve("universal.jar");
        writeJar(jar, entries);

        var fabricJars = new LinkedHashMap<Path, FabricModInfo>();
        FabricModScanner.examineJar(jar, fabricJars, 0);

        assertTrue(fabricJars.isEmpty());
        assertTrue(FabricJarRegistry.isForeignModPath(jar));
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

    @Test
    void collectsDeclaredMixinConfigsFromTomlAndNestedJars() throws IOException {
        var toml = """
                [[mixins]]
                config="outer.mixins.json" # trailing comment
                [[mixins]]
                config = "second.mixins.json"
                [[dependencies.demo]]
                config="ignored.mixins.json"
                """.getBytes(StandardCharsets.UTF_8);

        var configs = new java.util.HashSet<String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(
                zipBytes("META-INF/neoforge.mods.toml", toml)))) {
            FabricModScanner.collectDeclaredMixinConfigsStream(zip, configs);
        }
        assertEquals(Set.of("outer.mixins.json", "second.mixins.json"), configs);

        var innerJar = zipBytes("META-INF/neoforge.mods.toml",
                "[[mixins]]\nconfig=\"inner.mixins.json\"\n");
        var undeclaredNested = zipBytes("META-INF/neoforge.mods.toml",
                "[[mixins]]\nconfig=\"ignored.mixins.json\"\n");
        var outer = tempDir.resolve("outer.jar");
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/neoforge.mods.toml",
                "[[mods]]\nmodId=\"Demo-Mod\"\nversion=\"1.0.0\"\n[[mixins]]\nconfig=\"outer.mixins.json\"\n"
                        .getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"custom/declared.jar\"}]}".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/jars/inner.jar", innerJar);
        entries.put("custom/declared.jar", zipBytes("META-INF/neoforge.mods.toml",
                "[[mixins]]\nconfig=\"declared.mixins.json\"\n"));
        entries.put("unlisted/nested.jar", undeclaredNested);
        writeJar(outer, entries);

        var modsDir = tempDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(outer, modsDir.resolve("outer.jar"));
        Files.writeString(modsDir.resolve("readme.txt"), "not a jar");

        assertEquals(Set.of("outer.mixins.json", "inner.mixins.json", "declared.mixins.json"),
                FabricModScanner.readForgeDeclaredMixinConfigs(modsDir));
        assertEquals(Set.of("demo_mod"), FabricModScanner.readForgeModIds(modsDir));
    }

    @Test
    void collectsJarJarModIdsAndPackageSets() throws IOException {
        var nested = zipBytes("META-INF/neoforge.mods.toml",
                "[[mods]]\nmodId=\"Nested-Lib\"\n");
        var jar = tempDir.resolve("host.jar");
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"META-INF/jars/lib.jar\"}]}".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/jars/lib.jar", nested);
        writeJar(jar, entries);
        var ids = new java.util.HashSet<String>();
        FabricModScanner.collectJarJarModIds(jar, ids);
        assertEquals(Set.of("nested_lib"), ids);

        var packagesJar = tempDir.resolve("packages.jar");
        var packageEntries = new LinkedHashMap<String, byte[]>();
        packageEntries.put("a/Outer.class", new byte[] {1});
        packageEntries.put("META-INF/jars/plain.jar", zipBytes(Map.of("b/Plain.class", new byte[] {1})));
        packageEntries.put("META-INF/jars/fabric-only.jar", zipBytes(Map.of(
                "fabric.mod.json", "{}".getBytes(StandardCharsets.UTF_8),
                "c/Fabric.class", new byte[] {1})));
        packageEntries.put("META-INF/jars/fabric-fml.jar", zipBytes(Map.of(
                "fabric.mod.json", "{}".getBytes(StandardCharsets.UTF_8),
                "META-INF/MANIFEST.MF", "FMLModType: LIBRARY\n".getBytes(StandardCharsets.UTF_8),
                "d/Fml.class", new byte[] {1})));
        packageEntries.put("META-INF/jars/declared.jar", zipBytes(Map.of(
                "fabric.mod.json", "{}".getBytes(StandardCharsets.UTF_8),
                "e/Declared.class", new byte[] {1})));
        packageEntries.put("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"META-INF/jars/declared.jar\"}]}".getBytes(StandardCharsets.UTF_8));
        writeJar(packagesJar, packageEntries);
        try (var zip = new ZipFile(packagesJar.toFile())) {
            var packages = new java.util.HashSet<String>();
            FabricModScanner.collectPackages(zip, 0, packages);
            assertEquals(Set.of("a", "b", "d", "e"), packages);
        }
    }
}
