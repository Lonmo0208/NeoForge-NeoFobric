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

/** Publishes the Fabric mod metadata consumed by the NeoForge mod list screen. */
final class BridgeModsMenuWriter {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeModsMenuWriter.class);

    private BridgeModsMenuWriter() {}

    /**
     * Writes the display metadata of every discovered Fabric mod to
     * {@code .neofobric/mods-menu.json}, which NeoForge's mod list screen reads back
     * (see {@code ModListContributions}). Also raises the {@code neofobric.active} flag the screen
     * gates the file read on, so a launch with the bridge disabled never shows a stale list.
     */
    static void writeModsMenuFile(Map<Path, FabricModInfo> fabricJars, Map<Path, Path> realignedJars) {
        System.setProperty("neofobric.active", "true");
        if (!fabricJars.isEmpty()) {
            // Fabric mods routinely add synced data to vanilla entities through a mixin; NeoForge's
            // verifyEntityDataAccessorRegistration rejects that outright. The bridge sets this flag so
            // the platform logs a warning instead, keeping those mods loadable when both peers run the
            // same Fabric mod set.
            System.setProperty("neofobric.allowForeignEntityData", "true");
        }
        var file = FMLPaths.GAMEDIR.get()
                .resolve(".neofobric").resolve("mods-menu.json");
        try {
            Files.createDirectories(file.getParent());
            var out = new StringBuilder(4096);
            out.append("{\"mods\":[");
            var first = true;
            var written = 0;
            var seenIds = new java.util.HashSet<String>();
            for (var entry : fabricJars.entrySet()) {
                var info = entry.getValue();
                // Two mods can carry the same nested jar (fabric-api bundles its modules, and sodium
                // bundles the same ones again), which would list the module twice. The first occurrence
                // is the one whose classes win in the composite module, so it is the one shown.
                if (!seenIds.add(info.modId())) {
                    continue;
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                written++;
                var effective = realignedJars.getOrDefault(entry.getKey(), entry.getKey());
                out.append("{\"id\":").append(jsonString(info.modId()))
                        .append(",\"name\":").append(jsonString(info.displayName()))
                        .append(",\"version\":").append(jsonString(info.version()))
                        .append(",\"description\":").append(jsonString(info.description()))
                        .append(",\"authors\":").append(jsonString(String.join(", ", info.authors())))
                        .append(",\"license\":").append(jsonString(info.license()))
                        .append(",\"website\":").append(jsonString(info.websiteUrl()))
                        .append(",\"issues\":").append(jsonString(info.issuesUrl()))
                        .append(",\"icon\":").append(jsonString(iconInJar(effective, info.iconPath())))
                        .append(",\"root\":").append(jsonString(effective.toString()))
                        .append(",\"bundledBy\":").append(jsonString(info.bundledBy()))
                        .append('}');
            }
            out.append("]}");
            Files.writeString(file, out.toString(), java.nio.charset.StandardCharsets.UTF_8);
            // The main menu's branding line reads this to show both loaders' mods in one count:
            // NeoForge counts its own through ModList, and this is the number of Fabric mods the
            // bridge loaded (one per mod id - nested jars that ship the same module twice collapse,
            // matching what the mod list screen shows).
            System.setProperty("neofobric.fabricModCount", Integer.toString(written));
            LOGGER.info("[NeoFobric] Published {} Fabric mod(s) to the mod list screen manifest", written);
        } catch (IOException e) {
            // Display only: a missing manifest means the mod list simply does not show Fabric mods.
            LOGGER.warn("[NeoFobric] Failed to write the mod list screen manifest {}", file, e);
        }
    }

    /**
     * {@return the icon path when the jar actually carries that entry, else null}
     *
     * <p>The mod list screen resolves a contributed icon against the jar and logs a warning per missing
     * one; the wover modules, for example, declare per-module icons their jars never ship, which would be
     * sixteen warnings on every open of the screen. An icon that is not there is simply not advertised,
     * and the screen draws its placeholder instead.
     */
    static String iconInJar(Path jarPath, String iconPath) {
        if (iconPath == null || iconPath.isEmpty()) {
            return null;
        }
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            return zip.getEntry(iconPath) != null ? iconPath : null;
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not check the icon {} of {}", iconPath, jarPath, e);
            return null;
        }
    }

    static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        var out = new StringBuilder(value.length() + 8);
        out.append('"');
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
        return out.toString();
    }

}