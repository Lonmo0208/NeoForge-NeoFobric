package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class PatchCacheTest {
    @TempDir
    Path tempDir;

    private static final List<String> DIAGNOSTIC_SWITCHES = List.of(
            "neofobric.noTransferBridge",
            "neofobric.noHandlerFix",
            "neofobric.noHandlerExtension",
            "neofobric.noAccessorRenames",
            "neofobric.neutralizeAccessors",
            "neofobric.shadePlatformCopies",
            "neofobric.keepFabricDefaultFont",
            "neofobric.keepCreateWorldOpenFlowsMixin",
            "neofobric.keepOwoCompoundTagMixin",
            "neofobric.keepOwoFreezeHooks",
            "neofobric.keepRegistrySyncBlocksMixin",
            "neofobric.keepReglassCreativeMixin",
            "neofobric.noIrisModPipelineFallback");

    @Test
    void stampHasStableFormatWithJarGameBridgeModSetEnvironmentAndSwitches() throws IOException {
        var jar = tempDir.resolve("mods/demo.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "jar-bytes");
        var game = tempDir.resolve("game.jar");
        Files.writeString(game, "game-bytes");
        var extra = tempDir.resolve("extra.jar");
        Files.writeString(extra, "extra-bytes");

        Files.setLastModifiedTime(jar, FileTime.fromMillis(1_700_000_000_000L));
        Files.setLastModifiedTime(game, FileTime.fromMillis(1_700_000_001_000L));
        Files.setLastModifiedTime(extra, FileTime.fromMillis(1_700_000_002_000L));

        var jarSize = Files.size(jar);
        var jarMtime = Files.getLastModifiedTime(jar).toMillis();
        var gameSize = Files.size(game);
        var gameMtime = Files.getLastModifiedTime(game).toMillis();
        var extraSize = Files.size(extra);
        var extraMtime = Files.getLastModifiedTime(extra).toMillis();

        try (var resolver = new MixinJarPatcher.TargetResolver(List.of(game), List.of(extra))) {
            var expected = "v1/" + jarSize + ":" + jarMtime
                    + "/" + gameSize + ":" + gameMtime + ","
                    + "/" + PatchCache.bridgeStamp()
                    + "/" + extra.getFileName() + ":" + extraSize + ":" + extraMtime + ";"
                    + "/" + MixinJarPatcher.currentEnvironmentName()
                    + "/" + PatchCache.diagnosticSwitchStamp();
            assertEquals(expected, PatchCache.patchCacheStamp(jar, resolver));

            Files.setLastModifiedTime(jar, FileTime.fromMillis(1_700_000_003_000L));
            assertNotEquals(expected, PatchCache.patchCacheStamp(jar, resolver));
            assertNull(PatchCache.patchCacheStamp(tempDir.resolve("missing.jar"), resolver));
        }
    }

    @Test
    void diagnosticSwitchStampNamesEverySwitchAndTracksValues() {
        var previous = new LinkedHashMap<String, String>();
        for (var name : DIAGNOSTIC_SWITCHES) {
            previous.put(name, System.getProperty(name));
            System.clearProperty(name);
        }
        try {
            assertEquals("neofobric.noTransferBridge=;neofobric.noHandlerFix=;neofobric.noHandlerExtension="
                            + ";neofobric.noAccessorRenames=;neofobric.neutralizeAccessors="
                            + ";neofobric.shadePlatformCopies=;neofobric.keepFabricDefaultFont="
                            + ";neofobric.keepCreateWorldOpenFlowsMixin=;neofobric.keepOwoCompoundTagMixin="
                            + ";neofobric.keepOwoFreezeHooks=;neofobric.keepRegistrySyncBlocksMixin="
                            + ";neofobric.keepReglassCreativeMixin=;neofobric.noIrisModPipelineFallback=;",
                    PatchCache.diagnosticSwitchStamp());

            System.setProperty("neofobric.noHandlerFix", "1");
            var withSwitch = PatchCache.diagnosticSwitchStamp();
            assertTrue(withSwitch.contains("neofobric.noHandlerFix=1;"));
            assertFalse(withSwitch.contains("neofobric.noHandlerFix=;"));
        } finally {
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) {
                    System.clearProperty(entry.getKey());
                } else {
                    System.setProperty(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    @Test
    void cacheEntriesRoundTripAndInvalidate() throws IOException {
        var jar = tempDir.resolve("mods/cache.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "original");

        var patched = MixinJarPatcher.realignedPath(jar);
        var cacheFile = PatchCache.patchCacheFile(jar);
        assertEquals(patched.resolveSibling(patched.getFileName() + ".neofobric-stamp"), cacheFile);

        assertNull(PatchCache.readPatchCache(jar, null));
        assertNull(PatchCache.readPatchCache(jar, "stamp"));

        PatchCache.writePatchCache(jar, "stamp", false);
        assertEquals("unchanged:stamp", Files.readString(cacheFile));
        assertEquals(jar, PatchCache.readPatchCache(jar, "stamp"));
        assertNull(PatchCache.readPatchCache(jar, "other"));

        PatchCache.writePatchCache(jar, "stamp2", true);
        assertEquals("patched:stamp2", Files.readString(cacheFile));
        assertNull(PatchCache.readPatchCache(jar, "stamp2"), "a missing patched copy must not be returned");
        Files.createDirectories(patched.getParent());
        Files.writeString(patched, "patched");
        assertEquals(patched, PatchCache.readPatchCache(jar, "stamp2"));

        PatchCache.writePatchCache(jar, null, true);
        assertEquals("patched:stamp2", Files.readString(cacheFile), "null stamps are not written");

        PatchCache.invalidatePatchCache(jar);
        assertFalse(Files.exists(cacheFile));
        assertNull(PatchCache.readPatchCache(jar, "stamp2"));
    }
}
