package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("neofobric.locator-state")
class BridgeFabricModLocatorTest {
    @TempDir
    Path tempDir;

    @Test
    void normalizesModIdsAndPackages() {
        assertEquals("cloth_config", BridgeFabricModLocator.normalizeModId("Cloth-Config"));
        assertEquals("sodium", BridgeFabricModLocator.normalizeModId("Sodium"));

        assertEquals("net.example", BridgeFabricModLocator.packageOfEntry("net/example/Test.class"));
        assertEquals("twilightforest", BridgeFabricModLocator.packageOfEntry("twilightforest/Foo.class"));
        assertEquals("net.example",
                BridgeFabricModLocator.packageOfEntry("META-INF/versions/17/net/example/Test.class"));
        assertEquals(null, BridgeFabricModLocator.packageOfEntry("META-INF/services/Foo"));
        assertEquals(null, BridgeFabricModLocator.packageOfEntry("Foo.class"));
        assertEquals(null, BridgeFabricModLocator.packageOfEntry("net/example/readme.txt"));
        assertEquals(null, BridgeFabricModLocator.packageOfEntry("net/9bad/Test.class"));
    }

    @Test
    void classifiesPlatformNamespacesAndLibraries() {
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("net.neoforged"));
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("net.neoforged.neoforge.common"));
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("cpw.mods"));
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("cpw.mods.fml"));
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("net.minecraft"));
        assertTrue(BridgeFabricModLocator.isPlatformNamespace("net.minecraft.world.level"));
        assertFalse(BridgeFabricModLocator.isPlatformNamespace("net.minecraftforge"));
        assertFalse(BridgeFabricModLocator.isPlatformNamespace("net.neoforgedx"));
        assertFalse(BridgeFabricModLocator.isPlatformNamespace("org.example"));

        assertTrue(BridgeFabricModLocator.isAlwaysPlatformLibrary("com.llamalad7.mixinextras"));
        assertTrue(BridgeFabricModLocator.isAlwaysPlatformLibrary("com.llamalad7.mixinextras.sugar.ref"));
        assertFalse(BridgeFabricModLocator.isAlwaysPlatformLibrary("com.llamalad7.mixinextrasx"));
        assertFalse(BridgeFabricModLocator.isAlwaysPlatformLibrary("org.example"));
    }

    @Test
    void platformModAndHiddenDuplicatePredicatesUseTheirRegistries() {
        var previousProvided = BridgeFabricModLocator.fmlProvidedModIds;
        try {
            BridgeFabricModLocator.fmlProvidedModIds = Set.of("cloth_config");
            assertTrue(BridgeFabricModLocator.isProvidedByPlatformMod("cloth_config"));
            assertTrue(BridgeFabricModLocator.isProvidedByPlatformMod("Cloth-Config"));
            assertFalse(BridgeFabricModLocator.isProvidedByPlatformMod("other"));
            assertFalse(BridgeFabricModLocator.isProvidedByPlatformMod(null));
        } finally {
            BridgeFabricModLocator.fmlProvidedModIds = previousProvided;
        }

        var previousHidden = DuplicateModResolver.hiddenDuplicateJars;
        var hidden = tempDir.resolve("old.jar");
        var visible = tempDir.resolve("new.jar");
        try {
            DuplicateModResolver.hiddenDuplicateJars = Set.of(hidden);
            assertTrue(BridgeFabricModLocator.isHiddenDuplicateJar(hidden));
            assertFalse(BridgeFabricModLocator.isHiddenDuplicateJar(visible));
        } finally {
            DuplicateModResolver.hiddenDuplicateJars = previousHidden;
        }
    }

    @Test
    void recognizesJarSignatureEntries() {
        assertTrue(BridgeFabricModLocator.isJarSignature("META-INF/TEST.SF"));
        assertTrue(BridgeFabricModLocator.isJarSignature("META-INF/test.rsa"));
        assertTrue(BridgeFabricModLocator.isJarSignature("META-INF/TEST.DSA"));
        assertTrue(BridgeFabricModLocator.isJarSignature("META-INF/TEST.EC"));
        assertFalse(BridgeFabricModLocator.isJarSignature("META-INF/MANIFEST.MF"));
        assertFalse(BridgeFabricModLocator.isJarSignature("net/example/Test.SF"));
    }

    @Test
    void sodiumGateOnlyMatchesSodiumWithFabricRendererApiLoaded() throws IOException {
        var jar = tempDir.resolve("sodium.jar");
        writeTomlJar(jar, "[[mods]]\nmodId=\"sodium\"\n");
        assertTrue(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(jar, Set.of("fabric_renderer_api_v1")));
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(jar, Set.of()));
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(jar, Set.of("fabric_api")));

        var dependencyOnly = tempDir.resolve("dependency-only.jar");
        writeTomlJar(dependencyOnly, "[[dependencies.demo]]\nmodId=\"sodium\"\n");
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(dependencyOnly, Set.of("fabric_renderer_api_v1")));

        var otherMod = tempDir.resolve("other.jar");
        writeTomlJar(otherMod, "[[mods]]\nmodId=\"other\"\n");
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(otherMod, Set.of("fabric_renderer_api_v1")));

        var noToml = tempDir.resolve("no-toml.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(noToml))) {
            out.putNextEntry(new ZipEntry("fabric.mod.json"));
            out.write("{}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(noToml, Set.of("fabric_renderer_api_v1")));
        assertFalse(SodiumEmitterGate.sodiumRunsItsFrapiEmitter(tempDir.resolve("missing.jar"),
                Set.of("fabric_renderer_api_v1")));
    }

    private static void writeTomlJar(Path jar, String toml) throws IOException {
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            out.write(toml.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }
}
