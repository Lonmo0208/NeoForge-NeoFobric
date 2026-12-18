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

/** Locates the Minecraft class and data roots the bridge resolves mixin targets and vanilla resources against. */
final class BridgeGameContent {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeGameContent.class);

    private BridgeGameContent() {}

    /**
     * {@return every root the system classloader searches} The launcher feeds FML and the game
     * through the classpath in both dev and production, so this is the platform's own view of
     * itself - no need to guess at directory names or jar file names.
     */
    static java.util.Set<Path> systemClasspathRoots() {
        var roots = new java.util.LinkedHashSet<Path>();
        for (var entry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
            if (!entry.isBlank()) {
                roots.add(Path.of(entry));
            }
        }
        try {
            for (var url : ((java.net.URLClassLoader) ClassLoader.getSystemClassLoader()).getURLs()) {
                if ("file".equals(url.getProtocol())) {
                    roots.add(Path.of(url.toURI()));
                }
            }
        } catch (Throwable ignored) {
            // Not a URLClassLoader (or the URL is not a file) - the class path property is enough.
        }
        return roots;
    }

    static java.util.List<Path> gameContentRoots() {
        return classpathGameContent();
    }

    static java.util.List<Path> classpathGameContent() {
        // The installed game first: that jar is the one the runtime classes come from, and handler realignment
        // has to be resolved against exactly that. The class path is not a safe substitute on a production
        // client - there it leads to the launcher's own versions/<id>/<id>.jar, the *unpatched* game, and a
        // handler whose target NeoForge re-ordered then looks like it needs no rewrite at all. Fabric's loot
        // api realigns one in ReloadableServerRegistries, and the mismatch that followed from resolving
        // against the vanilla jar was a VerifyError that killed the client as soon as it loaded server
        // resources. In dev there is no installed game, so the class path (the extracted classes) is used.
        var found = new ArrayList<Path>(installedGameContent());
        if (found.isEmpty()) {
            for (var candidate : systemClasspathRoots()) {
                if (exposesGameContent(candidate)) {
                    found.add(candidate);
                }
            }
        }
        LOGGER.info("[NeoFobric] Game content roots for mixin target resolution (in resolution order): {}", found);
        return found;
    }

    /**
     * {@return the patched Minecraft jars from the install's library directory, most recently installed first}
     *
     * <p>These describe the game as it runs. A production dedicated server has nothing else to offer - the game
     * lives in its own module layer rather than on the class path - and without a game to resolve against the
     * whole realigning pass used to be skipped there, which cost everything the bridge does to the jars: the
     * config registration redirect never happened, ForgeConfigAPIPort threw {@code NoSuchMethodError} inside
     * Twilight Forest's entrypoint, and the server died loading registries that referred to those
     * registrations. A production client does have a game on its class path, but the wrong one, so it uses
     * these too (see {@link #classpathGameContent()}).
     */
    static java.util.List<Path> installedGameContent() {
        var found = new ArrayList<Path>();
        // NeoFobric: the libraries root moves with the install layout, exactly like MixinJarPatcher's
        // FML layer scan. A standard install puts it under the game directory; an isolated per-version
        // install (game directory = .minecraft/versions/<version>) keeps it two levels above. Missing
        // the walk-up left isolated installs with no patched game here, so mixin target resolution
        // fell back to the class path - the *unpatched* versions/<id>.jar - and a handler whose anchor
        // NeoForge moved then scanned 0 targets at runtime.
        var gameDir = FMLPaths.GAMEDIR.get();
        var roots = new ArrayList<Path>();
        roots.add(gameDir.resolve("libraries").resolve("net").resolve("neoforged"));
        var parent = gameDir.getParent();
        if (parent != null) {
            roots.add(parent.resolve("libraries").resolve("net").resolve("neoforged"));
            var grandParent = parent.getParent();
            if (grandParent != null) {
                roots.add(grandParent.resolve("libraries").resolve("net").resolve("neoforged"));
            }
        }
        for (var patchedRoot : roots) {
            // Whichever side this is, the newest install of either jar describes the same patched game; a
            // client-only or server-only install simply has one of them.
            for (var name : new String[] { "minecraft-client-patched", "minecraft-server-patched" }) {
                var versions = patchedRoot.resolve(name);
                if (!Files.isDirectory(versions)) {
                    continue;
                }
                var byNewest = new ArrayList<Path>();
                try (var entries = Files.list(versions)) {
                    entries.filter(Files::isDirectory).forEach(byNewest::add);
                } catch (IOException e) {
                    LOGGER.debug("[NeoFobric] Failed to list the installed game versions under {}", versions, e);
                    continue;
                }
                // Newest first, by when the version directory was written: an install that was upgraded leaves the
                // older game behind, and resolving mixin targets against it would realign handlers for a Minecraft
                // that is not the one running. (Ordering by name would misread 26.2.0.99 as newer than 26.2.0.117.)
                byNewest.sort(java.util.Comparator.comparingLong(BridgeGameContent::lastModified).reversed());
                // NeoFobric: one shared libraries directory holds the patched jars of EVERY NeoFobric line the
                // launcher has installed - a 26.2 and a 26.3 install sit side by side, and "newest first" then
                // hands a 26.3 run the 26.2 game's shapes. The realigner resolved fabric-entity-events'
                // nearby-monsters redirect against the 26.2 lambda signature (one BlockPos parameter) while the
                // running game's lambda takes four, and the half-rewritten handler died in verification. Serve
                // only the running game's jar; serving none makes the realigner skip instead of guessing.
                // The directory is named after the platform version (for example
                // 26.4.1.36-beta-26.4.1-NeoFobric), which need not share a prefix with the Minecraft version
                // at all when that is a release candidate (26.4.1-rc-4). Matching the platform version first
                // is what actually picks the running game there; the numeric line prefix is only a fallback
                // for installs whose exact directory FML has not described yet.
                var neoForgeVersion = currentNeoForgeVersion();
                var exactDirs = neoForgeVersion == null ? java.util.List.<Path>of() : byNewest.stream()
                        .filter(dir -> {
                            var dirName = dir.getFileName().toString();
                            return dirName.equals(neoForgeVersion) || dirName.startsWith(neoForgeVersion + "-");
                        })
                        .toList();
                if (!exactDirs.isEmpty()) {
                    byNewest = new ArrayList<>(exactDirs);
                } else {
                    var mcVersion = currentMcVersion();
                    var mcLine = mcVersion == null ? null : mcVersion.replaceFirst("-.*$", "") + ".";
                    if (mcLine != null) {
                        var lineDirs = byNewest.stream()
                                .filter(dir -> dir.getFileName().toString().startsWith(mcLine))
                                .toList();
                        if (!lineDirs.isEmpty()) {
                            byNewest = new ArrayList<>(lineDirs);
                        } else {
                            // A broken install (the running line's game is absent). Serving another line's jar
                            // realigned handlers against the wrong Minecraft once already - serve none instead,
                            // which makes the realigner skip rather than guess.
                            LOGGER.warn("[NeoFobric] No patched game for Minecraft {} (NeoForge {}) under {} - none"
                                    + " of the other lines' installs can describe the running game",
                                    mcVersion, neoForgeVersion, versions);
                            byNewest.clear();
                        }
                    }
                }
                for (var versionDir : byNewest) {
                    try (var jars = Files.list(versionDir)) {
                        for (var jar : jars.filter(path -> path.getFileName().toString().endsWith(".jar")).toList()) {
                            if (exposesGameContent(jar)) {
                                found.add(jar);
                            }
                        }
                    } catch (IOException e) {
                        LOGGER.debug("[NeoFobric] Failed to list the game jars under {}", versionDir, e);
                    }
                    if (!found.isEmpty()) {
                        break;
                    }
                }
                if (!found.isEmpty()) {
                    break;
                }
            }
        }
        return found;
    }

    static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * {@return the Minecraft version the game is running as, or {@code null} when FML has not told yet} Used to
     * pick the installed patched game of the running line out of a libraries directory that holds several.
     */
    static String currentMcVersion() {
        try {
            var loader = net.neoforged.fml.loading.FMLLoader.getCurrentOrNull();
            if (loader != null) {
                return loader.getVersionInfo().mcVersion();
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] FML has not published the running Minecraft version yet", t);
        }
        return null;
    }

    /**
     * {@return whether a classpath entry carries the Minecraft classes} In dev this is the folder of
     * extracted classes, in production the patched Minecraft jar - probing for one class covers both
     * without guessing at file names. A dev entry holding only the client sourceset is accepted too
     * (see {@link #CLIENT_GAME_CONTENT_MARKER}).
     */
    static boolean exposesGameContent(Path candidate) {
        try {
            if (Files.isDirectory(candidate)) {
                return Files.isRegularFile(candidate.resolve(GAME_CONTENT_MARKER))
                        || Files.isRegularFile(candidate.resolve(CLIENT_GAME_CONTENT_MARKER));
            }
            if (Files.isRegularFile(candidate)) {
                try (var jar = JarContents.ofPath(candidate)) {
                    return jar.readFile(GAME_CONTENT_MARKER) != null || jar.readFile(CLIENT_GAME_CONTENT_MARKER) != null;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Failed to probe classpath entry {}", candidate, e);
        }
        return false;
    }

    /**
     * {@return the classpath entries that carry Minecraft's own data files}
     *
     * <p>Fabric's {@code minecraft} mod is built from the paths the bridge hands it, and Fabric APIs read vanilla
     * files by path: the client tag API walks the mods' jars for tag files, and a tag a mod aliases to a vanilla
     * one (its {@code c:ores} against {@code #minecraft:diamond_ores}) dead-ends unless the entry holding the
     * vanilla data is one of them. In dev the patched game jar holds classes only - the data lives in the
     * resources jar neodev assembles - and this has to be probed for, because the paths are needed while FML is
     * still discovering mods, long before any mod file can be queried.
     */
    static java.util.List<Path> vanillaDataRoots() {
        var cached = vanillaDataRoots;
        if (cached != null) {
            return cached;
        }

        var found = new ArrayList<Path>();
        for (var candidate : systemClasspathRoots()) {
            if (exposesVanillaData(candidate)) {
                found.add(candidate);
            }
        }

        cached = java.util.List.copyOf(found);
        vanillaDataRoots = cached;
        LOGGER.info("[NeoFobric] Classpath entries carrying Minecraft's data: {}", cached);
        return cached;
    }

    static boolean exposesVanillaData(Path candidate) {
        try {
            if (Files.isDirectory(candidate)) {
                return Files.isRegularFile(candidate.resolve(VANILLA_DATA_MARKER));
            }
            if (Files.isRegularFile(candidate)) {
                try (var jar = JarContents.ofPath(candidate)) {
                    return jar.readFile(VANILLA_DATA_MARKER) != null;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Failed to probe classpath entry {} for data", candidate, e);
        }
        return false;
    }

    /**
     * {@return the jar on the system classpath that contains the given resource, or null if the
     * resource is absent or not served from a jar file}
     */
    static Path locateSystemJarContaining(String resourcePath) {
        try {
            var url = ClassLoader.getSystemResource(resourcePath);
            if (url == null) {
                return null;
            }

            var spec = url.toURI().getSchemeSpecificPart();
            int bang = spec.indexOf('!');
            if (bang >= 0) {
                spec = spec.substring(0, bang);
            }
            if (spec.startsWith("file:")) {
                var path = Path.of(URI.create(spec));
                return Files.isRegularFile(path) ? path : null;
            }
            return null;
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Failed to locate the system jar containing {}", resourcePath, e);
            return null;
        }
    }

    static final String GAME_CONTENT_MARKER = "net/minecraft/server/MinecraftServer.class";

    static final String CLIENT_GAME_CONTENT_MARKER = "net/minecraft/client/Minecraft.class";

    static final String VANILLA_DATA_MARKER = "data/minecraft/tags/block/mineable/pickaxe.json";

    static volatile java.util.List<Path> vanillaDataRoots;

    /**
     * {@return the platform version the game is running as, or {@code null} when FML has not told yet} The
     * installed patched game directory is named after it.
     */
    static String currentNeoForgeVersion() {
        try {
            var loader = net.neoforged.fml.loading.FMLLoader.getCurrentOrNull();
            if (loader != null) {
                return loader.getVersionInfo().neoForgeVersion();
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] FML has not published the running NeoForge version yet", t);
        }
        return null;
    }

}