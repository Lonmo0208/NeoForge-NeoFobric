package net.neoforged.fabricbridge.compbridlnk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.junit.jupiter.api.Test;

class MixinConfigCompatTest {
    private static BridgeOptions options(Map<String, String> values) {
        return new BridgeOptions(values::get);
    }

    private static String text(MixinConfigCompat.Result result) {
        assertNotNull(result.replacement());
        return new String(result.replacement(), StandardCharsets.UTF_8);
    }

    @Test
    void owoRemovesBothEntriesFromTheSameConfig() {
        var config = """
                {
                  "mixins": [
                    "serialization.CompoundTagMixin",
                    "MinecraftMixin",
                    "KeepMixin"
                  ]
                }
                """;
        var result = MixinConfigCompat.patch(options(Map.of()), "owo-lib-0.1.jar", "owo.mixins.json",
                () -> config.getBytes(StandardCharsets.UTF_8));
        var out = text(result);
        assertFalse(out.contains("serialization.CompoundTagMixin"));
        assertFalse(out.contains("MinecraftMixin"));
        assertTrue(out.contains("KeepMixin"));
    }

    @Test
    void reglassAndRegistrySyncDropTheirConflictingEntries() {
        var reglass = "{\n  \"client\": [\n    \"client.CreativeModeInventoryScreenMixin\",\n    \"KeepMixin\"\n  ]\n}\n";
        var reglassResult = MixinConfigCompat.patch(options(Map.of()), "reglass-1.jar", "reglass.mixins.json",
                () -> reglass.getBytes(StandardCharsets.UTF_8));
        assertFalse(text(reglassResult).contains("CreativeModeInventoryScreenMixin"));
        assertTrue(text(reglassResult).contains("KeepMixin"));

        var registrySync = "{\n  \"mixins\": [\n    \"BlocksMixin\",\n    \"KeepMixin\"\n  ]\n}\n";
        var syncResult = MixinConfigCompat.patch(options(Map.of()), "fabric-registry-sync-v0-1.jar",
                "fabric-registry-sync-v0.mixins.json", () -> registrySync.getBytes(StandardCharsets.UTF_8));
        assertFalse(text(syncResult).contains("BlocksMixin"));
        assertTrue(text(syncResult).contains("KeepMixin"));
    }

    @Test
    void keepFlagsRestoreTheEntries() {
        var config = "{\n  \"mixins\": [\n    \"BlocksMixin\",\n    \"MinecraftMixin\",\n    \"serialization.CompoundTagMixin\"\n  ]\n}\n";
        var options = options(Map.of(
                "neofobric.keepRegistrySyncBlocksMixin", "true",
                "neofobric.keepOwoFreezeHooks", "true",
                "neofobric.keepOwoCompoundTagMixin", "true"));
        assertNull(MixinConfigCompat.patch(options, "x.jar", "fabric-registry-sync-v0.mixins.json",
                () -> config.getBytes(StandardCharsets.UTF_8)).replacement());
        assertNull(MixinConfigCompat.patch(options, "x.jar", "owo.mixins.json",
                () -> config.getBytes(StandardCharsets.UTF_8)).replacement());
    }

    @Test
    void modelLoadingConfigGetsTheGeneratedMixin() {
        var config = "{\n  \"client\": [\n    \"SomeMixin\"\n  ]\n}\n";
        var result = MixinConfigCompat.patch(options(Map.of()), "fabric-model-loading-api-v1-1.jar",
                "fabric-model-loading-api-v1.mixins.json", () -> config.getBytes(StandardCharsets.UTF_8));
        assertTrue(text(result).contains("BridgeModelDiscoveryMixin"));
        assertEquals(1, result.generated().size());
        assertEquals(ModelDiscoveryCompat.MIXIN_CLASS_PATH, result.generated().get(0).path());
        var generatedClass = new org.objectweb.asm.ClassReader(result.generated().get(0).bytes());
        assertEquals("net/fabricmc/fabric/mixin/client/model/loading/BridgeModelDiscoveryMixin",
                generatedClass.getClassName());
    }

    @Test
    void noxesiumDiagnosticDropsOnlyListedEntries() {
        var config = "{\n  \"mixins\": [\n    \"foo.BarMixin\",\n    \"BazMixin\"\n  ]\n}\n";
        var result = MixinConfigCompat.patch(
                options(Map.of("neofobric.debugDropNoxesiumMixins", "BarMixin")),
                "noxesium-1.jar", "noxesium.mixins.json",
                () -> config.getBytes(StandardCharsets.UTF_8));
        assertFalse(text(result).contains("BarMixin"));
        assertTrue(text(result).contains("BazMixin"));
    }

    @Test
    void unrelatedEntriesAndJarsAreLeftAlone() {
        assertFalse(MixinConfigCompat.patch(options(Map.of()), "x.jar", "other.mixins.json",
                () -> "{}".getBytes(StandardCharsets.UTF_8)).changed());
        assertFalse(MixinConfigCompat.patch(options(Map.of()), "x.jar", "owo.mixins.json",
                () -> "{\"mixins\":[\"KeepMixin\"]}".getBytes(StandardCharsets.UTF_8)).changed());
    }
}
