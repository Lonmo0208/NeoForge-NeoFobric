/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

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

/**
 * Discovers Fabric mods in the mods folder and hands them to FML as a single game library.
 *
 * <p><strong>Why one single module?</strong> FML loads all game content through a JPMS
 * {@code ModuleLayer}, where each jar becomes its own module and two modules may not export the
 * same package. Fabric mods routinely share package namespaces across jars (Fabric API's modules
 * are full of overlaps), which kills module resolution with a {@code ResolutionException}. The
 * Fabric ecosystem has no such restriction because Knot uses a flat classpath, so we replicate
 * that by merging every discovered Fabric jar - top-level and nested alike - into one composite
 * module. Inside a single module, overlapping packages are perfectly legal.
 *
 * <p>This locator runs at the highest priority, before FML's own mods folder locator, and claims
 * every Fabric jar via {@code ILaunchContext#addLocated}, so the built-in locators skip them.
 */
public final class BridgeFabricModLocator implements IModFileCandidateLocator {

    public BridgeFabricModLocator() {
        // Belt-and-braces for the same option FabricBootstrapProcessor sets: FML loads this locator
        // through ServiceLoader while it scans for candidates - earlier than the class-processor
        // pipeline is even built - so the property is guaranteed to be in place before any mixin
        // environment can read it. See FabricBootstrapProcessor's static block for the rationale.
        if (!"SAFE".equals(System.getProperty("mixin.initialiserInjectionMode"))) {
            System.setProperty("mixin.initialiserInjectionMode", "SAFE");
            LOGGER.info("[NeoFobric] mixin.initialiserInjectionMode=SAFE (else Fabric instance field initialisers land inside NeoForge loop bodies)");
        }
    }
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeFabricModLocator.class);

    private static final int MAX_NESTING_DEPTH = 10;

    /**
     * Marker file identifying a classpath entry that exposes the Minecraft classes.
     */
    private static final String GAME_CONTENT_MARKER = "net/minecraft/server/MinecraftServer.class";

    /** A plain mod id, as both loaders spell them. */
    private static final java.util.regex.Pattern MOD_ID = java.util.regex.Pattern.compile("[a-z0-9_.-]+");

    /**
     * {@return the mod id when it is usable as a cache directory name, otherwise null}
     *
     * <p>Mod ids arrive from a jar's own {@code fabric.mod.json}, so they are attacker-controlled
     * input: an id like {@code ../../Downloads} would walk out of the cache directory the moment it
     * is resolved into a path.
     */
    private static String safeCacheId(String modId) {
        return modId != null && MOD_ID.matcher(modId).matches() ? modId : null;
    }

    /**
     * {@return the plain file name of a nested jar entry, or null when it is not one}
     *
     * <p>The same trust question as {@link #safeCacheId}: an entry name is split on both separators
     * (a zip may use either), must come back a plain name, and must not carry {@code ..} or the
     * drive/stream separator {@code :} into a write.
     */
    private static String safeNestedFileName(String nestedJar) {
        var name = nestedJar == null ? "" : nestedJar;
        var slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf(':') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf('/') >= 0) {
            return null;
        }
        return name;
    }

    /** The mod ids the NeoForge mods in the mods folder provide, for the current discovery pass. */
    private static volatile java.util.Set<String> fmlProvidedModIds = java.util.Set.of();

    /** {@return the mixin config paths the FML side declares for itself, nested JarInJar mods included} */
    public static java.util.Set<String> fmlDeclaredMixinConfigs() {
        return fmlDeclaredMixinConfigs;
    }

    /**
     * Mixin config paths the FML side declares for itself - by a NeoForge mod in the mods folder or by
     * a nested JarInJar mod of one (lambdynamiclights' bundled spruceui is the case). The Fabric-side
     * registration must yield these: registering the same path from a Fabric jar puts one config name
     * on Mixin's list twice, and FML's MixinFacade decorates each name it scanned unguarded, which
     * kills the launch on the second decoration.
     */
    private static volatile java.util.Set<String> fmlDeclaredMixinConfigs = java.util.Set.of();

    /** Collects every {@code [[mixins]]} config path declared by a NeoForge mods.toml, nested jars included. */
    private static java.util.Set<String> readForgeDeclaredMixinConfigs(Path modsDir) {
        var configs = new java.util.HashSet<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (!Files.isRegularFile(jarPath)
                        || !jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                    // A Fabric build carrying a dead neoforge.mods.toml is claimed by the bridge
                    // (examineJar), so its [[mixins]] configs are registered on the Fabric side.
                    if (isFabricOnlyHybrid(zip)) {
                        continue;
                    }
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

    private static void collectDeclaredMixinConfigs(java.util.zip.ZipFile zip, java.util.Set<String> configs) {
        var entry = zip.getEntry("META-INF/neoforge.mods.toml");
        if (entry == null) {
            return;
        }
        try {
            var text = new String(readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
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
                    var value = tomlValue(line.substring(line.indexOf('=') + 1).strip());
                    if (!value.isEmpty()) {
                        configs.add(value);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void collectDeclaredMixinConfigsStream(java.util.zip.ZipInputStream zip, java.util.Set<String> configs) {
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
                        var value = tomlValue(line.substring(line.indexOf('=') + 1).strip());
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

    /** The Fabric jars skipped because an FML mod provides the same id; claimed in {@code findCandidates}. */
    private static final java.util.List<Path> fmlProvidedJars = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The mod ids of the Fabric jars skipped because an FML mod provides the same normalised id (see
     * examineJar). Most pairs spell the id the same way on both sides (sodium, iris), but a few differ in
     * the dash: Cloth Config's NeoForge build declares {@code cloth_config} while the Fabric build - and
     * every Fabric mod depending on it - says {@code cloth-config}. The skipped jar is hidden from
     * fabric-loader, so without exposing the loaded FML build under the Fabric spelling, a Fabric mod
     * depending on {@code cloth-config} resolves whatever stale copy happens to sit in some mod's nested
     * jars (Toms Storage bundles cloth-config 26.3.159) or finds no provider at all.
     */
    private static final java.util.Set<String> fmlProvidedFabricIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The ids the skipped Fabric jars declare under {@code provides} (Cloth Config's Fabric build lists
     * {@code cloth-config2}), keyed by the Fabric mod id. The FML build does not declare Fabric's
     * provided ids, so the Fabric-id alias written by exposeFabricIdAliases has to carry them or a
     * Fabric mod depending on the alias finds no provider.
     */
    private static final java.util.Map<String, java.util.Set<String>> fmlProvidedFabricProvides =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Packages the FML side of the game layer will provide, so the Fabric composite module must not claim
     * them. Filled while the mods folder is scanned: every jar that is not a Fabric mod (an FML mod, or a
     * jar with no metadata at all) contributes the packages of its classes - recursively, because these
     * jars carry more jars: a NeoForge mod's JiJ modules, and the wrapper artifacts with which a mod hands
     * its own dependencies to the loader. c2me's OpenCL wrapper is the case this exists for: it nests
     * lwjgl-zstd, lwjgl-opencl and friends under {@code META-INF/jars/}, and c2me's language provider adds
     * them to FML's file set, so they become automatic modules of FML's layer ({@code lwjgl.zstd}). A
     * Fabric mod that bundles a copy of the same library - voxy ships lwjgl-zstd for the dedicated servers
     * that have no LWJGL of their own - would put the same package into the Fabric module too, and the JDK
     * refuses to build the layer:
     * <pre>Modules neofobric.fabric.mods and lwjgl.zstd export package org.lwjgl.util.zstd to module jei</pre>
     * Whichever copy the FML side supplies wins; the classes stay visible to both loaders' mods through the
     * shared layer, and a run without the c2me wrapper keeps the Fabric copy because nothing claims the
     * package then.
     */
    private static final java.util.Set<String> fmlSidePackages = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The packages each FML-side jar contributed, so a jar whose nested jars are dropped later (requirement
     * relaxation writes a copy without them) can have exactly those contributions withdrawn again - while
     * packages its own top-level classes still provide stay.
     */
    private static final java.util.Map<java.nio.file.Path, java.util.Set<String>> fmlPackagesByJar =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@return the mod ids every NeoForge mod in the folder provides}
     *
     * <p>Read before the Fabric jars are examined, because a Fabric jar can only be skipped once it is known
     * that the platform provides the same mod.
     */
    /**
     * {@return the id in the form both loaders agree on}
     *
     * <p>NeoForge normalises mod ids to lower case with hyphens turned into underscores, while Fabric keeps
     * the id as written. Both are the same mod: the NeoForge build of Cloth Config is {@code cloth_config}
     * where the Fabric one is {@code cloth-config}, and without this the lookup below misses the pair, the
     * Fabric jar is claimed as well, and the two module layers fail to resolve because both export
     * {@code me.shedaniel.*} (ResolutionException: Module cloth_config contains package ...).
     */
    private static String normalizeModId(String id) {
        return id.toLowerCase(java.util.Locale.ROOT).replace('-', '_');
    }

    private static java.util.Set<String> readForgeModIds(Path modsDir) {
        var ids = new java.util.HashSet<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (Files.isRegularFile(jarPath)
                        && jarPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    boolean fabricOnlyHybrid;
                    try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                        fabricOnlyHybrid = isFabricOnlyHybrid(zip);
                    } catch (IOException | RuntimeException e) {
                        fabricOnlyHybrid = false;
                    }
                    if (!fabricOnlyHybrid) {
                        for (var mod : readForgeModsDotToml(jarPath)) {
                            if (!mod[0].isEmpty()) {
                                ids.add(normalizeModId(mod[0]));
                            }
                        }
                    }
                    // FML's JarJar loads the nested NeoForge modules declared in this jar as mods of
                    // their own, with their own module and packages. A Fabric mod (or Fabric JiJ
                    // entry) carrying the same id has to be skipped exactly like a top-level NeoForge
                    // build: the FML module owns the package, so the Fabric entrypoint class resolves
                    // to the NeoForge build's class and fails its entrypoint cast (meza_core nested in
                    // inventorysorter-fabric vs in soundsbegone-neoforge).
                    collectJarJarModIds(jarPath, ids);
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
    private static void collectJarJarModIds(Path jarPath, java.util.Set<String> ids) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            for (var path : fmlJarjarPaths(zip)) {
                var entry = zip.getEntry(path);
                if (entry == null) {
                    continue;
                }
                var bytes = readEntry(zip, entry);
                var toml = readEntryTextFromZip(bytes, "META-INF/neoforge.mods.toml");
                if (toml == null) {
                    toml = readEntryTextFromZip(bytes, "META-INF/mods.toml");
                }
                if (toml == null) {
                    continue;
                }
                for (var mod : parseForgeModsDotToml(toml)) {
                    if (!mod[0].isEmpty()) {
                        ids.add(normalizeModId(mod[0]));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("[NeoFobric] Could not read the JarJar metadata of {}", jarPath, e);
        }
    }

    /**
     * Marker for entries that only carry the client half of the Minecraft classes. In dev the main
     * and client sourcesets are compiled into separate folders, and only the common one contains
     * {@link #GAME_CONTENT_MARKER} - but client-only classes (for example BakedQuad) are exactly the
     * ones the jar patcher has to resolve to realign client mixins, so a client-only entry counts as
     * game content too.
     */
    private static final String CLIENT_GAME_CONTENT_MARKER = "net/minecraft/client/Minecraft.class";

    /**
     * Metadata files that mark a jar as a NeoForge mod. Such a jar is never claimed by the bridge, so a
     * multi-loader build (the NeoForge Sodium/Iris jars carry both this and a {@code fabric.mod.json})
     * stays with FML.
     */
    private static final java.util.List<String> FML_MOD_METADATA = java.util.List.of(
            "META-INF/neoforge.mods.toml", "META-INF/mods.toml");

    /**
     * Module name of the composite module holding all Fabric mod classes.
     */
    public static final String FABRIC_MODULE_NAME = "neofobric.fabric.mods";

    /**
     * Classpath resources identifying Minecraft dependency jars that Fabric mods mixin into.
     * Each marker locates a jar that gets integrated into the composite game library.
     */
    private static final String[] EXTRA_LIBRARY_MARKERS = {
            // datafixerupper, mixin-ed by fabric-dimensions-v1. (MixinExtras is not listed here:
            // it carries an FMLModType manifest attribute, so FML's InDevJarLocator already loads
            // it as its own game library when present on the classpath, and the production JiJ
            // expansion covers installed clients.)
            "com/mojang/datafixers/DSL.class",
            // JOML, mixin-ed by owo: Matrix3x2fStackAccessor adds an accessor interface onto
            // Matrix3x2fStack for braid's matrix stacks. Without this the mixin never applies (the
            // library sits on the system classpath, outside the transformation pipeline) and every
            // owo braid screen/HUD dies with a ClassCastException when it pushes a matrix.
            "org/joml/Matrix3x2fStack.class",
            // Brigadier, mixin-ed by Fabric API 26.4's command and entity-event modules: the command
            // module adds the requirement validator to ArgumentBuilder (its CommandsMixin casts every
            // literal the vanilla registry builds to that extension, so an untransformed brigadier
            // dies on the very first command with a ClassCastException during Bootstrap), and the
            // entity-event module hooks ContextChain. Brigadier is a plain classpath library, so
            // without this its classes never reach the mixin pipeline.
            "com/mojang/brigadier/builder/ArgumentBuilder.class"
    };

    @Override
    public int getPriority() {
        // Run before FML's built-in locators, so we claim the Fabric jars before the mods
        // folder locator tries to load them as NeoForge mods.
        // Priority 1000 is the highest system priority; FML sorts locators by descending priority.
        return 1000;
    }

    @Override
    public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
        var modsDir = FMLPaths.MODSDIR.get();
        if (!Files.isDirectory(modsDir)) {
            return;
        }

        if (net.neoforged.fabricbridge.FabricBridge.isDisabled()) {
            // A/B diagnosis switch (-Dneofobric.disabled=true): leave the Fabric jars to FML's own
            // locators so the same NeoForge build runs without the bridge.
            LOGGER.warn("[NeoFobric] Bridge disabled via neofobric.disabled - Fabric mods are not bridged");
            return;
        }

        // Fabric mod paths in discovery order (top-level jars, then nested jars as they are
        // extracted from their parents).
        var fabricJars = new LinkedHashMap<Path, FabricModInfo>();

        // NeoFobric: mod ids the NeoForge mods in this folder provide. A Fabric jar that provides one of them
        // is skipped (see examineJar) - keeping both builds puts the same packages into the FML module layer
        // and into the Fabric one, and the JDK refuses to resolve that (Sodium and Iris both died with
        // "Modules neofobric.fabric.mods and sodium export package net.caffeinemc.mods.sodium.api.util").
        fmlProvidedJars.clear();
        fmlProvidedFabricIds.clear();
        fmlProvidedFabricProvides.clear();
        fmlSidePackages.clear();
        fmlPackagesByJar.clear();
        fmlProvidedModIds = readForgeModIds(modsDir);
        fmlDeclaredMixinConfigs = readForgeDeclaredMixinConfigs(modsDir);

        try (var files = Files.list(modsDir)) {
            var listingStarted = System.nanoTime();
            files.filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(path -> examineJar(path, fabricJars, 0));
            LOGGER.info("[NeoFobric] Scanned the mods folder in {} ms: {} Fabric jar(s), {} left to FML",
                    (System.nanoTime() - listingStarted) / 1_000_000L, fabricJars.size(), fmlProvidedJars.size());
        } catch (IOException e) {
            LOGGER.error("[NeoFobric] Failed to list the mods folder", e);
            return;
        }

        if (fabricJars.isEmpty() && fmlProvidedJars.isEmpty()) {
            return;
        }

        // Claim every Fabric jar so no other locator (mods folder, game locator, ...) picks it up. The jars
        // skipped for an FML counterpart are claimed too: FML would otherwise report the Fabric metadata it
        // cannot use as a broken file.
        for (var path : fabricJars.keySet()) {
            context.addLocated(path);
        }
        for (var path : fmlProvidedJars) {
            context.addLocated(path);
        }

        // NeoFobric: FML mods whose requirements only a Fabric mod can satisfy. Iris requires Sodium, and in
        // a mixed pack the Sodium that loads is the Fabric build - FML alone would refuse the whole launch
        // ("Mod iris requires sodium ... which is missing"). Those requirements are relaxed in a rewritten
        // copy of the mod file, which claims the original and takes its place in the pipeline.
        relaxFabricSatisfiableRequirements(context, pipeline, modsDir, fabricJars);

        // NeoFobric: Architectury's NeoForge build resolves a mod's event bus through FML's mod list
        // (`EventBusesHooks.getModEventBus(modId)` -> `ModList.get().getModContainerById(id)`), and a
        // Fabric mod has no entry there - every `DeferredRegister.register()` in a Fabric mod then dies
        // with `NoSuchElementException: No value present` before a single entry is registered.
        // MoreSpearEnchantments is the everyday case: its seven enchantment effect types never register,
        // and the moment a world's data pack decodes those enchantments the world refuses to open
        // (the "当前选中的数据包中出现了错误" screen). Each Architectury-using Fabric mod gets a shell FML
        // mod - its id and version, no code - so the lookup finds a container with an event bus, and
        // Architectury's direct registration path then runs inside the registry window the bridge keeps
        // open for the Fabric entrypoints.
        registerArchitecturyShellMods(pipeline, modsDir, fabricJars);

        // Packages the platform (Minecraft, NeoForge, FML and the libraries they bring) already
        // provides must not be merged into the composite module: a JPMS module may not claim a
        // package another module of the same layer owns, and FML then refuses to start with
        //   Modules neofobric.fabric.mods and neoforge export package net.neoforged.neoforge.common
        // Multi-loader libraries are exactly that case - ForgeConfigAPIPort's Fabric build
        // reimplements the whole net.neoforged config API, and both it and Create Fly bring
        // nightconfig with them. The platform copy is the authoritative implementation on NeoForge,
        // so the Fabric duplicate is shadowed (and reported) instead of being merged.
        var platformPackages = platformProvidedPackages(fabricJars.keySet());

        // A package more than one Fabric jar provides is resolved class by class from the last jar that has it,
        // so a jar bundling an older copy of a module overwrites the newer one piecemeal. That is how fabric-api's
        // ScreenEvents lost afterForeground: the recipe-book mixin was fabric-api's 5.2.1 while the class it calls
        // came from the 5.0.3 copy ModMenu bundles. The newest provider of each duplicated package keeps it, and
        // the older copies are hidden by the same per-jar filter that shadows platform packages.
        var duplicatePackages = duplicateFabricPackages(fabricJars);

        // Merge all Fabric content into one JPMS module to avoid split-package conflicts.
        // contentsList stays index-aligned with fabricPaths, so the realigning pass below can swap
        // individual entries for their rewritten copies.
        var fabricPaths = new ArrayList<Path>(fabricJars.size());
        var contentsList = new ArrayList<JarContents>(fabricJars.size());
        var contentFilters = new ArrayList<JarContents.PathFilter>(fabricJars.size());
        var shadowedPackages = new java.util.concurrent.ConcurrentHashMap<Path, java.util.Set<String>>();
        for (var path : fabricJars.keySet()) {
            try {
                var duplicatesHere = duplicatePackages.get(path);
                // A copy whose entire content belongs to packages a newer copy owns contributes nothing to
                // the composite: every class in it would be shadowed anyway, and keeping the jar in the
                // module list left the duplicate package names in the layer (JPMS resolves a package to one
                // reader, and the 220 net.fabricmc.fabric mixins of the copies that should have been
                // shadowed became ClassNotFoundException). Leave it out instead of filtering file by file.
                if (duplicatesHere != null && !duplicatesHere.isEmpty()
                        && packageNamesOf(path).stream().allMatch(duplicatesHere::contains)) {
                    LOGGER.info("[NeoFobric] Leaving {} out of the module layer - every package it carries"
                            + " belongs to a newer copy of {}", path.getFileName(), fabricJars.get(path).modId());
                    continue;
                }
                var content = JarContents.ofPath(path);
                fabricPaths.add(path);
                contentsList.add(content);
                var shadowed = duplicatesHere == null ? platformPackages
                        : platformPackages.isEmpty() ? duplicatesHere
                                : union(duplicatesHere, platformPackages);
                var danglingServices = danglingServiceFiles(path, platformPackages);
                if (!danglingServices.isEmpty()) {
                    LOGGER.info("[NeoFobric] Hid {} service file(s) whose providers live in a"
                                    + " platform-provided package from {}: {}",
                            danglingServices.size(), path.getFileName(), danglingServices);
                }
                contentFilters.add(shadowed.isEmpty() && danglingServices.isEmpty()
                        ? null
                        : platformShadowFilter(path, shadowed, shadowedPackages, danglingServices));
            } catch (Exception e) {
                LOGGER.error("[NeoFobric] Failed to open Fabric mod jar {}", path, e);
                // Un-claim so the file is reported by the regular discovery pipeline instead.
                // (addLocated returns false if already present; there is no remove, but
                // re-adding a path is a no-op, so just log and continue.)
            }
        }
        if (contentsList.isEmpty()) {
            return;
        }
        for (var entry : shadowedPackages.entrySet()) {
            LOGGER.info("[NeoFobric] Shadowed {} platform-provided package(s) from {}: {}",
                    entry.getValue().size(), entry.getKey().getFileName(), entry.getValue());
        }

        // Pull Minecraft dependency jars that Fabric mods mixin into (duck-type interfaces,
        // redirects) into the composite module as well. Knot controls the entire classpath in a
        // pure Fabric environment, so those jars are mixin-able there; on FML they are loaded by
        // the system classloader, outside the mixin transformation pipeline, so mixins into them
        // silently fail (and blow up later on casts to the duck interfaces). The game layer has
        // priority over the parent classloader, so once the jar is part of it, its classes are
        // transformed like any other game content.
        for (var marker : EXTRA_LIBRARY_MARKERS) {
            var libraryJar = locateSystemJarContaining(marker);
            if (libraryJar != null) {
                try {
                    contentsList.add(JarContents.ofPath(libraryJar));
                    contentFilters.add(null);
                    context.addLocated(libraryJar);
                    LOGGER.info("[NeoFobric] Integrated {} into the Fabric game library for mixin support", libraryJar.getFileName());
                } catch (Exception e) {
                    // Without this jar in the game layer, every mixin into it silently does nothing.
                    throw new RuntimeException(
                            "NeoFobric failed to integrate " + libraryJar + " into the Fabric game library", e);
                }
            }
        }

        // Realign Mixin injector handlers before the game layer is built: FML's mixin service reads
        // mixin class bytes straight from the jar entries, so the rewrite has to exist as a jar by
        // now. Fabric mods are not on the classpath yet, so the resolution view is built from the
        // game content the bootstrap classpath already exposes (the classes folder in dev, the
        // patched Minecraft jars in production) - without it no mixin target resolves and nothing
        // gets realigned. The view only ever covers game content, and it is closed before the jars
        // are written so no handle is held on them.
        var gameContent = classpathGameContent();
        // Original jar path -> realigned copy. Only jars that actually needed a rewrite appear here.
        // Written from every patching thread at once.
        var realignedJars = new java.util.concurrent.ConcurrentHashMap<Path, Path>();
        if (!gameContent.isEmpty()) {
            // Every copy is regenerated this pass, so the cache starts empty - which also stops a
            // removed mod from leaving a copy of itself behind forever.
            clearRealignedCache(modsDir);
            var realigned = 0;
            // One resolver for the whole pass: the jars are opened once and held, and lookups are
            // memoized, instead of reopening the game jar (and walking the mods folder on a miss)
            // for every single target lookup.
            try (var resolver = new MixinJarPatcher.TargetResolver(gameContent, fabricPaths)) {
                // Colliding accessor members are planned before any jar is written: a call site can live
                // in a different jar than the accessor it calls.
                var accessorRenames = net.neoforged.fabricbridge.patch.AccessorCollisionPlanner.scan(fabricPaths, resolver);
                var patchingStarted = System.nanoTime();
                var patchedJars = new java.util.concurrent.ConcurrentHashMap<Path, Path>();
                // A jar whose patch failed must not be loaded in its original shape: the handlers that
                // needed realigning stay broken and the game dies later, far away from the cause. Collect
                // the failures and abort the launch after every jar has been attempted, with the real
                // stack trace in the report.
                var patchFailures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
                // The jars are independent of each other (the accessor collisions were planned across all of
                // them before this), and patching one is pure bytecode work on that jar, so they go through
                // every core. One jar at a time left eleven of this machine's twelve cores idle during the
                // longest phase of startup.
                fabricPaths.parallelStream().forEach(path -> {
                    var jarStarted = System.nanoTime();
                    try {
                        var effective = MixinJarPatcher.patchJar(path, resolver, accessorRenames);
                        if (!effective.equals(path)) {
                            realignedJars.put(path, effective);
                            patchedJars.put(path, effective);
                        }
                        LOGGER.info("[NeoFobric] Patched {} in {} ms", path.getFileName(),
                                (System.nanoTime() - jarStarted) / 1_000_000L);
                    } catch (Throwable t) {
                        patchFailures.add(t);
                        LOGGER.error("[NeoFobric] Failed to patch {}", path.getFileName(), t);
                    }
                });
                LOGGER.info("[NeoFobric] Patched {} Fabric jar(s) in {} ms wall clock on {} threads",
                        fabricPaths.size(), (System.nanoTime() - patchingStarted) / 1_000_000L,
                        Runtime.getRuntime().availableProcessors());
                if (!patchFailures.isEmpty()) {
                    var first = patchFailures.peek();
                    throw new RuntimeException("NeoFobric could not patch " + patchFailures.size()
                            + " Fabric jar(s); refusing to load them in their unpatched shape, where a"
                            + " handler realignment the mod needs is missing", first);
                }
                realigned = patchedJars.size();
                // A patched nested jar has to travel inside its parent as well: fabric-loader unpacks the
                // copies it finds in the parent jar, so a nested mod whose classes were rewritten would
                // otherwise be loaded in its original shape (that is how the platform-namespace shading
                // failed to reach the classpath).
                injectPatchedNestedJars(fabricJars, realignedJars);
            }
            if (realigned > 0) {
                LOGGER.info("[NeoFobric] Realigned Mixin handlers in {} Fabric jar(s)", realigned);
            }
        }

        // Point the game library at the realigned copies where one was produced, keeping the
        // filters aligned with their delegates.
        var gameLibraryContents = new ArrayList<JarContents>(contentsList.size());
        for (var i = 0; i < contentsList.size(); i++) {
            var content = contentsList.get(i);
            var effective = i < fabricPaths.size() ? realignedJars.get(fabricPaths.get(i)) : null;
            if (effective == null) {
                gameLibraryContents.add(content);
                continue;
            }
            try {
                gameLibraryContents.add(JarContents.ofPath(effective));
            } catch (Exception e) {
                LOGGER.error("[NeoFobric] Failed to open the realigned copy {} - falling back to the original", effective, e);
                gameLibraryContents.add(content);
            }
        }

        appendVanillaVersionMetadata(gameLibraryContents, contentFilters);

        // A composite is only needed when it actually combines something or filters something:
        // CompositeJarContents rejects a single unfiltered delegate.
        var filtered = contentFilters.stream().anyMatch(java.util.Objects::nonNull);
        var composite = gameLibraryContents.size() == 1 && !filtered
                ? gameLibraryContents.getFirst()
                : new CompositeJarContents(gameLibraryContents, filtered ? contentFilters : null);
        var moduleInfo = new FabricCompositeModuleInfo(platformPackages);
        IModFile modFile;
        try {
            modFile = IModFile.create(composite, moduleInfo, JarModsDotTomlModFileReader::manifestParser,
                    IModFile.Type.GAMELIBRARY, ModFileDiscoveryAttributes.DEFAULT);
        } catch (Exception e) {
            LOGGER.error("[NeoFobric] Failed to create the composite Fabric game library", e);
            return;
        }

        pipeline.addModFile(modFile);
        var hiddenEffective = new java.util.HashSet<Path>();
        for (var entry : fabricJars.entrySet()) {
            // The registry must point at the jar that actually carries the mixin configs the bridge
            // will read back, i.e. the realigned copy when there is one.
            var effective = realignedJars.getOrDefault(entry.getKey(), entry.getKey());
            FabricJarRegistry.register(effective, entry.getValue());
            FabricJarRegistry.markGameLayerPath(effective);
            // The bootstrap reads configs from the realigned jar, so record the path it will actually
            // see for a duplicate whose classes were hidden (see hiddenDuplicateJars).
            if (duplicatePackages.containsKey(entry.getKey())) {
                hiddenEffective.add(effective);
            }
        }
        hiddenDuplicateJars = java.util.Set.copyOf(hiddenEffective);

        // Publish what the Mods screen should show. NeoForge's own screen knows only FML's mod list,
        // which the composite game library deliberately is not part of (single-module JPMS merge), so
        // the display metadata travels through this file instead of through FML structures. Written
        // on every launch, so a mod removed from mods/ cannot leave a ghost row behind.
        writeModsMenuFile(fabricJars, realignedJars);

        // Fabric-loader's own discovery walks the mods folder and takes every jar that carries a
        // fabric.mod.json as a Fabric mod. A multi-loader NeoForge jar sitting there (the NeoForge
        // builds of Sodium and Iris do) would then be read as a Fabric mod too, and its Fabric
        // dependency list resolved against a fabric side that is not installed. The mods folder it
        // scans is redirected to a view that links the Fabric jars only, which leaves exactly the same
        // set discoverable there as before minus the jars that belong to FML.
        //
        // The redirect also lives there when no FML jar carries Fabric metadata at all: the view is what
        // carries the platform-mod view jars (exposePlatformMods), and a Fabric mod may depend on a
        // library only the NeoForge side provides - skyboxify/ijmtweaks/smoothskies need
        // yet_another_config_lib_v3, whose NeoForge build is the one installed. Without the view the
        // loader resolves against a folder without that mod and refuses the whole set.
        if (!fabricJars.isEmpty()) {
            redirectFabricModsFolder(modsDir, fabricJars, realignedJars);
        }

        // Boot fabric-loader here, not in the FML registration window: discovery has just finished and
        // the mods folder redirect above is in place, which is everything the loader's own mod scan
        // needs. The mod list has to exist before the game layer transforms its first class, because
        // that is when mixin config plugins are constructed - and they legitimately ask the loader for
        // their own mod container. Create's plugin does it through
        // com.zurrtum.create.Create.<clinit> (FabricLoader.getModContainer("create").orElseThrow()),
        // which turned the too-late boot into ExceptionInInitializerError and no startup at all.
        try {
            net.neoforged.fabricbridge.FabricBridge.bootIfNeeded();
        } catch (Throwable t) {
            LOGGER.error("[NeoFobric] Early fabric-loader boot failed - the bridge retries during the"
                    + " registration window, mixin config plugins that ask for their mod container"
                    + " before that will not find it", t);
        }

        LOGGER.info("[NeoFobric] Merged {} Fabric jar(s) into the composite game library", fabricJars.size());
    }

    /**
     * Points fabric-loader at a mods folder holding links to the Fabric jars only, so the NeoForge jars
     * in the real folder cannot be discovered as Fabric mods through that scan either.
     *
     * <p>Only <em>top-level</em> Fabric jars are linked: the nested jars were never reachable through
     * this scan (they live in the bridge cache, not in the mods folder), and leaving that set unchanged
     * is the whole point of the redirect.
     */
    private static void redirectFabricModsFolder(Path modsDir, Map<Path, FabricModInfo> fabricJars,
            java.util.Map<Path, Path> realignedJars) {
        var view = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve(".neofobric").resolve("fabricMods");
        try {
            if (Files.isDirectory(view)) {
                try (var entries = Files.list(view)) {
                    for (var entry : (Iterable<Path>) entries::iterator) {
                        deleteQuietly(entry);
                    }
                }
            } else {
                Files.createDirectories(view);
            }
            var linked = 0;
            for (var path : fabricJars.keySet()) {
                if (!modsDir.equals(path.toAbsolutePath().normalize().getParent())) {
                    continue;
                }
                var link = view.resolve(path.getFileName().toString());
                // Link the rewritten copy when there is one: fabric-loader unpacks nested jars from whatever it
                // finds here, so a parent that only carries a rewritten nested jar has to be the rewritten one.
                var source = realignedJars.getOrDefault(path, path);
                try {
                    Files.createLink(link, source);
                } catch (Exception linkUnavailable) {
                    Files.copy(source, link, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                // fabric-loader may offer it back through addToClassPath; it is game content already.
                FabricJarRegistry.markGameLayerPath(link);
                linked++;
            }
            System.setProperty("fabric.modsFolder", view.toString());
            exposePlatformMods(modsDir, view, fabricJars);
            LOGGER.info("[NeoFobric] Pointed fabric-loader's mods folder at {} ({} Fabric jar(s)); the NeoForge jars in {} stay FML's",
                    view, linked, modsDir);
        } catch (IOException e) {
            LOGGER.error("[NeoFobric] Failed to prepare the Fabric-only mods folder {} - NeoForge jars that ship a fabric.mod.json may be read as Fabric mods",
                    view, e);
        }
    }

    /**
     * Writes the display metadata of every discovered Fabric mod to
     * {@code .neofobric/mods-menu.json}, which NeoForge's mod list screen reads back
     * (see {@code ModListContributions}). Also raises the {@code neofobric.active} flag the screen
     * gates the file read on, so a launch with the bridge disabled never shows a stale list.
     */
    private static void writeModsMenuFile(Map<Path, FabricModInfo> fabricJars, Map<Path, Path> realignedJars) {
        System.setProperty("neofobric.active", "true");
        if (!fabricJars.isEmpty()) {
            // Fabric mods routinely add synced data to vanilla entities through a mixin; NeoForge's
            // verifyEntityDataAccessorRegistration rejects that outright. The bridge sets this flag so
            // the platform logs a warning instead, keeping those mods loadable when both peers run the
            // same Fabric mod set.
            System.setProperty("neofobric.allowForeignEntityData", "true");
        }
        var file = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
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
    private static String iconInJar(Path jarPath, String iconPath) {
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

    /** JSON string literal with the control characters the metadata can realistically carry. */
    private static String jsonString(String value) {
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

    /**
     * Deletes the bridge's generated copies under {@code <mods>/.neofobric/}.
     *
     * <p>They are regenerated during this same pass; wiping them first keeps a mod the player
     * removed from leaving its copy behind, and clears copies from older bridge versions that were
     * written next to their originals (the suffix check in {@link #examineJar} covers those).
     */
    private static void clearRealignedCache(Path modsDir) {
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        if (!Files.isDirectory(cacheDir)) {
            return;
        }
        try (var entries = Files.list(cacheDir)) {
            var removed = 0;
            for (var entry : (Iterable<Path>) entries.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(MixinJarPatcher.PATCHED_SUFFIX))::iterator) {
                try {
                    if (Files.deleteIfExists(entry)) {
                        removed++;
                    }
                } catch (IOException e) {
                    LOGGER.debug("[NeoFobric] Could not remove the old realigned copy {}", entry, e);
                }
            }
            if (removed > 0) {
                LOGGER.debug("[NeoFobric] Cleared {} realigned cop(y/ies) from {}", removed, cacheDir);
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Failed to list {}", cacheDir, e);
        }
    }

    /**
     * Examines a jar file: if it is a Fabric mod, records it and recursively examines its nested jars.
     */
    private static void examineJar(Path path, Map<Path, FabricModInfo> fabricJars, int depth) {
        examineJar(path, fabricJars, depth, "");
    }

    /**
     * @param bundledBy the mod id of the jar this one came out of, or an empty string for a jar in the
     *            mods folder itself
     */
    private static void examineJar(Path path, Map<Path, FabricModInfo> fabricJars, int depth, String bundledBy) {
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
        deleteQuietly(path.resolveSibling(path.getFileName() + MixinJarPatcher.PATCHED_SUFFIX));

        FabricModInfo info;
        java.util.List<String> provides = java.util.List.of();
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
            byte[] metadata = readJarEntryAllowingBadSignature(path, jar, FabricJarRegistry.FABRIC_MOD_JSON);
            byte[] fmlToml = readJarEntryAllowingBadSignature(path, jar, "META-INF/neoforge.mods.toml");
            // A multiloader build can be published with an unfinished NeoForge metadata file: Glowing
            // Torchflower's Fabric build ships "version = ${version}", a Gradle placeholder nobody expanded.
            // FML refuses that version with InvalidModFileException, which aborts the whole discovery - no
            // game at all. The same jar's fabric.mod.json is a complete, working build, so a jar whose only
            // FML metadata is a build placeholder belongs to the Fabric side instead of FML.
            if (fmlToml != null && metadata != null && bundledBy.isEmpty() && hasUnresolvedFmlVersion(fmlToml)) {
                LOGGER.warn("[NeoFobric] {} ships an unfinished neoforge.mods.toml (its version is a build"
                        + " placeholder) - loading its Fabric build instead of aborting the launch", path.getFileName());
            } else if (fmlToml != null && (bundledBy.isEmpty() || metadata == null)) {
                // A Fabric build occasionally ships a neoforge.mods.toml template without any class the
                // FML side could start (no @Mod annotation): FML then registers the mod and applies its
                // mixins, but no initializer ever runs, so static configuration stays null. When there is
                // a fabric.mod.json next to it, the Fabric build is the one that actually works.
                boolean fmlStartsWithNothing = metadata != null && bundledBy.isEmpty()
                        && !declaresFmlModEntrypoint(jar)
                        && FabricModJsonParser.parseDeclaresEntrypoints(metadata);
                if (fmlStartsWithNothing) {
                    LOGGER.warn("[NeoFobric] {} declares META-INF/neoforge.mods.toml but has no @Mod class -"
                            + " its FML side would never start, loading its Fabric build instead", path.getFileName());
                } else {
                    LOGGER.info("[NeoFobric] Leaving {} to FML - it declares META-INF/neoforge.mods.toml",
                            path.getFileName());
                    FabricJarRegistry.markForeignModPath(path);
                    noteFmlSidePackages(path);
                    // A multi-loader jar can bundle Fabric mods of its own (Distant Horizons ships the Fabric API
                    // modules its code compiles against). FML's JarJar does not load a nested jar that only has a
                    // fabric.mod.json, so those modules were never on the Fabric side either - and the parent's
                    // own references to them died with NoClassDefFoundError. Take them into the composite the same
                    // way a Fabric parent's nested jars are taken.
                    if (metadata != null) {
                        var foreignInfo = FabricModJsonParser.parse(metadata);
                        if (foreignInfo != null) {
                            pruneNestedCache(foreignInfo);
                            for (var nestedJar : foreignInfo.nestedJarPaths()) {
                                try {
                                    var extracted = extractNestedJar(path, foreignInfo, nestedJar);
                                    examineJar(extracted, fabricJars, depth + 1, foreignInfo.modId());
                                } catch (Exception e) {
                                    LOGGER.error("[NeoFobric] Failed to process the nested jar {} of {}",
                                            nestedJar, path.getFileName(), e);
                                }
                            }
                        }
                    }
                    return;
                }
            }
            // Below NeoForge sits Fabric. A Fabric build that also ships a stray legacy mods.toml is still a
            // Fabric mod - Create: Ultimate Factory's carries one with modLoader="javafml" and
            // loaderVersion="[47,)" left over from a Forge build - and leaving it to FML means FML skips the
            // jar as an old Forge build while the bridge never picks it up either, so the mod never loads.
            if (metadata == null && readJarEntryAllowingBadSignature(path, jar, "META-INF/mods.toml") != null) {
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
            provides = FabricModJsonParser.parseProvides(metadata);
        } catch (Exception e) {
            LOGGER.warn("[NeoFobric] Could not read {} while checking for Fabric metadata - the jar is ignored", path, e);
            return;
        }

        if (fmlProvidedModIds.contains(normalizeModId(info.modId()))) {
            // NeoFobric: both loaders ship this mod, so only one build may be loaded. The Fabric one is the one
            // to go: FML's dependencies and mixin gating are written against the NeoForge build, and skipping it
            // here is what keeps the two module layers from exporting the same packages (Sodium).
            LOGGER.info("[NeoFobric] Skipping {} - the NeoForge mod {} provides the same mod id, and its build is the one loaded",
                    path.getFileName(), info.modId());
            FabricJarRegistry.markForeignModPath(path);
            fmlProvidedJars.add(path);
            fmlProvidedFabricIds.add(info.modId());
            if (!provides.isEmpty()) {
                fmlProvidedFabricProvides.computeIfAbsent(info.modId(),
                        ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet()).addAll(provides);
            }
            return;
        }

        if (!bundledBy.isEmpty()) {
            info = info.withBundledBy(bundledBy);
        }
        fabricJars.put(path, info);
        LOGGER.info("[NeoFobric] Found Fabric mod {} {} ({})", info.modId(), info.version(), path);

        // Extract nested jars to the cache and examine them as well.
        pruneNestedCache(info);
        for (var nestedJar : info.nestedJarPaths()) {
            try {
                var extracted = extractNestedJar(path, info, nestedJar);
                examineJar(extracted, fabricJars, depth + 1, info.modId());
            } catch (Exception e) {
                LOGGER.error("[NeoFobric] Failed to process nested jar {} of Fabric mod {}", nestedJar, info.modId(), e);
            }
        }
    }

    /**
     * Makes the platform's NeoForge mods visible to fabric-loader.
     *
     * <p>Fabric mods decide features by asking {@code FabricLoader.isModLoaded(...)} - Create's client
     * mixin plugin is the canonical example: with sodium loaded it adds its Sodium render helper, with
     * iris loaded it adds {@code IrisPipelinesMixin}, which registers Create's FRAPI pipelines
     * ("ponder:pipeline/*") with Iris so shader packs can map them to their programs. In this setup
     * sodium and iris are the <em>NeoForge</em> builds and are not Fabric mods, so the question
     * answered "no": Iris never learned those pipelines and fell back to the vanilla program for them
     * ("Missing program ponder:pipeline/entity_block_solid in override list"), which under a shader
     * pack renders the affected blocks unshaded - visible as transparent-with-shadows geometry.
     *
     * <p>The fix is not to fake containers: every NeoForge mod found in the platform mods folder gets
     * a one-file jar with a {@code fabric.mod.json} carrying its real id, version and name, written
     * into the redirected Fabric mods folder. fabric-loader's own discovery then resolves it like any
     * other mod, so {@code isModLoaded}, {@code getModContainer} and version-range dependency checks
     * all see the platform mods with their true metadata.
     *
     * <p>The loader-side ids ({@code neoforge}, {@code minecraft}, {@code forge}, ...) are left alone:
     * a Fabric mod asking about them would take loader-specific code paths that this bridge does not
     * provide, whereas sodium/iris-style content mods are exactly the ported counterpart the bridge
     * stands on. Ids already claimed by a real Fabric jar are skipped - the real mod wins.
     *
     * <p>When the jar is multi-loader (a {@code fabric.mod.json} sits next to the toml), the top-level
     * {@code custom} object of that file is carried into the synthetic metadata: custom values are
     * plain data, and Fabric-side code does read them across mods - Tapestry's platform adapter scans
     * every mod's {@code custom.tapestry.implementations} to find its platform methods and fails its
     * class init when the block is missing. Everything else of the Fabric side (entry points, mixins)
     * stays out: the FML side of the jar already runs those.
     */
    private static void exposePlatformMods(Path modsDir, Path view, Map<Path, FabricModInfo> fabricJars) {
        var claimed = new java.util.HashSet<String>();
        for (var info : fabricJars.values()) {
            claimed.add(info.modId());
        }
        for (var info : FabricJarRegistry.getEntries().values()) {
            claimed.add(info.modId());
        }

        var blocked = java.util.Set.of("minecraft", "neoforge", "forge", "fml", "fabricloader", "java", "javafml", "lowcodefml");
        var exposed = new ArrayList<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (!Files.isRegularFile(jarPath) || !jarPath.toString().endsWith(".jar")) {
                    continue;
                }
                // Multi-loader jars also carry a fabric.mod.json; its `custom` block is plain data that
                // Fabric-side lookups read (Tapestry's platform adapter is the canonical case - it scans
                // every Fabric mod's custom.tapestry.implementations to find its platform methods, and
                // with the block dropped it fails its own class init). Entry points and mixins stay out:
                // the FML side of the jar already runs those.
                //
                // When the toml carries [modproperties] for the mod, THOSE win over the fabric.mod.json
                // values: the mod properties name this platform's implementation classes (Tapestry again -
                // its Fabric adapter hands out implementations to code that runs on the FML side, and the
                // Fabric-named class fails the caller's cast), so the flavour that matches the loader the
                // jar actually runs under is the only one that composes.
                var customInner = readTopLevelCustomInner(jarPath);
                var platformMods = readForgeModsDotToml(jarPath);
                for (var mod : platformMods) {
                    var id = mod[0];
                    if (id.isEmpty() || blocked.contains(id) || claimed.contains(id)) {
                        continue;
                    }
                    // NeoFobric: an id that is still not a plain mod id (an unparsed annotation, a stray
                    // character) is skipped instead of being used as a file name - one malformed mods.toml must
                    // not take the whole locator down, which is exactly what happened: an id of
                    // `"bagus_lib" #mandatory` threw InvalidPathException out of the discovery pass and the
                    // game never started.
                    if (!MOD_ID.matcher(id).matches()) {
                        LOGGER.warn("[NeoFobric] Ignoring the mod id '{}' in {} - it is not a plain mod id",
                                id, jarPath.getFileName());
                        continue;
                    }
                    var effectiveCustom = customInner;
                    try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                        var entry = zip.getEntry("META-INF/neoforge.mods.toml");
                        if (entry != null) {
                            var propsInner = extractModPropertiesJson(new String(
                                    readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8), id);
                            if (propsInner != null) {
                                effectiveCustom = propsInner;
                            }
                        }
                    } catch (java.io.IOException ignored) {
                    }
                    var version = sanitizeFabricVersion(mod[1]);
                    var name = mod[2].isEmpty() ? id : mod[2];
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id,
                            version, name, effectiveCustom, jarPath, exposed);
                    exposeFabricIdAliases(view, id, version, name, claimed, exposed);
                }
                // The same data gap exists one level down: FML loads a nested jar through its own JarInJar
                // mechanics, so a multi-loader library shipped inside a platform mod (Tapestry inside
                // Camerapture) is invisible to Fabric-side custom-value lookups in exactly the same way.
                // Only jars FML itself owns are scanned: a nested jar inside a Fabric mod is not an FML
                // mod, and claiming it here would answer isModLoaded with a lie.
                if (!platformMods.isEmpty()) {
                    exposeNestedPlatformMods(jarPath, view, claimed, blocked, exposed);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.error("[NeoFobric] Failed to expose the NeoForge mods in {} to fabric-loader", modsDir, e);
            return;
        }
        if (!exposed.isEmpty()) {
            LOGGER.info("[NeoFobric] Exposed {} NeoForge mod(s) to fabric-loader (mods probing isModLoaded see them): {}",
                    exposed.size(), String.join(", ", exposed));
        }
    }

    /**
     * Exposes an FML mod that the Fabric side knows under another spelling of the same normalised id under
     * that Fabric id as well (Cloth Config: the NeoForge build declares {@code cloth_config}, the Fabric
     * build - and every Fabric mod depending on it - says {@code cloth-config}). The Fabric jar carrying
     * the second spelling was skipped in examineJar and is hidden from fabric-loader, so without this
     * alias those dependencies either found no provider or resolved a stale copy nested inside another
     * mod. The alias is metadata only; the classes stay in the FML module layer.
     */
    private static void exposeFabricIdAliases(Path view, String fmlId, String version, String name,
            java.util.Set<String> claimed, ArrayList<String> exposed) {
        for (var fabricId : fmlProvidedFabricIds) {
            if (fabricId.equals(fmlId) || claimed.contains(fabricId) || !MOD_ID.matcher(fabricId).matches()
                    || !normalizeModId(fabricId).equals(normalizeModId(fmlId))) {
                continue;
            }
            claimed.add(fabricId);
            writePlatformModJar(view.resolve("neofobric-platform-" + fabricId + ".jar"), fabricId, version, name,
                    null, null, fmlProvidedFabricProvides.getOrDefault(fabricId, java.util.Set.of()), exposed);
        }
    }

    /**
     * Exposes the {@code META-INF/jars} entries of a platform jar that FML loads as nested mods, but
     * only when the nested jar is itself multi-loader and carries custom values worth handing over -
     * bare nested mods keep the previous behaviour of staying invisible, so mod probing answers do not
     * change for the packs that have none of these libraries.
     */
    private static void exposeNestedPlatformMods(Path jarPath, Path view, java.util.Set<String> claimed,
            java.util.Set<String> blocked, ArrayList<String> exposed) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var nestedEntries = zip.entries();
            while (nestedEntries.hasMoreElements()) {
                var entry = nestedEntries.nextElement();
                var name = entry.getName();
                if (!name.startsWith("META-INF/jars/") || !name.endsWith(".jar")) {
                    continue;
                }
                var nested = readEntry(zip, entry);
                var fabricModJson = readEntryTextFromZip(nested, "fabric.mod.json");
                if (fabricModJson == null) {
                    continue;
                }
                var customInner = extractTopLevelCustomInner(fabricModJson);
                var toml = readEntryTextFromZip(nested, "META-INF/neoforge.mods.toml");
                if (customInner == null) {
                    continue;
                }
                if (toml == null) {
                    // A Fabric-only library nested in a platform mod. FML loads it as a game library, but
                    // Fabric-side custom-value lookups (Tapestry reads every mod's "tapestry" block while
                    // selecting its platform implementation) never see it: the loader's nested-mod pass
                    // only runs for Fabric parents, and this parent is a platform shell. Expose it as its
                    // own Fabric view mod so those lookups answer, which is what Camerapture needs.
                    var idMatcher = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(fabricModJson);
                    if (!idMatcher.find()) {
                        continue;
                    }
                    var id = idMatcher.group(1);
                    if (id.isEmpty() || blocked.contains(id) || !MOD_ID.matcher(id).matches()) {
                        continue;
                    }
                    var versionMatcher = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"")
                            .matcher(fabricModJson);
                    var version = versionMatcher.find() ? sanitizeFabricVersion(versionMatcher.group(1)) : "unspecified";
                    var nameMatcher = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(fabricModJson);
                    var displayName = nameMatcher.find() ? nameMatcher.group(1) : id;
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id, version,
                            displayName, customInner, null, exposed);
                    continue;
                }
                for (var mod : parseForgeModsDotToml(toml)) {
                    var id = mod[0];
                    // No "claimed" test here: the bridge's own discovery claims the nested Fabric jars of a
                    // platform mod (they have to join the composite module), but fabric-loader never sees
                    // them - the loader's nested-mod pass only runs for Fabric parents, and this parent is
                    // a platform shell. Its custom values then stay invisible to Fabric-side lookups
                    // (Tapestry inside Camerapture reads its own "tapestry" block that way), so the id being
                    // claimed is exactly the situation this exposure exists for.
                    if (id.isEmpty() || blocked.contains(id) || !MOD_ID.matcher(id).matches()) {
                        continue;
                    }
                    // Same flavour rule as the top-level jars: the toml's [modproperties] name the
                    // NeoForge implementations, which is the platform the code reading them runs on here.
                    var effectiveCustom = extractModPropertiesJson(toml, id);
                    if (effectiveCustom == null) {
                        effectiveCustom = customInner;
                    }
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id,
                            sanitizeFabricVersion(mod[1]), mod[2].isEmpty() ? id : mod[2], effectiveCustom, null, exposed);
                }
            }
        } catch (java.io.IOException | RuntimeException e) {
            LOGGER.debug("[NeoFobric] Did not expose nested mods of {}", jarPath, e);
        }
    }

    /**
     * Writes the jar that stands in for a platform mod inside the Fabric mods view: the synthetic
     * {@code fabric.mod.json}, plus every resource of the real jar. The metadata carries no entry
     * points and no mixins (the FML side of the jar already runs those), but the files have to be
     * there: multi-loader libraries read their own defaults through the loader's mod container -
     * Yumi's {@code ModContainer.findPath}, which LambDynamicLights uses for its {@code .toml}, is
     * the canonical case - and against a metadata-only jar that lookup answers "broken distribution".
     * Byte-identical copies are safe to stack next to the FML-applied originals. A null
     * {@code sourceJar} writes the metadata alone, which is all a nested library needs.
     */
    private static void writePlatformModJar(Path target, String id, String version, String name,
            String customInner, Path sourceJar, ArrayList<String> exposed) {
        writePlatformModJar(target, id, version, name, customInner, sourceJar, java.util.Set.of(), exposed);
    }

    private static void writePlatformModJar(Path target, String id, String version, String name,
            String customInner, Path sourceJar, java.util.Collection<String> provides, ArrayList<String> exposed) {
        var customJson = customInner == null || customInner.isBlank()
                ? "{\"neofobric\":\"platform-mod\"}"
                // The original object's members are spliced in verbatim: the text is lifted from a
                // fabric.mod.json that already parsed, so it needs no re-encoding.
                : "{\"neofobric\":\"platform-mod\"," + customInner + "}";
        var providesJson = new StringBuilder();
        for (var provided : provides) {
            if (provided == null || provided.isBlank()) {
                continue;
            }
            if (providesJson.length() > 0) {
                providesJson.append(',');
            }
            providesJson.append('"').append(escapeJson(provided)).append('"');
        }
        var metadata = ("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version
                + "\",\"name\":\"" + escapeJson(name)
                + "\",\"environment\":\"*\""
                + (providesJson.length() > 0 ? ",\"provides\":[" + providesJson + "]" : "")
                + ",\"custom\":" + customJson + "}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (sourceJar == null) {
            try (var out = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(target))) {
                out.putNextEntry(new java.util.zip.ZipEntry("fabric.mod.json"));
                out.write(metadata);
                out.closeEntry();
                exposed.add(id + " " + version);
            } catch (java.io.IOException e) {
                LOGGER.warn("[NeoFobric] Failed to write the Fabric view of platform mod {}", id, e);
            }
            return;
        }
        try (var source = new java.util.zip.ZipFile(sourceJar.toFile());
                var out = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(target))) {
            out.putNextEntry(new java.util.zip.ZipEntry("fabric.mod.json"));
            out.write(metadata);
            out.closeEntry();
            var entries = source.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var entryName = entry.getName();
                // Classes stay out (the FML module owns them, and a second copy would only invite
                // classloader ambiguity), META-INF carries signatures that would not match the new
                // jar, and fabric.mod.json is replaced by the metadata written above.
                if (entry.isDirectory() || entryName.endsWith(".class")
                        || entryName.startsWith("META-INF/") || entryName.equals("fabric.mod.json")) {
                    continue;
                }
                out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                try (var in = source.getInputStream(entry)) {
                    in.transferTo(out);
                }
                out.closeEntry();
            }
            exposed.add(id + " " + version);
        } catch (java.io.IOException e) {
            LOGGER.warn("[NeoFobric] Failed to write the Fabric view of platform mod {}", id, e);
        }
    }

    /**
     * {@return the members of the top-level {@code custom} object of the jar's {@code fabric.mod.json},
     * without the outer braces, or {@code null} when the jar has no such object}
     *
     * <p>A string-aware scan rather than a JSON tree: the goal is to splice the original text into the
     * synthetic metadata, and the object is found by tracking whether the parser is between a key and
     * its value, so a {@code "custom"} string that appears as a value elsewhere in the file is not
     * mistaken for the key.
     */
    private static String readTopLevelCustomInner(Path jarPath) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }
            return extractTopLevelCustomInner(
                    new String(readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Extracts the inside of the top-level {@code "custom"} object, or {@code null} when the document
     * has none. Understands just enough JSON to walk past strings (with escapes) and nesting.
     */
    private static String extractTopLevelCustomInner(String json) {
        int depth = 0;
        boolean expectKey = false;
        int i = 0;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = i + 1;
                while (end < json.length()) {
                    char e = json.charAt(end);
                    if (e == '\\') {
                        end += 2;
                        continue;
                    }
                    if (e == '"') {
                        break;
                    }
                    end++;
                }
                if (end >= json.length()) {
                    return null;
                }
                if (depth == 1 && expectKey && "custom".equals(json.substring(i + 1, end))) {
                    int v = end + 1;
                    while (v < json.length() && Character.isWhitespace(json.charAt(v))) v++;
                    if (v >= json.length() || json.charAt(v) != ':') {
                        return null;
                    }
                    v++;
                    while (v < json.length() && Character.isWhitespace(json.charAt(v))) v++;
                    if (v >= json.length() || json.charAt(v) != '{') {
                        return null;
                    }
                    int body = v + 1;
                    int balance = 1;
                    int j = body;
                    while (j < json.length() && balance > 0) {
                        char x = json.charAt(j);
                        if (x == '"') {
                            j++;
                            while (j < json.length()) {
                                char y = json.charAt(j);
                                if (y == '\\') {
                                    j += 2;
                                    continue;
                                }
                                if (y == '"') {
                                    break;
                                }
                                j++;
                            }
                        } else if (x == '{') {
                            balance++;
                        } else if (x == '}') {
                            balance--;
                        }
                        j++;
                    }
                    if (balance != 0) {
                        return null;
                    }
                    var inner = json.substring(body, j - 1).strip();
                    return inner.isEmpty() ? null : inner;
                }
                i = end + 1;
                continue;
            }
            if (c == '{') {
                depth++;
                expectKey = true;
            } else if (c == '}') {
                depth--;
            } else if (c == ',' && depth >= 1) {
                expectKey = true;
            } else if (c == ':' && depth >= 1) {
                expectKey = false;
            }
            i++;
        }
        return null;
    }

    static byte[] readJarEntryAllowingBadSignature(Path path, JarContents jar, String entry) throws IOException {
        return LenientJarEntryReader.read(path, entry, jar::readFile, (format, args) -> LOGGER.warn(format, args));
    }

    /**
     * {@return the entry's bytes, closing the stream the ZipFile hands out}
     *
     * <p>Reading an entry without closing its stream leaks the inflater behind it (and, on Windows, the
     * file handle the jar is opened with) until the whole ZipFile goes away.
     */
    private static byte[] readEntry(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry) throws IOException {
        try (var in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    /** {@return the UTF-8 text of a zip entry stored in the given bytes, or {@code null} when absent} */
    private static String readEntryTextFromZip(byte[] zipBytes, String wanted) {
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (wanted.equals(entry.getName())) {
                    return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (java.io.IOException e) {
            return null;
        }
        return null;
    }

    /**
     * {@return {id, version, displayName} of every {@code [[mods]]} entry in the jar's
     *         {@code neoforge.mods.toml}, or an empty list when the jar has none}
     *
     * <p>Deliberately a section-aware line scan rather than a TOML parser: only {@code modId} /
     * {@code version} / {@code displayName} lines inside {@code [[mods]]} are read, so the
     * {@code modId = ...} lines of {@code [[dependencies.x]]} blocks (which name other mods, not this
     * jar's) are never mistaken for a mod.
     */
    private static java.util.List<String[]> readForgeModsDotToml(Path jarPath) {
        var mods = new ArrayList<String[]>();
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return mods;
            }
            var text = new String(readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            mods.addAll(parseForgeModsDotToml(text));
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not read neoforge.mods.toml of {}", jarPath, e);
        }
        return mods;
    }

    /** The text-level half of {@link #readForgeModsDotToml(Path)}, reusable for nested-jar bytes. */
    private static java.util.List<String[]> parseForgeModsDotToml(String text) {        var mods = new ArrayList<String[]>();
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
    private static String extractModPropertiesJson(String toml, String modId) {
        // The bracket is already stripped from the header at this point, so the prefix matches on
        // the plain dotted path.
        var prefix = "modproperties." + modId;
        var root = new java.util.LinkedHashMap<String, Object>();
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
            java.util.Map<String, Object> dir = root;
            for (int i = 0; i < path.size(); i++) {
                var segment = path.get(i);
                @SuppressWarnings("unchecked")
                var next = (java.util.Map<String, Object>) dir.computeIfAbsent(segment,
                        k -> new java.util.LinkedHashMap<String, Object>());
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

    /** One member list of a JSON object; values are the maps/lists/strings produced above. */
    private static void writeJsonMembers(java.util.Map<String, Object> map, StringBuilder json) {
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
                var nested = (java.util.Map<String, Object>) value;
                json.append('{');
                writeJsonMembers(nested, json);
                json.append('}');
            }
        }
    }

    /** A toml value of the shapes these tables use, or {@code null} for anything richer. */
    private static Object convertTomlValue(String value) {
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

    /** A toml scalar kept in its JSON spelling, so numbers and booleans stay unquoted. */
    private record RawJson(String text) {}

    /** Splits on commas that are not inside a quoted string. */
    private static java.util.List<String> splitTopLevel(String text) {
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

    /** The content of a quoted toml string, or {@code null} when the value is not one. */
    private static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1)
                    .replace("\\\\", "\\")
                    .replace("\\\"", "\"");
        }
        return null;
    }

    /** Suffix of the rewritten copy of an FML mod whose unsatisfiable-in-FML requirements were relaxed. */
    private static final String RELAXED_SUFFIX = ".neofobric-fml.jar";

    /** Suffix of Sodium's emitter-gated copy (see {@link #writeSodiumEmitterGateCopy}). */
    private static final String SODIUM_GATE_SUFFIX = ".neofobric-emittergate.jar";

    /**
     * Relaxes the mod-file requirements that only a Fabric mod can satisfy.
     *
     * <p>FML resolves a mod's dependencies against FML mods alone, so a NeoForge mod that requires a library
     * whose only build on disk is the Fabric one is refused outright - in a mixed pack Iris requires
     * Sodium, and Sodium is the Fabric build there. The requirement is turned into an optional one in a
     * freshly written copy of the mod file (same container, same classes, only that entry changed): the
     * bridge claims the original path so FML's folder locator skips it, and hands the copy to the discovery
     * pipeline instead. The classes keep working because the Fabric build answers for the same code at
     * runtime, and the loader layout link moves the mod's own references onto that build
     * (see compbridlnk.SodiumLoaderLayoutLink).
     *
     * <p>Only requirements whose id no FML mod provides and a loading Fabric mod does are touched; anything
     * else stays exactly as the mod declared it. The declared version range is not evaluated - the
     * substitution is logged so a mismatch is visible.
     */
    private static void relaxFabricSatisfiableRequirements(ILaunchContext context, IDiscoveryPipeline pipeline,
            Path modsDir, Map<Path, FabricModInfo> fabricJars) {
        if (fabricJars.isEmpty()) {
            return;
        }
        var fabricIds = new java.util.HashMap<String, FabricModInfo>();
        for (var info : fabricJars.values()) {
            fabricIds.putIfAbsent(normalizeModId(info.modId()), info);
        }
        var loadedFabricIds = java.util.Set.copyOf(fabricIds.keySet());
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                var fileName = jarPath.getFileName().toString();
                if (!Files.isRegularFile(jarPath) || !fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                if (fabricJars.containsKey(jarPath)) {
                    // Already claimed by the bridge as a Fabric mod (including Fabric builds that carry a
                    // dead neoforge.mods.toml): FML never sees this file, so it must not get an FML copy.
                    continue;
                }
                if (sodiumRunsItsFrapiEmitter(jarPath, loadedFabricIds)) {
                    var gated = writeSodiumEmitterGateCopy(modsDir, jarPath);
                    if (gated != null) {
                        context.addLocated(jarPath);
                        pipeline.addPath(gated, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
                        LOGGER.info("[NeoFobric] Left {} to the emitter-gated copy {} - the Fabric renderer API "
                                + "is visible to FML here, and Sodium's FRAPI emitter drops Continuity's tint on "
                                + "this build; the default emitter re-tints every quad itself", fileName,
                                gated.getFileName());
                        continue;
                    }
                }
                var relaxed = planRequirementRelaxations(jarPath, fabricIds);
                if (relaxed == null) {
                    continue;
                }
                var copy = writeRelaxedCopy(modsDir, jarPath, relaxed, loadedFabricIds);
                if (copy == null) {
                    continue;
                }
                context.addLocated(jarPath);
                pipeline.addPath(copy, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
                // The relaxed copy drops the nested jars, so FML no longer provides their packages: the
                // composite has to be able to export them again (jei's nested mezz_config -> Fabric side).
                dropNestedPackageContributions(jarPath);
                for (var substitution : relaxed.substitutions()) {
                    LOGGER.info("[NeoFobric] {}: {} - the requirement is relaxed and the Fabric build answers "
                            + "for it at runtime", fileName, substitution);
                }
                LOGGER.info("[NeoFobric] Left {} to the rewritten copy {}", fileName, copy.getFileName());
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder for requirement relaxation", e);
        }
    }

    private record RelaxedToml(byte[] bytes, java.util.List<String> substitutions) {}

    /** One {@code [[dependencies.<owner>]]} block while it is being evaluated. */
    private static final class DependencyBlock {
        String owner;
        String modId;
        String type;
        int modIdLine = -1;
        int typeLine = -1;
    }

    /**
     * {@return the relaxed {@code META-INF/neoforge.mods.toml} of this jar, or null when every requirement
     *         is already satisfiable within FML}
     */
    private static RelaxedToml planRequirementRelaxations(Path jarPath, Map<String, FabricModInfo> fabricIds) {
        String text;
        String jarJarMetadata = null;
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return null;
            }
            text = new String(readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            var metaEntry = zip.getEntry("META-INF/jarjar/metadata.json");
            if (metaEntry != null) {
                jarJarMetadata = new String(readEntry(zip, metaEntry), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not read neoforge.mods.toml of {}", jarPath, e);
            return null;
        }
        // A Fabric mod that already runs on the Fabric side must not be turned into an FML copy at all:
        // its copy would drop the nested jars (see writeRelaxedCopy) that satisfy its own dependencies
        // (LambDynamicLights' lambdynlights_api is the case), and dropping them makes the copy unloadable.
        // Pure FML jars are exempt from this guard: for them the relaxation is the point - their nested
        // jars are dropped and the Fabric side answers for the relaxed requirement (FancyMenu's konkret).
        // The guard therefore applies only to jars that carry BOTH jarjar metadata and fabric.mod.json.
        if (jarJarMetadata != null && jarJarMetadata.contains("\"jars\"")) {
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                if (zip.getEntry("fabric.mod.json") != null) {
                    LOGGER.debug("[NeoFobric] Leaving {} unrelaxed - it carries JarInJar metadata and runs on the Fabric side", jarPath.getFileName());
                    return null;
                }
            } catch (Exception ignored) {
            }
        }

        var lines = new ArrayList<>(java.util.List.of(text.split("\n", -1)));
        var blocks = new ArrayList<DependencyBlock>();
        DependencyBlock current = null;
        for (var i = 0; i < lines.size(); i++) {
            var stripped = lines.get(i).strip();
            if (stripped.startsWith("[[dependencies") && stripped.endsWith("]]")) {
                current = new DependencyBlock();
                current.owner = stripped.substring("[[dependencies".length(), stripped.length() - 2).strip();
                blocks.add(current);
                continue;
            }
            if (stripped.startsWith("[")) {
                current = null;
                continue;
            }
            if (current == null || stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            var eq = stripped.indexOf('=');
            if (eq < 0) {
                continue;
            }
            var key = stripped.substring(0, eq).strip();
            var value = tomlValue(stripped.substring(eq + 1).strip());
            if ("modId".equals(key)) {
                current.modId = value;
                current.modIdLine = i;
            } else if ("type".equals(key)) {
                current.type = value;
                current.typeLine = i;
            }
        }

        // An absent type means required, and only a requirement that no FML mod provides but a loading
        // Fabric mod does gets relaxed. Replacements go in by index; insertions are remembered and applied
        // afterwards in descending order, so the indexes stay valid while the list grows.
        var substitutions = new ArrayList<String>();
        var insertions = new ArrayList<Integer>();
        for (var dep : blocks) {
            if (dep.modId == null || dep.modId.isEmpty()) {
                continue;
            }
            var normalized = normalizeModId(dep.modId);
            var provider = fabricIds.get(normalized);
            if (provider == null || fmlProvidedModIds.contains(normalized)) {
                continue;
            }
            if (dep.type != null && !"required".equals(dep.type)) {
                continue;
            }
            if (dep.typeLine >= 0) {
                lines.set(dep.typeLine, "type = \"optional\"");
            } else {
                insertions.add(dep.modIdLine);
            }
            substitutions.add(dep.owner + " depends on " + dep.modId + ", answered by "
                    + provider.modId() + " " + provider.version());
        }
        if (substitutions.isEmpty()) {
            return null;
        }
        // The relaxed copy also drops every nested jar (see writeRelaxedCopy), so the toml's
        // [[jars]] declarations must go with them - FML validates that a declared JiJ actually
        // exists in the file and refuses the whole mod otherwise. Only the [[jars]] blocks are
        // rewritten: [[accessTransformers]] uses the same "file =" key for the AT file, which the
        // copy keeps, and dropping that line left FancyMenu without its access transformers.
        // The insertions go in first, while the recorded indexes still describe this list: the jars
        // removal below deletes lines, and an insertion index recorded before it could land outside
        // its dependency block once a [[jars]] block above it is gone.
        insertions.sort(java.util.Collections.reverseOrder());
        for (var after : insertions) {
            lines.add(after + 1, "type = \"optional\"");
        }
        var hadJars = false;
        var inJarsSection = false;
        for (var i = 0; i < lines.size(); i++) {
            var stripped = lines.get(i).strip();
            if (stripped.startsWith("[")) {
                inJarsSection = stripped.startsWith("[[jars");
                if (inJarsSection) {
                    lines.remove(i);
                    i--;
                    hadJars = true;
                }
                continue;
            }
            if (inJarsSection && (stripped.startsWith("file =") || stripped.startsWith("file="))) {
                lines.remove(i);
                i--;
            }
        }
        if (hadJars) {
            substitutions.add("nested jar declarations removed together with the dropped META-INF/jars entries");
        }
        return new RelaxedToml(String.join("\n", lines).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.util.List.copyOf(substitutions));
    }

    /**
     * Writes the relaxed copy of an FML mod file into the bridge's cache directory.
     *
     * <p>Class entries go through the loader layout link while they are copied: with the Fabric build of
     * Sodium loading, the NeoForge layout the mod was compiled against does not exist, and its references
     * have to point at the Fabric one. Signature files are dropped - a rewritten entry invalidates them.
     */
    private static Path writeRelaxedCopy(Path modsDir, Path jarPath, RelaxedToml relaxed,
            java.util.Set<String> loadedFabricIds) {
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        var copy = cacheDir.resolve(jarPath.getFileName().toString() + RELAXED_SUFFIX);
        try {
            Files.createDirectories(cacheDir);
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile());
                    var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(copy,
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING))) {
                // The nested jars the relaxation drops are the META-INF/jars ones; the metadata
                // declarations of those must go with them, while the declarations of the META-INF/jarjar
                // jars (the FML mod's own dependencies, e.g. chunksfadein's toml4j) have to stay - removing
                // the whole metadata file orphaned every JarJar dependency of a relaxed mod.
                var droppedJars = new java.util.HashSet<String>();
                var names = zip.entries();
                while (names.hasMoreElements()) {
                    var name = names.nextElement().getName();
                    if (name.startsWith("META-INF/jars/") && name.endsWith(".jar")) {
                        droppedJars.add(name);
                    }
                }
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    var entryName = entry.getName();
                    if (isJarSignature(entryName)) {
                        continue;
                    }
                    // Drop nested jars from the FML-side copy: every META-INF/jars member becomes an FML
                    // JarInJar mod, and a Fabric mod bundled twice this way (skinshuffle's and
                    // lambdynamiclights' spruceui, for example) then reaches FML's MixinFacade twice -
                    // its unguarded decoration of an already-registered config kills the launch. The
                    // Fabric side answers for these libraries at runtime, which is the whole premise of
                    // the relaxation.
                    if (entryName.startsWith("META-INF/jars/") && entryName.endsWith(".jar")) {
                        continue;
                    }
                    if (entryName.equals("META-INF/jarjar/metadata.json")) {
                        var filtered = filterJarJarMetadata(zip, entry, droppedJars);
                        if (filtered == null) {
                            continue;
                        }
                        out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                        out.write(filtered);
                        out.closeEntry();
                        continue;
                    }
                    out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                    if (entry.getName().equals("META-INF/neoforge.mods.toml")) {
                        out.write(relaxed.bytes());
                    } else if (entry.getName().endsWith(".class")) {
                        byte[] bytes;
                        try (var in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }
                        out.write(net.neoforged.fabricbridge.compbridlnk.SodiumLoaderLayoutLink
                                .retargetForFabricBuild(entry.getName(), bytes, loadedFabricIds));
                    } else {
                        try (var in = zip.getInputStream(entry)) {
                            in.transferTo(out);
                        }
                    }
                    out.closeEntry();
                }
            }
            return copy;
        } catch (IOException e) {
            LOGGER.error("[NeoFobric] Could not write the relaxed copy of {}", jarPath, e);
            return null;
        }
    }

    /**
     * {@return the JarJar metadata with the declarations of the dropped nested jars removed, or
     * {@code null} when nothing remains to declare}
     *
     * <p>FML validates every declared jar against the file's contents, so the declarations pointing at
     * the dropped {@code META-INF/jars/} members must go. The jars under {@code META-INF/jarjar/} stay in
     * the relaxed copy - they are the FML mod's own dependencies - and so must their declarations;
     * dropping the whole metadata file left those jars orphaned and the mod died with
     * {@code NoClassDefFoundError: com/moandjiezana/toml/Toml} (chunksfadein).
     */
    private static byte[] filterJarJarMetadata(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry,
            java.util.Set<String> droppedJars) {
        try (var in = zip.getInputStream(entry)) {
            var root = com.google.gson.JsonParser.parseReader(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var jars = root.getAsJsonArray("jars");
            if (jars == null) {
                return null;
            }
            var kept = new com.google.gson.JsonArray();
            for (var element : jars) {
                if (element.isJsonObject()) {
                    var path = element.getAsJsonObject().get("path");
                    if (path != null && path.isJsonPrimitive() && droppedJars.contains(path.getAsString())) {
                        continue;
                    }
                }
                kept.add(element);
            }
            if (kept.isEmpty()) {
                return null;
            }
            root.add("jars", kept);
            return root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            // Unreadable metadata: keep the old conservative behaviour and omit it.
            return null;
        }
    }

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
    private static boolean sodiumRunsItsFrapiEmitter(Path jarPath, java.util.Set<String> loadedFabricIds) {
        // The set is keyed by normalizeModId, which folds dashes to underscores.
        if (!loadedFabricIds.contains("fabric_renderer_api_v1")) {
            return false;
        }
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return false;
            }
            var text = new String(readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            boolean inModsBlock = false;
            for (var rawLine : text.split("\n", -1)) {
                var stripped = rawLine.strip();
                if (stripped.startsWith("[")) {
                    inModsBlock = stripped.equals("[[mods]]");
                    continue;
                }
                if (inModsBlock && stripped.startsWith("modId")) {
                    var eq = stripped.indexOf('=');
                    if (eq >= 0 && "sodium".equals(tomlValue(stripped.substring(eq + 1).strip()))) {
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
    private static Path writeSodiumEmitterGateCopy(Path modsDir, Path jarPath) {
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        var copy = cacheDir.resolve(jarPath.getFileName().toString() + SODIUM_GATE_SUFFIX);
        try {
            Files.createDirectories(cacheDir);
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                byte[] innerBytes = null;
                var outerEntries = new java.util.LinkedHashMap<String, byte[]>();
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    var entryName = entry.getName();
                    if (isJarSignature(entryName) || entryName.equals("META-INF/jarjar/metadata.json")) {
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
                var merged = new java.util.LinkedHashMap<String, byte[]>(outerEntries);
                try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(innerBytes))) {
                    java.util.zip.ZipEntry innerEntry;
                    while ((innerEntry = in.getNextEntry()) != null) {
                        var name = innerEntry.getName();
                        if (isJarSignature(name) || name.endsWith("/")) {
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

    /** Concatenates two {@code META-INF/services} files, dropping repeated provider lines. */
    private static byte[] concatServiceEntries(byte[] first, byte[] second) {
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

    private static boolean isJarSignature(String entryName) {
        var upper = entryName.toUpperCase(java.util.Locale.ROOT);
        return upper.startsWith("META-INF/")
                && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC"));
    }

    private static final String SHELL_SUFFIX = ".neofobric-shell.jar";

    /**
     * NeoFobric: writes the shell FML mod for a bridged Fabric mod, so NeoForge-side code can resolve
     * an event bus for it by id (see the call site). The shell carries nothing but the mod metadata:
     * same id and version as the Fabric mod, no classes, so it cannot conflict with the Fabric side's
     * copy of the mod. The loader it names is the bridge's own - its bus replays registrations that
     * arrive after the platform's startup window closed.
     */
    private static void registerArchitecturyShellMods(IDiscoveryPipeline pipeline, Path modsDir,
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
                    collectJarJarModIds(jarPath, jarJarProvidedIds);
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
            if (jarJarProvidedIds.contains(normalizeModId(info.modId()))) {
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
    private static java.util.Set<String> fmlModsResolvingModEventBuses(Path modsDir,
            Map<Path, FabricModInfo> fabricJars) {
        var interesting = new java.util.HashSet<String>();
        for (var info : fabricJars.values()) {
            for (var dependency : info.depends()) {
                var normalized = normalizeModId(dependency);
                if (fmlProvidedModIds.contains(normalized)) {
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
                var wanted = new java.util.ArrayList<String>();
                for (var mod : readForgeModsDotToml(jarPath)) {
                    var id = normalizeModId(mod[0]);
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
                        var bytes = readEntry(zip, entry);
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

    /** {@return whether the needle appears in the bytes} */
    private static boolean containsAscii(byte[] haystack, String needle) {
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

    /** {@return a mod id that passes FML's {@code ^[a-z][a-z0-9_]*$} check} */
    private static String fmlShellModId(String modId) {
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
    private static String fmlShellVersion(String fabricVersion) {
        if (fabricVersion == null) {
            return "1.0.0";
        }
        var matcher = java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)*").matcher(fabricVersion);
        if (!matcher.find()) {
            return "1.0.0";
        }
        return matcher.group();
    }

    /**
     * {@return the value of one TOML assignment in a mods.toml, comment and all}
     *
     * <p>NeoForge's MDK template writes its entries with a trailing annotation - {@code modId = "bagus_lib"
     * #mandatory} - and a plain unquote hands back {@code "bagus_lib" #mandatory} (quotes and comment included),
     * which then went on to become a file name. The comment is cut first, then the quotes.
     */
    private static String tomlValue(String value) {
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

    private static String unquoteToml(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * {@return the version as fabric-loader's version parser accepts it} FML versions are often
     * placeholders or loose strings ({@code ${file.jarVersion}); fabric-loader rejects anything that
     * is not a version, so those degrade to {@code 0.0.0} instead of failing resolution.
     */
    private static String sanitizeFabricVersion(String version) {
        if (version == null || version.isBlank() || version.contains("${")) {
            return "0.0.0";
        }
        var cleaned = version.replaceAll("[^0-9A-Za-z.+_-]", "-");
        return cleaned.isEmpty() ? "0.0.0" : cleaned;
    }

    private static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not delete {}", path, e);
        }
    }

    /**
     * Removes cached nested jars that the parent no longer ships.
     *
     * <p>Extraction only ever writes (a jar the parent still ships is replaced when the parent is
     * newer), so a module the parent used to bundle stayed in the cache forever. After a mod update
     * that dropped or bumped a nested library, both copies were found as mods: Distant Horizons' old
     * Fabric API module was still extracted while the standalone Fabric API brought the newer one, and
     * the duplicate registration split the resource-condition types from the copy that parses data
     * files - every conditioned recipe and worldgen file was skipped with "Unknown resource condition
     * key". The cache directory belongs to one parent, so anything in it that the current nested list
     * does not name is a leftover.
     */
    private static void pruneNestedCache(FabricModInfo info) {
        var cacheId = safeCacheId(info.modId());
        if (cacheId == null || !NESTED_CACHE_PRUNED.add(cacheId)) {
            return;
        }
        var dir = getCacheDirectory().resolve(cacheId);
        if (!Files.isDirectory(dir)) {
            return;
        }
        var wanted = new java.util.HashSet<String>();
        for (var nestedJar : info.nestedJarPaths()) {
            var name = safeNestedFileName(nestedJar);
            if (name == null) {
                continue;
            }
            wanted.add(name);
            // The patcher writes its rewritten copy next to the extracted one.
            wanted.add(name + ".neofobric-realigned.jar");
            wanted.add(name + ".neofobric-realigned.jar.neofobric-stamp");
        }
        var removed = 0;
        try (var files = Files.list(dir)) {
            for (var file : (Iterable<Path>) files::iterator) {
                if (!wanted.contains(file.getFileName().toString())) {
                    deleteQuietly(file);
                    removed++;
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not prune the nested jar cache of {}", info.modId(), e);
        }
        if (removed > 0) {
            LOGGER.info("[NeoFobric] Removed {} cached nested jar(s) of {} that the mod no longer ships",
                    removed, info.modId());
        }
    }

    /** One prune per parent and launch; examineJar can reach the same parent more than once. */
    private static final java.util.Set<String> NESTED_CACHE_PRUNED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static Path extractNestedJar(Path parentPath, FabricModInfo parentInfo, String nestedJar) throws IOException {
        byte[] nestedBytes;
        try (var jar = JarContents.ofPath(parentPath)) {
            nestedBytes = readJarEntryAllowingBadSignature(parentPath, jar, nestedJar);
        }
        if (nestedBytes == null) {
            throw new IOException("Nested jar " + nestedJar + " does not exist in " + parentPath);
        }

        var fileName = safeNestedFileName(nestedJar);
        var cacheId = safeCacheId(parentInfo.modId());
        if (fileName == null || cacheId == null) {
            throw new IOException("Refusing to extract nested jar '" + nestedJar + "' of mod '"
                    + parentInfo.modId() + "': the entry name or the mod id is not usable as a file name");
        }

        var targetDir = getCacheDirectory().resolve(cacheId);
        Files.createDirectories(targetDir);
        var target = targetDir.resolve(fileName);

        // Re-extract when the source jar changes so upstream mod updates are picked up. The size is
        // deliberately not compared: the cached copy may carry a Mixin handler realignment, which
        // changes its length without the source having changed. An updated source jar is newer than
        // the cache, so it still triggers a fresh extraction and a fresh realignment pass.
        if (!Files.exists(target)
                || Files.getLastModifiedTime(parentPath).toMillis() > Files.getLastModifiedTime(target).toMillis()) {
            // Write beside the target and move into place: a kill mid-write left a truncated cached jar
            // whose fresh mtime made the check above skip re-extraction forever.
            var temporary = Files.createTempFile(targetDir, fileName, ".tmp");
            try {
                Files.write(temporary, nestedBytes);
                try {
                    Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException
                        | java.nio.file.FileAlreadyExistsException e) {
                    try {
                        Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AccessDeniedException denied) {
                        // The cached copy is open in another instance sharing this game directory.
                        target = MixinJarPatcher.moveAside(temporary, target);
                    }
                } catch (java.nio.file.AccessDeniedException denied) {
                    target = MixinJarPatcher.moveAside(temporary, target);
                }
            } catch (IOException e) {
                Files.deleteIfExists(temporary);
                throw e;
            }
        }
        return target;
    }

    /**
     * {@return the classpath entries that currently expose the Minecraft classes}
     *
     * <p>Used to resolve Mixin targets while the game layer is not built yet. In dev that is the
     * Minecraft classes folder NeoForm compiles into, in production the patched Minecraft jar;
     * both are on the bootstrap classpath. Entries are verified by probing for a Minecraft class
     * instead of being trusted by name, so nothing is loaded from a wrong location.
     */
    /**
     * {@return the packages the platform classpath provides out of the packages the Fabric jars
     * claim} Only the intersection is material: it is exactly the set of packages the composite
     * module must not claim itself. Everything the platform classpath exposes counts as platform
     * content - in dev the extracted class folders plus FML/NeoForge/library jars, in production
     * the patched game jars plus the launcher libraries.
     */
    /**
     * Adds the game's {@code version.json} as an extra delegate of the composite module when the game
     * class loader does not serve it to Fabric classes on its own.
     *
     * <p>Fabric mods read {@code /version.json} through their own class loader to check the game version
     * (Axiom's {@code LatticeMixinConfigPlugin} does, and throws when the stream is null). In a production
     * install the vanilla jar is part of the game layer and carries the file; in dev it sits in
     * {@code minecraft-resources.jar} on the plain classpath, which the layer's class loader does not
     * hand to the composite module's classes. Copying the same bytes into a tiny delegate makes the
     * resource resolve from the composite module exactly like it does in production.
     */
    private static void appendVanillaVersionMetadata(ArrayList<JarContents> gameLibraryContents,
            ArrayList<JarContents.PathFilter> contentFilters) {
        byte[] versionJson;
        try (var in = ClassLoader.getSystemResourceAsStream("version.json")) {
            if (in == null) {
                return;
            }
            versionJson = in.readAllBytes();
        } catch (IOException e) {
            return;
        }
        for (var content : gameLibraryContents) {
            if (content.containsFile("version.json")) {
                return;
            }
        }
        try {
            var cacheDir = getCacheDirectory().resolve("vanilla-metadata");
            java.nio.file.Files.createDirectories(cacheDir);
            var jarPath = cacheDir.resolve("version-json.jar");
            try (var out = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(jarPath))) {
                out.putNextEntry(new java.util.zip.ZipEntry("version.json"));
                out.write(versionJson);
                out.closeEntry();
            }
            gameLibraryContents.add(JarContents.ofPath(jarPath));
            contentFilters.add(null);
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not expose version.json to the Fabric module", e);
        }
    }

    private static java.util.Set<String> platformProvidedPackages(java.util.Collection<Path> fabricJars) {
        var fabricPackages = new java.util.HashSet<String>();
        for (var path : fabricJars) {
            try (var contents = JarContents.ofPath(path)) {
                contents.visitContent((relativePath, resource) -> {
                    var packageName = packageOfEntry(relativePath);
                    if (packageName != null) {
                        fabricPackages.add(packageName);
                    }
                });
            } catch (Exception e) {
                LOGGER.debug("[NeoFobric] Failed to index the packages of {}", path, e);
            }
        }
        if (fabricPackages.isEmpty()) {
            return java.util.Set.of();
        }

        var platform = new java.util.LinkedHashSet<String>();
        // NeoFobric: the platform's own namespaces are platform content no matter where their classes
        // happen to live. In an installed client NeoForge and FML sit in the "neoforge"/"fml"/"cpw.mods"
        // modules of the transforming layer, so the classpath probe below finds nothing there, and a
        // Fabric jar carrying a copy of those classes (ForgeConfigAPIPort ships the config API) then
        // shares the package with the platform module and the whole layer is refused:
        //   Modules neofobric.fabric.mods and neoforge export package net.neoforged.neoforge.client.gui
        // Only these two namespaces are taken as given: the platform really does provide them on every
        // NeoForge install, unlike "net.minecraftforge.*" (the pre-1.20.5 Forge namespace), which only
        // ForgeConfigAPIPort provides and which must therefore stay with the Fabric jar that ships it.
        for (var packageName : fabricPackages) {
            if (isPlatformNamespace(packageName) || isAlwaysPlatformLibrary(packageName)) {
                platform.add(packageName);
            }
        }
        for (var root : systemClasspathRoots()) {
            try {
                if (Files.isDirectory(root)) {
                    for (var packageName : fabricPackages) {
                        if (Files.isDirectory(root.resolve(packageName.replace('.', '/')))) {
                            platform.add(packageName);
                        }
                    }
                } else if (Files.isRegularFile(root)) {
                    try (var contents = JarContents.ofPath(root)) {
                        contents.visitContent((relativePath, resource) -> {
                            var packageName = packageOfEntry(relativePath);
                            if (packageName != null && fabricPackages.contains(packageName)) {
                                platform.add(packageName);
                            }
                        });
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("[NeoFobric] Failed to scan the classpath entry {}", root, e);
            }
            if (platform.size() == fabricPackages.size()) {
                break;
            }
        }
        // Packages the FML side will provide count the same as the classpath's: the jars that are not
        // Fabric mods (and what those jars nest) end up in FML's layer, and a package exported by both
        // modules makes the JDK refuse to build the layer - see fmlSidePackages for the c2me/voxy case.
        for (var packageName : fabricPackages) {
            if (fmlSidePackages.contains(packageName)) {
                platform.add(packageName);
            }
        }
        return platform;
    }

    /**
     * Records the packages of a jar that belongs to FML's side of the layer, nested jars included.
     *
     * <p>Called for every mods-folder jar that the bridge does not claim as a Fabric mod. The nesting
     * matters: an FML mod's JiJ modules and the wrapper jars a mod hides under {@code META-INF/jars/}
     * (c2me's OpenCL wrapper keeps lwjgl-zstd and friends there) are added to the FML layer at runtime,
     * and their packages then clash with a Fabric mod that bundles the same library.
     */
    private static void noteFmlSidePackages(Path jar) {
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var packages = new java.util.HashSet<String>();
            collectPackages(zip, 0, packages);
            fmlPackagesByJar.put(jar, packages);
            fmlSidePackages.addAll(packages);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not index the packages of the FML-side jar {}", jar, t);
        }
    }

    /**
     * Withdraws the nested-jar contributions of a jar whose FML copy was written without its nested jars.
     *
     * <p>Requirement relaxation writes a copy of the mods.toml and drops the nested jars on purpose, so
     * the FML layer does not actually receive their classes. Keeping those packages in
     * {@code fmlSidePackages} made the composite shadow the Fabric-side copies too - jei's relaxed copy
     * has no nested mezz_config, and the composite then also refused to export {@code net.mezzdev.config},
     * so jei died with {@code NoClassDefFoundError: net/mezzdev/config/api/Configs}. Only this jar's own
     * top-level packages stay: they are what the relaxed copy still contains.
     */
    private static void dropNestedPackageContributions(Path jar) {
        var packages = fmlPackagesByJar.get(jar);
        if (packages == null || packages.isEmpty()) {
            return;
        }
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var own = new java.util.HashSet<String>();
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                if (entry.getName().endsWith(".class")) {
                    var packageName = packageOfEntry(entry.getName());
                    if (packageName != null) {
                        own.add(packageName);
                    }
                }
            }
            packages.retainAll(own);
            fmlSidePackages.clear();
            for (var contributed : fmlPackagesByJar.values()) {
                fmlSidePackages.addAll(contributed);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not drop the nested package contributions of {}", jar, t);
        }
    }

    private static void collectPackages(java.util.zip.ZipFile zip, int depth, java.util.Set<String> out) throws IOException {
        var nested = new java.util.ArrayList<java.util.zip.ZipEntry>();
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
                var packageName = packageOfEntry(name);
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
                    // The exception is a nested jar that declares an FML mod type: FML loads those into its
                    // own layer as a game library even when they carry a fabric.mod.json, and their packages
                    // then clash with the composite's copy of the same library
                    // ("Modules neofobric.fabric.mods and parser export package org.redlance.mocha.parser.ast",
                    // PlayerAnimationLibMerged nests the Loom-generated redlance libraries).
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

    /** {@return whether the nested jar declares an FML mod type, so FML loads it into its own layer} */
    private static boolean declaresFmlModType(java.util.zip.ZipFile inner) {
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

    /**
     * {@return whether a mods.toml still carries a build placeholder in a mod version}
     *
     * <p>Multiloader builds are expected to expand {@code ${version}} at build time; a jar published with
     * the placeholder left in its NeoForge metadata makes FML reject the file with
     * {@code Illegal version number specified}, and that exception aborts discovery - not one mod, the
     * whole launch. The same jar usually carries a complete fabric.mod.json, so its Fabric build can run.
     */
    private static boolean hasUnresolvedFmlVersion(byte[] toml) {
        var text = new String(toml, java.nio.charset.StandardCharsets.UTF_8);
        var matcher = java.util.regex.Pattern.compile("(?m)^\\s*version\\s*=\\s*\"([^\"]*)\"").matcher(text);
        while (matcher.find()) {
            if (matcher.group(1).contains("${")) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether any class in the jar carries NeoForge's {@code @Mod} annotation}
     *
     * <p>FML's javafml only instantiates a mod when it finds a class annotated with
     * {@code net.neoforged.fml.common.Mod}. A fabric.mod.json build whose neoforge.mods.toml is just a
     * packaging leftover has none, so FML would apply its mixins while never running its initializer.
     */
    private static boolean declaresFmlModEntrypoint(JarContents jar) {
        var found = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            jar.visitContent((relativePath, resource) -> {
                if (found.get() || !relativePath.endsWith(".class") || relativePath.startsWith("META-INF/")) {
                    return;
                }
                try {
                    byte[] bytes = jar.readFile(relativePath);
                    if (bytes != null && new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                            .contains("Lnet/neoforged/fml/common/Mod;")) {
                        found.set(true);
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception e) {
            return false;
        }
        return found.get();
    }

    /** {@return whether the jar is a Fabric build whose neoforge.mods.toml cannot start anything} */
    private static boolean isFabricOnlyHybrid(java.util.zip.ZipFile zip) {
        if (zip.getEntry("META-INF/neoforge.mods.toml") == null) {
            return false;
        }
        var fabricMetadata = zip.getEntry(FabricJarRegistry.FABRIC_MOD_JSON);
        if (fabricMetadata == null) {
            return false;
        }
        byte[] metadata;
        try {
            metadata = readEntry(zip, fabricMetadata);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return FabricModJsonParser.parseDeclaresEntrypoints(metadata) && !declaresFmlModEntrypoint(zip);
    }

    private static boolean declaresFmlModEntrypoint(java.util.zip.ZipFile zip) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (entry.isDirectory()) {
                continue;
            }
            var name = entry.getName();
            if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                continue;
            }
            try (var in = zip.getInputStream(entry)) {
                if (new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1)
                        .contains("Lnet/neoforged/fml/common/Mod;")) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    /** {@return the nested jar paths the jar's FML JarJar metadata declares} */
    private static java.util.Set<String> fmlJarjarPaths(java.util.zip.ZipFile zip) {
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
     * {@return whether {@code packageName} belongs to the platform (FML, NeoForge, the game, the boot
     * launcher)} Those namespaces are provided by the game layer on every NeoForge install, so a Fabric
     * jar that ships them must not merge them into the composite module - see
     * {@link #platformProvidedPackages}.
     */
    public static boolean isPlatformNamespace(String packageName) {
        return packageName.equals("net.neoforged") || packageName.startsWith("net.neoforged.")
                || packageName.equals("cpw.mods") || packageName.startsWith("cpw.mods.")
                // The game itself. NeoForge always loads net.minecraft from its own minecraft module, so a
                // class in this namespace never belongs to a mod. It matters most for mixin frame types
                // that name an intermediary class (EuphoriaPatcher's client mixins mention class_310, which
                // exists in no jar on disk): the frame-stub writer must not invent a stub here, or the
                // composite module starts exporting net.minecraft next to the minecraft module and JPMS
                // refuses the layer ("Modules minecraft and neofobric.fabric.mods export package
                // net.minecraft to module ixeris").
                || packageName.equals("net.minecraft") || packageName.startsWith("net.minecraft.");
    }

    /**
     * {@return whether the package belongs to a library the platform always provides}
     *
     * <p>MixinExtras travels inside the platform's own {@code mixinextras.neoforge} module, which FML
     * adds to the transforming layer on every install and which exports its packages to the game's
     * module. A Fabric jar bundling its own copy of the library (ViaFabricPlus and IAS do) then files
     * the same package into the composite module, and the JDK refuses the whole layer:
     *   Modules mixinextras.neoforge and neofobric.fabric.mods export package
     *   com.llamalad7.mixinextras.sugar.ref to module minecraft
     * This library is not on the launch classpath and not a mods-folder jar, so neither probe in
     * {@link #platformProvidedPackages} could see it; the platform's copy stays and the bundled one is
     * shadowed, exactly like the platform namespaces above.
     */
    public static boolean isAlwaysPlatformLibrary(String packageName) {
        return packageName.equals("com.llamalad7.mixinextras")
                || packageName.startsWith("com.llamalad7.mixinextras.");
    }

    /**
     * The Fabric jars whose classes were hidden in favour of a newer copy of the same mod.
     *
     * <p>{@link #duplicateFabricPackages} moves every package of an older duplicate out of the composite
     * classpath, but a mixin config is not a class: it stays visible to the bootstrap pass, and the pass
     * registers the <em>first</em> copy of a shared config path. When the older jar happens to come first,
     * Mixin ends up owning a package from the newer jar with the older jar's list - a Sodium 0.9.2 config
     * ("no OptionInstanceAccessor") next to Sodium 0.9.3 classes, which dies with
     * {@code Illegal classload request for accessor mixin ... missing from sodium-common.mixins.json}
     * during the resource reload. Recording the hidden jars lets the bootstrap skip their configs too.
     */
    private static volatile java.util.Set<Path> hiddenDuplicateJars = java.util.Set.of();

    /** {@return whether the jar's classes were hidden in favour of a newer copy of the same mod} */
    public static boolean isHiddenDuplicateJar(Path path) {
        return hiddenDuplicateJars.contains(path);
    }

    /**
     * {@return whether the platform (FML) supplies a mod with this id}
     *
     * <p>Used to keep the Fabric half of a mod that both loaders ship from running its entrypoints. The
     * discovery pass already skips a top-level jar whose id the platform provides, but a Fabric build
     * nested in another mod's {@code jars} array is discovered by fabric-loader itself, after the bridge's
     * own scan, so that pass cannot skip it: Cloth Config's Fabric build is nested in Cinderscapes and
     * Tom's Storage, and its {@code main}/{@code client} entrypoints then run against the platform build's
     * classes - the second {@code AutoConfig.register} throws "Config ... already registered", and the
     * {@code modmenu} entrypoint names a class only the Fabric build ships
     * ({@code ClothConfigModMenuDemo}), which duplicate-package hiding keeps off the classpath.
     */
    public static boolean isProvidedByPlatformMod(String modId) {
        return modId != null && fmlProvidedModIds.contains(normalizeModId(modId));
    }

    /**
     * {@return the packages to hide per jar, because the same Fabric mod is present in a newer version elsewhere}
     * The composite resolves a class from the last jar that carries it, so two copies of one module overwrite each
     * other piecemeal - a mixin from the newer copy calling into the older one's API, which is where
     * {@code NoSuchMethodError}s like fabric-api's {@code ScreenEvents.afterForeground} come from. Mods that
     * bundle Fabric API modules are the usual source of the second copy.
     *
     * <p>The rule is per mod, never per package: a module's packages have to come from one place, or its own
     * classes end up split across two jars and fail to initialise (that is how the first attempt broke
     * fabric-resource-loader). The copy with the highest version keeps all of its packages, the others lose
     * all of theirs.
     */
    private static java.util.Map<Path, java.util.Set<String>> duplicateFabricPackages(Map<Path, FabricModInfo> fabricJars) {
        var copies = new java.util.HashMap<String, java.util.List<Map.Entry<Path, FabricModInfo>>>();
        for (var entry : fabricJars.entrySet()) {
            copies.computeIfAbsent(entry.getValue().modId(), key -> new java.util.ArrayList<>()).add(entry);
        }

        var hidden = new java.util.HashMap<Path, java.util.Set<String>>();
        for (var modCopies : copies.entrySet()) {
            if (modCopies.getValue().size() < 2) {
                continue;
            }
            var winner = modCopies.getValue().getFirst();
            for (var candidate : modCopies.getValue()) {
                if (compareModuleVersions(candidate.getValue().version(), winner.getValue().version()) > 0) {
                    winner = candidate;
                } else if (compareModuleVersions(candidate.getValue().version(), winner.getValue().version()) == 0
                        && compareBuildSuffix(candidate.getValue().version(), winner.getValue().version()) > 0) {
                    // The base versions are equal and only the "+build" suffix differs - a mod that
                    // bundles a whole older Fabric API (Distant Horizons ships 46 modules) duplicates
                    // every module of the installed one. Leaving the winner to map order made it vary
                    // per launch: when the old copy won, the newer copy's mixin configs were registered
                    // while the classes came from the old jar, and every class it names was missing
                    // (220 mixin classes, 1416 errors). The suffix is the only ordering left, and it is
                    // the one the build actually differs in.
                    winner = candidate;
                }
            }
            for (var candidate : modCopies.getValue()) {
                if (candidate.getKey().equals(winner.getKey())) {
                    continue;
                }
                var packages = packageNamesOf(candidate.getKey());
                if (packages.isEmpty()) {
                    continue;
                }
                hidden.computeIfAbsent(candidate.getKey(), key -> new java.util.LinkedHashSet<>()).addAll(packages);
                LOGGER.info("[NeoFobric] Hid the older copy of Fabric mod {} ({}) from {} - {} {} keeps its {} package(s)",
                        modCopies.getKey(), candidate.getValue().version(), candidate.getKey().getFileName(),
                        winner.getValue().modId(), winner.getValue().version(), packages.size());
            }
        }
        return hidden;
    }

    /** {@return every package the jar provides} */
    private static java.util.Set<String> packageNamesOf(Path jar) {
        var packages = new java.util.LinkedHashSet<String>();
        try (var contents = JarContents.ofPath(jar)) {
            contents.visitContent((relativePath, resource) -> {
                var packageName = packageOfEntry(relativePath);
                if (packageName != null) {
                    packages.add(packageName);
                }
            });
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Failed to index the packages of {}", jar, e);
        }
        return packages;
    }

    /** {@return the union of two package sets} */
    private static java.util.Set<String> union(java.util.Set<String> first, java.util.Set<String> second) {
        var union = new java.util.LinkedHashSet<String>(first);
        union.addAll(second);
        return union;
    }

    /**
     * {@return how two Fabric module versions compare} Versions carry a build suffix after {@code +} that never
     * takes part in the ordering, and are otherwise dotted numbers; anything that does not parse compares as
     * text, so an unusual version can only order wrongly, never throw.
     */
    /**
     * {@return how two "1.2.3+build" version strings compare by their build suffix}
     *
     * <p>Only the part after {@code +} is read, which is what tells two builds of the same module
     * apart: {@code 2.0.9+3434d6d95d} must beat {@code 2.0.9+3434d6d902} when a mod bundles a whole
     * older Fabric API and both copies declare the same base version. Text ordering is all that is
     * available there - the suffix is a hash, not a number - and it is stable across launches, which
     * is the property that matters: map iteration order is not.
     */
    private static int compareBuildSuffix(String first, String second) {
        var firstPlus = first.indexOf('+');
        var secondPlus = second.indexOf('+');
        var firstSuffix = firstPlus < 0 ? "" : first.substring(firstPlus + 1);
        var secondSuffix = secondPlus < 0 ? "" : second.substring(secondPlus + 1);
        return firstSuffix.compareTo(secondSuffix);
    }

    private static int compareModuleVersions(String first, String second) {
        // A placeholder version ("unspecified", as shipped by some dummy nested jars) must never
        // outrank a real one: the string fallback below sorts "unspecified" above "1.8.3", which hid
        // amecs' real API implementation in favour of an empty dummy jar.
        var firstPlaceholder = isPlaceholderVersion(first);
        var secondPlaceholder = isPlaceholderVersion(second);
        if (firstPlaceholder != secondPlaceholder) {
            return firstPlaceholder ? -1 : 1;
        }
        var left = stripBuildSuffix(first);
        var right = stripBuildSuffix(second);
        var leftParts = left.split("\\.");
        var rightParts = right.split("\\.");
        for (var i = 0; i < Math.max(leftParts.length, rightParts.length); i++) {
            var leftPart = i < leftParts.length ? leftParts[i] : "0";
            var rightPart = i < rightParts.length ? rightParts[i] : "0";
            int comparison;
            try {
                comparison = Integer.compare(Integer.parseInt(leftPart.trim()), Integer.parseInt(rightPart.trim()));
            } catch (NumberFormatException notNumeric) {
                comparison = leftPart.compareTo(rightPart);
            }
            if (comparison != 0) {
                return comparison;
            }
        }
        return left.compareTo(right);
    }

    private static String stripBuildSuffix(String version) {
        var plus = version.indexOf('+');
        return plus < 0 ? version : version.substring(0, plus);
    }

    /** {@return whether the version is a placeholder that must sort below any real version} */
    private static boolean isPlaceholderVersion(String version) {
        var stripped = stripBuildSuffix(version).trim();
        return stripped.isEmpty() || stripped.equalsIgnoreCase("unspecified");
    }

    /**
     * {@return a filter that hides the classes of {@code jar} living in {@link
     * #platformProvidedPackages platform-provided packages}, and the {@code META-INF/services} files
     * named in {@code hiddenServiceFiles}} Those classes cannot be part of the composite module
     * (split package), and the platform implementation is the one that should be used anyway. Other
     * non-class entries (assets, fabric.mod.json, ...) are never filtered. What was hidden is
     * recorded in {@code shadowedPackages} for the startup report.
     */
    private static JarContents.PathFilter platformShadowFilter(
            Path jar, java.util.Set<String> platformPackages, Map<Path, java.util.Set<String>> shadowedPackages,
            java.util.Set<String> hiddenServiceFiles) {
        return relativePath -> {
            if (hiddenServiceFiles.contains(relativePath)) {
                return false;
            }
            var packageName = packageOfEntry(relativePath);
            if (packageName == null || !platformPackages.contains(packageName)) {
                return true;
            }
            shadowedPackages.computeIfAbsent(jar, key -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                    .add(packageName);
            return false;
        };
    }

    /**
     * {@return the {@code META-INF/services} files of {@code jar} whose listed providers live in a
     * platform-provided package} Filtering the classes of such a package out of the composite leaves
     * the service file pointing at a class the module no longer contains, and FML's module scan
     * rejects that outright ({@code InvalidModuleDescriptorException}: service not in this Jar file)
     * during startup. Annotation processors are the usual occupant: a NeoForge mod nesting its own
     * flavor of a library whose Fabric twin is loaded through the bridge puts the Fabric copy's
     * classes behind the platform's (AsyncParticles' mixinsquared next to c2me's Fabric copy).
     */
    private static java.util.Set<String> danglingServiceFiles(Path jar, java.util.Set<String> platformPackages) {
        if (platformPackages.isEmpty()) {
            return java.util.Set.of();
        }
        var dangling = new java.util.HashSet<String>();
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().startsWith("META-INF/services/")) {
                    continue;
                }
                try (var reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(zip.getInputStream(entry), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        var comment = line.indexOf('#');
                        if (comment >= 0) {
                            line = line.substring(0, comment);
                        }
                        line = line.trim();
                        if (line.isEmpty()) {
                            continue;
                        }
                        var lastDot = line.lastIndexOf('.');
                        if (lastDot > 0 && platformPackages.contains(line.substring(0, lastDot))) {
                            dangling.add(entry.getName());
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not inspect the service files of {}", jar, t);
        }
        return dangling;
    }

    /**
     * {@return the package a class entry belongs to, or null if the entry is not a class or has no
     * package} Multi-release jars store classes as {@code META-INF/versions/<n>/a/b/C.class} while
     * they are loaded as {@code a.b.C}, so the version prefix is stripped - and keeping it would
     * produce the illegal package name {@code META-INF.versions.17.a.b} that JPMS rejects outright.
     */
    private static String packageOfEntry(String relativePath) {
        if (!relativePath.endsWith(".class")) {
            return null;
        }
        if (relativePath.startsWith("META-INF/versions/")) {
            var versionEnd = relativePath.indexOf('/', "META-INF/versions/".length());
            if (versionEnd < 0) {
                return null;
            }
            relativePath = relativePath.substring(versionEnd + 1);
        } else if (relativePath.startsWith("META-INF/")) {
            return null;
        }
        var lastSlash = relativePath.lastIndexOf('/');
        if (lastSlash < 1) {
            return null;
        }
        var directory = relativePath.substring(0, lastSlash);
        // A single-segment directory (twilightforest/Foo.class) is a normal JPMS package named
        // "twilightforest", not the default package. Only a path with no directory at all is the
        // default package, which lastSlash < 1 already rejected.
        var packageName = directory.replace('/', '.');
        return isValidPackageName(packageName) ? packageName : null;
    }

    /** {@return whether every segment of the name is a legal Java identifier} */
    private static boolean isValidPackageName(String name) {
        var start = 0;
        while (start < name.length()) {
            var end = name.indexOf('.', start);
            if (end < 0) {
                end = name.length();
            }
            if (!Character.isJavaIdentifierStart(name.charAt(start))) {
                return false;
            }
            for (var i = start + 1; i < end; i++) {
                if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                    return false;
                }
            }
            start = end + 1;
        }
        return true;
    }

    /**
     * {@return every root the system classloader searches} The launcher feeds FML and the game
     * through the classpath in both dev and production, so this is the platform's own view of
     * itself - no need to guess at directory names or jar file names.
     */
    private static java.util.Set<Path> systemClasspathRoots() {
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

    public static java.util.List<Path> gameContentRoots() {
        return classpathGameContent();
    }

    private static java.util.List<Path> classpathGameContent() {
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
    private static java.util.List<Path> installedGameContent() {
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
                byNewest.sort(java.util.Comparator.comparingLong(BridgeFabricModLocator::lastModified).reversed());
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

    /** {@return when a path was last written, or 0 when that cannot be read} Used to rank installed games. */
    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * {@return the platform version the game is running as, or {@code null} when FML has not told yet} The
     * installed patched game directory is named after it.
     */
    private static String currentNeoForgeVersion() {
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

    /**
     * {@return the Minecraft version the game is running as, or {@code null} when FML has not told yet} Used to
     * pick the installed patched game of the running line out of a libraries directory that holds several.
     */
    private static String currentMcVersion() {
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
    private static boolean exposesGameContent(Path candidate) {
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
     * Marker file identifying a classpath entry that exposes Minecraft's own data files.
     */
    private static final String VANILLA_DATA_MARKER = "data/minecraft/tags/block/mineable/pickaxe.json";

    /** The classpath entries carrying Minecraft's data, found on the first call. */
    private static volatile java.util.List<Path> vanillaDataRoots;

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
    public static java.util.List<Path> vanillaDataRoots() {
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

    private static boolean exposesVanillaData(Path candidate) {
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
     * {@return the directory extracted nested jars are cached in}
     */
    public static Path getCacheDirectory() {
        return FMLPaths.GAMEDIR.get().resolve(".neofobric").resolve("processedMods");
    }

    /**
     * Replaces the nested jars inside a rewritten parent jar with the copies that were rewritten too.
     *
     * <p>Nested jars are extracted and patched as mods of their own, but the parent jar still carries the
     * original bytes of each one. fabric-loader reads mods from the parent (it unpacks {@code META-INF/jars}
     * entries itself), so anything a pass changed inside a nested jar - a rewritten mixin, a shaded class -
     * only takes effect if the same bytes are also inside the parent. A parent that needed no rewrite of its
     * own gets a rewritten copy here for exactly that reason.
     */
    private static void injectPatchedNestedJars(Map<Path, FabricModInfo> fabricJars,
            java.util.Map<Path, Path> realignedJars) {
        var injected = 0;
        for (var entry : fabricJars.entrySet()) {
            var parent = entry.getKey();
            var info = entry.getValue();
            if (info.nestedJarPaths().isEmpty()) {
                continue;
            }
            var replacements = nestedReplacements(info.modId(), info.nestedJarPaths());
            if (replacements.isEmpty()) {
                continue;
            }
            try {
                var target = realignedJars.get(parent);
                if (target == null) {
                    target = MixinJarPatcher.realignedPath(parent);
                    // Copy beside the destination and move into place, so a crash never leaves a
                    // half-written parent jar where the cache stamp expects a complete one.
                    var copy = target.resolveSibling(target.getFileName() + ".copying");
                    Files.copy(parent, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException
                            | java.nio.file.FileAlreadyExistsException e) {
                        try {
                            Files.move(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (java.nio.file.AccessDeniedException denied) {
                            // The previous realigned copy is still open (Windows refuses to replace
                            // it). The rewritten nested jars have to travel inside *some* copy, so the
                            // new one lands beside it - see MixinJarPatcher.moveAside. Continuing with
                            // the locked file would mean writing into a handle this process cannot get.
                            target = MixinJarPatcher.moveAside(copy, target);
                        }
                    } catch (java.nio.file.AccessDeniedException denied) {
                        target = MixinJarPatcher.moveAside(copy, target);
                    }
                }
                var repack = replaceNestedEntries(target, replacements);
                target = repack.parent();
                if (!target.equals(MixinJarPatcher.realignedPath(parent))) {
                    // The rewritten parent landed beside the canonical (locked) copy, so the
                    // canonical file still carries the original nested jars. The cache stamp for
                    // the parent must not be trusted: the next launch has to redo this injection
                    // into the file it can actually replace.
                    MixinJarPatcher.invalidatePatchCache(parent);
                }
                if (repack.replaced() > 0) {
                    realignedJars.put(parent, target);
                    injected += repack.replaced();
                    LOGGER.info("[NeoFobric] Carried {} rewritten nested jar(s) inside {}", repack.replaced(),
                            target.getFileName());
                }
            } catch (Exception e) {
                // Continuing here loaded the parent with its original nested jars - every rewrite made
                // for those mods silently missing, with the resulting failure far from this point.
                throw new RuntimeException(
                        "NeoFobric could not carry the rewritten nested jars of " + parent + " along", e);
            }
        }
        if (injected > 0) {
            LOGGER.info("[NeoFobric] {} rewritten nested jar(s) now travel inside their parent jars", injected);
        }
    }

    /** {@return the nested entry name -> the rewritten copy that should replace it} */
    private static java.util.Map<String, Path> nestedReplacements(String parentModId,
            java.util.List<String> nestedJarPaths) {
        var replacements = new java.util.HashMap<String, Path>();
        var cacheId = safeCacheId(parentModId);
        if (cacheId == null) {
            return replacements;
        }
        for (var nested : nestedJarPaths) {
            var fileName = safeNestedFileName(nested);
            if (fileName == null) {
                continue;
            }
            var patched = getCacheDirectory().resolve(cacheId)
                    .resolve(fileName + ".neofobric-realigned.jar");
            if (Files.isRegularFile(patched)) {
                replacements.put(nested, patched);
            }
        }
        return replacements;
    }

    /**
     * Repacks {@code parentRealigned} with the rewritten nested jars.
     *
     * <p>{@return the file the repacked parent actually landed on (it differs from the argument when the
     * canonical copy is open in another process and had to be moved aside) and how many nested entries
     * were replaced}
     */
    private static RepackResult replaceNestedEntries(Path parentRealigned,
            java.util.Map<String, Path> replacements) throws IOException {
        var temporary = parentRealigned.resolveSibling(parentRealigned.getFileName() + ".repacking");
        var replaced = 0;
        try (var zip = new java.util.zip.ZipFile(parentRealigned.toFile());
                var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(temporary))) {
            var it = zip.entries();
            while (it.hasMoreElements()) {
                var entry = it.nextElement();
                var patched = replacements.get(entry.getName());
                var outEntry = new java.util.zip.ZipEntry(entry.getName());
                if (entry.getMethod() == java.util.zip.ZipEntry.STORED && patched == null) {
                    outEntry.setMethod(java.util.zip.ZipEntry.STORED);
                    outEntry.setSize(entry.getSize());
                    outEntry.setCompressedSize(entry.getSize());
                    outEntry.setCrc(entry.getCrc());
                }
                out.putNextEntry(outEntry);
                if (patched != null) {
                    Files.copy(patched, out);
                    replaced++;
                } else if (!entry.isDirectory()) {
                    try (var in = zip.getInputStream(entry)) {
                        in.transferTo(out);
                    }
                }
                out.closeEntry();
            }
        }
        try {
            Files.move(temporary, parentRealigned, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException
                | java.nio.file.FileAlreadyExistsException e) {
            try {
                Files.move(temporary, parentRealigned, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AccessDeniedException denied) {
                // The realigned parent is open in another instance sharing this game directory
                // (Windows refuses to replace it). Land the repacked copy beside it - the caller
                // invalidates the patch cache so the next launch redoes this into the canonical file.
                parentRealigned = MixinJarPatcher.moveAside(temporary, parentRealigned);
            }
        } catch (java.nio.file.AccessDeniedException denied) {
            parentRealigned = MixinJarPatcher.moveAside(temporary, parentRealigned);
        }
        return new RepackResult(parentRealigned, replaced);
    }

    /** The file a repacked parent jar actually landed on, plus how many nested entries were replaced. */
    private record RepackResult(Path parent, int replaced) {
    }

    /**
     * {@return the jar on the system classpath that contains the given resource, or null if the
     * resource is absent or not served from a jar file}
     */
    private static Path locateSystemJarContaining(String resourcePath) {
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

    /**
     * A {@link JarModuleInfo} describing the composite module that contains all Fabric mods.
     * Scanned like an automatic module: every package with classes is part of the module and all
     * {@code META-INF/services} entries are collected as service providers.
     */
    private static final class FabricCompositeModuleInfo implements JarModuleInfo {
        /** Packages the platform owns; the composite module must not claim them (split package). */
        private final java.util.Set<String> platformPackages;
        /**
         * Classes that are not on the platform but sit in one of its packages. They are dropped:
         * JPMS cannot put a single class of the composite into the platform's package. This is
         * expected to stay empty - it only fills when a mod adds classes into platform packages.
         */
        private final java.util.Set<String> strandedClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();

        FabricCompositeModuleInfo(java.util.Set<String> platformPackages) {
            this.platformPackages = platformPackages;
        }

        @Override
        public String name() {
            return FABRIC_MODULE_NAME;
        }

        @Override
        public String version() {
            return null;
        }

        @Override
        public java.lang.module.ModuleDescriptor createDescriptor(JarContents contents) {
            var builder = java.lang.module.ModuleDescriptor.newAutomaticModule(name());
            // 复合模块必须登记每个 Fabric jar 的包。FML 的 ModuleClassLoader 按"包名 -> 模块"查表来
            // 定位类，包没登记就直接抛 ClassNotFoundException —— 这正是 Fabric 入口点全部加载失败的原因
            // （Minecraft 自己的包登记在别的模块里，所以只有 mod 的类受影响）。
            var packages = new java.util.HashSet<String>();
            var serviceFiles = new java.util.ArrayList<String>();
            contents.visitContent((path, resource) -> {
                collectPackage(packages, path);
                if (path.startsWith("META-INF/services/") && !path.endsWith("/")) {
                    serviceFiles.add(path);
                }
            });
            builder.packages(packages);
            // 不能调用 scanAutomaticModule：只要有一个 service 指向不存在的可选 provider
            // (Jackson core 的 ObjectCodec -> 未安装的 databind ObjectMapper)，它就会整份失败。
            // 那会把 IrisPlatformHelpers 这类合法 ServiceLoader 入口也一起丢掉，Iris 的
            // Mixin plugin 随即 NPE。这里逐条校验 provider 类是否真的在复合模块里，只丢坏条目。
            var seenProviders = new java.util.HashSet<String>();
            for (var serviceFile : serviceFiles) {
                var serviceName = serviceFile.substring("META-INF/services/".length());
                String text;
                try {
                    text = new String(contents.readFile(serviceFile), java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception e) {
                    LOGGER.debug("[NeoFobric] Could not read service file {}", serviceFile, e);
                    continue;
                }
                for (var raw : text.split("\\R")) {
                    var line = raw;
                    var comment = line.indexOf('#');
                    if (comment >= 0) {
                        line = line.substring(0, comment);
                    }
                    line = line.strip();
                    if (line.isEmpty()) {
                        continue;
                    }
                    if (!contents.containsFile(line.replace('.', '/') + ".class")) {
                        LOGGER.debug("[NeoFobric] Dropping stale service provider {} for {}", line, serviceName);
                        continue;
                    }
                    if (!seenProviders.add(serviceName + " " + line)) {
                        continue;
                    }
                    try {
                        builder.provides(serviceName, java.util.List.of(line));
                    } catch (RuntimeException e) {
                        LOGGER.debug("[NeoFobric] Dropping invalid service entry {} -> {}", serviceName, line, e);
                    }
                }
            }
            if (!strandedClasses.isEmpty()) {
                LOGGER.warn("[NeoFobric] Dropped {} class(es) that live in a platform-owned package and"
                                + " therefore cannot be loaded from the Fabric composite module: {}",
                        strandedClasses.size(), strandedClasses.stream().limit(10).toList());
            }
            return builder.build();
        }

        /**
         * 从一个资源路径推出它所属的包名，只认类文件。平台已经拥有的包会被跳过：复合模块声明它会直接
         * 让模块解析失败（ResolutionException: Modules neofobric.fabric.mods and neoforge export
         * package ...）。同名类的副本在进入这里之前就已被内容过滤器挡掉了，所以这里挡下的是平台没有
         * 的新类，记进 {@link #strandedClasses} 供启动日志报告。
         */
        private void collectPackage(java.util.Set<String> packages, String path) {
            var packageName = packageOfEntry(path);
            if (packageName == null) {
                return;
            }
            if (platformPackages.contains(packageName)) {
                strandedClasses.add(classNameOfEntry(path));
                return;
            }
            packages.add(packageName);
        }

        /** {@return the binary name of a class entry, with the multi-release prefix removed} */
        private static String classNameOfEntry(String path) {
            if (path.startsWith("META-INF/versions/")) {
                var versionEnd = path.indexOf('/', "META-INF/versions/".length());
                if (versionEnd >= 0) {
                    path = path.substring(versionEnd + 1);
                }
            }
            return path.substring(0, path.length() - ".class".length()).replace('/', '.');
        }
    }
}
