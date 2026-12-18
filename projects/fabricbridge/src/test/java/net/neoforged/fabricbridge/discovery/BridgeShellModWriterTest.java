package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BridgeShellModWriterTest {
    @TempDir
    Path tempDir;

    @Test
    void sanitisesModIdsAndVersionsForFml() {
        assertEquals("my_mod", BridgeShellModWriter.fmlShellModId("my-mod"));
        assertEquals("fabric_9mod", BridgeShellModWriter.fmlShellModId("9mod"));
        assertEquals("fabric_", BridgeShellModWriter.fmlShellModId(""));
        assertEquals("demo_mod", BridgeShellModWriter.fmlShellModId("Demo.Mod"));

        assertEquals("1.0.0", BridgeShellModWriter.fmlShellVersion(null));
        assertEquals("1.0.0", BridgeShellModWriter.fmlShellVersion("unspecified"));
        assertEquals("1.2.3", BridgeShellModWriter.fmlShellVersion("1.2.3-beta+build"));
        assertEquals("2.1", BridgeShellModWriter.fmlShellVersion("v2.1"));
    }

    @Test
    void writesShellJarWithExpectedMetadata() throws IOException {
        var shell = tempDir.resolve("cache/demo-mod.jar.neofobric-shell.jar");
        BridgeShellModWriter.writeShellJar(shell, "demo_mod", "Demo \"Mod\"", "1.2.3+abc", "javafml");
        assertTrue(Files.isRegularFile(shell));

        try (var zip = new ZipFile(shell.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            assertTrue(entry != null, "shell must contain neoforge.mods.toml");
            var toml = new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(toml.contains("modLoader=\"javafml\""));
            assertTrue(toml.contains("modId=\"demo_mod\""));
            assertTrue(toml.contains("version=\"1.2.3\""));
            assertTrue(toml.contains("displayName=\"Demo 'Mod' (Fabric, bridged)\""));
        }
    }
}
