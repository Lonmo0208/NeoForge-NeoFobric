package net.neoforged.fabricbridge.discovery;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.readEntry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.neoforged.fabricbridge.compbridlnk.MixinConfigCompat;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-entry policy for a jar being realigned: partial fonts, Fabric mixin-config resource rewrites,
 * shaded-name text entries and stripping stale signature/digest metadata.
 */
final class JarEntryPolicy {
    private static final Logger LOGGER = LoggerFactory.getLogger(JarEntryPolicy.class);

    private JarEntryPolicy() {}

    /**
     * Fabric mods' partial {@code assets/minecraft/font/default.json} replaces the vanilla font when
     * Fabric API's resource loader registers the mod pack, dropping unifont and turning every CJK glyph
     * into a box. Keep files that still reference unifont; drop partial ones from the patched copy.
     */
    static boolean shouldDropPartialDefaultFont(Path jarPath, ZipFile zip, ZipEntry entry) throws IOException {
        if (!entry.getName().equals("assets/minecraft/font/default.json")
                || BridgeOptions.system().enabled(BridgeOptions.Option.KEEP_FABRIC_DEFAULT_FONT)) {
            return false;
        }
        var fontJson = new String(readEntry(zip, entry), StandardCharsets.UTF_8);
        if (fontJson.contains("unifont")) {
            return false;
        }
        LOGGER.info("[NeoFobric] Dropped {} from {} so it cannot replace the vanilla font",
                entry.getName(), jarPath.getFileName());
        return true;
    }

    /** Applies the known jar-resource compatibility rules to one entry and records any rewritten entries. */
    static void applyResourceCompat(Path jarPath, ZipFile zip, ZipEntry entry,
            List<String> entries, Map<String, byte[]> patched) {
        var resourceCompat = MixinConfigCompat.patch(
                jarPath.getFileName().toString(), entry.getName(), () -> readEntry(zip, entry));
        if (resourceCompat.changed()) {
            patched.put(entry.getName(), resourceCompat.replacement());
        }
        for (var generated : resourceCompat.generated()) {
            entries.add(generated.path());
            patched.put(generated.path(), generated.bytes());
        }
    }

    /**
     * Text entries name shaded classes too: a Fabric class tweaker injects the missing interface into
     * the game's lookup class by name, and it is read after this pass, so the text has to move with them.
     */
    static void applyShadedTextRewrite(ZipFile zip, ZipEntry entry,
            Map<String, String> shading, Map<String, byte[]> patched) throws IOException {
        if (shading.isEmpty() || entry.getName().endsWith(".class")) {
            return;
        }
        var text = new String(readEntry(zip, entry), StandardCharsets.UTF_8);
        var rewritten = text;
        for (var moved : shading.entrySet()) {
            rewritten = rewritten.replace(moved.getKey(), moved.getValue())
                    .replace(moved.getKey().replace('/', '.'), moved.getValue().replace('/', '.'));
        }
        if (!rewritten.equals(text)) {
            patched.put(entry.getName(), rewritten.getBytes(StandardCharsets.UTF_8));
            LOGGER.info("[NeoFobric] Moved the shaded classes in {}", entry.getName());
        }
    }

    /** {@return whether the entry is signature metadata that cannot describe a patched jar} */
    static boolean isSignatureEntry(String name) {
        if (!name.startsWith("META-INF/")) {
            return false;
        }
        var upper = name.toUpperCase(java.util.Locale.ROOT);
        return upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC");
    }

    /** {@return whether a manifest line carries a digest attribute or one of its wrapped continuation lines} */
    static boolean isDigestLine(String line) {
        var colon = line.indexOf(':');
        if (colon < 0) {
            return false;
        }
        var key = line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT);
        return key.endsWith("-digest") || key.equals("signature-version") || key.equals("signature-algorithm");
    }

    /**
     * Rewrites {@code META-INF/MANIFEST.MF}, dropping per-entry digest attributes and their wrapped
     * continuation lines while keeping the rest of the manifest intact.
     */
    static byte[] stripManifestDigests(ZipFile zip, ZipEntry entry) throws IOException {
        var stripped = new ByteArrayOutputStream();
        try (var in = zip.getInputStream(entry);
                var reader = new java.io.BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            var droppingDigest = false;
            while ((line = reader.readLine()) != null) {
                if (isDigestLine(line)) {
                    // The value wraps at 72 bytes; its continuation lines start with a space and have to
                    // go too, or they attach to the preceding attribute.
                    droppingDigest = true;
                    continue;
                }
                if (droppingDigest && line.startsWith(" ")) {
                    continue;
                }
                droppingDigest = false;
                stripped.write(line.getBytes(StandardCharsets.UTF_8));
                stripped.write('\r');
                stripped.write('\n');
            }
        }
        return stripped.toByteArray();
    }
}