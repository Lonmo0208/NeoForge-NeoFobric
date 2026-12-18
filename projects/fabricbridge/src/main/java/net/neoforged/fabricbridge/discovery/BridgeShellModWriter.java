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

/** Writes the class-less FML shell mod jars that give bridged Fabric mods a platform mod container and event bus. */
final class BridgeShellModWriter {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeShellModWriter.class);

    private BridgeShellModWriter() {}

    /**
     * NeoFobric: writes the shell FML mod for every Fabric mod that ships Architectury classes, so
     * Architectury's NeoForge build can resolve an event bus for it (see the call site). The shell
     * carries nothing but the mod metadata: same id and version as the Fabric mod, no classes, so it
     * cannot conflict with the Fabric side's copy of the mod.
     */
    static void registerArchitecturyShellMods(IDiscoveryPipeline pipeline, Path modsDir,
            Map<Path, FabricModInfo> fabricJars) {
        if (fabricJars.isEmpty()) {
            return;
        }
        // A real FML mod that FML's JarJar loads from a nested jar already answers Architectury's
        // event-bus lookup, and it brings the classes. Writing a class-less shell with the same id and
        // version competed with that jar in JarJar's selection ("Attempted to select a dependency jar
        // for JarJar which was passed in as source: tiny_config. Using jar(...neofobric-shell.jar)")
        // and the real jar was never loaded: spell_power then died with
        // NoClassDefFoundError: net/tiny_config/ConfigManager while bootstrap registered Attributes.
        var jarJarProvidedIds = new java.util.HashSet<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (Files.isRegularFile(jarPath)
                        && jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    BridgeFabricModLocator.collectJarJarModIds(jarPath, jarJarProvidedIds);
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder to check the JarJar-provided mod ids", e);
        }
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        var shellIds = new ArrayList<String>();
        var writtenShellIds = new java.util.HashSet<String>();
        // A shell is what makes FML answer `ModList.getModContainerById(<fabric id>)` with a container
        // that has an event bus; Architectury's NeoForge hooks need exactly that lookup while the
        // Fabric entrypoints run. `-Dneofobric.shellAllFabricMods=true` shells every bridged mod for
        // diagnosis.
        var allFabricMods = BridgeOptions.system().enabled(BridgeOptions.Option.SHELL_ALL_FABRIC_MODS);
        // Which loader the shell jars name. The bridge's loader hands out a bus that replays
        // registrations arriving after the platform's window closed.
        var shellLoader = BridgeOptions.system().string(BridgeOptions.Option.SHELL_LANGUAGE_LOADER, net.neoforged.fabricbridge.shell.BridgeShellLanguageLoader.NAME);
        for (var entry : fabricJars.entrySet()) {
            var jarPath = entry.getKey();
            var info = entry.getValue();
            var displayName = info.displayName() == null || info.displayName().isBlank()
                    ? info.modId() : info.displayName();
            if (!allFabricMods
                    && !net.neoforged.fabricbridge.compbridlnk.ArchitecturyCompat.usesArchitectury(jarPath)) {
                continue;
            }
            if (jarJarProvidedIds.contains(BridgeFabricModLocator.normalizeModId(info.modId()))) {
                continue;
            }
            // Fabric allows hyphens in mod ids; FML does not. The shell only exists so FML can hand the
            // Fabric mod an event bus, so its FML id can differ from the Fabric id (nothing depends on it).
            var shellId = fmlShellModId(info.modId());
            if (!writtenShellIds.add(shellId)) {
                continue;
            }
            var shell = cacheDir.resolve(jarPath.getFileName().toString() + SHELL_SUFFIX);
            try {
                Files.createDirectories(cacheDir);
                var toml = ("modLoader=\"" + shellLoader + "\"\n"
                        + "loaderVersion=\"[1,)\"\n"
                        + "license=\"See the Fabric build of this mod\"\n"
                        + "\n"
                        + "[[mods]]\n"
                        + "modId=\"" + shellId + "\"\n"
                        + "version=\"" + fmlShellVersion(info.version()) + "\"\n"
                        + "displayName=\"" + displayName.replace("\"", "'") + " (Fabric, bridged)\"\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(shell,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING))) {
                    out.putNextEntry(new java.util.zip.ZipEntry("META-INF/neoforge.mods.toml"));
                    out.write(toml);
                    out.closeEntry();
                }
            } catch (IOException e) {
                LOGGER.error("[NeoFobric] Could not write the shell mod copy for {}", jarPath, e);
                continue;
            }
            pipeline.addPath(shell, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
            shellIds.add(shellId);
            LOGGER.info("[NeoFobric] Registered the shell FML mod {} ({}) {} through {} so the Fabric build's "
                    + "NeoForge-side lookups resolve it", shellId, info.modId(), info.version(), shellLoader);
        }
        if (!shellIds.isEmpty()) {
            // The platform re-posts the RegisterEvent pass for these buses right behind the Fabric
            // entrypoints (Architectury's listeners arrive too late for the first pass): see
            // GameData.postRegisterEventsForShellMods.
            System.setProperty("neofobric.shellMods", String.join(",", shellIds));
        }
    }

    static String fmlShellModId(String modId) {
        var id = modId.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (id.isEmpty() || id.charAt(0) < 'a' || id.charAt(0) > 'z') {
            id = "fabric_" + id;
        }
        return id;
    }

    /**
     * {@return a version FML can parse for the shell} A Fabric mod may declare no version at all
     * ({@code fabric.mod.json} without a version, or one built from a manifest placeholder that never
     * got substituted - fabric-loader then reports {@code unspecified}), and FML refuses a mod whose
     * version does not parse: "Illegal version number specified unspecified". The shell only carries
     * the version so mod lists and dependency ranges see something sensible, so the first numeric
     * group is used and {@code 1.0.0} stands in when there is none.
     */
    static String fmlShellVersion(String fabricVersion) {
        if (fabricVersion == null) {
            return "1.0.0";
        }
        var matcher = java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)*").matcher(fabricVersion);
        if (!matcher.find()) {
            return "1.0.0";
        }
        return matcher.group();
    }

    static final String SHELL_SUFFIX = ".neofobric-shell.jar";

}