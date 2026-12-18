package net.neoforged.fabricbridge.discovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Detects Sodium builds that need the FRAPI emitter gate and writes flattened emitter-gated copies. */
final class SodiumEmitterGate {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(SodiumEmitterGate.class);

    private SodiumEmitterGate() {}

    /**
     * {@return whether this FML mod file is Sodium's NeoForge build while the Fabric renderer API loads,
     * the combination under which its FRAPI emitter would activate and drop Continuity's tint}
     *
     * <p>On upstream NeoForge no Fabric renderer API exists, so Sodium's own check answers false and its
     * default emitter runs; the bridge's Fabric modules make that check succeed here, which is the one
     * state the NeoForge build was never shipped for. Forcing the default emitter restores the path
     * where every quad is re-tinted by Sodium's own per-block color provider (see
     * compbridlnk.SodiumFrapiGate).
     */
    static boolean sodiumRunsItsFrapiEmitter(Path jarPath, java.util.Set<String> loadedFabricIds) {
        // The set is keyed by normalizeModId, which folds dashes to underscores.
        if (!loadedFabricIds.contains("fabric_renderer_api_v1")) {
            return false;
        }
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return false;
            }
            var text = new String(BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            boolean inModsBlock = false;
            for (var rawLine : text.split("\n", -1)) {
                var stripped = rawLine.strip();
                if (stripped.startsWith("[")) {
                    inModsBlock = stripped.equals("[[mods]]");
                    continue;
                }
                if (inModsBlock && stripped.startsWith("modId")) {
                    var eq = stripped.indexOf('=');
                    if (eq >= 0 && "sodium".equals(BridgeTomlSupport.tomlValue(stripped.substring(eq + 1).strip()))) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not read {} while checking for Sodium's FRAPI emitter gate", jarPath, e);
            return false;
        }
    }

    /**
     * Writes the emitter-gated copy of Sodium's NeoForge mod file: a flat jar carrying every class of
     * the wrapper and of its nested code jar, with the FRAPI emitter provider patched to answer
     * disabled.
     *
     * <p>The copy cannot keep the jarjar layout: a mod file that enters through the discovery pipeline
     * (as every bridge-claimed file does) does not get its nested jar wired into the mod - the original
     * works only because the folder locator resolves the jarjar chain itself. Flattening makes the copy
     * a plain single-file mod, wired exactly like the original, with the wrapper's {@code [[mods]]} and
     * {@code [[mixins]]} tables staying authoritative. Metadata follows the nested jar when it carries
     * any: Sodium's wrapper can be an FML {@code LIBRARY} (a launcher-warning tool whose manifest says
     * {@code FMLModType: LIBRARY}) with only the nested jar being the mod, so keeping the wrapper's
     * manifest would make FML register the flattened copy as a library again and every dependency
     * would report "sodium is not installed". Service files the two jars both carry are concatenated.
     */
    static Path writeSodiumEmitterGateCopy(Path modsDir, Path jarPath) {
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        var copy = cacheDir.resolve(jarPath.getFileName().toString() + SODIUM_GATE_SUFFIX);
        try {
            Files.createDirectories(cacheDir);
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                byte[] innerBytes = null;
                var outerEntries = new LinkedHashMap<String, byte[]>();
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    var entryName = entry.getName();
                    if (BridgeFabricModLocator.isJarSignature(entryName) || entryName.equals("META-INF/jarjar/metadata.json")) {
                        continue;
                    }
                    if (entryName.startsWith("META-INF/jarjar/") && entryName.endsWith(".jar")) {
                        try (var in = zip.getInputStream(entry)) {
                            innerBytes = in.readAllBytes();
                        }
                        continue;
                    }
                    try (var in = zip.getInputStream(entry)) {
                        outerEntries.put(entryName, in.readAllBytes());
                    }
                }
                if (innerBytes == null) {
                    LOGGER.warn("[NeoFobric] The emitter gate found no nested code jar in {} - the original "
                            + "file stays in place instead", jarPath.getFileName());
                    return null;
                }
                var gated = false;
                byte[] innerManifest = null;
                byte[] innerModsToml = null;
                var merged = new LinkedHashMap<String, byte[]>(outerEntries);
                try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(innerBytes))) {
                    java.util.zip.ZipEntry innerEntry;
                    while ((innerEntry = in.getNextEntry()) != null) {
                        var name = innerEntry.getName();
                        if (BridgeFabricModLocator.isJarSignature(name) || name.endsWith("/")) {
                            continue;
                        }
                        var bytes = in.readAllBytes();
                        if (name.equals("META-INF/MANIFEST.MF")) {
                            innerManifest = bytes;
                            continue;
                        }
                        if (name.equals("META-INF/neoforge.mods.toml")) {
                            innerModsToml = bytes;
                            continue;
                        }
                        if (name.equals(net.neoforged.fabricbridge.compbridlnk.SodiumFrapiGate.PROVIDER_CLASS)) {
                            var rewritten = net.neoforged.fabricbridge.compbridlnk.SodiumFrapiGate
                                    .forceDefaultEmitter(bytes);
                            if (rewritten != null) {
                                bytes = rewritten;
                                gated = true;
                            }
                        }
                        var existing = merged.get(name);
                        if (existing != null) {
                            if (name.startsWith("META-INF/services/")) {
                                merged.put(name, concatServiceEntries(existing, bytes));
                            }
                            // Anything else: the wrapper's own file wins, the nested copy is redundant.
                        } else {
                            merged.put(name, bytes);
                        }
                    }
                }
                // The nested jar may carry the mod (Sodium's wrapper can be an FML LIBRARY); its own
                // metadata has to win, or the flattened copy is registered as a library again.
                if (innerModsToml != null) {
                    merged.put("META-INF/neoforge.mods.toml", innerModsToml);
                }
                if (innerManifest != null) {
                    merged.put("META-INF/MANIFEST.MF", innerManifest);
                }
                if (!gated) {
                    LOGGER.warn("[NeoFobric] The emitter-gated Sodium copy carries no patched provider - "
                            + "the original file stays in place instead");
                    return null;
                }
                try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(copy,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING))) {
                    for (var flattened : merged.entrySet()) {
                        out.putNextEntry(new java.util.zip.ZipEntry(flattened.getKey()));
                        out.write(flattened.getValue());
                        out.closeEntry();
                    }
                }
            }
            return copy;
        } catch (IOException e) {
            LOGGER.error("[NeoFobric] Could not write the emitter-gated copy of {}", jarPath, e);
            return null;
        }
    }

    static byte[] concatServiceEntries(byte[] first, byte[] second) {
        var lines = new java.util.LinkedHashSet<String>();
        for (var part : new byte[][] {first, second}) {
            for (var line : new String(part, java.nio.charset.StandardCharsets.UTF_8).split("\n", -1)) {
                var stripped = line.strip();
                if (!stripped.isEmpty() && !stripped.startsWith("#")) {
                    lines.add(stripped);
                }
            }
        }
        var out = new java.lang.StringBuilder();
        for (var line : lines) {
            out.append(line).append('\n');
        }
        return out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    static final String SODIUM_GATE_SUFFIX = ".neofobric-emittergate.jar";


}
