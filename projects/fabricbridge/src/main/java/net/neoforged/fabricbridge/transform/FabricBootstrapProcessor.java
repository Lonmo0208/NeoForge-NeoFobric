/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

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

/**
 * The FML {@link ClassProcessor} through which the bridge integrates itself:
 *
 * <ul>
 * <li>{@link #link} registers the mixin configs of all discovered Fabric mods into FML's mixin
 * pipeline, before any game class is transformed. This is what makes Fabric mods' mixins apply
 * to Minecraft classes.</li>
 * <li>{@link #processClass} applies the small runtime patches to Minecraft classes that
 * fabric-loader would normally apply itself through its {@code GamePatch}es: handing the game
 * instance over ({@code Minecraft.<init>} / the server main class) and appending the
 * {@code fabric} brand ({@code getServerModName}/{@code getClientModName}).</li>
 * </ul>
 */
public final class FabricBootstrapProcessor implements ClassProcessor {
    static {
        // A Fabric mixin may declare instance <em>field initialisers</em>; sponge-mixin then has to
        // guess where to place them inside the target's constructor. Its default heuristic
        // (Initialiser.InjectionMode.DEFAULT) picks the last INVOKESPECIAL <init> of the target class
        // or its superclass. NeoForge's patched constructors can contain a nested "new Target(...)"
        // inside a loop, so the initialiser ends up <em>inside the loop body</em> and never runs when
        // that loop is skipped - leaving the field null (real crash: fabric-resource-loader-v1's
        // PackMixin.parentsPredicate, null NPE in Pack.fabric$parentsEnabled).
        //
        // Initialiser.InjectionMode.SAFE skips the heuristic entirely and always inserts the
        // initialisers directly after the super() call. The option is read lazily
        // (MixinEnvironment$Option.getEnumValue -> System.getProperty) on every initialiser
        // application, i.e. long after this class is initialised and before any game class is
        // transformed, and the value is compared with toUpperCase(Locale.ROOT), so the literal
        // below is exactly right. On by default; "neofobric.initialiserInjectionSafe=false" restores
        // sponge-mixin's DEFAULT heuristic for A/B diagnosis only - it brings the Pack.parentsPredicate
        // NPE back, so never ship with it disabled.
        if (BridgeOptions.system().enabled(BridgeOptions.Option.INITIALISER_INJECTION_SAFE)) {
            System.setProperty("mixin.initialiserInjectionMode", "SAFE");
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(FabricBootstrapProcessor.class);

    private static final String HOOKS_CLASS = "net/neoforged/fabricbridge/FabricBridgeHooks";

    private static final String MINECRAFT_CLASS = "net/minecraft/client/Minecraft";
    private static final String BOOTSTRAP_CLASS = "net/minecraft/server/Bootstrap";
    private static final String MINECRAFT_SERVER_CLASS = "net/minecraft/server/MinecraftServer";
    private static final String BUILT_IN_REGISTRIES_CLASS = "net/minecraft/core/registries/BuiltInRegistries";
    /**
     * Where the built-in registry bootstrap body lives since 26.4: {@code BuiltInRegistries.bootStrap}
     * only forwards to {@code BuiltinRegistryBuilder.bootStrap}, which owns the {@code freeze()} call the
     * registry-window guard wraps.
     */
    private static final String BUILTIN_REGISTRY_BUILDER_CLASS = "net/minecraft/core/registries/BuiltinRegistryBuilder";
    private static final String CLIENT_BRAND_RETRIEVER_CLASS = "net/minecraft/client/ClientBrandRetriever";
    private static final String SERVER_MAIN_CLASS = "net/minecraft/server/Main";
    private static final String DEDICATED_SERVER_CLASS = "net/minecraft/server/dedicated/DedicatedServer";
    private static final String NETWORK_REGISTRY_CLASS = "net/neoforged/neoforge/network/registration/NetworkRegistry";
    /**
     * The first game class either dist loads, and therefore where {@link #forceMixinPreparationIfPending}
     * gets its first chance to run.
     */
    private static final String SHARED_CONSTANTS_CLASS = "net/minecraft/SharedConstants";

    /** {@code NetworkRegistry#getCodec(Identifier, ConnectionProtocol, PacketFlow)}. */
    private static final String GET_CODEC_DESC =
            "(Lnet/minecraft/resources/Identifier;Lnet/minecraft/network/ConnectionProtocol;"
                    + "Lnet/minecraft/network/protocol/PacketFlow;)Lnet/minecraft/network/codec/StreamCodec;";

    private static boolean mixinRegistrationDone;
    /** Set once Mixin has really prepared the Fabric configs; see {@link #forceMixinPreparationIfPending}. */
    private static volatile boolean mixinPrepared;
    /** Consecutive failed forced-preparation attempts, for escalation out of the DEBUG retry noise. */
    private static int forcedPreparationFailures;

    @Override
    public ProcessorName name() {
        return new ProcessorName("neofobric", "fabric_bootstrap");
    }

    @Override
    public OrderingHint orderingHint() {
        return OrderingHint.EARLY;
    }

    @Override
    public void link(LinkContext context) {
        // FML's own mixin facade may prepare the Fabric configs before the first class is transformed;
        // install the permissive enum-extension validator while the service is being linked, then again
        // in forceMixinPreparationIfPending for the paths where the service was not ready yet.
        try {
            net.neoforged.fabricbridge.FabricBridge.allowFabricEnumExtensions();
        } catch (Throwable ignored) {
            // The service is not up yet; the forced preparation path retries it.
        }
        // Mixin may prepare the registered configs the first time the platform asks it about any class,
        // which happens while the module layer is still being assembled - at that moment FML's bytecode
        // provider cannot answer for the bridge's composite game library, and Mixin drops every Fabric
        // mixin class it asks about. Install the fallback before any config exists.
        FabricMixinBytecodeFallback.install();
        // Register the bridged fabric launcher as early as possible: Minecraft's own early
        // hooks (registry-sync's server Main mixin) query fabric-loader's launcher long before
        // the full loader boot runs in CommonModLoader.
        net.neoforged.fabricbridge.FabricBridge.ensureLauncherRegistered();
        // Same reason for the earliest possible moment: modernfix's mixin plugin reads its options file
        // when its config is first selected, and the option this writes must be in place by then.
        net.neoforged.fabricbridge.compbridlnk.ModernfixMixinGuard.ensure();
        // Provide the bytecode source for conflict pre-filtering before any registration.
        net.neoforged.fabricbridge.transform.MixinConflictFilter.install(context);
        if (mixinRegistrationDone) {
            return;
        }
        mixinRegistrationDone = true;
        registerFabricMixinConfigs();
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!FabricBridge.hasFabricMods()) {
            return false;
        }
        return switch (context.type().getInternalName()) {
            case MINECRAFT_CLASS, MINECRAFT_SERVER_CLASS, BUILT_IN_REGISTRIES_CLASS, BUILTIN_REGISTRY_BUILDER_CLASS, BOOTSTRAP_CLASS,
                    CLIENT_BRAND_RETRIEVER_CLASS, SERVER_MAIN_CLASS, DEDICATED_SERVER_CLASS, NETWORK_REGISTRY_CLASS,
                    SHARED_CONSTANTS_CLASS -> true;
            default -> false;
        };
    }

    /*
     * MixinExtras is deliberately NOT initialised here any more.
     *
     * NeoForge embeds mixinextras-neoforge through jarJar and lets Mixin load it, so
     * com.llamalad7.mixinextras.MixinExtrasBootstrap is already defined by the time the bridge runs.
     * Every attempt to load it again - MixinService's class provider (defineClass) or Class.forName
     * (ModuleClassLoader.readerToClass) - aborts with
     * "LinkageError: attempted duplicate class definition for MixinExtrasBootstrap", and that failure
     * then disables every @WrapOperation/@WrapMethod in the process. The call was making things
     * worse, not better: it never once succeeded in the whole debugging session.
     */

    private static volatile boolean layerProbed;

    /** TEMPORARY DIAGNOSTIC: logs which loaders/modules can see a Fabric mixin class right now. */
    private static void probeLayerVisibility() {
        var probeClass = "net.fabricmc.fabric.mixin.advancement.AdvancementBuilderMixin";
        var loaders = new java.util.LinkedHashMap<String, ClassLoader>();
        loaders.put("system", ClassLoader.getSystemClassLoader());
        loaders.put("context", Thread.currentThread().getContextClassLoader());
        loaders.put("bridge", FabricBootstrapProcessor.class.getClassLoader());
        try {
            loaders.put("fabricTarget", net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader());
        } catch (Throwable t) {
            LOGGER.info("[NeoFobric/Probe] no Fabric target loader: {}", t.toString());
        }
        for (var entry : loaders.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            try {
                Reflect.load(probeClass, entry.getValue());
                LOGGER.info("[NeoFobric/Probe] {} sees {}", entry.getKey(), probeClass);
            } catch (Throwable t) {
                LOGGER.info("[NeoFobric/Probe] {} does NOT see {}: {}", entry.getKey(), probeClass, t);
            }
        }
        var layer = ModuleLayer.boot();
        var names = new java.util.ArrayList<String>();
        for (var module : layer.modules()) {
            if (module.getName().contains("fabric") || module.getName().contains("neoforge")) {
                names.add(module.getName() + "(pkg=" + module.getPackages().size() + ")");
            }
        }
        LOGGER.info("[NeoFobric/Probe] boot layer modules: {}", names);
        var found = layer.findModule("neofobric.fabric.mods");
        LOGGER.info("[NeoFobric/Probe] neofobric.fabric.mods in boot layer: {}", found.isPresent());
        found.ifPresent(module -> LOGGER.info("[NeoFobric/Probe] composite lists advancement package: {}",
                module.getPackages().contains("net.fabricmc.fabric.mixin.advancement")));
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_CLASS_PATCH)) {
            return ComputeFlags.NO_REWRITE;
        }
        // TEMPORARY DIAGNOSTIC (remove after use): -Dneofobric.layerProbe=true reports where a Fabric
        // mixin class is visible from at the first game class, to attribute "specified mixin not found".
        if (BridgeOptions.system().enabled(BridgeOptions.Option.LAYER_PROBE) && !layerProbed) {
            layerProbed = true;
            probeLayerVisibility();
        }
        // The pipeline hands us game classes from here on, which is exactly when Mixin can be asked to
        // prepare the Fabric configs - and the last moment before the game's own class loading starts.
        forceMixinPreparationIfPending();
        var node = context.node();
        var changed = switch (node.name) {
            case MINECRAFT_CLASS -> injectClientGameInstanceHandoff(node) | injectClientTickHook(node);
            case MINECRAFT_SERVER_CLASS -> wrapBranding(node, "getServerModName");
            case BUILTIN_REGISTRY_BUILDER_CLASS -> injectBootstrapFreeze(node);
            case BUILT_IN_REGISTRIES_CLASS -> injectWindowCloseAtTail(node, "BuiltInRegistries.bootStrap");
            case BOOTSTRAP_CLASS -> injectFreezeAtBootstrapTail(node);
            case CLIENT_BRAND_RETRIEVER_CLASS -> wrapBranding(node, "getClientModName");
            case SERVER_MAIN_CLASS -> injectServerGameInstanceHandoff(node);
            case NETWORK_REGISTRY_CLASS -> injectFabricCodecFallback(node);
            default -> false;
        };

        if (changed) {
            context.audit("neofobric.fabric_bootstrap", "injected fabric bridge hooks");
        }
        // Every injection in this processor is straight-line and keeps the stack shape of the code it
        // replaces, so the existing stack map frames stay valid and none are recomputed here.
        return changed ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
    }

    /**
     * Makes NeoForge ask Fabric first when it looks up a payload codec.
     *
     * <p>Both sides claim {@code minecraft:register} but with different payload classes: Fabric sends
     * its own {@code RegistrationPayload}, while NeoForge's encoder resolves the id to its
     * {@code MinecraftRegisterPayload} and casts - the connection then dies with
     * {@code ClassCastException: RegistrationPayload cannot be cast to MinecraftRegisterPayload} in the
     * configuration phase, which is what stops a client entering any world, singleplayer included.
     *
     * <p>Injecting here rather than replacing NeoForge's registration keeps NeoForge in charge of
     * everything Fabric does not know about: the call returns {@code null} unless Fabric registered a
     * codec for that exact id in that protocol and direction, so ids only NeoForge handles (including
     * every NeoForge mod payload) keep NeoForge's codec.
     */
    /**
     * Redirects NeoForge's payload-codec lookup through the bridge.
     *
     * <p>Both sides claim {@code minecraft:register} but with different payload classes: Fabric sends its
     * own {@code RegistrationPayload}, while NeoForge's encoder resolves the id to its
     * {@code MinecraftRegisterPayload} and casts - the connection then dies with
     * {@code ClassCastException} in the configuration phase, so no world can be entered, singleplayer
     * included.
     *
     * <p>The whole method is replaced by one call, deliberately without any branch. Injecting a branch
     * here aborts class loading with
     * {@code VerifyError: Expecting a stackmap frame at branch target} - FML writes the transformed class
     * without recomputing stack map frames, so any new jump target needs a frame that does not exist.
     * The hook consults Fabric first and falls back to NeoForge's own lookup by calling this method
     * again, guarded by a re-entrancy flag so the second entry runs the original NeoForge logic.
     */
    private static boolean injectFabricCodecFallback(ClassNode node) {
        // Disabled by default. Redirecting getCodec made NeoForge encode its own
        // MinecraftUnregisterPayload through a different codec, and the connection aborted with
        // "MinecraftUnregisterPayload cannot be cast to DiscardedPayload". It is also no longer needed:
        // Fabric stops sending its own register/unregister packets entirely (see
        // NeoFobricClassTweakerProcessor#suppressFabricChannelPackets), so the payload-id conflict this
        // was meant to resolve cannot arise. Kept behind a flag for a Fabric mod payload that needs it.
        if (!BridgeOptions.system().enabled(BridgeOptions.Option.CODEC_REDIRECT)) {
            return false;
        }
        for (var method : node.methods) {
            if (!"getCodec".equals(method.name) || !GET_CODEC_DESC.equals(method.desc)) {
                continue;
            }
            var body = new InsnList();
            body.add(new VarInsnNode(Opcodes.ALOAD, 0));
            body.add(new VarInsnNode(Opcodes.ALOAD, 1));
            body.add(new VarInsnNode(Opcodes.ALOAD, 2));
            // The hook is declared with Object parameters and an Object return so the bridge needs no
            // compile-time dependency on either loader; the stack types still line up because every
            // argument is a reference.
            body.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "net/neoforged/fabricbridge/FabricBridgeHooks",
                    "fabricPayloadCodec",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    false));
            body.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/network/codec/StreamCodec"));
            body.add(new InsnNode(Opcodes.ARETURN));

            method.instructions.clear();
            method.tryCatchBlocks = new java.util.ArrayList<>();
            method.localVariables = null;
            method.instructions.add(body);
            method.maxStack = 3;
            method.maxLocals = 3;
            LOGGER.info("[NeoFobric] Redirected NetworkRegistry#getCodec through the Fabric payload lookup");
            return true;
        }
        return false;
    }

    /**
     * Appends the registry-window close to the end of {@code Bootstrap.bootStrap}, i.e. behind the
     * datapack registry pass ({@code validate}) that some Fabric mods' blocks are still registered from.
     *
     * <p>Closing it at the front of {@code BuiltInRegistries.bootStrap}'s freeze was one step too early for
     * Create's Fabric build: its {@code HoneycombItem} mixin loads {@code AllBlocks} while
     * {@code Bootstrap.validate} builds the datapack registries, and that registration then dies with
     * {@code Registry is already frozen}. The close point only ever mattered for how long the window stays
     * open, and every write it must let through happens before this method returns.
     */
    private static boolean injectFreezeAtBootstrapTail(ClassNode node) {
        return injectWindowCloseAtTail(node, "Bootstrap.bootStrap");
    }

    /**
     * Appends the registry-window close to the end of {@code BuiltInRegistries.bootStrap}.
     *
     * <p>Since 26.4 the vanilla bootstrap chain is {@code Bootstrap.bootStrap} ->
     * {@code BuiltInRegistries.bootStrap} -> {@code BuiltinRegistryBuilder.bootStrap}, and Fabric's
     * registry sync runs its deferred second bootstrap against the middle link: its client mixin calls
     * {@code BuiltInRegistries.bootStrap()} straight from the Minecraft constructor, without going
     * through {@code Bootstrap.bootStrap} again. The close therefore has to hang off that link as well,
     * or the window armed by the hand-off would stay open until the tick safety net found it. The hook
     * is a no-op whenever no window is pending, so the first bootstrap (which runs through this method
     * too) is unaffected.
     */
    private static boolean injectWindowCloseAtTail(ClassNode node, String where) {
        for (var method : node.methods) {
            if (!"bootStrap".equals(method.name) || !"()V".equals(method.desc)) {
                continue;
            }
            var changed = false;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == Opcodes.RETURN) {
                    method.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            "net/neoforged/fabricbridge/FabricBridgeHooks",
                            "freezeRegistriesAfterBootstrap",
                            "()V",
                            false));
                    changed = true;
                }
            }
            if (changed) {
                LOGGER.info("[NeoFobric] Armed the registry-window close at the tail of {}", where);
                return true;
            }
        }
        return false;
    }

    /**
     * Injects the deferred registry freeze into the built-in registry bootstrap, directly in front of its
     * own {@code freeze()} call - {@code BuiltinRegistryBuilder#bootStrap} since 26.4, where vanilla
     * moved the body out of {@code BuiltInRegistries} (the call is an instance one now).
     *
     * <p>The registry window the bridge keeps open for the Fabric entrypoints (see
     * {@code FabricBridgeHooks#deferFabricWindow}) used to close right behind the entrypoints, inside
     * the Minecraft-constructor hand-off. That is too early: Fabric API's registry sync re-runs the
     * bootstrap from its own mixin on that same constructor, and mods register late content inside that
     * second bootstrap - ViaFabricPlus hangs its particle-type registration behind the
     * {@code createContents()} call. Freezing behind the entrypoints handed those registrations
     * "Registry is already frozen". The hand-off now only arms the freeze, and the window is closed
     * behind the second bootstrap instead (see {@link #injectWindowCloseAtTail}).
     *
     * <p>With Fabric's registry sync in the mod set this guard is dormant: the sync redirects the
     * {@code BuiltinRegistryBuilder.bootStrap()} call away and calls {@code createContents()} and
     * {@code freeze()} itself, and that {@code freeze()} is the patched one, which leaves registries
     * that are closed already alone. The guard matters for a Fabric mod set without the registry sync:
     * there the vanilla bootstrap runs as written, and its first freeze would close the registries long
     * before the Fabric entrypoints. On the datagen and dedicated-server paths nothing is armed (the
     * window was never taken over), so NeoForge's own freeze closes the registries as always.
     */
    private static boolean injectBootstrapFreeze(ClassNode node) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_FREEZE_HOOK)) {
            return false;
        }
        for (var method : node.methods) {
            if (!"bootStrap".equals(method.name) || !"()V".equals(method.desc)) {
                continue;
            }
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call
                        && "freeze".equals(call.name)
                        && "()V".equals(call.desc)
                        && node.name.equals(call.owner)) {
                    // Hand the call over to a hook that runs it unless a Fabric client window is going to
                    // close the registries later (the Minecraft constructor runs the entrypoints, the
                    // window closes at the tail of the second bootstrap). The vanilla call still closed
                    // them during the FIRST bootstrap - long before that window - and then BetterX/wover's
                    // freeze-time definition loaders built attribute suppliers against NeoForge's
                    // not-yet-rebased attributes ("Trying to access unbound value: neoforge:swim_speed"),
                    // while Create's Fabric build registered blocks into the frozen registry. When no
                    // window is taken over (datagen, dedicated server) the original call runs exactly as
                    // before.
                    //
                    // The call is replaced rather than wrapped in a branch: since 26.4 it is an instance
                    // call, and its receiver sits on the stack where a branch around it would meet the
                    // skipped path with one slot more - ASM's frame computation dies on that merge
                    // (ArrayIndexOutOfBoundsException out of Frame.merge, and with it the bootstrap). The
                    // hook has the same stack effect as the call it replaces and adds no branch at all.
                    var hook = new MethodInsnNode(Opcodes.INVOKESTATIC,
                            "net/neoforged/fabricbridge/FabricBridgeHooks",
                            "freezeBuiltInRegistriesUnlessDeferred",
                            "(Ljava/lang/Object;)V",
                            false);
                    if (call.getOpcode() == Opcodes.INVOKESTATIC) {
                        // Before 26.4 the freeze was static: the hook gets the owner class instead of a receiver.
                        method.instructions.insertBefore(call, new LdcInsnNode(org.objectweb.asm.Type.getObjectType(node.name)));
                    }
                    method.instructions.set(call, hook);
                    LOGGER.info("[NeoFobric] {}#bootStrap's freeze now yields to the Fabric registry window", node.name);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Registers every Fabric mod's mixin config with FML's mixin service, mirroring what
     * {@code FabricMixinBootstrap} does in a pure Fabric environment. Runs once during class
     * processor linking, i.e. before the first game class is transformed.
     */
    /**
     * Mixin configs that must not be registered, because applying them stops the integrated server
     * from finishing world generation.
     *
     * <p>{@code fabric-networking-api-v1} is the culprit: with it registered the world load stalls
     * right after {@code 准备生成区域中：16%} and the server shuts down without any exception, while
     * skipping it lets the same save load in ~2s. Bisection showed it is not one mixin but the
     * combination - keeping only the accessors loads fine, and dropping any of the trailing eleven
     * plain mixins breaks it again, which points at a cumulative interaction rather than a single
     * bad injection. Override with {@code -Dneofobric.forcedMixinConfigs=<substring>} when working on
     * a real fix, or {@code -Dneofobric.registerAllMixinConfigs=true} to register everything.
     */
    /**
     * Mixin configs that must not be registered at all.
     *
     * <p>Currently empty: the one entry this used to hold ({@code fabric-networking-api-v1}) is now
     * handled far more precisely by dropping only the four payload mixins that clash with NeoForge,
     * which keeps the rest of Fabric's networking working. See
     * {@code MixinConflictFilter.DEFAULT_SKIPPED_MIXIN_CLASSES}. Override with
     * {@code -Dneofobric.registerAllMixinConfigs=true} to register everything.
     */
    private static final List<String> DEFAULT_SKIPPED_MIXIN_CONFIGS = List.of(
            // fabric-registry-sync-v0 used to be skipped here: it defers the vanilla registry freeze to
            // after mod initialization (BootstrapMixin redirects bootStrap() to createContents, then
            // MainMixin/MinecraftMixin run bootStrap() again), and NeoForge's single freeze made that
            // second pass die on an already closed registry. Both halves are fixed now - the root registry
            // stays open, and BuiltInRegistries.freeze() skips registries that are closed already - and it
            // has to be registered: its ListenableRegistry/RegistryAttribute layer is what
            // RegistryEntryAddedCallback, FabricRegistryBuilder, the menu API and the recipe API stand on.
            // Without it they throw "Unsupported registry" / "registry not marked as modded".
            // fabric-model-loading-api-v1 also used to be skipped whole: its
            // BlockStateModelUnbakedMixin replaces the codecs of BlockStateModel.Unbaked.<clinit> and
            // bypasses NeoForge's custom-model dispatch, so every blockstate model failed to decode.
            // That one mixin is now dropped by name (see MixinConflictFilter
            // DEFAULT_SKIPPED_MIXIN_CLASSES) and the config is registered again: its plugin machinery
            // is what puts Fabric mods' extra models into the bakery - without it Create's
            // dynamically rendered parts (partial models, create:block/flywheel/block) silently fall
            // back to the missing model and draw black-and-magenta.
            // Fabric's creative tab module ships its own page switcher for the creative inventory: the
            // client mixin adds previous/next arrows and filters tab visibility by its own page model,
            // right next to the page arrows and filtering the host loader already does - the screen ends up
            // with two switchers that disagree about which tabs are on the current page. NeoForge's paging
            // is the one that stays (it is where every tab lives in this setup), and the Fabric API methods
            // of that interface are routed onto it by MixinJarPatcher#bridgeCreativeTabApi. Only the client
            // config is dropped: the common one carries the tab registration API Fabric mods actually use.
            "fabric-creative-tab-api-v1.client.mixins.json");

    private static void registerFabricMixinConfigs() {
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
        for (var entry : net.neoforged.fabricbridge.discovery.FabricJarRegistry.getEntries().entrySet()) {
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
                        && DEFAULT_SKIPPED_MIXIN_CONFIGS.stream().anyMatch(configPath::contains)) {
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
    private static byte[] pinMixinEnvironment(byte[] content) {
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
     * {@return whether the mixin config names a mixin environment other than DEFAULT}
     *
     * <p>A Fabric mixin config may carry {@code "target": "@env(INIT)"} - OneConfig's
     * {@code mixins.oneconfigv1.init.json} does, purely to bootstrap MixinSquared before the game
     * starts. FML's mixin service only ever runs the DEFAULT environment, so such a config's
     * {@code select()} returns false forever: it stays in {@code Mixins.getConfigs()} and the forced
     * preparation waits for it on every class transformation. It never applied in DEFAULT either, so
     * leaving it unregistered changes no mixin and lets preparation complete.
     */
    private static boolean declaresNonDefaultMixinEnvironment(byte[] content) {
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

    /**
     * {@return the Fabric jar that actually carries {@code configPath}, or {@code null}} A mod's
     * {@code fabric.mod.json} may list mixin configs that live in one of its nested jars: Adventure
     * Platform declares the shared module's configs, but the files sit in the nested
     * {@code adventure-platform-mod-shared} jar. Reading the config from the declaring jar alone
     * loses them silently, and with them the shared mixins - including the one that makes
     * {@code Identifier} implement Adventure's {@code Key}, without which every {@code Key} cast
     * fails at runtime.
     */
    private static java.nio.file.Path locateMixinConfigJar(String configPath, java.nio.file.Path declaredJar) {
        try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(declaredJar)) {
            if (jar.containsFile(configPath)) {
                return declaredJar;
            }
        } catch (Exception ignored) {
            // Fall through to the nested jars.
        }
        for (var candidate : net.neoforged.fabricbridge.discovery.FabricJarRegistry.getEntries().keySet()) {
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
    private static void feedParentMixinConfigs(FMLMixinService service, byte[] configContent,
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

    /** {@return the "parent" resource a mixin config names, or null} */
    private static String parentConfigOf(byte[] configContent) {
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
    private static byte[] findConfigResource(net.neoforged.fml.jarcontents.JarContents primary, String path) {
        try {
            var content = primary.readFile(path);
            if (content != null) {
                return content;
            }
        } catch (Throwable ignored) {
            // Fall through to the scan.
        }
        for (var other : net.neoforged.fabricbridge.discovery.FabricJarRegistry.getEntries().keySet()) {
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

    /**
     * Makes Mixin select and prepare the just-registered configs, and retries until it takes.
     *
     * <p>Why: Mixin reads a config lazily - "Preparing {@code <config>} (N)" only happens when it next
     * selects, and nothing selects before the platform's own mixin phase transitions. A class that is
     * defined before its config was prepared <em>silently</em> keeps no mixins from that config: Mixin never
     * revisits a loaded class and the miss is invisible in every log.
     *
     * <p>That is what cost us Create's {@code ComponentSerializationMixin}. The platform's first game class
     * is {@code SharedConstants}, whose static initialiser pulls in the whole component codec chain;
     * {@code ComponentSerialization} was therefore defined at 20.769 s while {@code create.mixins.json} was
     * only prepared around 21.0 s (measured with {@code -verbose:class} plus Mixin's own log). Create's
     * component type never came into existence, so its sequenced-assembly recipes failed to decode with
     * {@code No matching codec found} and the world would not load - surfacing three layers away as
     * "Failed to load level data or datapacks".
     *
     * <p>Neither a class load nor a phase change can trigger the select here (the platform has already mixed
     * classes, so {@code MixinProcessor.checkSelect} stays quiet), and at {@code link()} time it is not
     * possible either: Mixin rejects every config with "Service initialisation incomplete, launch plugin was
     * not created" until the platform's mixin facade has run. So this is attempted from
     * {@code processClass}, on the first game class the transformation pipeline hands over - which is after
     * that facade, and before the class's own static initialiser drags in everything else.
     *
     * <p>The phase is moved to {@code DEFAULT} first (reflectively - {@code gotoPhase} is package-private,
     * and the platform's own facade calls it the same way) so the current environment is the one every
     * Fabric config is pinned to by {@link #pinMixinEnvironment}. Both the phase change and the select are
     * the same operations the platform performs on its phase transitions, only earlier.
     */
    /** Set while this method is inside {@code MixinProcessor.select}; see the re-entrancy note below. */
    private static boolean forcingPreparation;

    /** The mixin config paths the bridge registered for Fabric jars (see registerFabricMixinConfigs). */
    private static final java.util.Set<String> registeredFabricConfigs = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Last logged set of Fabric configs still pending, so the retry path does not log on every attempt. */
    private static volatile String lastPendingFabricSignature = "";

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
            net.neoforged.fabricbridge.FabricBridge.allowFabricEnumExtensions();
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
    public static void prepareBeforeEntrypoints() {
        forceMixinPreparationIfPending();
    }

    /** {@return whether Mixin's own machinery is on this thread's stack} */
    private static boolean insideMixin() {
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
    private static byte[] relaxMixinConfig(byte[] content, boolean client, String configName) {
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
    private static byte[] foldDistSections(byte[] content, boolean client, String configName) {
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

    private static void skipFully(net.fabricmc.loader.impl.lib.gson.JsonReader reader) throws IOException {
        while (true) {
            if (reader.peek() == net.fabricmc.loader.impl.lib.gson.JsonToken.END_DOCUMENT) {
                return;
            }
            reader.skipValue();
        }
    }

    /**
     * Finds the instruction that stores into the named instance field of the class under
     * transformation.
     *
     * <p>Used as a stable anchor in the Minecraft constructor: the field a client needs (its window,
     * its options) is a far more durable place to hook than a log message, which upstream texts
     * change freely between versions.
     *
     * @return the instruction storing into the field, or {@code null}
     */
    private static AbstractInsnNode findFieldAssignment(MethodNode method, String fieldName) {
        for (var insn : method.instructions) {
            if (insn instanceof FieldInsnNode fieldInsn && fieldInsn.getOpcode() == Opcodes.PUTFIELD
                    && fieldInsn.name.equals(fieldName)) {
                return insn;
            }
        }
        return null;
    }

    /**
     * {@return the {@code Thread.currentThread()} call the client hand-off goes in front of}
     *
     * <p>Same instruction fabric-loader's {@code EntrypointPatch} picks on 1.19.4+: the last
     * {@code currentThread()} call before the "Backend library" log line in the constructor. Fabric API's
     * registry sync hangs its deferred registry freeze on that very call through its own mixin, which is
     * why the bridge's entrypoints have to be in front of it (see the anchor comment in
     * {@link #injectClientGameInstanceHandoff}). Callers insert <em>before</em> the returned instruction -
     * Mixin's injection at the same call would otherwise end up ahead of them.
     */
    private static AbstractInsnNode findCurrentThreadCall(MethodNode method) {
        AbstractInsnNode result = null;
        for (var insn : method.instructions) {
            if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String value
                    && (value.startsWith("Backend library") || value.startsWith("LWJGL Version"))) {
                break;
            }
            if (insn instanceof MethodInsnNode methodInsn && methodInsn.getOpcode() == Opcodes.INVOKESTATIC
                    && methodInsn.owner.equals("java/lang/Thread") && methodInsn.name.equals("currentThread")
                    && methodInsn.desc.equals("()Ljava/lang/Thread;")) {
                result = methodInsn;
            }
        }
        return result;
    }

    /**
     * {@return the instruction that constructs the options object in the Minecraft constructor} Fabric's
     * key mapping API refuses to register a key binding once the options are initialised, and the object
     * is fully built before it is stored in its field - so the hook has to sit in front of the constructor
     * call itself, not in front of the assignment.
     */
    private static AbstractInsnNode findBeforeOptionsConstruction(MethodNode method) {
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode methodInsn && methodInsn.getOpcode() == Opcodes.INVOKESPECIAL
                    && methodInsn.name.equals("<init>")
                    && methodInsn.owner.equals("net/minecraft/client/Options")) {
                return insn;
            }
        }
        return null;
    }

    /**
     * @return the last {@code RETURN} of the method, i.e. the point where every field is assigned
     */
    private static AbstractInsnNode lastReturn(MethodNode method) {
        AbstractInsnNode result = null;
        for (var insn : method.instructions) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                result = insn;
            }
        }
        return result;
    }

    /**
     * Injects {@code FabricBridgeHooks.attachGameInstance(this)} into the Minecraft constructor,
     * right after the "Backend library" log call (the same spot fabric-loader uses) or, failing
     * that, right after the super constructor call.
     */
    private static boolean injectClientGameInstanceHandoff(ClassNode node) {
        MethodNode target = null;
        for (var method : node.methods) {
            if (method.name.equals("<init>") && (target == null || method.instructions.size() > target.instructions.size())) {
                target = method;
            }
        }
        if (target == null) {
            LOGGER.warn("[NeoFobric] Could not find the Minecraft constructor, Fabric mods will not receive the game instance");
            return false;
        }

        // Anchor inside the constructor, directly in front of `this.gameThread = Thread.currentThread()`.
        //
        // That is the point fabric-loader itself starts the client entrypoints from (its EntrypointPatch
        // moves the hook "just before the Thread.currentThread() call" on 1.19.4+), and the spot carries
        // two independent constraints:
        //
        // 1. The registry freeze. Fabric API's registry sync performs its deferred registry freeze from a
        //    mixin on that same instruction, and entrypoints do register content (Fabric's particle test
        //    mod registers a particle type). A mixin on that instruction lands ahead of code inserted here
        //    by this transformer, so anchoring anywhere later loses that race and the registering mod is
        //    handed "Registry is already frozen"; the registry window NeoForge keeps open for these
        //    entrypoints (see FabricBridgeHooks#deferFabricWindow) is closed behind them.
        // 2. The state the entrypoints read. `Minecraft.getInstance()` has to work (the instance is
        //    assigned well before this point) - both entrypoint sets run from here, the way fabric-loader
        //    runs them, and a Fabric main entrypoint may read the client too (voxy-extra reads it in its
        //    class initialiser) - the options must not exist yet (Fabric's key mapping API
        //    refuses to register a key binding once they are initialised), and Fabric mod mixins that read
        //    client state during this constructor - Sodium's Minecraft#setFullscreen hook reads its config
        //    while the window is created - all run after it. A null window is tolerated (Sodium's config
        //    builder stores it without touching it), a null instance is not.
        //
        // The later anchors below are fallbacks for a Minecraft whose constructor does not contain that
        // call in a recognisable place any more.
        var insertionPoint = findCurrentThreadCall(target);
        var anchor = "before-current-thread";
        // Mixin injects Fabric API's registry-sync freeze callback at that same call and its insertion
        // ends up ahead of anything placed directly after it, so this one goes in front of the call.
        var insertBefore = insertionPoint != null;

        if (insertionPoint == null) {
            // In front of the Options constructor, not after it: Fabric's key mapping API refuses to
            // register once the options are initialised (see the method javadoc).
            insertBefore = true;
            insertionPoint = findBeforeOptionsConstruction(target);
            anchor = "before-options";
        }
        if (insertionPoint == null) {
            insertBefore = false;
            insertionPoint = findFieldAssignment(target, "options");
            anchor = "options-field";
        }
        if (insertionPoint == null) {
            insertBefore = false;
            insertionPoint = findFieldAssignment(target, "window");
            anchor = "window-field";
        }
        if (insertionPoint == null) {
            // Before the final RETURN; inserting after it puts the hand-off on unreachable code.
            insertBefore = true;
            insertionPoint = lastReturn(target);
            anchor = "constructor-end";
        }
        if (insertionPoint == null) {
            insertBefore = false;
            insertionPoint = findBackendLibraryLogInsn(target);
            anchor = "backend-library-log";
        }
        if (insertionPoint == null) {
            // Last resort: directly after the super constructor call.
            for (var insn : target.instructions) {
                if (insn instanceof MethodInsnNode methodInsn && methodInsn.getOpcode() == Opcodes.INVOKESPECIAL
                        && methodInsn.name.equals("<init>") && !methodInsn.owner.equals(node.name)) {
                    insertionPoint = insn;
                    anchor = "super-call";
                    break;
                }
            }
        }
        if (insertionPoint == null) {
            // No anchor means no attachGameInstance hand-off: the Fabric entrypoints never run and the
            // registry window never freezes - the game would boot with Fabric content missing and open
            // registries. Upstream drift (a reshaped constructor) must not degrade into a single warning.
            LOGGER.error("[NeoFobric] Could not find an injection point in the Minecraft constructor - "
                    + "Fabric entrypoints will not run and the registries will not freeze. This is a bridge bug; report it with the log.");
            return false;
        }
        LOGGER.info("[NeoFobric] Client hand-off anchored at {} in the Minecraft constructor", anchor);

        var instructions = new InsnList();
        instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS_CLASS, "attachGameInstance", "(Ljava/lang/Object;)V", false));
        if (insertBefore) {
            target.instructions.insertBefore(insertionPoint, instructions);
        } else {
            target.instructions.insert(insertionPoint, instructions);
        }

        // The Fabric entrypoints are invoked from attachGameInstance, i.e. here, while the
        // Minecraft instance is still being constructed. That ordering is required, not incidental:
        // Sodium's Minecraft#setFullscreen mixin reads the client config during this same
        // constructor, so the entrypoint that registers that config has to run first. Running them
        // after construction (or after the first screen) is too late and crashes the client.
        return true;
    }

    /**
     * Injects {@code FabricBridgeHooks.clientTick()} at the head of {@code Minecraft#tick()}.
     *
     * <p>This is the bridge's own client heartbeat. It exists because compat work sometimes has to wait
     * for a moment that only the game can announce but Fabric API's tick events cannot be used for: the
     * bridge does not bundle Fabric API, and a minimal install (Iris + Sodium only) has no Fabric API at
     * all. Sodium's config mod-info fallback is the first user - the NeoForge build of Sodium installs
     * its FML-only lookup from the {@code Minecraft} constructor, after the entrypoint hand-off, and
     * assembles its config pages at the end of the loading overlay. The first tick sits exactly between
     * the two.
     *
     * <p>The hook is a static call with no arguments and no branches, so it needs no stack map frame and
     * is a non-issue for classes FML writes back without recomputing frames.
     */
    private static boolean injectClientTickHook(ClassNode node) {
        MethodNode target = null;
        for (var method : node.methods) {
            if (method.name.equals("tick") && method.desc.equals("()V")) {
                target = method;
                break;
            }
        }
        if (target == null) {
            LOGGER.error("[NeoFobric] Could not find Minecraft#tick() - the Sodium config mod-info fallback"
                    + " will not be installed before Sodium builds its pages, and a Fabric mod with a"
                    + " Sodium config page will crash at the end of the loading overlay");
            return false;
        }
        for (var insn : target.instructions) {
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                    && call.owner.equals(HOOKS_CLASS) && call.name.equals("clientTick")) {
                return false; // Already injected.
            }
        }
        target.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS_CLASS, "clientTick", "()V", false));
        LOGGER.info("[NeoFobric] Client tick hook injected into Minecraft#tick()");
        return true;
    }

    /**
     * Finds the instruction that logs the "Backend library" message in the Minecraft constructor.
     */
    private static AbstractInsnNode findBackendLibraryLogInsn(MethodNode method) {
        for (var insn : method.instructions) {
            if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String value && value.startsWith("Backend library")) {
                // Insert after the actual log invocation that follows the LDC.
                var next = insn.getNext();
                while (next != null && !(next instanceof MethodInsnNode)) {
                    next = next.getNext();
                }
                if (next != null) {
                    return next;
                }
            }
        }
        return null;
    }

    /**
     * Wraps every return value of the given brand method with {@code FabricBridgeHooks#insertBranding}.
     */
    private static boolean wrapBranding(org.objectweb.asm.tree.ClassNode node, String methodName) {
        var changed = false;
        for (var method : node.methods) {
            if (!method.name.equals(methodName) || !method.desc.endsWith(")Ljava/lang/String;")) {
                continue;
            }

            var instructions = method.instructions;
            for (var insn = instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == Opcodes.ARETURN) {
                    instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS_CLASS, "insertBranding",
                            "(Ljava/lang/String;)Ljava/lang/String;", false));
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * Injects {@code FabricBridgeHooks.setServerGameInstance(server)} into the server main class:
     * fabric-loader hooks the synthetic method that constructs the dedicated server, we hook the
     * same spot when it directly returns the constructed server.
     */
    private static boolean injectServerGameInstanceHandoff(ClassNode node) {
        for (var method : node.methods) {
            if (method.name.equals("main") || !method.desc.endsWith(")L" + DEDICATED_SERVER_CLASS + ";")) {
                continue;
            }

            for (var insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode methodInsn)
                        || methodInsn.getOpcode() != Opcodes.INVOKESPECIAL
                        || !methodInsn.owner.equals(DEDICATED_SERVER_CLASS)
                        || !methodInsn.name.equals("<init>")) {
                    continue;
                }

                // Only apply for the simple `return new DedicatedServer(...)` pattern.
                var next = nextRealInsn(insn);
                if (next != null && next.getOpcode() == Opcodes.ARETURN) {
                    var instructions = new InsnList();
                    instructions.add(new InsnNode(Opcodes.DUP));
                    instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS_CLASS, "setServerGameInstance", "(Ljava/lang/Object;)V", false));
                    method.instructions.insertBefore(next, instructions);
                    return true;
                }
            }
        }

        LOGGER.debug("[NeoFobric] No game instance hand-off point found in the server main class");
        return false;
    }

    private static AbstractInsnNode nextRealInsn(AbstractInsnNode insn) {
        var next = insn.getNext();
        while (next != null && (next instanceof org.objectweb.asm.tree.LabelNode || next instanceof FrameNode
                || next instanceof org.objectweb.asm.tree.LineNumberNode)) {
            next = next.getNext();
        }
        return next;
    }
}
