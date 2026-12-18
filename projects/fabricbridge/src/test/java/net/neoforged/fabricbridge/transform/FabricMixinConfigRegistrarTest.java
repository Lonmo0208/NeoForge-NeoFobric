package net.neoforged.fabricbridge.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Pins the config folding/relaxing and parent lookup extracted from {@link FabricBootstrapProcessor}. */
class FabricMixinConfigRegistrarTest {
    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String string(byte[] data) {
        return new String(data, StandardCharsets.UTF_8);
    }

    @Test
    void defaultEnvironmentIsPinnedWithoutRewritingAlreadyPinnedConfigs() {
        var config = bytes("{\"mixins\":[\"ExampleMixin\"]}");
        var pinned = string(FabricMixinConfigRegistrar.pinMixinEnvironment(config));
        assertTrue(pinned.contains("DEFAULT"));
        assertTrue(pinned.contains("ExampleMixin"));

        var alreadyPinned = bytes("{\"environment\":\"DEFAULT\",\"target\":\"@env(DEFAULT)\",\"mixins\":[]}");
        assertEquals("{\"environment\":\"DEFAULT\",\"target\":\"@env(DEFAULT)\",\"mixins\":[]}", string(
                FabricMixinConfigRegistrar.pinMixinEnvironment(alreadyPinned)));
    }

    @Test
    void foldsTheMatchingDistSectionIntoMixinsAndDropsTheOtherOne() {
        var config = bytes("""
                {
                  "mixins": ["CommonMixin"],
                  "client": ["ClientMixin"],
                  "server": ["ServerMixin"]
                }
                """);
        var folded = string(FabricMixinConfigRegistrar.foldDistSections(config, true, "example.mixins.json"));
        assertNotNull(folded);
        assertTrue(folded.contains("CommonMixin"));
        assertTrue(folded.contains("ClientMixin"));
        assertFalse(folded.contains("ServerMixin"));
        assertFalse(folded.contains("\"client\""));
        assertFalse(folded.contains("\"server\""));

        assertNull(FabricMixinConfigRegistrar.foldDistSections(bytes("{\"mixins\":[]}"), true, "plain"));
    }

    @Test
    void readsParentConfigAndSkipsConfigsWithoutOne() {
        assertEquals("parent.mixins.json",
                FabricMixinConfigRegistrar.parentConfigOf(bytes("{\"parent\":\"parent.mixins.json\"}")));
        assertNull(FabricMixinConfigRegistrar.parentConfigOf(bytes("{\"mixins\":[]}")));
        assertNull(FabricMixinConfigRegistrar.parentConfigOf(bytes("not-json")));
    }
}
