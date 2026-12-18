package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BridgeTomlSupportTest {
    @TempDir
    Path tempDir;

    @Test
    void parsesMultipleModsAndIgnoresDependencySections() {
        var toml = """
                modLoader="javafml"
                [[mods]]
                modId="first"
                version="1.2.3"
                displayName="First"
                [[dependencies.first]]
                modId="forge"
                versionRange="[47,)"
                type="required"
                [[dependencies.first]]
                modId="unrelated"
                [[mods]] #mandatory
                modId = "second" # comment
                version = '2.0' # trailing comment
                displayName = 'Second Mod'
                """;
        var mods = BridgeTomlSupport.parseForgeModsDotToml(toml);
        assertEquals(2, mods.size());
        assertEquals(List.of("first", "1.2.3", "First"), List.of(mods.get(0)));
        assertEquals(List.of("second", "2.0", "Second Mod"), List.of(mods.get(1)));
    }

    @Test
    void tomlValuesStripCommentsOnlyOutsideQuotes() {
        assertEquals("bagus_lib", BridgeTomlSupport.tomlValue("\"bagus_lib\" #mandatory"));
        assertEquals("a # b", BridgeTomlSupport.tomlValue("\"a # b\""));
        assertEquals("single", BridgeTomlSupport.tomlValue("'single' # comment"));
        assertEquals("plain", BridgeTomlSupport.tomlValue("plain # comment"));
        assertEquals("hello", BridgeTomlSupport.unquote("\"hello\""));
        assertEquals("a\"b", BridgeTomlSupport.unquote("\"a\\\"b\""));
        assertEquals("a\\b", BridgeTomlSupport.unquote("\"a\\b\""));
        assertNull(BridgeTomlSupport.unquote("not-quoted"));
        assertEquals("x", BridgeTomlSupport.unquoteToml("'x'"));
        assertEquals("raw", BridgeTomlSupport.unquoteToml("raw"));
    }

    @Test
    void splitsTopLevelCommasAndConvertsArraysAndNumbers() {
        assertEquals(3, BridgeTomlSupport.splitTopLevel("\"a,b\", c, \"d,e\"").size());
        var array = BridgeTomlSupport.convertTomlValue("[\"a,b\", \"c\"]");
        assertEquals(List.of("a,b", "c"), array);
        assertEquals("42", ((BridgeTomlSupport.RawJson) BridgeTomlSupport.convertTomlValue("42")).text());
        assertEquals("true", ((BridgeTomlSupport.RawJson) BridgeTomlSupport.convertTomlValue("true")).text());
        assertNull(BridgeTomlSupport.convertTomlValue("{ inline = true }"));
        assertNull(BridgeTomlSupport.convertTomlValue("[\"unterminated\""));
    }

    @Test
    void extractModPropertiesReencodesNestedTables() {
        var toml = """
                [modproperties.demo]
                ignored="no"

                [modproperties.demo.platform]
                key="value"
                list=["a", "b,c"]
                count=3
                enabled=true
                "quoted.key"="quoted value"
                """;
        var json = BridgeTomlSupport.extractModPropertiesJson(toml, "demo");
        assertEquals(
                "\"platform\":{\"key\":\"value\",\"list\":[\"a\",\"b,c\"],\"count\":3,\"enabled\":true,"
                        + "\"quoted.key\":\"quoted value\"}",
                json);
    }

    @Test
    void extractModPropertiesBacksOffOnUnsupportedValue() {
        var toml = """
                [modproperties.demo.platform]
                key=value
                """;
        assertNull(BridgeTomlSupport.extractModPropertiesJson(toml, "demo"));
        assertNull(BridgeTomlSupport.extractModPropertiesJson("[other]\nx=1", "demo"));
    }

    @Test
    void readForgeModsDotTomlHandlesMissingJarAndMissingEntry() throws IOException {
        assertTrue(BridgeTomlSupport.readForgeModsDotToml(tempDir.resolve("absent.jar")).isEmpty());

        var withoutToml = tempDir.resolve("without-toml.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(withoutToml))) {
            out.putNextEntry(new ZipEntry("fabric.mod.json"));
            out.write("{}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertTrue(BridgeTomlSupport.readForgeModsDotToml(withoutToml).isEmpty());

        var withToml = tempDir.resolve("with-toml.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(withToml))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            out.write("""
                    [[mods]]
                    modId="demo"
                    version="1.0"
                    displayName="Demo"
                    """.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        var mods = BridgeTomlSupport.readForgeModsDotToml(withToml);
        assertEquals(1, mods.size());
        assertEquals("demo", mods.get(0)[0]);
        assertEquals("1.0", mods.get(0)[1]);
        assertEquals("Demo", mods.get(0)[2]);
    }
}
