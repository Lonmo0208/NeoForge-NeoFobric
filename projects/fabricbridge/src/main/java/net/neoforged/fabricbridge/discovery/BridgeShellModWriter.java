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
     * NeoFobric: writes the shell FML mod for a bridged Fabric mod, so NeoForge-side code can resolve
     * an event bus for it by id (see the call site). The shell carries nothing but the mod metadata:
     * same id and version as the Fabric mod, no classes, so it cannot conflict with the Fabric side's
     * copy of the mod. The loader it names is the bridge's own - its bus replays registrations that
     * arrive after the platform's startup window closed.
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
        // Fabric entrypoints run. Shells are not free: `ModList.isLoaded` starts reporting the Fabric
        // mod, and a NeoForge mod's compat plugin that keys off it (IMBlocker turns on its ReplayMod
        // mixin, which only exists in its own Fabric build) then loads classes that are not there. A
        // mod that reaches a platform library's registry manager (puzzleslib's NeoForge build, the
        // Item Interactions case) needs the bus too, but a shell alone does not make it work: its
        // registries are created and its datapack registries are looked up after the platform's
        // registration window, which NeoForge cannot serve - so that mod set is a flavour mismatch to
        // fix in the set, not something a shell should paper over. `-Dneofobric.shellAllFabricMods=true`
        // shells every bridged mod for diagnosis.
        var allFabricMods = BridgeOptions.system().enabled(BridgeOptions.Option.SHELL_ALL_FABRIC_MODS);
        // Which loader the shell jars name. The stock "javafml" gives FML's own container and a plain
        // bus; the bridge's loader hands out a bus that replays registrations arriving after the
        // platform's window closed. Kept switchable so a broken shell loader can be ruled out without
        // a rebuild.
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

    /**
     * {@return the FML-provided mod ids whose code resolves a mod's event bus by that mod's id}
     *
     * <p>Not wired in: a shell answers the bus lookup, but a Fabric mod that reaches a platform
     * library's registry manager also creates its own registries (and looks up its datapack registries)
     * after the platform's registration window, which a shell cannot serve. Kept next to the shell
     * code because it is the scan such a bridge would start from once late datapack registries are
     * supported.
     *
     * <p>A Fabric mod may reach a platform-flavoured library - puzzleslib is the everyday case - that
     * kept its NeoForge implementation in the jar the pack installed. Through the library's common
     * API the Fabric mod ends up asking that implementation for its own event bus, which FML can only
     * answer when the bridge registered a container for it. Only libraries some Fabric mod actually
     * declares in {@code depends} are scanned: reading every installed jar would cost seconds for a
     * handful of lookups.
     */
    static java.util.Set<String> fmlModsResolvingModEventBuses(Path modsDir,
            Map<Path, FabricModInfo> fabricJars) {
        var interesting = new java.util.HashSet<String>();
        for (var info : fabricJars.values()) {
            for (var dependency : info.depends()) {
                var normalized = BridgeFabricModLocator.normalizeModId(dependency);
                if (BridgeFabricModLocator.fmlProvidedModIds.contains(normalized)) {
                    interesting.add(normalized);
                }
            }
        }
        if (interesting.isEmpty()) {
            return java.util.Set.of();
        }

        var found = new java.util.HashSet<String>();
        // Every spelling a library uses to ask FML for a mod's bus. The class names matter more than
        // the methods: they are the entry points of the two APIs that do this on NeoForge.
        var markers = new String[] { "getModEventBus", "getModContainerById", "EventBusesHooks",
                "ModContainerHelper", "NeoForgeRegistryManager" };
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (!Files.isRegularFile(jarPath)
                        || !jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                var wanted = new ArrayList<String>();
                for (var mod : BridgeTomlSupport.readForgeModsDotToml(jarPath)) {
                    var id = BridgeFabricModLocator.normalizeModId(mod[0]);
                    if (interesting.contains(id)) {
                        wanted.add(id);
                    }
                }
                if (wanted.isEmpty()) {
                    continue;
                }
                try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                    var hit = false;
                    var entries = zip.entries();
                    while (!hit && entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                            continue;
                        }
                        var bytes = BridgeFabricModLocator.readEntry(zip, entry);
                        for (var marker : markers) {
                            if (containsAscii(bytes, marker)) {
                                hit = true;
                                break;
                            }
                        }
                    }
                    if (hit) {
                        found.addAll(wanted);
                        LOGGER.info("[NeoFobric] {} resolves bridged mods' event buses by id, so the Fabric "
                                + "mods depending on it get a shell container", wanted);
                    }
                } catch (Exception e) {
                    LOGGER.debug("[NeoFobric] Could not scan {} for mod event bus lookups", jarPath, e);
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder to look for mod event bus lookups", e);
        }
        return found;
    }

    static boolean containsAscii(byte[] haystack, String needle) {
        var target = needle.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i <= haystack.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) {
                if (haystack[i + j] != target[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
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