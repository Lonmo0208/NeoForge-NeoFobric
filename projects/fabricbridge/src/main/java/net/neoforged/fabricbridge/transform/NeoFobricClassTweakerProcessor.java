/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.transform;

import net.neoforged.fabricbridge.reflect.Reflect;

import net.neoforged.fabricbridge.config.BridgeOptions;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweaker;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fabricbridge.FabricBridge;
import net.neoforged.fabricbridge.compbridlnk.PolymerCompat;
import net.neoforged.fabricbridge.compbridlnk.SodiumCompat;
import net.neoforged.fabricbridge.discovery.FabricJarRegistry;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;

public final class NeoFobricClassTweakerProcessor implements ClassProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(NeoFobricClassTweakerProcessor.class);

    public static void registerAccessorField(String targetInternalName, String methodName,
            String ownerInternalName, String fieldName, String fieldDesc) {
        FabricDuckInterfaceSupport.ACCESSOR_FIELDS.computeIfAbsent(targetInternalName, key -> new java.util.concurrent.ConcurrentHashMap<>())
                .put(methodName, new String[] { fieldName, fieldDesc, ownerInternalName });
    }

    public static void registerDuckFallback(String targetInternalName, List<String> interfaces) {
        FabricDuckInterfaceSupport.DUCK_FALLBACKS.computeIfAbsent(targetInternalName, key -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .addAll(interfaces);
    }

    /**
     * Game enums a Fabric mod extends through Mixin's enum extension.
     *
     * <p>FML refuses that feature on any class implementing {@code IExtensibleEnum} - the enum NeoForge made
     * extensible itself, so that mods use its registration API instead. A Fabric mod cannot know about that API,
     * and with the interface left in place its mixin is rejected during config preparation, which takes the whole
     * game down before the main menu (IllagerInvasion's raid types were the case that surfaced this). The bridge
     * therefore drops the marker from exactly the classes a Fabric enum extension targets, detected from the
     * mixin itself rather than from a list of mods, and Mixin's own extension then applies as it does on Fabric.
     */
    private static final Set<String> ENUM_EXTENSION_TARGETS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String I_EXTENSIBLE_ENUM = "net/neoforged/fml/common/asm/enumextension/IExtensibleEnum";

    /** Marks a game enum that some Fabric mixin extends, so the marker interface can step aside. */
    public static void registerEnumExtensionTarget(String targetInternalName) {
        if (ENUM_EXTENSION_TARGETS.add(targetInternalName)) {
            LOGGER.info("[NeoFobric] {} is enum-extended by a Fabric mixin; the platform's IExtensibleEnum marker will be dropped from it",
                    targetInternalName.replace('/', '.'));
        }
    }

    private static final String FABRIC_CHANNELED_ADDON =
            "net/fabricmc/fabric/impl/networking/AbstractChanneledNetworkAddon";

    private static final Set<String> FABRIC_CHANNEL_CLASSES = Set.of(
            FABRIC_CHANNELED_ADDON,
            "net/fabricmc/fabric/impl/networking/server/ServerConfigurationNetworkAddon",
            "net/fabricmc/fabric/impl/networking/server/ServerPlayNetworkAddon",
            "net/fabricmc/fabric/impl/networking/server/ServerLoginNetworkAddon");

    private static final List<String> FABRIC_CHANNEL_PACKET_SENDERS = List.of(
            "handleRegistration", "handleUnregistration");

    /** Holds the {@code minecraft:register}/{@code minecraft:unregister} channel constants of Fabric. */
    private static final String FABRIC_NETWORKING_IMPL = "net/fabricmc/fabric/impl/networking/NetworkingImpl";

    private static final String CHANNEL_NAME_DESC = "(Lnet/minecraft/resources/Identifier;)V";

    /**
     * BuiltInRegistries: Fabric's BootstrapMixin redirects Bootstrap's bootStrap() to
     * createContents(), which is private in NeoForge's tree. Fabric reaches it directly, so the call
     * dies with IllegalAccessError during Bootstrap and nothing ever launches. Widening the method is
     * the minimal fix - the behaviour Fabric wants (create the contents without the freeze) is intact.
     */
    private static final String BUILT_IN_REGISTRIES = "net/minecraft/core/registries/BuiltInRegistries";

    /**
     * Ingredient: Fabric's recipe API extends it ({@code CustomIngredientImpl extends Ingredient}), but
     * NeoForge's tree marks the class final, so loading the subclass dies with
     * {@code IncompatibleClassChangeError} during Bootstrap and nothing starts. Dropping ACC_FINAL keeps
     * everything else about the class intact.
     */
    private static final String INGREDIENT = "net/minecraft/world/item/crafting/Ingredient";

    /**
     * Fabric renderer API's baked-model interface, and the NeoForge extension it must hang off of.
     *
     * <p>Upstream (pure-Fabric) {@code FabricBlockStateModel} re-declares {@code createGeometryKey} and
     * {@code particleMaterial(BlockAndTintGetter, BlockPos, BlockState)} with defaults behaviourally
     * identical to NeoForge's {@code BlockStateModelExtension} - but the two interfaces are unrelated.
     * When the renderer-api mixin adds {@code FabricBlockStateModel} onto {@code BlockStateModel},
     * which NeoForge's source already makes extend the extension, every model class inherits two
     * unrelated defaults of the same signature and dies with
     * {@code IncompatibleClassChangeError: Conflicting default methods} while loading. And skipping
     * that mixin instead is not an option either, because sodium and Indigo cast every model to the
     * Fabric interface ({@code FRAPIEmitter}), which then dies with "does not implement the requested
     * interface".
     *
     * <p>The Forgified Fabric API build solves exactly this by declaring
     * {@code FabricBlockStateModel extends BlockStateModelExtension} in its source, turning the
     * re-declared methods into proper overrides on a single inheritance chain. That supertype edge
     * cannot be reproduced at source level here: the fabric-api jar is read-only upstream, and
     * NeoForge's source cannot reference Fabric classes to declare its interface as the subtype. So
     * the bridge adds the edge to the interface's bytecode as the interface loads (form B: hang the
     * Fabric-side interface under the NeoForge extension). The re-declared default bodies are kept;
     * they call the no-context vanilla methods, which is what the extension's defaults do too.
     */
    private static final String FABRIC_BLOCK_STATE_MODEL =
            "net/fabricmc/fabric/api/client/renderer/v1/model/FabricBlockStateModel";

    private static final String BLOCK_STATE_MODEL_EXTENSION =
            "net/neoforged/neoforge/client/extensions/BlockStateModelExtension";

    /**
     * The model-set half of the same story as {@link #FABRIC_BLOCK_STATE_MODEL}: Fabric's
     * {@code FabricBlockStateModelSet} and NeoForge's {@code BlockStateModelSetExtension} both declare a
     * default {@code getParticleMaterial(BlockState, BlockAndTintGetter, BlockPos)}, and both end up on
     * {@code BlockStateModelSet} - NeoForge injects its extension at compile time, Fabric's
     * {@code BlockStateModelSetMixin} adds its interface. Breaking a block then dies with
     * {@code IncompatibleClassChangeError: Conflicting default methods} in
     * {@code TerrainParticle}, because the particle factory asks the model set for its material.
     */
    private static final String FABRIC_BLOCK_STATE_MODEL_SET =
            "net/fabricmc/fabric/api/client/renderer/v1/model/FabricBlockStateModelSet";

    private static final String BLOCK_STATE_MODEL_SET_EXTENSION =
            "net/neoforged/neoforge/client/extensions/BlockStateModelSetExtension";

    /**
     * The block-state half of the same story as {@link #FABRIC_BLOCK_STATE_MODEL}: Fabric's
     * {@code FabricBlockState} and NeoForge's {@code IBlockStateExtension} both declare a default
     * {@code getAppearance(BlockAndLightGetter, BlockPos, Direction, BlockState, BlockPos)} with the
     * same erased descriptor, and both interfaces end up on {@code BlockState} (NeoForge injects its
     * extension at compile time, fabric-block-api-v1's {@code BlockStateMixin} adds Fabric's). A class
     * inheriting two unrelated same-signature defaults dies with
     * {@code IncompatibleClassChangeError: Conflicting default methods} the first time one is called -
     * Create's connected-texture code does exactly that while rendering a schematic. Hanging
     * {@code FabricBlockState} under {@code IBlockStateExtension} gives the two defaults one chain, so
     * Fabric's own (equal in meaning, delegating to the block) wins by being most specific.
     */
    private static final String FABRIC_BLOCK_STATE =
            "net/fabricmc/fabric/api/block/v1/FabricBlockState";

    private static final String IBLOCK_STATE_EXTENSION =
            "net/neoforged/neoforge/common/extensions/IBlockStateExtension";

    /**
     * The item half of the same story as {@link #FABRIC_BLOCK_STATE}: Fabric's {@code FabricItemStack} and
     * NeoForge's {@code ItemInstanceExtension} both declare a default {@code getCraftingRemainder()}, and
     * both interfaces end up on {@code ItemStack} - Fabric's through the duck fallback, NeoForge's through
     * its own build (and, in a dev run, through the same fallback). The JVM refuses to choose between two
     * unrelated defaults and the first use dies with
     * {@code IncompatibleClassChangeError: Conflicting default methods}; a brewing stand does exactly that
     * while brewing, which is what fabric-item-api-v1's gametest hits. Hanging Fabric's interface under
     * NeoForge's gives the two defaults one chain, where Fabric's overrides as it should.
     */
    private static final String FABRIC_ITEM_STACK =
            "net/fabricmc/fabric/api/item/v1/FabricItemStack";

    private static final String ITEM_INSTANCE_EXTENSION =
            "net/neoforged/neoforge/common/extensions/ItemInstanceExtension";

    /**
     * The block-side twin of {@link #FABRIC_BLOCK_STATE}: {@code FabricBlock.getAppearance(BlockState,
     * BlockAndLightGetter, BlockPos, Direction, BlockState, BlockPos)} and NeoForge's
     * {@code IBlockExtension.getAppearance(...)} have the same erased descriptor and both default to
     * {@code return state} - and both interfaces sit on {@code Block}. Fabric's state-level default
     * calls {@code block.getAppearance(...)}, so the block-level conflict would fire on the very next
     * frame after the state-level one is fixed.
     */
    private static final String FABRIC_BLOCK =
            "net/fabricmc/fabric/api/block/v1/FabricBlock";

    private static final String IBLOCK_EXTENSION =
            "net/neoforged/neoforge/common/extensions/IBlockExtension";

    @Override
    public void link(ClassProcessor.LinkContext context) {
        FabricClassTweakerRules.bytecodeProvider = context.bytecodeProvider();
    }

    /**
     * {@return the raw bytes of another class, read as a resource instead of through FML's bytecode
     * provider}
     *
     * <p>The provider transforms the requested class through the whole processor chain. Asking it for
     * an ancestor while defining a class re-enters that chain for the ancestor, and a mod transformer
     * that loads a helper class while it runs (LibJF's unsafe transformer builds its domain class on
     * first use) then re-enters the class being defined - an endless class-loading recursion that
     * filled the stack, and once the stack exceeded the exception's 1024-frame limit it also broke the
     * mixin-preparation guard and aborted the launch with a ConcurrentModificationException. The
     * hierarchy walk only needs the super name and interfaces, which are the same in the untransformed
     * bytes; reading them as a resource from the game layer cannot re-enter.
     */
    static byte[] rawClassBytes(String dotName) throws ClassNotFoundException {
        var resource = dotName.replace('.', '/') + ".class";
        var loaders = new java.util.ArrayList<ClassLoader>();
        try {
            var loader = net.neoforged.fml.loading.FMLLoader.getCurrentOrNull();
            if (loader != null) {
                loaders.add(loader.getCurrentClassLoader());
            }
        } catch (Throwable ignored) {
            // Not published yet; the other loaders still get their chance.
        }
        loaders.add(Thread.currentThread().getContextClassLoader());
        loaders.add(NeoFobricClassTweakerProcessor.class.getClassLoader());
        for (var loader : loaders) {
            if (loader == null) {
                continue;
            }
            try (var in = loader.getResourceAsStream(resource)) {
                if (in != null) {
                    return in.readAllBytes();
                }
            } catch (IOException ignored) {
                // Try the next loader.
            }
        }
        throw new ClassNotFoundException(dotName);
    }

    /**
     * Adds each transitive interface to every class that extends or implements its target.
     *
     * <p>Runs for every class once any jar declares a transitive rule; the hierarchy walk is cached per
     * class name, so this is a set lookup for the vast majority of classes.
     */

    /**
     * Classes whose private members Fabric mixins reach directly, keyed by class, valued by member name.
     *
     * <p>Fabric normally relies on its own access wideners to touch vanilla internals. NeoForge's access
     * transformer covers a different set, so every gap becomes an {@code IllegalAccessError} while the
     * game is starting - and because the JVM reports it as the class is loaded, it shows up as an opaque
     * crash rather than anything Fabric-side. Widening the member is what Fabric's own access widener
     * would have done.
     *
     * <p>Grows as new gaps surface; the values are simple member names, matched exactly.
     */
    private static final Map<String, Set<String>> WIDEN_PRIVATE_MEMBERS = buildPinnedWidenMembers();

    /**
     * Game classes some Fabric mixin config targets. Their method visibility is deferred past Mixin (see
     * {@link #deferMethodVisibility}).
     */
    private static final Set<String> MIXIN_TARGETS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Method access flags as they should look after Mixin, keyed by owner and {@code name + desc}. */
    private static final Map<String, Map<String, Integer>> DEFERRED_METHOD_ACCESS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Method access flags as they were before this processor applied any access rule, keyed by owner and
     * {@code name + desc}. Recorded at the start of {@code processClass}, which runs before NeoForge's
     * access transformers.
     */
    private static final Map<String, Map<String, Integer>> ORIGINAL_METHOD_ACCESS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Private fields NeoForge's own coremods own.
     *
     * <p>{@code ReplaceFieldWithGetterAccess} rewrites the field's internal reads into getter calls and
     * refuses to run unless the field is private; widening one (the access scan does that for any member a
     * Fabric mixin names) turns every launch into "Field settings ... is not private and an instance field".
     * A Fabric mixin that touches these classes does not need the field public - the getter is the API.
     */
    private static final Map<String, Set<String>> COREMOD_PRIVATE_FIELDS = Map.of(
            "net/minecraft/world/level/levelgen/structure/Structure", Set.of("settings"),
            "net/minecraft/world/level/biome/Biome", Set.of("climateSettings", "specialEffects"),
            "net/minecraft/world/level/block/FlowerPotBlock", Set.of("potted"));

    /**
     * The pinned entries start as plain sorted sets; the first {@code registerWidenedMembers} merge
     * copies each one it touches into a {@link java.util.concurrent.ConcurrentSkipListSet}. Keeping
     * them mutable (never {@code Set.of}) remains the rule for any future pin: an immutable value once
     * made the merge throw {@code UnsupportedOperationException}, an exception the jar patcher
     * swallowed at debug level, so every owner alphabetically after the first pinned class the scan hit
     * was silently never registered (that is how GrassColor.pixels could be found by the scan yet
     * still crash at runtime).
     */
    private static Map<String, Set<String>> buildPinnedWidenMembers() {
        var map = new java.util.concurrent.ConcurrentHashMap<String, Set<String>>();
        map.put("net/minecraft/client/renderer/SectionBufferBuilderPool", new java.util.TreeSet<>(Set.of("<init>", "allocate")));
        map.put("net/minecraft/world/item/CreativeModeTabs", new java.util.TreeSet<>(Set.of("CACHED_PARAMETERS")));
        map.put("com/mojang/blaze3d/vertex/PoseStack$Pose", new java.util.TreeSet<>(Set.of("trustedNormals")));
        map.put("net/minecraft/server/packs/metadata/pack/PackMetadataSection", new java.util.TreeSet<>(Set.of("codecForPackType", "<init>")));
        map.put("net/minecraft/server/packs/repository/FolderRepositorySource", new java.util.TreeSet<>(Set.of("packSource")));
        map.put("net/minecraft/server/packs/repository/PackRepository", new java.util.TreeSet<>(Set.of("sources")));
        // 26.4 moved the built-in registry bootstrap into BuiltinRegistryBuilder, and Fabric's registry
        // sync calls straight into it from its redirect handler: createContents() on the first bootstrap,
        // freeze() and validate(Registry) on the deferred second one. Vanilla keeps all three private
        // (Fabric's own access widener opens them on a real Fabric install), so without the widening the
        // very first bootstrap dies with an IllegalAccessError out of BuiltInRegistriesMixin.
        map.put("net/minecraft/core/registries/BuiltinRegistryBuilder",
                new java.util.TreeSet<>(Set.of("createContents", "freeze", "validate")));
        return map;
    }

    /**
     * Adds members found by {@link MixinAccessScanner}. Called while the game layer is built, once per
     * Fabric mod jar - and those scan-and-merge calls run <em>in parallel</em>, so the per-owner sets
     * this merges into have to be thread-safe. They started out as {@code TreeSet}s, and two jars whose
     * scans reached the same owner corrupted one red-black tree between them: one worker died with a
     * {@code NullPointerException} out of {@code TreeMap.rotateLeft} while the other spun forever inside
     * {@code TreeSet.add} on the broken tree - the client hung in its patching phase, two cores pegged.
     */
    public static void registerWidenedMembers(Map<String, Set<String>> found) {
        found.forEach((owner, members) -> {
            // compute() is atomic per key, so exactly one thread builds the concurrent set for an
            // owner and every later merge - and every reader above - sees that same instance. The add
            // below is then safe, and iteration by the class transform is weakly consistent instead of
            // throwing ConcurrentModificationException.
            var existing = WIDEN_PRIVATE_MEMBERS.compute(owner, (key, current) -> {
                if (current instanceof java.util.concurrent.ConcurrentSkipListSet) {
                    return current;
                }
                var concurrent = new java.util.concurrent.ConcurrentSkipListSet<String>();
                if (current != null) {
                    concurrent.addAll(current);
                }
                return concurrent;
            });
            for (var member : members) {
                if (existing.add(member)) {
                    // Debug, not info: the scan widens every private member of every referenced
                    // class, which is tens of thousands of members - printing them was 98% of the
                    // whole log and cost real startup time in synchronous console writes. The
                    // per-jar summary (Access scan of ...) carries the counts.
                    LOGGER.debug("[NeoFobric] Will widen {}.{} to public (reached by a Fabric mixin)",
                            owner.replace('/', '.'), member);
                }
            }
        });
    }
    /**
     * Notes every class a Fabric mixin applies to, so its method visibility can be deferred past Mixin.
     * Called by {@link MixinAccessScanner} while the game layer is built.
     */
    public static void registerMixinTargets(java.util.Collection<String> targets) {
        MIXIN_TARGETS.addAll(targets);
    }

    private static final String SEND_INITIAL_REGISTRATION = "sendInitialChannelRegistrationPacket";

    private static final Set<String> RESOURCE_IMPL_CANDIDATES = Set.of(
            "net/minecraft/server/packs/resources/PathResource",
            "net/minecraft/server/packs/resources/FileResource",
            "net/minecraft/server/packs/resources/Resource",
            "net/minecraft/server/packs/PathPackResources",
            "net/minecraft/server/packs/resources/FallbackResourceManager");

    @Override
    public ProcessorName name() {
        return new ProcessorName("neofobric", "class_tweaker");
    }

    @Override
    public boolean handlesClass(SelectionContext selection) {
        if (!FabricBridge.hasFabricMods()) {
            return false;
        }
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_CLASS_TWEAKER)) {
            return false;
        }
        // Every class, not only the ones a tweaker rule names. This processor also runs the repairs that
        // have to see whatever Mixin produced: the stripped-handler drop and the parameter-annotation fit.
        // Mixin merges a handler method into whichever class its mixin targets - the broken handler of a
        // failed injection sits on e.g. net.minecraft.client.particle.QuadParticleGroup, which no tweaker
        // rule mentions. The name lists are still consulted by processClass for the actual rules, and each
        // lookup there is a map hit. Before this change the same class list omitted those classes and the
        // repair silently never ran on the class that needed it.
        return true;
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        // Record before this processor (or the access transformer that follows it) widens anything.
        // Every handled class is recorded, not only the Fabric mixin targets: a Fabric access widener
        // can widen a method (fabric-api's PoiTypes#register) that a NeoForge mod's mixin then selects
        // with local capture, and that mixin needs the same original flags.
        recordOriginalMethodAccess(context.node());
        // Whichever of the bridge's processors sees a class first asks Mixin to prepare the Fabric configs;
        // until that has happened, a config's target class would keep no mixins from it, silently. See
        // FabricBootstrapProcessor#forceMixinPreparationIfPending.
        FabricBootstrapProcessor.forceMixinPreparationIfPending();
        // Mixin has already run on this node (this processor runs after it), so a handler a failed
        // injection left stripped is visible here - see dropStrippedSugarHandlers.
        boolean repairedMixins = VanillaShapeShims.dropStrippedSugarHandlers(context.node());
        VanillaShapeShims.sanitizeParameterAnnotations(context.node());
        // NeoForge re-shaped some vanilla static helpers (CropBlock#getGrowthSpeed now takes the crop's
        // BlockState instead of its Block). A Fabric mod compiled against the vanilla shape calls the old
        // descriptor and dies with NoSuchMethodError on the first tick that reaches it; the old shape is
        // restored as an overload that adapts to the new one - see VanillaShapeShims.VANILLA_SHAPE_SHIMS.
        boolean shimmedVanillaShapes = VanillaShapeShims.addVanillaShapeShims(context.node());
        // Guarded: this runs before every other decision, so anything it throws would abort the whole
        // transformation for this class - which is how a missing interface injection could look like
        // "handlesClass said yes but nothing happened".
        boolean isResourceImpl;
        try {
            isResourceImpl = FabricDuckInterfaceSupport.FABRIC_RESOURCE_INTERFACE.equals(FabricDuckInterfaceSupport.pendingResourceInterface(context.node()));
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] pendingResourceInterface failed for {}", context.node().name, t);
            isResourceImpl = false;
        }
        // One more decision before the early out: a class that inherits from a transitive
        // inject-interface target gets the interface here even though none of the other checks match.
        boolean transitiveChanged = FabricClassTweakerRules.applyTransitiveInjectedInterfaces(context.node());
        // A NeoForge mod built against the older FML still names ModConfig.Type.COMMON/SERVER, which FML 12
        // renamed to LOCAL/SYNCED; the NoSuchFieldError otherwise kills the mod's entrypoint at its first
        // config registration (Twilight Forest Re26, Carry On, Particular, UntitledDuck, YDM's Weapon Master).
        boolean oldConfigConstantsChanged = rewriteOldModConfigTypeConstants(context.node());
        if (!transitiveChanged && !oldConfigConstantsChanged && !FabricDuckInterfaceSupport.DUCK_FALLBACKS.containsKey(context.node().name) && !isResourceImpl
                && !FabricDuckInterfaceSupport.ACCESSOR_FIELDS.containsKey(context.node().name)
                && !FABRIC_CHANNEL_CLASSES.contains(context.node().name)
                && !FABRIC_NETWORKING_IMPL.equals(context.node().name)
                && !BUILT_IN_REGISTRIES.equals(context.node().name)
                && !INGREDIENT.equals(context.node().name)
                && !PolymerCompat.handlesClass(context.node().name)
                && !FABRIC_BLOCK_STATE_MODEL.equals(context.node().name)
                && !FABRIC_BLOCK_STATE_MODEL_SET.equals(context.node().name)
                && !FABRIC_BLOCK_STATE.equals(context.node().name)
                && !FABRIC_BLOCK.equals(context.node().name)
                && !FABRIC_ITEM_STACK.equals(context.node().name)
                && !WIDEN_PRIVATE_MEMBERS.containsKey(context.node().name)
                && !InjectedInterfaceSource.get().containsKey(context.node().name)
                && !ENUM_EXTENSION_TARGETS.contains(context.node().name)
                && !net.neoforged.fabricbridge.compbridlnk.OwoCompat.handlesClass(context.node().name)
                && !FabricClassTweakerRules.isFabricClassTweakerTarget(context.node().name)
                && !FabricClassTweakerRules.fabricAccessRules().touches(context.node().name)) {
            if (repairedMixins || shimmedVanillaShapes) {
                context.audit("neofobric.class_tweaker",
                        repairedMixins ? "dropped a mixin handler left stripped by a failed injection"
                                : "restored a vanilla shape a Fabric mod still calls");
                return ComputeFlags.COMPUTE_FRAMES;
            }
            return ComputeFlags.NO_REWRITE;
        }

        var node = context.node();
        var changed = transitiveChanged | oldConfigConstantsChanged | repairedMixins | shimmedVanillaShapes;
        // CompoundTag is defined before the Fabric mixin configs are prepared, so owo's mixin never sees it;
        // the tweaker adds the same MapCarrier methods while the class is still being transformed.
        if (net.neoforged.fabricbridge.compbridlnk.OwoCompat.handlesClass(node.name)) {
            changed |= net.neoforged.fabricbridge.compbridlnk.OwoCompat.addMapCarrier(node);
        }
        // A Fabric enum extension cannot apply while the platform's marker sits on the class - FML rejects the
        // mixin for it - and a Fabric mod has no way to know about the platform API that marker stands for.
        if (ENUM_EXTENSION_TARGETS.contains(node.name) && node.interfaces.remove(I_EXTENSIBLE_ENUM)) {
            changed = true;
            LOGGER.info("[NeoFobric] Dropped the IExtensibleEnum marker from {} so the Fabric enum extension applies",
                    node.name.replace('/', '.'));
        }
        // Polymer's tab teardown writes a static int page cursor reflectively - see PolymerCompat.
        if (PolymerCompat.giveCreativeScreenPageCursor(node)) {
            changed = true;
        }
        // First: a mod's access widener can widen or un-final anything, and the rest of this method
        // (and Mixin, which runs later) should see the tweaked class.
        if (FabricClassTweakerRules.isFabricClassTweakerTarget(node.name) || FabricClassTweakerRules.fabricAccessRules().touches(node.name)) {
            // Our own reading of the rules first: Fabric's tweaker only knows them once fabric-loader
            // has read the mods, and a class the game loads before that point (RegistryDataLoader is
            // one) would keep its `final` and reject the write Fabric's registry sync makes into it.
            changed |= FabricClassTweakerRules.applyFabricAccessRules(node);
            changed |= FabricClassTweakerRules.applyFabricClassTweaker(node);
            // A widener that makes a private method accessible leaves it un-overridable - that is the
            // point for a private method, nobody was allowed to override it - and the visitor spells that out
            // by marking the now public method final. Every other mod then reads "cannot override" for a
            // method the platform has always allowed overriding, and a NeoForge mod that overrides it dies on
            // IncompatibleClassChangeError at class load (sophisticatedbackpacks overriding
            // AbstractContainerScreen#getHoveredSlot). Dropping the flag only relaxes the class.
            var unfinalised = 0;
            for (var method : node.methods) {
                if ((method.access & Opcodes.ACC_FINAL) != 0) {
                    method.access &= ~Opcodes.ACC_FINAL;
                    unfinalised++;
                }
            }
            if (unfinalised > 0) {
                changed = true;
                LOGGER.debug("[NeoFobric] Dropped ACC_FINAL from {} method(s) of {} so the class stays overridable",
                        unfinalised, node.name.replace('/', '.'));
            }
        }
        // Fabric access wideners applied above are deferred past Mixin for the same reason as the
        // access transformers the separate deferrer processor handles: Mixin's ClassInfo still has the
        // file's original flags. This call is a no-op when nothing was widened.
        changed |= deferMethodVisibility(node);
        var addedMethods = false;
        var duckFallback = FabricDuckInterfaceSupport.DUCK_FALLBACKS.get(context.node().name);
        if (duckFallback != null || FabricDuckInterfaceSupport.ACCESSOR_FIELDS.containsKey(context.node().name)) {
            changed |= FabricDuckInterfaceSupport.applyDuckFallback(node, duckFallback != null ? duckFallback : List.of());
            addedMethods = true;
        }
        if (isResourceImpl && FabricDuckInterfaceSupport.findMethod(node, "getFabricPackSource",
                "()Lnet/minecraft/server/packs/repository/PackSource;") == null) {
            changed |= FabricDuckInterfaceSupport.applyDuckFallback(node, List.of(FabricDuckInterfaceSupport.FABRIC_RESOURCE_INTERFACE));
            addedMethods = true;
        }
        if (FABRIC_CHANNEL_CLASSES.contains(node.name)) {
            changed |= suppressFabricChannelPackets(node);
        }
        if (FABRIC_NETWORKING_IMPL.equals(node.name)) {
            changed |= renameFabricCommonChannelIds(node);
        }
        if (BUILT_IN_REGISTRIES.equals(node.name)) {
            changed |= widenCreateContents(node);
        }
        if (INGREDIENT.equals(node.name)) {
            changed |= FabricDuckInterfaceSupport.dropFinal(node);
        }
        if (FABRIC_BLOCK_STATE_MODEL.equals(node.name)) {
            changed |= hangFabricBlockStateModelUnderExtension(node);
        }
        if (FABRIC_BLOCK_STATE_MODEL_SET.equals(node.name)) {
            changed |= hangInterfaceUnder(node, BLOCK_STATE_MODEL_SET_EXTENSION);
        }
        if (FABRIC_BLOCK_STATE.equals(node.name)) {
            changed |= hangInterfaceUnder(node, IBLOCK_STATE_EXTENSION);
        }
        if (FABRIC_BLOCK.equals(node.name)) {
            changed |= hangInterfaceUnder(node, IBLOCK_EXTENSION);
        }
        if (FABRIC_ITEM_STACK.equals(node.name)) {
            changed |= hangInterfaceUnder(node, ITEM_INSTANCE_EXTENSION);
        }
        var toWiden = WIDEN_PRIVATE_MEMBERS.get(node.name);
        if (toWiden != null) {
            changed |= widenMembers(node, toWiden);
            if ((node.access & Opcodes.ACC_PUBLIC) == 0) {
                // Fabric's access wideners make these classes accessible ("accessible class"); a
                // non-public game class that Fabric bytecode names directly - sodium reaching the
                // package-private GlDevice - fails class resolution with IllegalAccessError even when
                // every member is already public.
                node.access |= Opcodes.ACC_PUBLIC;
                changed = true;
                LOGGER.debug("[NeoFobric] Widened class {} to public (Fabric bytecode references it directly)",
                        node.name.replace('/', '.'));
            }
        }
        var missing = InjectedInterfaceSource.get().get(node.name);
        // Off by default: the interfaces are already present at runtime (the dev jar carries them),
        // so injecting them again is redundant - and harmful where Fabric's own mixin adds an interface
        // with a method of the same name, because two unrelated defaults of the same signature make the
        // class unloadable with "Conflicting default methods". Kept behind a flag for a jar that really
        // is missing them.
        if (missing != null && BridgeOptions.system().enabled(BridgeOptions.Option.INJECT_INTERFACES)) {
            changed |= FabricDuckInterfaceSupport.injectMissingInterfaces(node, missing);
        }
        // Whatever the class already declares for those interfaces has to be public, or the JVM will
        // not use it and will not fall back to the interface's default either: a class's own method of
        // the same signature hides the default even when it is private.
        // Also off by default. It matched on name and parameters only, which made it hit synthetic
        // lambdas (lambda$lookupOrThrow$0) as well as the intended methods; ensurePublicSelf below
        // handles the case that actually matters, precisely.
        if (missing != null && BridgeOptions.system().enabled(BridgeOptions.Option.UNSHADOW_INTERFACES)) {
            changed |= FabricDuckInterfaceSupport.unshadowInterfaceMethods(node, node.interfaces);
        }
        if (FabricDuckInterfaceSupport.SELF_IMPLEMENTATIONS.containsKey(node.name)) {
            changed |= FabricDuckInterfaceSupport.ensurePublicSelf(node, FabricDuckInterfaceSupport.SELF_IMPLEMENTATIONS.get(node.name));
        }

        if (changed) {
            context.audit("neofobric.class_tweaker", "applied class tweaker rules");
        }
        // NeoFobric: a class this processor rewrites is written back with computed frames, not with the
        // table Mixin left on the node. Mixin injects at HEAD into classes this processor has widened or
        // given interfaces to, which shifts every frame of the method; SIMPLE_REWRITE wrote that table
        // back unchanged and the JVM rejected the class with "Expecting a stackmap frame at branch target
        // N" (ServerPlayer#calculateGameModeForNewPlayer). FML only honours COMPUTE_FRAMES from the last
        // transformer in the chain, which is this one.
        if (addedMethods || changed) {
            return ComputeFlags.COMPUTE_FRAMES;
        }
        return ComputeFlags.NO_REWRITE;
    }

    /**
     * Moves Fabric's own {@code minecraft:register}/{@code minecraft:unregister} channels onto ids of their
     * own ({@code minecraft:fabric_register} / {@code minecraft:fabric_unregister}).
     *
     * <p>Both loaders negotiate modded channels, and both originally did it on those two ids with different
     * wire formats: Fabric sends its {@code RegistrationPayload}, NeoForge its {@code MinecraftRegisterPayload}.
     * The collision used to be handled by stubbing Fabric's sends out ({@link #suppressFabricChannelPackets}),
     * which cost Fabric mods their channel declarations - the peer's "what can you receive" set stayed empty -
     * until it broke a mod that gates on {@code ServerConfigurationNetworking#canSend}. Renaming the two
     * constants lets both exchanges run side by side: Fabric's payloads travel on their own ids, where its own
     * payload lookup (its packet mixins wrap the vanilla {@code CustomPacketPayload#codec} call, see
     * {@code ClientboundCustomPayloadPacket}) answers for them, and NeoForge keeps its own ids untouched.
     *
     * <p>The ids are built in {@code NetworkingImpl}'s static initialiser as
     * {@code Identifier.withDefaultNamespace("register")}; every other user reads the resulting constant,
     * so rewriting the two literals here covers Fabric's whole stack. The resulting ids are also listed in
     * {@code FabricBridgeHooks#isFabricChannel}, so NeoForge's send gate lets them through.
     */
    private static boolean renameFabricCommonChannelIds(ClassNode node) {
        var changed = false;
        for (var method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc) || !(ldc.cst instanceof String literal)) {
                    continue;
                }
                if (!"register".equals(literal) && !"unregister".equals(literal)) {
                    continue;
                }
                if (!(insn.getNext() instanceof MethodInsnNode call)
                        || !"withDefaultNamespace".equals(call.name)
                        || !"net/minecraft/resources/Identifier".equals(call.owner)) {
                    continue;
                }
                ldc.cst = "fabric_" + literal;
                changed = true;
            }
        }
        if (changed) {
            LOGGER.info("[NeoFobric] Moved Fabric's register/unregister channels off the ids NeoForge claims");
        }
        return changed;
    }

    /**
     * Stubs Fabric's channel registration and de-registration sends out, so the bridge can keep Fabric's
     * channel bookkeeping out of the wire.
     *
     * <p>This was the bridge's answer to the {@code minecraft:register} collision: Fabric's
     * {@code RegistrationPayload} and NeoForge's {@code MinecraftRegisterPayload} claimed the same ids with
     * different formats, and encoding one through the other's codec killed the connection. That collision is
     * gone since {@link #renameFabricCommonChannelIds} moved Fabric's constants to ids of their own, so the
     * exchange is left alone and Fabric's side of the channel negotiation works again - which is what the
     * mods asking {@code ServerConfigurationNetworking#canSend} need. The switch remains for diagnosing a
     * Fabric peer whose declarations misbehave: {@code -Dneofobric.suppressFabricChannelPackets=true}.
     */
    private static boolean suppressFabricChannelPackets(ClassNode node) {
        if (!BridgeOptions.system().enabled(BridgeOptions.Option.SUPPRESS_FABRIC_CHANNEL_PACKETS)) {
            return false;
        }

        var changed = false;
        for (var method : node.methods) {
            var isInitialRegistration = SEND_INITIAL_REGISTRATION.equals(method.name) && "()V".equals(method.desc);
            var isIncremental = FABRIC_CHANNEL_PACKET_SENDERS.contains(method.name)
                    && CHANNEL_NAME_DESC.equals(method.desc);
            if (isInitialRegistration || isIncremental) {
                changed |= FabricDuckInterfaceSupport.stubOut(method, node);
            }
        }
        return changed;
    }

    /**
     * Makes {@code BuiltInRegistries#createContents()} public.
     *
     * <p>Fabric's {@code BootstrapMixin} redirects {@code Bootstrap.bootStrap()} to that method, which
     * NeoForge's tree declares private. Without this the very first call aborts startup with
     * {@code IllegalAccessError}, so not even the main menu is reached.
     */
    private static boolean widenCreateContents(ClassNode node) {
        for (var method : node.methods) {
            if (!"createContents".equals(method.name) || !"()V".equals(method.desc)) {
                continue;
            }
            if ((method.access & Opcodes.ACC_PUBLIC) != 0) {
                return false;
            }
            method.access = (method.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
            LOGGER.info("[NeoFobric] Widened {}#createContents to public for Fabric's BootstrapMixin",
                    node.name.replace('/', '.'));
            return true;
        }
        return false;
    }

    /**
     * Makes {@code FabricBlockStateModel} extend NeoForge's {@code BlockStateModelExtension}.
     *
     * <p>See {@link #FABRIC_BLOCK_STATE_MODEL} for why the supertype edge has to be added here. This
     * is the same shape the Forgified Fabric API ships in its own source. Idempotent: an interface
     * already present is left alone.
     */
    private static boolean hangFabricBlockStateModelUnderExtension(ClassNode node) {
        return hangInterfaceUnder(node, BLOCK_STATE_MODEL_EXTENSION);
    }

    /**
     * Adds {@code superInterface} to the interface {@code node} when it is not there yet, giving two
     * interfaces with same-signature defaults one inheritance chain instead of a conflict.
     */
    private static boolean hangInterfaceUnder(ClassNode node, String superInterface) {
        if (node.interfaces.contains(superInterface)) {
            return false;
        }
        node.interfaces.add(superInterface);
        LOGGER.info("[NeoFobric] Made {} extend {} so Fabric's and NeoForge's defaults share one chain",
                node.name.replace('/', '.'), superInterface.replace('/', '.'));
        return true;
    }

    /**
     * Makes the named members public.
     *
     * <p>Members Fabric's mixins reference but NeoForge's tree keeps private. The JVM raises
     * {@code IllegalAccessError} when the accessing class is loaded, so the game dies during startup
     * with a stack trace pointing at a mixin rather than at a missing access widener entry.
     */
    private static boolean widenMembers(ClassNode node, Set<String> members) {
        var changed = false;
        for (var field : node.fields) {
            if (members.contains(field.name) && (field.access & Opcodes.ACC_PUBLIC) == 0) {
                field.access = (field.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
                changed = true;
                // Debug: roughly ten thousand members get widened per launch, and one INFO line each
                // was the single largest cost in the startup log.
                LOGGER.debug("[NeoFobric] Widened field {}#{} to public", node.name.replace('/', '.'), field.name);
            }
        }
        return changed;
    }

    /**
     * {@return whether this class has private methods a Fabric class reaches directly}
     *
     * <p>These are widened by {@code FabricMethodWidenerProcessor}, not here: Mixin builds its
     * {@code ClassInfo} metadata from the class file before any widening, and a mixin that selects a
     * widened method through {@code @ModifyVariable}/{@code @Local} then cannot find that method's
     * metadata - {@code LVTGeneratorError} and a dead launch (measured with {@code Entity#collide},
     * {@code TranslatableContents#decomposeTemplate} and {@code ComponentSerialization#createCodec}).
     * Widening after Mixin leaves Mixin's view consistent and still gives the calling mod the public
     * method it needs in the final class.
     */
    static boolean hasScannedMethods(String internalName) {
        return WIDEN_PRIVATE_MEMBERS.containsKey(internalName);
    }

    /**
     * Widens the private methods the access scan found. Runs after Mixin (see {@link #hasScannedMethods});
     * fields and the class itself are widened earlier, because Mixin's method metadata is the thing that
     * has to stay in agreement.
     */
    static boolean widenScannedMethods(ClassNode node) {
        var members = WIDEN_PRIVATE_MEMBERS.get(node.name);
        if (members == null) {
            return false;
        }
        var changed = false;
        for (var method : node.methods) {
            if (members.contains(method.name) && (method.access & Opcodes.ACC_PUBLIC) == 0) {
                method.access = (method.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
                changed = true;
                LOGGER.debug("[NeoFobric] Widened method {}#{} to public", node.name.replace('/', '.'), method.name);
            }
        }
        return changed;
    }

    /** {@return whether a Fabric mixin applies to this class} */
    static boolean isMixinTarget(String internalName) {
        return MIXIN_TARGETS.contains(internalName);
    }

    /** {@return whether this class passed through the class tweaker, so its original access is known} */
    static boolean hasOriginalMethodAccess(String internalName) {
        return ORIGINAL_METHOD_ACCESS.containsKey(internalName);
    }

    private static void recordOriginalMethodAccess(ClassNode node) {
        ORIGINAL_METHOD_ACCESS.computeIfAbsent(node.name, key -> {
            var map = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
            for (var method : node.methods) {
                map.put(method.name + method.desc, method.access);
            }
            return map;
        });
    }

    /** {@return whether this class has method visibility waiting to be restored after Mixin} */
    static boolean hasDeferredMethodAccess(String internalName) {
        return DEFERRED_METHOD_ACCESS.containsKey(internalName);
    }

    /**
     * Restores the widened visibility recorded by {@link #deferMethodVisibility}. Runs after Mixin, so
     * the final class is exactly as wide as the access transformer/widener asked for while Mixin's
     * {@code ClassInfo} still saw the original flags.
     */
    static boolean applyDeferredMethodAccess(ClassNode node) {
        // Keep the record: a processor can be asked for the same class more than once (bytecode
        // provider lookups, separate class layers). Removing it on the first pass left every later
        // transform with the original visibility and no widening to restore.
        var deferred = DEFERRED_METHOD_ACCESS.get(node.name);
        if (deferred == null) {
            return false;
        }
        var mask = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE;
        var changed = false;
        for (var method : node.methods) {
            var access = deferred.get(method.name + method.desc);
            if (access != null) {
                method.access = (method.access & ~mask) | (access & mask);
                changed = true;
                LOGGER.debug("[NeoFobric] Restored the widened visibility of {}#{}",
                        node.name.replace('/', '.'), method.name);
            }
        }
        return changed;
    }

    /**
     * Hands every method whose visibility was widened by an access transformer or widener its original
     * flags back, remembering the widened flags for {@link #applyDeferredMethodAccess}.
     *
     * <p>Mixin's {@code ClassInfo} is built from the class file as it exists on disk, not from the node
     * being transformed. A mixin using {@code @ModifyVariable}/{@code @Local} looks the method up in
     * that metadata; when the node says public but ClassInfo says private, the lookup fails and the
     * whole launch dies with {@code LVTGeneratorError}. With the original flags in place during Mixin
     * the lookup succeeds, and the late processor widens the method in the class that is finally loaded.
     *
     * @return whether any method was changed
     */
    static boolean deferMethodVisibility(ClassNode node) {
        var originalAccess = ORIGINAL_METHOD_ACCESS.get(node.name);
        if (originalAccess == null) {
            return false;
        }
        var mask = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE;
        var changed = false;
        for (var method : node.methods) {
            var original = originalAccess.get(method.name + method.desc);
            if (original == null) {
                continue;
            }
            var currentVisibility = method.access & mask;
            var originalVisibility = original & mask;
            if (visibilityRank(currentVisibility) <= visibilityRank(originalVisibility)) {
                continue;
            }
            DEFERRED_METHOD_ACCESS
                    .computeIfAbsent(node.name, key -> new java.util.concurrent.ConcurrentHashMap<>())
                    .put(method.name + method.desc, method.access);
            method.access = (method.access & ~mask) | originalVisibility;
            changed = true;
            LOGGER.debug("[NeoFobric] Deferred the widened visibility of {}#{} until after Mixin",
                    node.name.replace('/', '.'), method.name);
        }
        return changed;
    }

    private static int visibilityRank(int access) {
        if ((access & Opcodes.ACC_PUBLIC) != 0) {
            return 3;
        }
        if ((access & Opcodes.ACC_PROTECTED) != 0) {
            return 2;
        }
        if ((access & Opcodes.ACC_PRIVATE) != 0) {
            return 0;
        }
        return 1;
    }

    /**
     * Makes methods that implement an injected interface public.
     *
     * <p>A class-level method hides an interface's default method of the same signature even when the
     * class-level one is private, and the JVM then refuses to use it because it is not accessible. The
     * interface cannot supply its default either, so the call site dies with {@code AbstractMethodError}
     * naming a method the class appears to have. {@code LivingEntity} arrived with a private
     * {@code self()} shadowing {@code ILivingEntityExtension.self()}.
     *
     * <p>Only methods whose name and parameter types match a method the interface declares are touched,
     * and only to raise their visibility.
     */

    private static final String MOD_CONFIG_TYPE_OWNER = "net/neoforged/fml/config/ModConfig$Type";

    /**
     * Rewrites references to the {@code ModConfig.Type} constants FML 12 renamed: {@code COMMON} became
     * {@code LOCAL} and {@code SERVER} became {@code SYNCED}. The names are one-to-one and carry the same
     * meaning (LOCAL is the common config, SYNCED the server config that is synced to clients), so a mod
     * compiled against the older FML keeps working instead of dying on {@code NoSuchFieldError} at its first
     * config registration - which happens inside the main entrypoint and takes everything the mod registers
     * after it down with it.
     */
    private static boolean rewriteOldModConfigTypeConstants(ClassNode node) {
        var renamed = 0;
        for (var method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            for (var insn : method.instructions) {
                if (insn instanceof FieldInsnNode field && MOD_CONFIG_TYPE_OWNER.equals(field.owner)) {
                    switch (field.name) {
                        case "COMMON" -> {
                            field.name = "LOCAL";
                            renamed++;
                        }
                        case "SERVER" -> {
                            field.name = "SYNCED";
                            renamed++;
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        if (renamed > 0) {
            LOGGER.info("[NeoFobric] Renamed {} old ModConfig.Type constant reference(s) in {}",
                    renamed, node.name.replace('/', '.'));
        }
        return renamed > 0;
    }
}