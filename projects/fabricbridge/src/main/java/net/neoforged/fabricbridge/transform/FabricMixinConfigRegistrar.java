package net.neoforged.fabricbridge.transform;

import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fabricbridge.config.BridgeOptions;
import java.io.IOException;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.mixin.FMLMixinService;
import net.neoforged.fabricbridge.FabricBridge;
import net.neoforged.fabricbridge.discovery.FabricJarRegistry;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Registers, relaxes and prepares the mixin configs declared by Fabric mods. */
final class FabricMixinConfigRegistrar {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricMixinConfigRegistrar.class);

    private FabricMixinConfigRegistrar() {}

    static void registerFabricMixinConfigs() {
        if (!FabricBridge.hasFabricMods()) {
            return;
        }
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_FABRIC_MIXINS)) {
            LOGGER.warn("[NeoFobric] Fabric mixin registration disabled (neofobric.noFabricMixins) - diagnostic only");
            return;
        }

        IMixinService mixinService = MixinService.getService();
        if (!(mixinService instanceof FMLMixinService fmlMixinService)) {
            LOGGER.warn("[NeoFobric] FML's mixin service is not active ({}), Fabric mods will not have their mixins applied", mixinService);
            return;
        }
        // Now that the service exists (it may not yet at link() time), put the Fabric-jar fallback in
        // front of its bytecode provider - before the first config is registered, because Mixin may
        // prepare them on the first class the platform transforms.
        FabricMixinBytecodeFallback.install();

        var loader = FMLLoader.getCurrentOrNull();
        if (loader == null) {
            return;
        }

        var client = FMLEnvironment.getDist() == Dist.CLIENT;
        var registered = 0;
        // A config path can be declared by more than one jar: Fabric API's own modules ship them, and
        // Sodium, Iris and friends bundle copies of the very same modules. Only the first copy may be
        // registered - the composite module takes the first jar's classes, so registering a second (often
        // older) copy of the config would leave Mixin owning a package with a list that does not match the
        // classes loaded from it. An accessor declared only in the first copy then cannot be applied, and
        // loading it dies with "Illegal classload request for accessor mixin ... The mixin is missing from
        // <config>.mixins.json which owns package ...". Twilight Forest goes through Fabric API's atlas
        // registry and hits exactly that when Sodium's bundled Fabric API differs from the standalone one.
        var registeredConfigPaths = new java.util.HashSet<String>();
        // Parent configs already fed to the mixin service this pass (a config path shared by many children
        // must only be fed once; the service tolerates repeats, but this keeps the log honest).
        var fedParentConfigs = new java.util.HashSet<String>();
        // Iterate the registry directly: all Fabric jars live in one composite game library,
        // so the loading mod list does not carry one entry per Fabric mod.
        for (var entry : FabricJarRegistry.getEntries().entrySet()) {
            var info = entry.getValue();

            // The classes of an older duplicate mod were already hidden in favour of the newer copy. Its
            // mixin config is not a class and would still be registered - and when it sorts first, Mixin
            // owns the package with the older list while the classes come from the newer jar (Sodium 0.9.2
            // config + 0.9.3 classes = "accessor mixin ... missing from sodium-common.mixins.json").
            if (net.neoforged.fabricbridge.discovery.BridgeFabricModLocator.isHiddenDuplicateJar(entry.getKey())) {
                LOGGER.info("[NeoFobric] Skipping the mixin configs of {} ({}) - a newer copy of the same mod owns its classes",
                        info.modId(), entry.getKey().getFileName());
                continue;
            }

            // fabric-loader does not load a mod whose environment is the other side, so its mixins never
            // apply there - and a client-only module's mixins are written against classes that side does
            // not have. Fabric's screen module is the visible case: registering its config on a dedicated
            // server makes Mixin reach for net.minecraft.client.gui.screens.Screen, which the dist cleaner
            // has already taken away, so every such config costs an ERROR and two WARNs and gains nothing.
            var environment = info.environment();
            if (environment != null && !environment.isBlank() && !"*".equals(environment)
                    && !(client ? "client" : "server").equals(environment)) {
                LOGGER.debug("[NeoFobric] Skipping the mixin configs of {} - its environment is \"{}\", not this {} side",
                        info.modId(), environment, client ? "client" : "server");
                continue;
            }

            for (var configPath : info.mixinConfigsFor(client)) {
                if (!registeredConfigPaths.add(configPath)) {
                    LOGGER.info("[NeoFobric] Ignoring the duplicate of mixin config {} from {} - another jar provides"
                            + " it, and that one's classes are the ones in the game layer", configPath, info.modId());
                    continue;
                }
                // The FML side owns this config: a NeoForge mod or one of its nested JarInJar mods declares
                // it (lambdynamiclights' bundled spruceui). Registering the Fabric copy as well would put
                // the same config name on Mixin's list twice, and FML's MixinFacade decorates every name
                // it scanned unguarded - the second decoration throws and kills the launch. The FML copy
                // runs; the Fabric classes of that library are not in the game layer anyway.
                if (net.neoforged.fabricbridge.discovery.BridgeFabricModLocator.fmlDeclaredMixinConfigs().contains(configPath)) {
                    LOGGER.info("[NeoFobric] Skipping mixin config {} from {} - the FML side declares the same"
                            + " path and owns it", configPath, info.modId());
                    continue;
                }
                // A/B diagnosis: -Dneofobric.skipMixinConfigs=<substring> skips matching configs.
                // -Dneofobric.onlyMixinConfigs=<substring> registers ONLY matching configs.
                var skip = BridgeOptions.system().string(BridgeOptions.Option.SKIP_MIXIN_CONFIGS);
                if (skip != null && !skip.isBlank() && configPath.contains(skip)) {
                    LOGGER.warn("[NeoFobric] Skipping mixin config {} (diagnostic filter)", configPath);
                    continue;
                }
                var only = BridgeOptions.system().string(BridgeOptions.Option.ONLY_MIXIN_CONFIGS);
                if (only != null && !only.isBlank() && !configPath.contains(only)) {
                    continue;
                }
                if (!BridgeOptions.system().enabled(BridgeOptions.Option.REGISTER_ALL_MIXIN_CONFIGS)
                        && !BridgeOptions.system().enabled(BridgeOptions.Option.NO_DEFAULT_MIXIN_SKIPS)
                        && FabricBootstrapProcessor.DEFAULT_SKIPPED_MIXIN_CONFIGS.stream().anyMatch(configPath::contains)) {
                    var forced = BridgeOptions.system().string(BridgeOptions.Option.FORCED_MIXIN_CONFIGS);
                    if (forced == null || forced.isBlank() || !configPath.contains(forced)) {
                        LOGGER.warn("[NeoFobric] Skipping mixin config {} - it stops world generation from completing", configPath);
                        continue;
                    }
                }
                byte[] configContent;
                var configJarPath = locateMixinConfigJar(configPath, entry.getKey());
                if (configJarPath == null) {
                    configContent = null;
                } else {
                    try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(configJarPath)) {
                        configContent = jar.readFile(configPath);
                        if (configContent != null && declaresNonDefaultMixinEnvironment(configContent)) {
                            LOGGER.info("[NeoFobric] Not registering mixin config {} from {} - it targets a mixin"
                                    + " environment other than DEFAULT, which FML's mixin service never runs",
                                    configPath, info.modId());
                            continue;
                        }
                        if (configContent != null) {
                            configContent = relaxMixinConfig(configContent, client, configPath);
                            configContent = MixinConflictFilter.filter(configContent, jar, info.modId(), client);
                            // A config may build on a "parent" config - a settings carrier no mod declares as
                            // one of its own; feed those into the service too (see feedParentMixinConfigs).
                            feedParentMixinConfigs(fmlMixinService, configContent, jar, fedParentConfigs, client);
                        }
                    } catch (Exception e) {
                        configContent = null;
                    }
                }
                if (configContent == null) {
                    LOGGER.warn("[NeoFobric] Fabric mod {} declares mixin config {}, which does not exist in its jar", info.modId(), configPath);
                    continue;
                }

                try {
                    fmlMixinService.addMixinConfigContent(configPath, configContent);
                    Mixins.addConfiguration(configPath);
                    registeredFabricConfigs.add(configPath);

                    // Tag the config the same way fabric-loader does, so FML's mixin behaviour
                    // versioning applies to it. Guarded: several Fabric mods can ship the same config
                    // path (a mod bundles a Fabric API module), and decorating an already decorated
                    // config throws - which used to abort the whole registration of that config.
                    for (var config : Mixins.getConfigs()) {
                        if (config.getName().equals(configPath)) {
                            try {
                                config.getConfig().decorate(FabricUtil.KEY_MOD_ID, info.modId());
                                config.getConfig().decorate(FabricUtil.KEY_COMPATIBILITY, FabricUtil.COMPATIBILITY_LATEST);
                            } catch (IllegalArgumentException alreadyDecorated) {
                                LOGGER.debug("[NeoFobric] Mixin config {} was already tagged by another Fabric mod", configPath);
                            }
                        }
                    }
                    registered++;
                } catch (Throwable t) {
                    LOGGER.error("[NeoFobric] Failed to register mixin config {} from Fabric mod {}", configPath, info.modId(), t);
                }
            }
        }

        if (registered > 0) {
            LOGGER.info("[NeoFobric] Registered {} Fabric mixin config(s)", registered);
        }
    }

    /**
     * Pins a Fabric mixin config to {@code DEFAULT}, the environment FML's mixin service runs in.
     *
     * <p>Mixin decides which environment a config belongs to when it reads the file: an
     * {@code "environment"} selector if present, and otherwise whatever {@code MixinEnvironment} happens to
     * be current at that moment. A config is only ever selected - and therefore only ever <em>prepared</em>,
     * the step that builds its target index - in the environment it belongs to. Our configs are registered
     * at {@code link()} time, so an unpinned one would belong to a phase the platform has already left,
     * {@code select()} would decline it, and nothing would prepare it until the phase came back around.
     */
    static byte[] pinMixinEnvironment(byte[] content) {
        try {
            var text = new String(content, java.nio.charset.StandardCharsets.UTF_8);
            var root = com.google.gson.JsonParser.parseString(text).getAsJsonObject();
            // The selector lives under "target" (@SerializedName("target") in MixinConfig); an
            // "environment" member means nothing to Mixin. A config that already names a target keeps
            // it (non-DEFAULT ones are skipped before this runs, dynamic selectors are left alone).
            if (root.has("target")) {
                return content;
            }
            root.addProperty("target", "@env(DEFAULT)");
            return root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not pin a mixin config to the DEFAULT environment", t);
            return content;
        }
    }

    /**
     * {@return the Fabric jar that actually carries {@code configPath}, or {@code null}} A mod's
     * {@code fabric.mod.json} may list mixin configs that live in one of its nested jars: Adventure
     * Platform declares the shared module's configs, but the files sit in the nested
     * {@code adventure-platform-mod-shared} jar. Reading the config from the declaring jar alone
     * loses them silently, and with them the shared mixins - including the one that makes
     * {@code Identifier} implement Adventure's {@code Key}, without which every {@code Key} cast
     * fails at runtime.
     */
    static java.nio.file.Path locateMixinConfigJar(String configPath, java.nio.file.Path declaredJar) {
        try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(declaredJar)) {
            if (jar.containsFile(configPath)) {
                return declaredJar;
            }
        } catch (Exception ignored) {
            // Fall through to the nested jars.
        }
        for (var candidate : FabricJarRegistry.getEntries().keySet()) {
            if (candidate.equals(declaredJar)) {
                continue;
            }
            try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(candidate)) {
                if (jar.containsFile(configPath)) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // A removed or unreadable jar is not this config's source.
            }
        }
        return null;
    }

    /**
     * Feeds the parent mixin configs a config builds on into FML's mixin service.
     *
     * <p>A "parent" config is a settings carrier that no mod declares as one of its own configs - in a pure
     * Fabric install the mixin service simply reads it out of the jar by name when a child names it. Here
     * the Fabric jars are not on the by-name-visible classpath while the configs are registered (the game
     * layer is built after this point), so the service only knows the configs it was fed; a child naming a
     * parent nobody fed then fails with
     *
     * <pre>Error initialising parent mixin config c2me.mixins.json of c2me-base.mixins.json: The specified
     * resource 'c2me.mixins.json' was invalid or could not be read</pre>
     *
     * which is how c2me's 22 module configs - all parented to {@code c2me.mixins.json} in its base jar -
     * lost every one of their mixins. The parent is only fed, never registered: pure Fabric does not
     * register it either, it just resolves it as a resource.
     */
    static void feedParentMixinConfigs(FMLMixinService service, byte[] configContent,
            net.neoforged.fml.jarcontents.JarContents jar, java.util.Set<String> fed, boolean client) {
        try {
            var parent = parentConfigOf(configContent);
            for (var depth = 0; parent != null && depth < 4 && fed.add(parent); depth++) {
                var parentContent = findConfigResource(jar, parent);
                if (parentContent == null) {
                    LOGGER.warn("[NeoFobric] Mixin config parent {} is referenced but exists in no Fabric jar", parent);
                    return;
                }
                // Relaxed and pinned like a registered config: the child inherits the parent's
                // "required" and "injectors.defaultRequire" - a parent carrying
                // {"required": true, "injectors": {"defaultRequire": 1}} (adventure-platform-mod-shared's
                // does) made every failed injection in the otherwise lenient child throw InjectionError,
                // an Error the platform turns into a fatal MixinTransformerError. Pinning is needed too:
                // Mixin reads the parent while the child is created at this same phase, so an unpinned
                // parent would land in the phase the platform has left.
                parentContent = relaxMixinConfig(parentContent, client, parent);
                service.addMixinConfigContent(parent, parentContent);
                parent = parentConfigOf(parentContent);
            }
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not feed a mixin config parent", t);
        }
    }

    static String parentConfigOf(byte[] configContent) {
        try {
            var text = new String(configContent, java.nio.charset.StandardCharsets.UTF_8);
            var parent = com.google.gson.JsonParser.parseString(text).getAsJsonObject().get("parent");
            return parent == null || parent.isJsonNull() ? null : parent.getAsString();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * {@return the named config resource} Looked up in the jar that declares the child first - c2me keeps
     * the parent in its base jar while the children live in their own module jars - and then across every
     * Fabric jar, because the two need not share a jar at all.
     */
    static byte[] findConfigResource(net.neoforged.fml.jarcontents.JarContents primary, String path) {
        try {
            var content = primary.readFile(path);
            if (content != null) {
                return content;
            }
        } catch (Throwable ignored) {
            // Fall through to the scan.
        }
        for (var other : FabricJarRegistry.getEntries().keySet()) {
            try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(other)) {
                var content = jar.readFile(path);
                if (content != null) {
                    return content;
                }
            } catch (Throwable ignored) {
                // The next jar may have it.
            }
        }
        return null;
    }

    static synchronized void forceMixinPreparationIfPending() {
        if (mixinPrepared || BridgeOptions.system().enabled(BridgeOptions.Option.NO_FORCED_MIXIN_PREPARATION)) {
            return;
        }
        // Mixin reaches for a target class's bytecode *while it prepares a config*, and that request runs
        // the whole transformation pipeline - this method included. Selecting from inside that would nest
        // a second select into the platform's own, which prepares the same configs twice and leaves every
        // mixin of theirs without a pending validation state (Mixin then fails them one by one, on every
        // application, for as many classes as it is asked about).
        // The explicit flag is needed as well as the stack walk: once a deep class-loading recursion pushes
        // the mixin frames past the JVM's 1024-frame stack trace limit, insideMixin() no longer sees them
        // and a nested select modified the config collection being iterated (ConcurrentModificationException).
        if (forcingPreparation || insideMixin()) {
            return;
        }
        forcingPreparation = true;
        try {
            var environmentClass = Reflect.loadInitialized("org.spongepowered.asm.mixin.MixinEnvironment");
            var phaseClass = Reflect.loadInitialized("org.spongepowered.asm.mixin.MixinEnvironment$Phase");
            var gotoPhase = environmentClass.getDeclaredMethod("gotoPhase", phaseClass);
            gotoPhase.setAccessible(true);
            gotoPhase.invoke(null, phaseClass.getField("DEFAULT").get(null));

            var environment = environmentClass.getMethod("getCurrentEnvironment").invoke(null);
            var processorClass = Reflect.loadInitialized("org.spongepowered.asm.mixin.transformer.MixinProcessor");

            var service = MixinService.getService();
            // The service exists now, and select() below is what prepares the Fabric configs. Let Fabric
            // enum extensions through before that: FML's validator would refuse a target still carrying
            // the platform's IExtensibleEnum marker, and the marker removal races with class loading.
            FabricBridge.allowFabricEnumExtensions();
            var transformer = service.getClass().getMethod("getMixinTransformer").invoke(service);
            Object processor = null;
            for (Class<?> type = transformer.getClass(); type != null && processor == null; type = type.getSuperclass()) {
                for (var field : type.getDeclaredFields()) {
                    if (processorClass.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);
                        processor = field.get(transformer);
                        break;
                    }
                }
            }
            if (processor == null) {
                throw new IllegalStateException("Mixin's transformer (" + transformer.getClass().getName()
                        + ") carries no MixinProcessor");
            }

            var select = processorClass.getDeclaredMethod("select", environmentClass);
            select.setAccessible(true);
            select.invoke(processor, environment);
            forcedPreparationFailures = 0;
            var pendingFabric = new java.util.ArrayList<String>();
            var pendingOther = 0;
            for (var config : Mixins.getConfigs()) {
                if (registeredFabricConfigs.contains(config.getName())) {
                    pendingFabric.add(config.getName());
                } else {
                    pendingOther++;
                }
            }
            // Only the Fabric configs this bridge registered are ours to wait for: a config of another
            // owner can stay in the pending set forever (its environment selector differs from DEFAULT),
            // and requiring an empty set kept the retry loop alive on every class transformation - each
            // one ran select again and logged the validator swap, hundreds of times per second.
            if (pendingFabric.isEmpty()) {
                mixinPrepared = true;
                if (pendingOther > 0) {
                    LOGGER.info("[NeoFobric] Made Mixin prepare the Fabric mixin configs before the game started"
                            + " ({} config(s) of other owners stay in their own environment)", pendingOther);
                } else {
                    LOGGER.info("[NeoFobric] Made Mixin prepare the Fabric mixin configs before the game started");
                }
            } else {
                var signature = String.join(",", pendingFabric);
                if (!signature.equals(lastPendingFabricSignature)) {
                    lastPendingFabricSignature = signature;
                    LOGGER.info("[NeoFobric] Mixin kept {} Fabric mixin config(s) pending after select: {}",
                            pendingFabric.size(), signature);
                }
                LOGGER.debug("[NeoFobric] Mixin kept {} Fabric mixin config(s) pending, will retry", pendingFabric.size());
            }
        } catch (Throwable t) {
            // Expected on the very first attempts, before the platform's mixin facade has run. A run of
            // failures that does not stop, however, means every Fabric mixin config stays unprepared -
            // and an unprepared config does not apply, silently. That must not stay hidden in DEBUG.
            var failures = ++forcedPreparationFailures;
            if (failures == 64) {
                LOGGER.error("[NeoFobric] Mixin refused to prepare the Fabric configs {} times in a row - "
                        + "Fabric mixins stay unapplied unless this recovers. Report this with the log.", failures, t);
            } else {
                if (failures == 1) {
                    // TEMPORARY DIAGNOSTIC: the first refusal is worth one line at INFO - a run that keeps
                    // failing leaves every Fabric mixin unapplied, and the cause (not the retry) is the point.
                    LOGGER.info("[NeoFobric] First Mixin preparation attempt was refused", t);
                }
                LOGGER.debug("[NeoFobric] Mixin is not ready to prepare the Fabric configs yet, will retry", t);
            }
        } finally {
            forcingPreparation = false;
        }
    }

    /**
     * Prepares the Fabric mixin configs before the Fabric entrypoints run. A Fabric mod can start its own
     * worker threads from its entrypoint (c2me does); if those workers load a class while Mixin is still
     * selecting/adding configs, the config list is modified under the transformer and the worker dies with
     * a ConcurrentModificationException. The entrypoints are the last point that is still guaranteed to be
     * on the main thread before such workers exist.
     */
    static void prepareBeforeEntrypoints() {
        forceMixinPreparationIfPending();
    }

    static boolean insideMixin() {
        for (var frame : new Throwable().getStackTrace()) {
            if (frame.getClassName().startsWith("org.spongepowered.asm.mixin.")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rewrites a Fabric mixin config: folds the dist sections into {@code "mixins"}, and makes the config
     * lenient - {@code "required": false} on the config and {@code "defaultRequire": 0} in every
     * {@code injectors} block.
     *
     * <p>The folding exists because FML's mixin service runs the configs in
     * {@code MixinEnvironment.DEFAULT}: the {@code "client"} and {@code "server"} arrays of a Fabric mixin
     * config are then never applied, on either dist. That silently disabled whole features - fabric-api's
     * gametest module starts its test server from a {@code server} block mixin, so the server looked like a
     * plain server and no test ever ran, and its client-block mixins were attempted on a server instead.
     * The section matching the running dist is therefore moved into {@code "mixins"} and the other one is
     * dropped.
     *
     * <p>NeoForge reshapes some Minecraft internals (event hooks replacing vanilla call sites,
     * refactored renderer interfaces, ...), so not every Fabric mixin finds its injection target
     * in this environment. Strict configs would turn any such mismatch into a hard game crash;
     * lenient ones log a warning and skip just that injection, letting the game run while the
     * affected loader-side integrations are implemented.
     */
    static byte[] relaxMixinConfig(byte[] content, boolean client, String configName) {
        var folded = foldDistSections(content, client, configName);
        if (folded != null) {
            content = folded;
        }

        content = pinMixinEnvironment(content);

        var text = new String(content, java.nio.charset.StandardCharsets.UTF_8);

        var relaxed = text
                // Config and per-injector "required" flags.
                .replaceAll("(\"required\"\\s*:\\s*)true", "$1false")
                // Existing defaultRequire values become 0.
                .replaceAll("(\"defaultRequire\"\\s*:\\s*)-?\\d+", "$10")
                // Injectors blocks without a defaultRequire get one inserted.
                .replaceAll("(\"injectors\"\\s*:\\s*\\{)(?![^{}]*\"defaultRequire\")", "$1\"defaultRequire\":0,");

        if (relaxed.equals(text)) {
            return content;
        }

        // Validate that the rewritten text is still valid JSON; fall back to the original otherwise.
        try (var reader = new net.fabricmc.loader.impl.lib.gson.JsonReader(
                new java.io.InputStreamReader(new java.io.ByteArrayInputStream(relaxed.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8))) {
            reader.setLenient(true);
            skipFully(reader);
        } catch (IOException e) {
            LOGGER.warn("[NeoFobric] Failed to relax a mixin config, registering it as-is", e);
            return content;
        }
        return relaxed.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Moves the {@code "client"} or {@code "server"} array of a mixin config into {@code "mixins"} -
     * whichever matches the running dist - and removes the other one.
     *
     * @return the rewritten config, or {@code null} when there is nothing to fold
     */
    static byte[] foldDistSections(byte[] content, boolean client, String configName) {
        com.google.gson.JsonObject root;
        try {
            root = com.google.gson.JsonParser.parseString(new String(content, java.nio.charset.StandardCharsets.UTF_8))
                    .getAsJsonObject();
        } catch (Throwable t) {
            // Not JSON, or not an object: leave it to the lenient rewrite below.
            return null;
        }

        var wantedKey = client ? "client" : "server";
        var unwantedKey = client ? "server" : "client";
        if (!root.has(wantedKey) && !root.has(unwantedKey)) {
            return null;
        }

        var mixins = root.getAsJsonArray("mixins");
        if (mixins == null) {
            mixins = new com.google.gson.JsonArray();
            root.add("mixins", mixins);
        }
        var wanted = root.getAsJsonArray(wantedKey);
        var moved = 0;
        if (wanted != null) {
            for (var entry : wanted) {
                var name = entry.getAsString();
                var present = false;
                for (var existing : mixins) {
                    if (existing.isJsonPrimitive() && name.equals(existing.getAsString())) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    mixins.add(name);
                    moved++;
                }
            }
        }
        root.remove(wantedKey);
        root.remove(unwantedKey);

        LOGGER.info("[NeoFobric] Folded the {} section of {} into \"mixins\" ({} entries); FML's mixin service"
                + " runs configs in the DEFAULT environment, where dist sections never apply", wantedKey, configName, moved);
        return new com.google.gson.Gson().toJson(root).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    static void skipFully(net.fabricmc.loader.impl.lib.gson.JsonReader reader) throws IOException {
        while (true) {
            if (reader.peek() == net.fabricmc.loader.impl.lib.gson.JsonToken.END_DOCUMENT) {
                return;
            }
            reader.skipValue();
        }
    }

    static volatile boolean mixinPrepared;

    static int forcedPreparationFailures;

    static boolean forcingPreparation;

    static final java.util.Set<String> registeredFabricConfigs = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static volatile String lastPendingFabricSignature = "";

    /**
     * {@return whether the mixin config names a mixin environment other than DEFAULT}
     *
     * <p>A Fabric mixin config may carry {@code "target": "@env(INIT)"} - OneConfig's
     * {@code mixins.oneconfigv1.init.json} does, purely to bootstrap MixinSquared before the game
     * starts. FML's mixin service only ever runs the DEFAULT environment, so such a config's
     * {@code select()} returns false forever: it stays in {@code Mixins.getConfigs()} and the forced
     * preparation waits for it on every class transformation. It never applied in DEFAULT either, so
     * leaving it unregistered changes no mixin and lets preparation complete.
     */
    static boolean declaresNonDefaultMixinEnvironment(byte[] content) {
        try {
            var root = com.google.gson.JsonParser.parseString(
                    new String(content, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var target = root.get("target");
            if (target == null || !target.isJsonPrimitive()) {
                return false;
            }
            var text = target.getAsString().trim();
            var matcher = java.util.regex.Pattern.compile("@env(?:ironment)?\\(([A-Z_]+)\\)").matcher(text);
            if (matcher.find()) {
                return !"DEFAULT".equals(matcher.group(1));
            }
            // A bare phase name (INIT, CLIENT, SERVER, MOD, ...) selects that phase too.
            return switch (text) {
                case "INIT", "PREINIT", "AGENT", "CLIENT", "SERVER", "MOD" -> true;
                default -> false;
            };
        } catch (Throwable t) {
            return false;
        }
    }

}