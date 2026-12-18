package net.neoforged.fabricbridge.discovery;

import net.neoforged.fabricbridge.config.BridgeOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.net.URI;
import java.util.Map;
import net.neoforged.fml.jarcontents.CompositeJarContents;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarmoduleinfo.JarModuleInfo;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.moddiscovery.readers.JarModsDotTomlModFileReader;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads the small TOML subset used by NeoForge mod metadata and mod properties. */
final class BridgeTomlSupport {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeTomlSupport.class);

    private BridgeTomlSupport() {}

    /**
     * {@return {id, version, displayName} of every {@code [[mods]]} entry in the jar's
     *         {@code neoforge.mods.toml}, or an empty list when the jar has none}
     *
     * <p>Deliberately a section-aware line scan rather than a TOML parser: only {@code modId} /
     * {@code version} / {@code displayName} lines inside {@code [[mods]]} are read, so the
     * {@code modId = ...} lines of {@code [[dependencies.x]]} blocks (which name other mods, not this
     * jar's) are never mistaken for a mod.
     */
    static java.util.List<String[]> readForgeModsDotToml(Path jarPath) {
        var mods = new ArrayList<String[]>();
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return mods;
            }
            var text = new String(BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            mods.addAll(parseForgeModsDotToml(text));
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not read neoforge.mods.toml of {}", jarPath, e);
        }
        return mods;
    }

    static java.util.List<String[]> parseForgeModsDotToml(String text) {        var mods = new ArrayList<String[]>();
        String id = null;
        String version = "";
        String displayName = "";
        var inModsSection = false;
        for (var rawLine : text.split("\n")) {
            var line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("[")) {
                if (inModsSection && id != null) {
                    mods.add(new String[] { id, version, displayName });
                }
                // A section header may carry a trailing comment ("[[mods]] #mandatory" - FancyMenu does
                // exactly that); the comment must not make the header unrecognizable.
                var headerEnd = line.indexOf('#');
                var header = headerEnd >= 0 ? line.substring(0, headerEnd).strip() : line;
                inModsSection = header.startsWith("[[mods]]") && header.endsWith("]]");
                if (!inModsSection) {
                    id = null;
                    version = "";
                    displayName = "";
                }
                continue;
            }
            if (!inModsSection) {
                continue;
            }
            var eq = line.indexOf('=');
            if (eq < 0) {
                continue;
            }
            var key = line.substring(0, eq).strip();
            var value = tomlValue(line.substring(eq + 1).strip());
            switch (key) {
                case "modId" -> id = value;
                case "version" -> version = value;
                case "displayName" -> displayName = value;
                default -> { }
            }
        }
        if (inModsSection && id != null) {
            mods.add(new String[] { id, version, displayName });
        }
        return mods;
    }

    /**
     * {@return the JSON members for the synthetic Fabric {@code custom} block built from the mod's
     * {@code [modproperties.<id>...]} tables, without the outer braces, or {@code null} when there
     * are none}
     *
     * <p>Mod properties are how a multi-loader mod hands loader-specific data to code on the NeoForge
     * side (Tapestry declares its platform implementations there), and they mirror the Fabric
     * {@code custom} block's shape - so the tables are re-encoded as JSON and offered under the same
     * key. Only the subset these tables actually use is understood: nested table paths, quoted
     * strings, string arrays, numbers and booleans; anything else stops the conversion for that
     * value (and a value that fails to convert makes the whole block back off to the Fabric copy).
     */
    static String extractModPropertiesJson(String toml, String modId) {
        // The bracket is already stripped from the header at this point, so the prefix matches on
        // the plain dotted path.
        var prefix = "modproperties." + modId;
        var root = new LinkedHashMap<String, Object>();
        java.util.List<String> path = null;
        for (var rawLine : toml.split("\n")) {
            var line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("[")) {
                var end = line.indexOf(']');
                if (end < 0) {
                    path = null;
                    continue;
                }
                var header = line.substring(1, end).strip();
                if (!header.startsWith(prefix + ".") || header.length() <= prefix.length() + 1) {
                    path = null;
                    continue;
                }
                var parts = new ArrayList<>(java.util.List.of(header.substring(prefix.length() + 1).split("\\.")));
                for (int i = 0; i < parts.size(); i++) {
                    // Segments are bare identifiers in practice, but a quoted one keeps its quotes off.
                    var segment = parts.get(i).strip();
                    var unquoted = unquote(segment);
                    parts.set(i, unquoted != null ? unquoted : segment);
                }
                path = parts;
                continue;
            }
            if (path == null) {
                continue;
            }
            var eq = line.indexOf('=');
            if (eq < 0) {
                continue;
            }
            var rawKey = line.substring(0, eq).strip();
            var unquotedKey = unquote(rawKey);
            var key = unquotedKey != null ? unquotedKey : rawKey;
            var value = convertTomlValue(line.substring(eq + 1).strip());
            if (key == null || value == null) {
                // One unreadable entry would corrupt the whole block, so the conversion gives up
                // and the caller falls back to the Fabric copy of the data.
                return null;
            }
            Map<String, Object> dir = root;
            for (int i = 0; i < path.size(); i++) {
                var segment = path.get(i);
                @SuppressWarnings("unchecked")
                var next = (Map<String, Object>) dir.computeIfAbsent(segment,
                        k -> new LinkedHashMap<String, Object>());
                if (i == path.size() - 1) {
                    next.put(key, value);
                }
                dir = next;
            }
        }
        if (root.isEmpty()) {
            return null;
        }
        var json = new StringBuilder();
        writeJsonMembers(root, json);
        return json.toString();
    }

    static void writeJsonMembers(Map<String, Object> map, StringBuilder json) {
        var first = true;
        for (var entry : map.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(escapeJson(entry.getKey())).append("\":");
            var value = entry.getValue();
            if (value instanceof String s) {
                json.append('"').append(escapeJson(s)).append('"');
            } else if (value instanceof RawJson raw) {
                json.append(raw.text());
            } else if (value instanceof java.util.List<?> list) {
                json.append('[');
                var firstItem = true;
                for (var item : list) {
                    if (!firstItem) {
                        json.append(',');
                    }
                    firstItem = false;
                    json.append('"').append(escapeJson(String.valueOf(item))).append('"');
                }
                json.append(']');
            } else {
                @SuppressWarnings("unchecked")
                var nested = (Map<String, Object>) value;
                json.append('{');
                writeJsonMembers(nested, json);
                json.append('}');
            }
        }
    }

    static Object convertTomlValue(String value) {
        if (value.startsWith("[")) {
            if (!value.endsWith("]")) {
                return null;
            }
            var items = new ArrayList<String>();
            for (var part : splitTopLevel(value.substring(1, value.length() - 1))) {
                var item = unquote(part.strip());
                if (item == null) {
                    return null;
                }
                items.add(item);
            }
            return items;
        }
        var unquoted = unquote(value);
        if (unquoted != null) {
            return unquoted;
        }
        // Numbers and booleans pass through: their toml and JSON spellings are the same.
        if (value.matches("-?\\d+(\\.\\d+)?|true|false")) {
            return new RawJson(value);
        }
        return null;
    }

    static java.util.List<String> splitTopLevel(String text) {
        var parts = new ArrayList<String>();
        var current = new StringBuilder();
        var inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' && (i == 0 || text.charAt(i - 1) != '\\')) {
                inString = !inString;
                current.append(c);
            } else if (c == ',' && !inString) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (!current.toString().strip().isEmpty()) {
            parts.add(current.toString());
        }
        return parts;
    }

    static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1)
                    .replace("\\\\", "\\")
                    .replace("\\\"", "\"");
        }
        return null;
    }

    /**
     * {@return the value of one TOML assignment in a mods.toml, comment and all}
     *
     * <p>NeoForge's MDK template writes its entries with a trailing annotation - {@code modId = "bagus_lib"
     * #mandatory} - and a plain unquote hands back {@code "bagus_lib" #mandatory} (quotes and comment included),
     * which then went on to become a file name. The comment is cut first, then the quotes.
     */
    static String tomlValue(String value) {
        var inSingle = false;
        var inDouble = false;
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '#' && !inSingle && !inDouble) {
                value = value.substring(0, i);
                break;
            }
        }
        return unquoteToml(value.strip());
    }

    static String unquoteToml(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static record RawJson(String text) {}

}