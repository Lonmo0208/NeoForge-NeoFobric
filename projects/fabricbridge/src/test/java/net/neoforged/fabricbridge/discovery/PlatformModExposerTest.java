package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class PlatformModExposerTest {
    @Test
    void extractsTopLevelCustomObjectWithoutConfusingValueStrings() {
        assertEquals("\"a\":1,\"nested\":{\"b\":\"} still string\"}",
                PlatformModExposer.extractTopLevelCustomInner(
                        "{\"id\":\"demo\",\"custom\":{\"a\":1,\"nested\":{\"b\":\"} still string\"}},\"x\":2}"));
        assertEquals("\"a\":1",
                PlatformModExposer.extractTopLevelCustomInner(
                        "{\"value\":\"custom\",\"custom\":{\"a\":1}}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"value\":\"custom\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"custom\":\"not-an-object\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"id\":\"demo\"}"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("{\"custom\":{\"a\":1"));
        assertNull(PlatformModExposer.extractTopLevelCustomInner("not-json"));
    }

    @Test
    void sanitisesFabricVersionsForFml() {
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion(null));
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion("  "));
        assertEquals("0.0.0", PlatformModExposer.sanitizeFabricVersion("${file.jarVersion}"));
        assertEquals("1.2.3+abc", PlatformModExposer.sanitizeFabricVersion("1.2.3+abc"));
        assertEquals("1-2", PlatformModExposer.sanitizeFabricVersion("1 2"));
    }
}
