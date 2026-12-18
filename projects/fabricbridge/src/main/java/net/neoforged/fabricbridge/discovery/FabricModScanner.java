package net.neoforged.fabricbridge.discovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import net.neoforged.fml.jarcontents.JarContents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Scans the mods folder and nested jars for Fabric mods and FML-side metadata. */
final class FabricModScanner {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(FabricModScanner.class);

    private FabricModScanner() {}

    static java.util.Set<String> readForgeDeclaredMixinConfigs(Path modsDir) {
        var configs = new java.util.HashSet<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (!Files.isRegularFile(jarPath)
                        || !jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                    collectDeclaredMixinConfigs(zip, configs);
                    // JarJar's metadata names the files it loads, and they can live outside
                    // META-INF/jarjar/ (spell_power keeps its tiny-config build under META-INF/jars/).
                    var jarJarDeclared = fmlJarjarPaths(zip);
                    var nested = zip.entries();
                    while (nested.hasMoreElements()) {
                        var entry = nested.nextElement();
                        var name = entry.getName();
                        // FML's JarJar loads the jars it declares into its own layer, so their [[mixins]]
                        // declarations are registered by FML too. Missing them here let the bridge
                        // register the Fabric copy of the same config name as well, and FML's MixinFacade
                        // then decorated an already decorated config: "Decoration with key 'fabric-modId'
                        // already exists on config transition.mixins.json" (firstperson/skinlayers3d nest the
                        // Fabric TRansition while entityculling/notenoughanimations nest the NeoForge build).
                        if (!name.endsWith(".jar")) {
                            continue;
                        }
                        if (!name.startsWith("META-INF/jars/") && !name.startsWith("META-INF/jarjar/")
                                && !jarJarDeclared.contains(name)) {
                            continue;
                        }
                        byte[] bytes;
                        try (var in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }
                        try (var nestedZip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
                            collectDeclaredMixinConfigsStream(nestedZip, configs);
                        } catch (IOException ignored) {
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    LOGGER.debug("[NeoFobric] Could not scan {} for declared mixin configs", jarPath, e);
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder to collect declared mixin configs", e);
        }
        return java.util.Set.copyOf(configs);
    }

    static void collectDeclaredMixinConfigs(java.util.zip.ZipFile zip, java.util.Set<String> configs) {
        var entry = zip.getEntry("META-INF/neoforge.mods.toml");
        if (entry == null) {
            return;
        }
        try {
            var text = new String(BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            var inMixins = false;
            for (var rawLine : text.split("\n")) {
                var line = rawLine.strip();
                if (line.startsWith("[")) {
                    var headerEnd = line.indexOf('#');
                    var header = headerEnd >= 0 ? line.substring(0, headerEnd).strip() : line;
                    inMixins = header.equals("[[mixins]]");
                    continue;
                }
                if (inMixins) {
                    var value = BridgeTomlSupport.tomlValue(line.substring(line.indexOf('=') + 1).strip());
                    if (!value.isEmpty()) {
                        configs.add(value);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    static void collectDeclaredMixinConfigsStream(java.util.zip.ZipInputStream zip, java.util.Set<String> configs) {
        try {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (!entry.getName().equals("META-INF/neoforge.mods.toml")) {
                    continue;
                }
                var text = new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                var inMixins = false;
                for (var rawLine : text.split("\n")) {
                    var line = rawLine.strip();
                    if (line.startsWith("[")) {
                        var headerEnd = line.indexOf('#');
                        var header = headerEnd >= 0 ? line.substring(0, headerEnd).strip() : line;
                        inMixins = header.equals("[[mixins]]");
                        continue;
                    }
                    if (inMixins && line.contains("=")) {
                        var value = BridgeTomlSupport.tomlValue(line.substring(line.indexOf('=') + 1).strip());
                        if (!value.isEmpty()) {
                            configs.add(value);
                        }
                    }
                }
                return;
            }
        } catch (IOException ignored) {
        }
    }

    static java.util.Set<String> readForgeModIds(Path modsDir) {
        var ids = new java.util.HashSet<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (Files.isRegularFile(jarPath)
                        && jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    for (var mod : BridgeTomlSupport.readForgeModsDotToml(jarPath)) {
                        if (!mod[0].isEmpty()) {
                            ids.add(BridgeFabricModLocator.normalizeModId(mod[0]));
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder to collect NeoForge mod ids", e);
        }
        return ids;
    }

    /**
     * Adds the mod ids the jar's FML JarJar nested jars declare.
     *
     * <p>The files JarJar loads are named by {@code META-INF/jarjar/metadata.json}, and they do not have
     * to sit under {@code META-INF/jarjar/}: spell_power/gazebo/jewelry keep their {@code tiny-config}
     * NeoForge build under {@code META-INF/jars/} while declaring it in the JarJar metadata. Following
     * the declared paths (not the folder) is what tells the bridge that FML itself provides this id.
     */
    static void collectJarJarModIds(Path jarPath, java.util.Set<String> ids) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            for (var path : fmlJarjarPaths(zip)) {
                var entry = zip.getEntry(path);
                if (entry == null) {
                    continue;
                }
                var bytes = BridgeFabricModLocator.readEntry(zip, entry);
                var toml = readEntryTextFromZip(bytes, "META-INF/neoforge.mods.toml");
                if (toml == null) {
                    toml = readEntryTextFromZip(bytes, "META-INF/mods.toml");
                }
                if (toml == null) {
                    continue;
                }
                for (var mod : BridgeTomlSupport.parseForgeModsDotToml(toml)) {
                    if (!mod[0].isEmpty()) {
                        ids.add(BridgeFabricModLocator.normalizeModId(mod[0]));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("[NeoFobric] Could not read the JarJar metadata of {}", jarPath, e);
        }
    }

    static String readEntryTextFromZip(byte[] zipBytes, String wanted) {
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (wanted.equals(entry.getName())) {
                    return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    /**
     * {@return whether a mods.toml still carries a build placeholder in a mod version}
     *
     * <p>Multiloader builds are expected to expand {@code ${version}} at build time; a jar published with
     * the placeholder left in its NeoForge metadata makes FML reject the file with
     * {@code Illegal version number specified}, and that exception aborts discovery - not one mod, the
     * whole launch. The same jar usually carries a complete fabric.mod.json, so its Fabric build can run.
     */
    /**
     * {@return whether the jar registers an implementation of a NeoForge/Forge loader SPI through
     * {@code META-INF/services}} Such a jar is already loaded and used by FML on its own; loading its
     * {@code fabric.mod.json} side as well would run the same mod twice.
     */
    static boolean declaresNeoForgeLoaderService(JarContents contents) {
        var found = new boolean[1];
        try {
            contents.visitContent((name, resource) -> {
                if (!found[0] && isNeoForgeLoaderServiceEntry(name)) {
                    found[0] = true;
                }
            });
        } catch (RuntimeException e) {
            LOGGER.debug("[NeoFobric] Could not scan the service entries of a jar", e);
        }
        return found[0];
    }

    static boolean isNeoForgeLoaderServiceEntry(String name) {
        if (!name.startsWith("META-INF/services/")) {
            return false;
        }
        var service = name.substring("META-INF/services/".length());
        return service.startsWith("net.neoforged.neoforgespi.")
                || service.startsWith("net.neoforged.fml.")
                || service.startsWith("cpw.mods.modlauncher.api.")
                || service.startsWith("net.minecraftforge.forgespi.")
                || service.startsWith("net.minecraftforge.fml.");
    }

    static boolean hasUnresolvedFmlVersion(byte[] toml) {
        var text = new String(toml, java.nio.charset.StandardCharsets.UTF_8);
        var matcher = java.util.regex.Pattern.compile("(?m)^\\s*version\\s*=\\s*\"([^\"]*)\"").matcher(text);
        while (matcher.find()) {
            if (matcher.group(1).contains("${")) {
                return true;
            }
        }
        return false;
    }

    static java.util.Set<String> fmlJarjarPaths(java.util.zip.ZipFile zip) {
        var metadata = zip.getEntry("META-INF/jarjar/metadata.json");
        if (metadata == null) {
            return java.util.Set.of();
        }
        try (var in = zip.getInputStream(metadata)) {
            var text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            var paths = new java.util.LinkedHashSet<String>();
            var matcher = java.util.regex.Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+)\"").matcher(text);
            while (matcher.find()) {
                paths.add(matcher.group(1));
            }
            return paths;
        } catch (Exception e) {
            return java.util.Set.of();
        }
    }

    /**
     * Examines a jar file: if it is a Fabric mod, records it and recursively examines its nested jars.
     */
    static void examineJar(Path path, Map<Path, FabricModInfo> fabricJars, int depth) {
        examineJar(path, fabricJars, depth, "");
    }

    /**
     * @param bundledBy the mod id of the jar this one came out of, or an empty string for a jar in the
     *            mods folder itself
     */
    static void examineJar(Path path, Map<Path, FabricModInfo> fabricJars, int depth, String bundledBy) {
        if (depth > MAX_NESTING_DEPTH || fabricJars.containsKey(path)) {
            return;
        }

        // The bridge's own realigned copies look exactly like Fabric mod jars (same metadata, same
        // suffix-eligible name), so without this they were discovered as a second mod: every patched
        // jar was loaded twice, scanned twice and patched twice, and the duplicate class entries went
        // into the game layer. The copy is a disposable artifact that patchJar regenerates from the
        // original during this same pass, so the stale one is removed rather than re-examined. Old
        // bridge versions wrote them next to their originals, which is why both the file itself and
        // its old-format sibling are cleaned up.
        if (path.getFileName().toString().endsWith(MixinJarPatcher.PATCHED_SUFFIX)) {
            try {
                Files.deleteIfExists(path);
                LOGGER.info("[NeoFobric] Removed the stale realigned copy {} (regenerated from its original)", path.getFileName());
            } catch (IOException e) {
                LOGGER.warn("[NeoFobric] Could not remove the stale realigned copy {} - ignoring it", path, e);
            }
            return;
        }
        BridgeNestedJarStore.deleteQuietly(path.resolveSibling(path.getFileName() + MixinJarPatcher.PATCHED_SUFFIX));

        FabricModInfo info;
        // True for the placeholder-version fallback below: the jar's own FML metadata names the Fabric
        // id, but FML cannot load the file, so the Fabric build is the one that runs. The duplicate
        // check must not read that self-reference as "another build already provides this id".
        boolean selfDeclaredForFallback = false;
        try (var jar = JarContents.ofPath(path)) {
            // Which loader a jar belongs to follows its metadata, newest first: NeoForge, then Fabric, and
            // only then the Forge era.
            //
            // A jar that declares itself a NeoForge mod belongs to FML, even when it also carries a
            // fabric.mod.json: the multi-loader builds of Sodium and Iris ship both files, and claiming such
            // a jar takes it away from FML entirely - the NeoForge mod never initialises, while fabric-loader
            // resolves the Fabric half of the metadata and dies on the sibling it names ("Mod 'Iris' (iris)
            // requires any 0.9.x version of sodium, which is missing", because the installed Sodium is the
            // NeoForge build).
            //
            // A jar nested inside a Fabric mod is the exception: Fabric's JiJ puts it on the parent's
            // classpath, so a multi-loader library there (SkinShuffle nests SpruceUI) has to stay on the
            // Fabric side even though it also declares neoforge.mods.toml - handing it to FML puts its
            // classes in another module, and the Fabric parent cannot see them (NoClassDefFoundError:
            // dev/lambdaurora/spruceui/screen/SpruceScreen).
            byte[] metadata = BridgeFabricModLocator.readJarEntryAllowingBadSignature(path, jar, FabricJarRegistry.FABRIC_MOD_JSON);
            byte[] fmlToml = BridgeFabricModLocator.readJarEntryAllowingBadSignature(path, jar, "META-INF/neoforge.mods.toml");
            // A multiloader build can be published with an unfinished NeoForge metadata file: Glowing
            // Torchflower's Fabric build ships "version = ${version}", a Gradle placeholder nobody expanded.
            // FML refuses that version with InvalidModFileException, which aborts the whole discovery - no
            // game at all. The same jar's fabric.mod.json is a complete, working build, so a jar whose only
            // FML metadata is a build placeholder belongs to the Fabric side instead of FML.
            if (fmlToml != null && metadata != null && bundledBy.isEmpty() && hasUnresolvedFmlVersion(fmlToml)) {
                LOGGER.warn("[NeoFobric] {} ships an unfinished neoforge.mods.toml (its version is a build"
                        + " placeholder) - loading its Fabric build instead of aborting the launch", path.getFileName());
            } else if (fmlToml != null && (bundledBy.isEmpty() || metadata == null)) {
                LOGGER.info("[NeoFobric] Leaving {} to FML - it declares META-INF/neoforge.mods.toml",
                        path.getFileName());
                FabricJarRegistry.markForeignModPath(path);
                noteFmlSidePackages(path);
                if (bundledBy.isEmpty()) {
                    BridgeFabricModLocator.fmlSideJarCount++;
                }
                // Stop here: the jar belongs to FML, and the bridge must leave its path alone. Claiming it
                // through ILaunchContext#addLocated (the duplicate handling below) marks the file as already
                // located, so FML's own mods-folder locator skips it and the jar loads in neither loader -
                // Better Combat's player_animation_library dependency resolved to nothing that way, and the
                // same held for every multiloader jar whose FML and Fabric ids match. The Fabric metadata
                // of such a jar must not put it on the Fabric side either: the same classes would be loaded
                // twice, and its Fabric dependency list can abort the whole Fabric launch (Glowing
                // Torchflower declares the Maven range "[26.1,26.2)", which Fabric's predicate parser does
                // not understand). Nested Fabric-only jars of an FML mod stay FML's business; the view mods
                // written for fabric-loader still expose the parent's metadata for isModLoaded probes.
                return;
            } else if (metadata != null && bundledBy.isEmpty() && declaresNeoForgeLoaderService(jar)) {
                // A multi-loader jar can register a NeoForge class processor/locator through the loader's
                // SPI without declaring neoforge.mods.toml (CustomSkinLoader's universal jar does). FML
                // already runs that side; claiming the same jar as a Fabric mod as well loads its Fabric
                // classes a second time and lets its Fabric mixin-plugin transformations run over classes
                // the NeoForge processor already transformed, where a required rule no longer matches.
                LOGGER.info("[NeoFobric] Leaving {} to FML - it provides NeoForge loader services and its NeoForge"
                        + " side is the one running", path.getFileName());
                FabricJarRegistry.markForeignModPath(path);
                noteFmlSidePackages(path);
                BridgeFabricModLocator.fmlSideJarCount++;
                return;
            }
            // Below NeoForge sits Fabric. A Fabric build that also ships a stray legacy mods.toml is still a
            // Fabric mod - Create: Ultimate Factory's carries one with modLoader="javafml" and
            // loaderVersion="[47,)" left over from a Forge build - and leaving it to FML means FML skips the
            // jar as an old Forge build while the bridge never picks it up either, so the mod never loads.
            if (metadata == null && BridgeFabricModLocator.readJarEntryAllowingBadSignature(path, jar, "META-INF/mods.toml") != null) {
                LOGGER.info("[NeoFobric] Leaving {} to FML - it declares META-INF/mods.toml and no fabric.mod.json",
                        path.getFileName());
                FabricJarRegistry.markForeignModPath(path);
                noteFmlSidePackages(path);
                return;
            }
            if (metadata == null) {
                // Not a Fabric mod. A jar with no metadata can still put its content into the FML layer (a
                // mod's language provider adds the wrapper jars it nests - see fmlSidePackages), so its
                // packages count as FML-side content too.
                noteFmlSidePackages(path);
                return;
            }
            info = FabricModJsonParser.parse(metadata);
            if (info == null) {
                LOGGER.warn("[NeoFobric] {} carries a fabric.mod.json that could not be parsed - the jar is ignored", path.getFileName());
                return;
            }
            selfDeclaredForFallback = fmlToml != null && bundledBy.isEmpty() && declaresFmlModId(fmlToml, info.modId());
        } catch (Exception e) {
            LOGGER.warn("[NeoFobric] Could not read {} while checking for Fabric metadata - the jar is ignored", path, e);
            return;
        }

        // A Fabric-only build of a mod whose NeoForge build is installed: only one build may be loaded.
        // The Fabric one is the one to go - FML's dependencies and mixin gating are written against the
        // NeoForge build, and skipping it here is what keeps the two module layers from exporting the
        // same packages. A top-level jar whose own metadata declares this id is not a duplicate of
        // itself: the placeholder-version fallback above routes that jar to Fabric precisely because
        // FML cannot load it, and its id is in the set because the set is read from the jar itself.
        if (BridgeFabricModLocator.fmlProvidedModIds.contains(BridgeFabricModLocator.normalizeModId(info.modId())) && !selfDeclaredForFallback) {
            LOGGER.info("[NeoFobric] Skipping {} - the NeoForge mod {} provides the same mod id, and its build is the one loaded",
                    path.getFileName(), info.modId());
            FabricJarRegistry.markForeignModPath(path);
            fmlProvidedJars.add(path);
            return;
        }

        if (!bundledBy.isEmpty()) {
            info = info.withBundledBy(bundledBy);
        }
        fabricJars.put(path, info);
        LOGGER.info("[NeoFobric] Found Fabric mod {} {} ({})", info.modId(), info.version(), path);

        // Extract nested jars to the cache and examine them as well.
        BridgeNestedJarStore.pruneNestedCache(info);
        for (var nestedJar : info.nestedJarPaths()) {
            try {
                var extracted = BridgeNestedJarStore.extractNestedJar(path, info, nestedJar);
                examineJar(extracted, fabricJars, depth + 1, info.modId());
                BridgeFabricModLocator.notePlatformDuplicateNested(path, nestedJar, extracted, fabricJars);
            } catch (Exception e) {
                LOGGER.error("[NeoFobric] Failed to process nested jar {} of Fabric mod {}", nestedJar, info.modId(), e);
            }
        }
    }

    /**
     * Records the packages of a jar that belongs to FML's side of the layer, nested jars included.
     *
     * <p>Called for every mods-folder jar that the bridge does not claim as a Fabric mod. The nesting
     * matters: an FML mod's JiJ modules and the wrapper jars a mod hides under {@code META-INF/jars/}
     * (c2me's OpenCL wrapper keeps lwjgl-zstd and friends there) are added to the FML layer at runtime,
     * and their packages then clash with a Fabric mod that bundles the same library.
     */
    static void noteFmlSidePackages(Path jar) {
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var packages = new java.util.HashSet<String>();
            collectPackages(zip, 0, packages);
            fmlPackagesByJar.put(jar, packages);
            fmlSidePackages.addAll(packages);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not index the packages of the FML-side jar {}", jar, t);
        }
    }

    static void collectPackages(java.util.zip.ZipFile zip, int depth, java.util.Set<String> out) throws IOException {
        var nested = new ArrayList<java.util.zip.ZipEntry>();
        // Nested jars FML's JarJar loads into its own layer, whatever their own metadata says. They are
        // FML-side content even when they carry a fabric.mod.json (Loom generates one into every library
        // jar, so the bridge would otherwise also take them into the composite and the two modules then
        // export the same package: "Modules tapestry and neofobric.fabric.mods export package
        // me.chrr.tapestry.base.neoforge").
        var fmlJarjar = fmlJarjarPaths(zip);
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (entry.isDirectory()) {
                continue;
            }
            var name = entry.getName();
            if (name.endsWith(".class")) {
                var packageName = BridgeFabricModLocator.packageOfEntry(name);
                if (packageName != null) {
                    out.add(packageName);
                }
            } else if (depth < 2 && name.endsWith(".jar")) {
                nested.add(entry);
            }
        }
        for (var entry : nested) {
            Path temp = null;
            try {
                temp = Files.createTempFile("neofobric-fmlside", ".jar");
                try (var in = zip.getInputStream(entry)) {
                    Files.copy(in, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                try (var inner = new java.util.zip.ZipFile(temp.toFile())) {
                    // A nested jar that declares itself a Fabric mod is taken into the bridge's composite
                    // module by examineJar, not left to FML's JarJar. Its packages therefore belong to the
                    // Fabric side; counting them as FML-side content made the composite treat them as
                    // platform-provided and filter them out, and the first game class that receives one of
                    // those interfaces then died with NoClassDefFoundError (Distant Horizons ships the whole
                    // Fabric API under META-INF/jars/, and that hid fabric-block-getter's FabricBlockGetter
                    // from the composite while Fabric's BlockGetterMixin kept adding it to BlockGetter).
                    // The exceptions are jars FML itself loads: one that declares an FML mod type, and one
                    // its JarJar metadata lists. FML loads those into its own layer as a game library even
                    // when they carry a fabric.mod.json, and their packages then clash with the composite's
                    // copy of the same library ("Modules neofobric.fabric.mods and parser export package
                    // org.redlance.mocha.parser.ast", PlayerAnimationLibMerged nests Loom-generated
                    // libraries; "Modules tapestry and neofobric.fabric.mods export package
                    // me.chrr.tapestry.base.neoforge", Camerapture declares its nested Tapestry in
                    // META-INF/jarjar/metadata.json).
                    if (inner.getEntry(FabricJarRegistry.FABRIC_MOD_JSON) != null
                            && !declaresFmlModType(inner) && !fmlJarjar.contains(entry.getName())) {
                        continue;
                    }
                    collectPackages(inner, depth + 1, out);
                }
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Could not read the nested jar {} of an FML-side mod jar", entry.getName(), t);
            } finally {
                if (temp != null) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException ignored) {
                        // A leftover temp file is harmless.
                    }
                }
            }
        }
    }

    static boolean declaresFmlModType(java.util.zip.ZipFile inner) {
        var manifest = inner.getEntry("META-INF/MANIFEST.MF");
        if (manifest == null) {
            return false;
        }
        try (var in = inner.getInputStream(manifest)) {
            var text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
            return text.contains("FMLModType:");
        } catch (Exception e) {
            return false;
        }
    }

    static final int MAX_NESTING_DEPTH = 10;

    static final java.util.List<Path> fmlProvidedJars = new java.util.concurrent.CopyOnWriteArrayList<>();

    static final java.util.Set<String> fmlSidePackages = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final Map<Path, java.util.Set<String>> fmlPackagesByJar =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@return whether the jar's own FML metadata declares {@code modId}}
     *
     * <p>Used to keep a jar that is routed to Fabric (the placeholder-version fallback) from being
     * mistaken for a Fabric duplicate of the NeoForge build that the same file's metadata announces.
     */
    static boolean declaresFmlModId(byte[] toml, String modId) {
        var normalized = BridgeFabricModLocator.normalizeModId(modId);
        for (var mod : BridgeTomlSupport.parseForgeModsDotToml(new String(toml, java.nio.charset.StandardCharsets.UTF_8))) {
            if (!mod[0].isEmpty() && BridgeFabricModLocator.normalizeModId(mod[0]).equals(normalized)) {
                return true;
            }
        }
        return false;
    }

}