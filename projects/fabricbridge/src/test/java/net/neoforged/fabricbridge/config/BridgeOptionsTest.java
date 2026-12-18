package net.neoforged.fabricbridge.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class BridgeOptionsTest {
    private static BridgeOptions options(Map<String, String> values) {
        return new BridgeOptions(values::get);
    }

    @Test
    void registryKeysAreUniqueAndWellFormed() {
        var keys = new HashSet<String>();
        for (var option : BridgeOptions.Option.values()) {
            assertTrue(option.key().startsWith("neofobric."), option.name());
            assertTrue(keys.add(option.key()), "duplicate option key " + option.key());
            assertNotNull(option.scope());
            assertNotNull(option.type());
            assertFalse(option.description().isBlank(), "missing description for " + option.key());
        }
    }

    @Test
    void booleanSemanticsMatchTheLegacySystemPropertyCalls() {
        var defaults = options(Map.of());
        assertFalse(defaults.enabled(BridgeOptions.Option.DISABLED));
        assertTrue(defaults.enabled(BridgeOptions.Option.INITIALISER_INJECTION_SAFE));
        assertTrue(defaults.enabled(BridgeOptions.Option.SELF_CHECK));

        var values = new HashMap<String, String>();
        values.put("neofobric.disabled", "TRUE");
        values.put("neofobric.initialiserInjectionSafe", "false");
        values.put("neofobric.selfCheck", "false");
        var set = options(values);
        assertTrue(set.enabled(BridgeOptions.Option.DISABLED));
        assertFalse(set.enabled(BridgeOptions.Option.INITIALISER_INJECTION_SAFE));
        assertFalse(set.enabled(BridgeOptions.Option.SELF_CHECK));

        values.put("neofobric.selfCheck", "FALSE");
        assertTrue(options(values).enabled(BridgeOptions.Option.SELF_CHECK),
                "legacy selfCheck check only disabled on the literal lowercase false");
    }

    @Test
    void integersAndStringsUseDefaultsAndFallbacks() {
        var defaults = options(Map.of());
        assertEquals(400, defaults.integer(BridgeOptions.Option.SELF_CHECK_SERVER_TICKS));
        assertEquals(null, defaults.string(BridgeOptions.Option.SHELL_LANGUAGE_LOADER));
        assertEquals("fallback", defaults.string(BridgeOptions.Option.SHELL_LANGUAGE_LOADER, "fallback"));

        var values = new HashMap<String, String>();
        values.put("neofobric.selfCheckServerTicks", "17");
        values.put("neofobric.shellLanguageLoader", "custom");
        var set = options(values);
        assertEquals(17, set.integer(BridgeOptions.Option.SELF_CHECK_SERVER_TICKS));
        assertEquals("custom", set.string(BridgeOptions.Option.SHELL_LANGUAGE_LOADER, "fallback"));

        values.put("neofobric.selfCheckServerTicks", "not-a-number");
        assertEquals(400, options(values).integer(BridgeOptions.Option.SELF_CHECK_SERVER_TICKS));
    }

    @Test
    void wrongAccessorsAreRejected() {
        var opts = options(Map.of());
        assertThrows(IllegalArgumentException.class, () -> opts.enabled(BridgeOptions.Option.SHELL_LANGUAGE_LOADER));
        assertThrows(IllegalArgumentException.class, () -> opts.integer(BridgeOptions.Option.DISABLED));
        assertThrows(IllegalArgumentException.class, () -> opts.string(BridgeOptions.Option.DISABLED));
    }

    @Test
    void activeAndSummaryReportOnlyExplicitlySetOptions() {
        assertEquals("no neofobric.* options set", options(Map.of()).summary());

        var values = new HashMap<String, String>();
        values.put("neofobric.disabled", "true");
        values.put("neofobric.traceTags", "true");
        var opts = options(values);
        assertEquals(2, opts.active().size());
        var summary = opts.summary();
        assertTrue(summary.contains("neofobric.disabled=true"));
        assertTrue(summary.contains("neofobric.traceTags=true [DIAG]"));
    }

    @Test
    void scopesSeparateCompatibilityBehaviourAndDiagnostics() {
        assertEquals(BridgeOptions.Scope.PRODUCTION, BridgeOptions.Option.INITIALISER_INJECTION_SAFE.scope());
        assertEquals(BridgeOptions.Scope.BEHAVIOUR, BridgeOptions.Option.NO_JAR_PATCHER.scope());
        assertEquals(BridgeOptions.Scope.BEHAVIOUR, BridgeOptions.Option.NO_PATCH_CACHE.scope());
        assertEquals(BridgeOptions.Scope.COMPAT, BridgeOptions.Option.SHADE_PLATFORM_COPIES.scope());
        assertEquals(BridgeOptions.Scope.COMPAT, BridgeOptions.Option.INJECT_INTERFACES.scope());
        assertEquals(BridgeOptions.Scope.COMPAT, BridgeOptions.Option.CODEC_REDIRECT.scope());
        assertEquals(BridgeOptions.Scope.DIAGNOSTIC, BridgeOptions.Option.TRACE_TAGS.scope());

        var values = new HashMap<String, String>();
        values.put("neofobric.noJarPatcher", "true");
        values.put("neofobric.shadePlatformCopies", "true");
        values.put("neofobric.traceTags", "true");
        var summary = options(values).summary();
        assertTrue(summary.contains("neofobric.noJarPatcher=true [BEHAVIOUR]"), summary);
        assertTrue(summary.contains("neofobric.shadePlatformCopies=true [COMPAT]"), summary);
        assertTrue(summary.contains("neofobric.traceTags=true [DIAG]"), summary);
    }

    @Test
    void temporaryBisectionSwitchesHaveBeenRemoved() {
        var keys = new HashSet<String>();
        for (var option : BridgeOptions.Option.values()) {
            keys.add(option.key());
        }
        for (var removed : List.of(
                "neofobric.registryProbe", "neofobric.componentProbe", "neofobric.createProbe",
                "neofobric.schematicTest", "neofobric.transferProbe", "neofobric.debugTags",
                "neofobric.debugContinuity", "neofobric.ctorRetarget", "neofobric.debugDropNoxesiumMixins",
                "neofobric.layerProbe", "neofobric.debugFluidTypes", "neofobric.debugSkipEntrypoints")) {
            assertFalse(keys.contains(removed), "temporary option still registered: " + removed);
        }
    }

    @Test
    void sourceReadsOptionsOnlyThroughThisRegistry() throws IOException {
        Path mainSources = Path.of("src/main/java");
        assertTrue(Files.isDirectory(mainSources), "expected fabricbridge test working directory, got " + Path.of("").toAbsolutePath());
        try (Stream<Path> files = Files.walk(mainSources)) {
            var offenders = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.endsWith("config/BridgeOptions.java"))
                    .filter(path -> {
                        try {
                            var text = Files.readString(path);
                            return text.contains("Boolean.getBoolean(\"neofobric.")
                                    || text.contains("Integer.getInteger(\"neofobric.")
                                    || text.contains("System.getProperty(\"neofobric.")
                                    || text.contains("Boolean.parseBoolean(System.getProperty(\"neofobric.");
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .map(Path::toString)
                    .toList();
            assertTrue(offenders.isEmpty(), "raw neofobric.* property reads outside BridgeOptions: " + offenders);
        }
    }
}
