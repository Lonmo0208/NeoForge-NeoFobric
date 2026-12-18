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

    private static final Map<String, List<String>> DUCK_FALLBACKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Map<String, String[]>> ACCESSOR_FIELDS = new java.util.concurrent.ConcurrentHashMap<>();


    public static void registerAccessorField(String targetInternalName, String methodName,
            String ownerInternalName, String fieldName, String fieldDesc) {
        ACCESSOR_FIELDS.computeIfAbsent(targetInternalName, key -> new java.util.concurrent.ConcurrentHashMap<>())
                .put(methodName, new String[] { fieldName, fieldDesc, ownerInternalName });
    }

    public static void registerDuckFallback(String targetInternalName, List<String> interfaces) {
        DUCK_FALLBACKS.computeIfAbsent(targetInternalName, key -> new java.util.concurrent.CopyOnWriteArrayList<>())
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
    private static final java.util.Set<String> ENUM_EXTENSION_TARGETS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String I_EXTENSIBLE_ENUM = "net/neoforged/fml/common/asm/enumextension/IExtensibleEnum";

    /** Marks a game enum that some Fabric mixin extends, so the marker interface can step aside. */
    public static void registerEnumExtensionTarget(String targetInternalName) {
        if (ENUM_EXTENSION_TARGETS.add(targetInternalName)) {
            LOGGER.info("[NeoFobric] {} is enum-extended by a Fabric mixin; the platform's IExtensibleEnum marker will be dropped from it",
                    targetInternalName.replace('/', '.'));
        }
    }

    private static final String FABRIC_RESOURCE_INTERFACE = "net/fabricmc/fabric/api/resource/v1/FabricResource";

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

    /**
     * Fabric's own access-widener/class-tweaker rules, read out of every mod's {@code accessWidener}
     * file by Fabric's {@code loadClassTweakers()} (called from {@code FabricBridge.bootIfNeeded}).
     *
     * <p>In Fabric these rules are applied by {@code FabricTransformer} while Knot loads a class. The
     * bridge does not use Knot, so nothing applied them here and every mod that widens or un-finals a
     * game class broke: iris declares {@code extendable class net/minecraft/client/OptionInstance}
     * and its {@code ShadowDistanceOption} then died with "cannot inherit from final class", which
     * happens the moment {@code Minecraft} starts.
     *
     * <p>The rules are applied by handing the class to Fabric's own
     * {@link ClassTweaker#createClassVisitor}, so the whole rule language (v1/v2 headers, transitive
     * forms, member access, class access, un-final, injected interfaces, enum extensions) behaves
     * exactly as it does on a Fabric install instead of being re-implemented here.
     */
    private static volatile ClassTweaker fabricClassTweaker;

    /**
     * {@return Fabric's class tweaker, or {@code null} when the loader is not reachable} The very same
     * instance is populated by {@code loadClassTweakers()}, so caching it before the rules are read is
     * safe.
     */
    private static ClassTweaker fabricClassTweaker() {
        var tweaker = fabricClassTweaker;
        if (tweaker != null) {
            return tweaker;
        }
        try {
            tweaker = FabricLoaderImpl.INSTANCE.getClassTweaker();
            fabricClassTweaker = tweaker;
            return tweaker;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isFabricClassTweakerTarget(String internalName) {
        var tweaker = fabricClassTweaker();
        if (tweaker == null) {
            return false;
        }
        try {
            return tweaker.getTargets().contains(internalName);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Hand the class to Fabric's class tweaker and adopt the result.
     *
     * <p>Only access flags, interfaces and (for enum extensions) members are ever changed, so the
     * transformed class is copied back onto the node the pipeline owns; the method bodies and their
     * stack map frames travel through unchanged.
     */
    private static boolean applyFabricClassTweaker(ClassNode node) {
        var tweaker = fabricClassTweaker();
        if (tweaker == null) {
            return false;
        }
        try {
            var output = new ClassNode();
            node.accept(tweaker.createClassVisitor(FabricLoaderImpl.ASM_VERSION, output, null));

            node.version = output.version;
            node.access = output.access;
            node.name = output.name;
            node.signature = output.signature;
            node.superName = output.superName;
            node.interfaces = output.interfaces;
            node.sourceFile = output.sourceFile;
            node.sourceDebug = output.sourceDebug;
            node.module = output.module;
            node.outerClass = output.outerClass;
            node.outerMethod = output.outerMethod;
            node.outerMethodDesc = output.outerMethodDesc;
            node.visibleAnnotations = output.visibleAnnotations;
            node.invisibleAnnotations = output.invisibleAnnotations;
            node.visibleTypeAnnotations = output.visibleTypeAnnotations;
            node.invisibleTypeAnnotations = output.invisibleTypeAnnotations;
            node.attrs = output.attrs;
            node.innerClasses = output.innerClasses;
            node.nestHostClass = output.nestHostClass;
            node.nestMembers = output.nestMembers;
            node.permittedSubclasses = output.permittedSubclasses;
            node.recordComponents = output.recordComponents;
            node.fields = output.fields;
            node.methods = output.methods;

            LOGGER.debug("[NeoFobric] Applied the Fabric class tweaker (access widener rules) to {}",
                    node.name.replace('/', '.'));
            return true;
        } catch (Throwable t) {
            LOGGER.error("[NeoFobric] Failed to apply the Fabric class tweaker to {}", node.name, t);
            return false;
        }
    }

    /** Provider for other classes' bytecode, handed in by FML when the processors are linked. */
    private static volatile net.neoforged.neoforgespi.transformation.BytecodeProvider bytecodeProvider;

    @Override
    public void link(net.neoforged.neoforgespi.transformation.ClassProcessor.LinkContext context) {
        bytecodeProvider = context.bytecodeProvider();
    }

    /**
     * The {@code transitive-inject-interface} pairs of every Fabric jar: target class to the interfaces
     * that must also reach its subclasses.
     *
     * <p>Fabric's class-tweaker library applies an injected interface to the class named in the rule and to
     * nothing else - the propagation down the hierarchy is done by Knot while it loads classes. The bridge
     * hands each class to the same library on its own, so without this pass Create's
     * {@code transitive-inject-interface Container ContainerExtension} left every container that is not
     * {@code Container} itself without the interface, and the mod's casts and {@code instanceof} checks
     * silently degraded. The rules are read straight from the jars because the class-tweaker reader keeps
     * the transitive flag while {@code ClassTweaker#getAllInjectedInterfaces} drops it.
     */
    private static volatile Map<String, List<String>> transitiveInterfaces;

    /** Guards against re-entering the scan from a class load triggered while reading the jars. */
    private static boolean scanningTransitiveInterfaces;

    /**
     * The access half of the same rule files: which classes a mod widener makes extendable, and which
     * members it makes mutable or extendable.
     *
     * <p>Fabric's own tweaker applies these too, but only once fabric-loader has read the mods. The
     * game loads some classes before that point - {@code RegistryDataLoader}, whose
     * {@code SYNCHRONIZED_REGISTRIES} fabric-api's registry sync assigns to from its own class, is
     * loaded during the bootstrap - and a rule that arrives after the class was transformed never
     * applies: the field stayed {@code static final} and the assignment died with
     * {@code IllegalAccessError: Update to static final field ... attempted from a different class},
     * which skipped the entrypoints of every mod that registers a synced dynamic registry (frozenlib,
     * spell_engine, Twilight Forest). Reading the rules out of the jars here makes them independent of
     * that ordering.
     */
    private record FabricAccessRules(Set<String> extendableClasses,
            Map<String, Set<String>> mutableFields,
            Map<String, Set<String>> extendableMethods) {
        static final FabricAccessRules EMPTY = new FabricAccessRules(Set.of(), Map.of(), Map.of());

        boolean touches(String internalName) {
            return extendableClasses.contains(internalName) || mutableFields.containsKey(internalName)
                    || extendableMethods.containsKey(internalName);
        }
    }

    private static volatile FabricAccessRules fabricAccessRules;

    private static FabricAccessRules fabricAccessRules() {
        // The scan below fills both caches; run it once.
        transitiveInterfaces();
        var rules = fabricAccessRules;
        return rules == null ? FabricAccessRules.EMPTY : rules;
    }

    /**
     * Applies the rules read out of the mods' rule files to one class.
     *
     * @return whether the class changed
     */
    private static boolean applyFabricAccessRules(ClassNode node) {
        var rules = fabricAccessRules;
        if (rules == null || !rules.touches(node.name)) {
            return false;
        }
        var changed = false;
        if (rules.extendableClasses().contains(node.name) && (node.access & Opcodes.ACC_FINAL) != 0) {
            node.access &= ~Opcodes.ACC_FINAL;
            changed = true;
        }
        var mutableFields = rules.mutableFields().get(node.name);
        if (mutableFields != null) {
            // Fields declared in an interface are implicitly public static final, and the JVM refuses a
            // class file that says otherwise ("ClassFormatError: Illegal field modifiers in class
            // ...: 0x9" - public static without final). Fabric's own access-widener applier leaves the
            // final flag on interface fields alone for that reason, so a mod's "mutable" rule for one
            // (farmersdelight's recipe types, among others) must not be honoured here either.
            var interfaceNode = (node.access & Opcodes.ACC_INTERFACE) != 0 && (node.access & Opcodes.ACC_ANNOTATION) == 0;
            for (var field : node.fields) {
                if ((field.access & Opcodes.ACC_FINAL) != 0 && mutableFields.contains(field.name + field.desc)) {
                    if (interfaceNode) {
                        LOGGER.debug("[NeoFobric] Leaving {}.{} final - the class is an interface and the JVM"
                                + " requires its fields to be final", node.name.replace('/', '.'), field.name);
                        continue;
                    }
                    field.access &= ~Opcodes.ACC_FINAL;
                    changed = true;
                }
            }
        }
        var extendableMethods = rules.extendableMethods().get(node.name);
        if (extendableMethods != null) {
            for (var method : node.methods) {
                if ((method.access & Opcodes.ACC_FINAL) != 0 && extendableMethods.contains(method.name + method.desc)) {
                    method.access &= ~Opcodes.ACC_FINAL;
                    changed = true;
                }
            }
        }
        if (changed) {
            LOGGER.debug("[NeoFobric] Applied the Fabric access rules to {}", node.name.replace('/', '.'));
        }
        return changed;
    }

    private static Map<String, List<String>> transitiveInterfaces() {
        var pairs = transitiveInterfaces;
        if (pairs != null) {
            return pairs;
        }
        synchronized (NeoFobricClassTweakerProcessor.class) {
            if (transitiveInterfaces != null) {
                return transitiveInterfaces;
            }
            if (scanningTransitiveInterfaces) {
                // A jar read loaded a class through this processor; answer with the safe default and
                // let the outer scan finish.
                return Map.of();
            }
            scanningTransitiveInterfaces = true;
            try {
                var collected = new java.util.HashMap<String, java.util.LinkedHashSet<String>>();
                // The access half of the same files, flattened into the shapes the transform pass looks up.
                var extendableClasses = new java.util.LinkedHashSet<String>();
                var mutableFields = new java.util.HashMap<String, java.util.LinkedHashSet<String>>();
                var extendableMethods = new java.util.HashMap<String, java.util.LinkedHashSet<String>>();
                for (var path : FabricJarRegistry.getPaths()) {
                    try (var jar = JarContents.ofPath(path)) {
                        jar.visitContent((name, resource) -> {
                            if (!name.endsWith(".classtweaker") && !name.endsWith(".accesswidener")) {
                                return;
                            }
                            try (var in = resource.open()) {
                                var bytes = in.readAllBytes();
                                // One tweaker per rule file. The reader binds the namespace its header
                                // declares, and a shared instance rejects every later file that declares a
                                // different one - its rules were dropped at debug level, so a mod set
                                // mixing "named" and "intermediary" files lost whole mods' widenings.
                                var fileTweaker = net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweaker.newInstance();
                                net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweakerReader.create(
                                        net.fabricmc.loader.impl.lib.classtweaker.api.visitor.ClassTweakerVisitor.forward(
                                                fileTweaker,
                                                new net.fabricmc.loader.impl.lib.classtweaker.api.visitor.ClassTweakerVisitor() {
                                                    @Override
                                                    public void visitInjectedInterface(String target, String iface, boolean transitive) {
                                                        if (transitive) {
                                                            collected.computeIfAbsent(target, key -> new java.util.LinkedHashSet<>())
                                                                    .add(ClassTweakerHierarchy.rawInterfaceName(iface));
                                                        }
                                                    }
                                                })).read(bytes);
                                fileTweaker.getAllAccessWideners().forEach((owner, widener) -> {
                                    var classAccess = widener.getClassAccess();
                                    if (classAccess != null && classAccess.isExtendable()) {
                                        extendableClasses.add(owner);
                                    }
                                    widener.getAllFieldAccesses().forEach((triple, access) -> {
                                        if (access.isMutable()) {
                                            mutableFields
                                                    .computeIfAbsent(triple.getOwner(), key -> new java.util.LinkedHashSet<>())
                                                    .add(triple.getName() + triple.getDesc());
                                        }
                                    });
                                    widener.getAllMethodAccesses().forEach((triple, access) -> {
                                        if (access.isExtendable()) {
                                            extendableMethods
                                                    .computeIfAbsent(triple.getOwner(), key -> new java.util.LinkedHashSet<>())
                                                    .add(triple.getName() + triple.getDesc());
                                        }
                                    });
                                });
                            } catch (Throwable t) {
                                // A dropped rule file is a real risk (its mod's widenings never apply), so
                                // this is not debug noise any more.
                                LOGGER.warn("[NeoFobric] Dropped the class tweaker {} of {}",
                                        name, path.getFileName(), t);
                            }
                        });
                    } catch (Throwable t) {
                        LOGGER.debug("[NeoFobric] Could not scan {} for transitive interfaces", path, t);
                    }
                }
                var frozen = new java.util.HashMap<String, List<String>>(collected.size());
                collected.forEach((target, ifaces) -> frozen.put(target, List.copyOf(ifaces)));
                transitiveInterfaces = Map.copyOf(frozen);
                if (!frozen.isEmpty()) {
                    LOGGER.info("[NeoFobric] Transitive interface injections declared by the Fabric jars: {}", frozen);
                }
                var frozenFields = new java.util.HashMap<String, Set<String>>(mutableFields.size());
                mutableFields.forEach((owner, members) -> frozenFields.put(owner, Set.copyOf(members)));
                var frozenMethods = new java.util.HashMap<String, Set<String>>(extendableMethods.size());
                extendableMethods.forEach((owner, members) -> frozenMethods.put(owner, Set.copyOf(members)));
                fabricAccessRules = new FabricAccessRules(Set.copyOf(extendableClasses),
                        Map.copyOf(frozenFields), Map.copyOf(frozenMethods));
                if (!extendableClasses.isEmpty() || !frozenFields.isEmpty() || !frozenMethods.isEmpty()) {
                    LOGGER.info("[NeoFobric] Access rules read from the Fabric jars: {} extendable class(es), "
                            + "{} class(es) with mutable fields, {} class(es) with extendable methods",
                            extendableClasses.size(), frozenFields.size(), frozenMethods.size());
                }
                return transitiveInterfaces;
            } finally {
                scanningTransitiveInterfaces = false;
            }
        }
    }

    /** Every supertype of a class, itself included; empty when the class cannot be read. */
    private static final Map<String, Set<String>> SUPERTYPES = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The supertypes of the class being transformed, itself included.
     *
     * <p>The class's own parents come from the node; asking the bytecode provider for the class that is
     * being defined right now would re-enter its transformation, and that is exactly how a data-generation
     * bootstrap turned into "Could not load super class TagAppender" the first time this pass ran.
     */
    private static Set<String> supertypes(ClassNode node) {
        var cached = SUPERTYPES.get(node.name);
        if (cached != null) {
            return cached;
        }
        var frozen = ClassTweakerHierarchy.supertypes(node, NeoFobricClassTweakerProcessor::rawClassBytes);
        SUPERTYPES.put(node.name, frozen);
        return frozen;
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
    private static byte[] rawClassBytes(String dotName) throws ClassNotFoundException {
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
            } catch (java.io.IOException ignored) {
                // Try the next loader.
            }
        }
        throw new ClassNotFoundException(dotName);
    }

    /** Interfaces already reported, so each transitive rule names one example instead of thousands. */
    private static final Set<String> REPORTED_TRANSITIVE = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Adds each transitive interface to every class that extends or implements its target.
     *
     * <p>Runs for every class once any jar declares a transitive rule; the hierarchy walk is cached per
     * class name, so this is a set lookup for the vast majority of classes.
     */
    /** { whether the loader about to define the class can resolve the interface} */
    private static boolean interfaceIsLoadable(String iface) {
        var name = iface.replace('/', '.');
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
            try {
                Reflect.load(name, loader);
                return true;
            } catch (Throwable notYet) {
                // Try the next one.
            }
        }
        return false;
    }

    private static boolean applyTransitiveInjectedInterfaces(ClassNode node) {
        var pairs = transitiveInterfaces();
        if (pairs.isEmpty()) {
            return false;
        }
        var hierarchy = supertypes(node);
        var changed = false;
        for (var entry : pairs.entrySet()) {
            if (!hierarchy.contains(entry.getKey())) {
                continue;
            }
            for (var iface : entry.getValue()) {
                if (node.name.equals(iface) || node.interfaces.contains(iface)) {
                    continue;
                }
                // The JVM resolves a class's interfaces when it defines it. While the module layer is
                // still being assembled the Fabric class may not be reachable through the loader that
                // defines this one, and adding it then turns a working class into a NoClassDefFoundError
                // that aborts startup (measured: FabricBlockGetter on net.minecraft.world.level.BlockGetter,
                // before the game reaches its window). Skipping the injection keeps the class loadable.
                if (!interfaceIsLoadable(iface)) {
                    if (REPORTED_TRANSITIVE.add("unloadable->" + iface)) {
                        LOGGER.warn("[NeoFobric] Not injecting {} into {} - the interface is not loadable"
                                        + " through the platform loader yet", iface.replace('/', '.'),
                                node.name.replace('/', '.'));
                    }
                    continue;
                }
                node.interfaces.add(iface);
                changed = true;
                if (REPORTED_TRANSITIVE.add("probe->" + iface)) {
                    var pkg = iface.substring(0, iface.lastIndexOf('/')).replace('/', '.');
                    var mod = java.lang.ModuleLayer.boot().findModule("neofobric.fabric.mods");
                    LOGGER.info("[NeoFobric/Probe] adding {} - composite present={} listsPackage={} modules={}",
                            iface, mod.isPresent(), mod.map(m -> m.getPackages().contains(pkg)).orElse(false),
                            java.lang.ModuleLayer.boot().modules().size());
                }
                if (REPORTED_TRANSITIVE.add(entry.getKey() + "->" + iface)) {
                    LOGGER.info("[NeoFobric] Transitive interface {} (from {}) reaches {} - injected",
                            iface.replace('/', '.'), entry.getKey().replace('/', '.'),
                            node.name.replace('/', '.'));
                }
            }
        }
        return changed;
    }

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

    /**
     * Keeps every method's parameter-annotation arrays the same length as its descriptor.
     *
     * <p>ASM indexes those arrays once per descriptor parameter when it serialises the class. A mixin
     * machinery that strips a handler parameter (MixinExtras' sugar bookkeeping) or a widening pass that
     * appends one can leave the array longer than the descriptor, and the write then dies with
     * {@code ArrayIndexOutOfBoundsException: Index 1 out of bounds for length 1} while the game class
     * loads - far away from the injection that caused it. Trimming here is safe: an annotation for a
     * parameter the method no longer has describes nothing.
     */
    private static void sanitizeParameterAnnotations(org.objectweb.asm.tree.ClassNode node) {
        for (var method : node.methods) {
            var argumentCount = org.objectweb.asm.Type.getArgumentTypes(method.desc).length;
            var visible = method.visibleParameterAnnotations;
            var invisible = method.invisibleParameterAnnotations;
            // ASM's MethodNode carries the attribute's num_parameters separately from the array it
            // indexes (visibleAnnotableParameterCount). MixinExtras shortens a sugar handler's
            // descriptor after copying its parameter annotations, and Mixin still merges the handler
            // into the target - leaving e.g. count=2 over an array of 1. MethodWriter then walks past
            // the array and the class write dies with an AIOOBE that names no method at all. Reset the
            // counts to 0 (ASM then derives num_parameters from the array) and fit the arrays to the
            // descriptor, which is the only shape a class file may carry.
            var mismatched = (visible != null && (visible.length != argumentCount || method.visibleAnnotableParameterCount > visible.length))
                    || (invisible != null && (invisible.length != argumentCount || method.invisibleAnnotableParameterCount > invisible.length));
            if (mismatched && REPORTED_PARAMETER_ANNOTATIONS.add(node.name + '#' + method.name + method.desc
                    + '#' + (visible == null ? -1 : visible.length) + '#' + method.visibleAnnotableParameterCount
                    + '#' + (invisible == null ? -1 : invisible.length) + '#' + method.invisibleAnnotableParameterCount)) {
                LOGGER.info("[NeoFobric] Repairing parameter annotations of {}.{}{}: visible={} count={},"
                                + " invisible={} count={}, descriptor arguments={}",
                        node.name.replace('/', '.'), method.name, method.desc,
                        visible == null ? "none" : visible.length, method.visibleAnnotableParameterCount,
                        invisible == null ? "none" : invisible.length, method.invisibleAnnotableParameterCount,
                        argumentCount);
            }
            method.visibleAnnotableParameterCount = 0;
            method.invisibleAnnotableParameterCount = 0;
            method.visibleParameterAnnotations = fit(visible, argumentCount);
            method.invisibleParameterAnnotations = fit(invisible, argumentCount);
        }
    }

    private static final java.util.Set<String> REPORTED_PARAMETER_ANNOTATIONS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** A vanilla static helper NeoForge re-shaped, as the descriptor a Fabric build still calls. */
    private record VanillaShapeShim(String name, String oldDesc, String newFirstArg, String blockStateGetter) {}

    /**
     * Vanilla static helpers whose first parameter NeoForge changed to the block state.
     *
     * <p>A Fabric mod compiled against the vanilla shape emits {@code invokestatic <subclass>.<helper>} with
     * the old descriptor; the JVM resolves it up the superclass chain and finds nothing, so the first tick
     * that reaches the call dies with {@code NoSuchMethodError} - FarmersDelight's Fabric build crashed the
     * integrated server the moment a tomato ticked. Restoring the old shape as an overload that adapts to
     * the new one keeps the mod working without knowing which mod it is.
     */
    private static final Map<String, List<VanillaShapeShim>> VANILLA_SHAPE_SHIMS = Map.of(
            "net/minecraft/world/level/block/CropBlock", List.of(
                    // 26.2/26.3: getGrowthSpeed(Block, BlockGetter, BlockPos) -> (BlockState, ...).
                    new VanillaShapeShim("getGrowthSpeed",
                            "(Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/BlockGetter;"
                                    + "Lnet/minecraft/core/BlockPos;)F",
                            "Lnet/minecraft/world/level/block/state/BlockState;", "defaultBlockState")));

    /**
     * Adds the vanilla-shaped overloads of {@link #VANILLA_SHAPE_SHIMS} to the class that lost them.
     *
     * @return whether a method was added
     */
    private static boolean addVanillaShapeShims(org.objectweb.asm.tree.ClassNode node) {
        var shims = VANILLA_SHAPE_SHIMS.get(node.name);
        if (shims == null) {
            return false;
        }
        var added = false;
        for (var shim : shims) {
            if (findMethod(node, shim.name, shim.oldDesc) != null) {
                continue;
            }
            MethodNode reshaped = null;
            for (var candidate : node.methods) {
                if (!candidate.name.equals(shim.name) || (candidate.access & Opcodes.ACC_STATIC) == 0) {
                    continue;
                }
                var arguments = org.objectweb.asm.Type.getArgumentTypes(candidate.desc);
                if (arguments.length != 3 || !arguments[0].getDescriptor().equals(shim.newFirstArg)) {
                    continue;
                }
                reshaped = candidate;
                break;
            }
            if (reshaped == null) {
                continue;
            }
            var shimMethod = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, shim.name, shim.oldDesc, null, null);
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            shimMethod.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "net/minecraft/world/level/block/Block", shim.blockStateGetter,
                    "()" + shim.newFirstArg, false));
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
            shimMethod.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    node.name, reshaped.name, reshaped.desc, false));
            shimMethod.instructions.add(new InsnNode(returnOpcode(org.objectweb.asm.Type.getReturnType(shim.oldDesc))));
            shimMethod.maxStack = 3;
            shimMethod.maxLocals = 3;
            node.methods.add(shimMethod);
            LOGGER.info("[NeoFobric] Restored {}.{}{} (delegates to the re-shaped {}) for Fabric callers",
                    node.name.replace('/', '.'), shim.name, shim.oldDesc, reshaped.desc);
            added = true;
        }
        return added;
    }

    private static int returnOpcode(org.objectweb.asm.Type type) {
        return switch (type.getSort()) {
            case org.objectweb.asm.Type.VOID -> Opcodes.RETURN;
            case org.objectweb.asm.Type.BOOLEAN, org.objectweb.asm.Type.BYTE, org.objectweb.asm.Type.CHAR,
                    org.objectweb.asm.Type.SHORT, org.objectweb.asm.Type.INT -> Opcodes.IRETURN;
            case org.objectweb.asm.Type.FLOAT -> Opcodes.FRETURN;
            case org.objectweb.asm.Type.LONG -> Opcodes.LRETURN;
            case org.objectweb.asm.Type.DOUBLE -> Opcodes.DRETURN;
            default -> Opcodes.ARETURN;
        };
    }


    /**
     * Drops mixin handler methods that a failed injection left with a shortened descriptor.
     *
     * <p>MixinExtras rewrites a handler's descriptor before it injects - the trailing sugar parameters
     * ({@code @Local}, {@code @Share}, ...) are removed so the injector sees the plain handler - and it
     * restores them in {@code SugarInjector#reSugarHandler} <em>after</em> a successful inject. When the
     * injector throws instead (a generated mixin whose target call is absent: "expected 1 invocation(s)
     * but 0 succeeded"), the restore never runs, and Mixin still merges the handler into the target class:
     * bytes that read the sugar parameters, under a descriptor that no longer has them. The class then
     * fails its own verification when it loads:
     * {@code VerifyError: Bad local variable type ... locals[2] is not assignable to reference type}
     * (measured on the AsyncParticles generated mixins and {@code QuadParticleGroup}).
     *
     * <p>The signal is exact: a method that <em>reads</em> a local slot it never stores, at or beyond its
     * descriptor's parameter slots, can only be a handler whose parameters were taken away. Ordinary
     * bytecode always stores a local before reading it, so nothing else matches. With no call site in the
     * class the method is dead - the injection it belonged to inserted nothing - and dropping it restores
     * the class to what it looked like before that mixin, which is the only state that verifies.
     */
    private static boolean dropStrippedSugarHandlers(org.objectweb.asm.tree.ClassNode node) {
        var referenced = new java.util.HashSet<String>();
        for (var method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call) {
                    if (node.name.equals(call.owner)) {
                        referenced.add(call.name + call.desc);
                    }
                } else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                    // A lambda body is reached through a method handle, not through a call instruction.
                    for (var argument : indy.bsmArgs) {
                        if (argument instanceof org.objectweb.asm.Handle handle && node.name.equals(handle.getOwner())) {
                            referenced.add(handle.getName() + handle.getDesc());
                        }
                    }
                }
            }
        }
        var dropped = false;
        for (var iterator = node.methods.iterator(); iterator.hasNext();) {
            var method = iterator.next();
            if (method.instructions == null || method.instructions.size() == 0) {
                continue;
            }
            var parameterSlots = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (var argument : org.objectweb.asm.Type.getArgumentTypes(method.desc)) {
                parameterSlots += argument.getSize();
            }
            var stored = new java.util.HashSet<Integer>();
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode variable
                        && variable.getOpcode() >= Opcodes.ISTORE && variable.getOpcode() <= Opcodes.ASTORE) {
                    stored.add(variable.var);
                } else if (insn instanceof org.objectweb.asm.tree.IincInsnNode increment) {
                    stored.add(increment.var);
                }
            }
            var lostParameter = -1;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode variable
                        && variable.getOpcode() >= Opcodes.ILOAD && variable.getOpcode() <= Opcodes.ALOAD
                        && variable.var >= parameterSlots && !stored.contains(variable.var)) {
                    lostParameter = Math.max(lostParameter, variable.var);
                }
            }
            if (lostParameter < 0) {
                continue;
            }
            var key = method.name + method.desc;
            if (referenced.contains(key)) {
                // Something still calls it, so removing the method would only move the failure to the
                // call site; leave it and let the class loader name the method if it ever runs.
                LOGGER.warn("[NeoFobric] {}.{}{} reads local {} beyond its parameters and is still called;"
                                + " leaving it in place (a mixin injection failed halfway)",
                        node.name.replace('/', '.'), method.name, method.desc, lostParameter);
                continue;
            }
            LOGGER.info("[NeoFobric] Dropped {} from {} - a failed mixin injection left it reading local {},"
                            + " which its shortened descriptor {} no longer declares",
                    method.name + method.desc, node.name.replace('/', '.'), lostParameter, method.desc);
            iterator.remove();
            dropped = true;
        }
        return dropped;
    }

    private static java.util.List<org.objectweb.asm.tree.AnnotationNode>[] fit(
            java.util.List<org.objectweb.asm.tree.AnnotationNode>[] annotations, int count) {
        if (annotations == null || annotations.length == count) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        var fitted = (java.util.List<org.objectweb.asm.tree.AnnotationNode>[]) new java.util.List<?>[count];
        System.arraycopy(annotations, 0, fitted, 0, Math.min(annotations.length, count));
        return fitted;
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
        boolean repairedMixins = dropStrippedSugarHandlers(context.node());
        sanitizeParameterAnnotations(context.node());
        // NeoForge re-shaped some vanilla static helpers (CropBlock#getGrowthSpeed now takes the crop's
        // BlockState instead of its Block). A Fabric mod compiled against the vanilla shape calls the old
        // descriptor and dies with NoSuchMethodError on the first tick that reaches it; the old shape is
        // restored as an overload that adapts to the new one - see VANILLA_SHAPE_SHIMS.
        boolean shimmedVanillaShapes = addVanillaShapeShims(context.node());
        // Guarded: this runs before every other decision, so anything it throws would abort the whole
        // transformation for this class - which is how a missing interface injection could look like
        // "handlesClass said yes but nothing happened".
        boolean isResourceImpl;
        try {
            isResourceImpl = FABRIC_RESOURCE_INTERFACE.equals(pendingResourceInterface(context.node()));
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] pendingResourceInterface failed for {}", context.node().name, t);
            isResourceImpl = false;
        }
        // One more decision before the early out: a class that inherits from a transitive
        // inject-interface target gets the interface here even though none of the other checks match.
        boolean transitiveChanged = applyTransitiveInjectedInterfaces(context.node());
        // A NeoForge mod built against the older FML still names ModConfig.Type.COMMON/SERVER, which FML 12
        // renamed to LOCAL/SYNCED; the NoSuchFieldError otherwise kills the mod's entrypoint at its first
        // config registration (Twilight Forest Re26, Carry On, Particular, UntitledDuck, YDM's Weapon Master).
        boolean oldConfigConstantsChanged = rewriteOldModConfigTypeConstants(context.node());
        if (!transitiveChanged && !oldConfigConstantsChanged && !DUCK_FALLBACKS.containsKey(context.node().name) && !isResourceImpl
                && !ACCESSOR_FIELDS.containsKey(context.node().name)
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
                && !isFabricClassTweakerTarget(context.node().name)
                && !fabricAccessRules().touches(context.node().name)) {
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
        if (isFabricClassTweakerTarget(node.name) || fabricAccessRules().touches(node.name)) {
            // Our own reading of the rules first: Fabric's tweaker only knows them once fabric-loader
            // has read the mods, and a class the game loads before that point (RegistryDataLoader is
            // one) would keep its `final` and reject the write Fabric's registry sync makes into it.
            changed |= applyFabricAccessRules(node);
            changed |= applyFabricClassTweaker(node);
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
        var duckFallback = DUCK_FALLBACKS.get(context.node().name);
        if (duckFallback != null || ACCESSOR_FIELDS.containsKey(context.node().name)) {
            changed |= applyDuckFallback(node, duckFallback != null ? duckFallback : List.of());
            addedMethods = true;
        }
        if (isResourceImpl && findMethod(node, "getFabricPackSource",
                "()Lnet/minecraft/server/packs/repository/PackSource;") == null) {
            changed |= applyDuckFallback(node, List.of(FABRIC_RESOURCE_INTERFACE));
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
            changed |= dropFinal(node);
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
            changed |= injectMissingInterfaces(node, missing);
        }
        // Whatever the class already declares for those interfaces has to be public, or the JVM will
        // not use it and will not fall back to the interface's default either: a class's own method of
        // the same signature hides the default even when it is private.
        // Also off by default. It matched on name and parameters only, which made it hit synthetic
        // lambdas (lambda$lookupOrThrow$0) as well as the intended methods; ensurePublicSelf below
        // handles the case that actually matters, precisely.
        if (missing != null && BridgeOptions.system().enabled(BridgeOptions.Option.UNSHADOW_INTERFACES)) {
            changed |= unshadowInterfaceMethods(node, node.interfaces);
        }
        if (SELF_IMPLEMENTATIONS.containsKey(node.name)) {
            changed |= ensurePublicSelf(node, SELF_IMPLEMENTATIONS.get(node.name));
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
                changed |= stubOut(method, node);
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

    /** {@return the class file as it was before access transformers, or {@code null} when unreadable} */
    /**
     * Adds the interfaces NeoForge declares for this class but that its runtime tree is missing.
     *
     * <p>In a development run the Minecraft classes come from the access-transformed vanilla jar, which
     * never went through NeoForge's interface-injection build step. The result is an
     * {@code AbstractMethodError} the first time a default method is used - for example ticking a glow
     * squid, which reaches {@code ILivingEntityExtension#canDrownInFluidType} and then the missing
     * {@code self()}. Adding the interface is what the build step would have done; because the interfaces
     * carry default implementations, no method has to be generated.
     *
     * <p>Idempotent: an interface the class already declares is skipped, so a jar that has the injection
     * is unaffected.
     */
    private static boolean injectMissingInterfaces(ClassNode node, List<String> interfaces) {
        var changed = false;
        for (var declared : interfaces) {
            // The declaration carries generics (IRegistryExtension<T>, Comparable<ResourceKey<?>>); the
            // class file needs the raw name. Injecting the parameterised form makes Mixin's ClassInfo
            // lookup miss, and its failure surfaces far away - as a NullPointerException while analysing
            // an unrelated @ModifyExpressionValue.
            var iface = stripGenerics(declared);
            if (!iface.isEmpty() && !node.interfaces.contains(iface)) {
                node.interfaces.add(iface);
                changed = true;
                LOGGER.info("[NeoFobric] Added missing interface {} to {}",
                        iface.replace('/', '.'), node.name.replace('/', '.'));
            }
        }
        return changed;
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
    /**
     * Classes that must expose a public {@code self()}.
     *
     * <p>{@code IEntityExtension} declares {@code self()} as private, and {@code ILivingEntityExtension}
     * overrides it with a default returning the narrowed type. A Fabric mixin on the class calls
     * {@code this.self()}, which Mixin satisfies by materialising the method on the target - privately,
     * because that is how the declaring interface has it. A class-level private method hides the
     * interface default even from the JVM, and is not accessible to the interface's own default methods
     * either, so {@code ILivingEntityExtension.canDrownInFluidType} blew up with
     * {@code AbstractMethodError: GlowSquid does not define or inherit ... self()} the moment a glow
     * squid ticked.
     *
     * <p>Declaring the method public up front leaves the mixin nothing to add and gives the default
     * methods something to reach.
     */
    private static final Map<String, String> SELF_IMPLEMENTATIONS = Map.of(
            "net/minecraft/world/entity/LivingEntity", "net/minecraft/world/entity/LivingEntity");

    /**
     * Ensures the class declares a public {@code self()} returning its own type, either by widening an
     * existing one or by adding the trivial {@code return (Type) this;}.
     */
    private static boolean ensurePublicSelf(ClassNode node, String returnType) {
        var desc = "()L" + returnType + ";";
        for (var method : node.methods) {
            if ("self".equals(method.name) && desc.equals(method.desc)) {
                if ((method.access & Opcodes.ACC_PUBLIC) != 0) {
                    return false;
                }
                method.access = (method.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                        | Opcodes.ACC_PUBLIC;
                LOGGER.info("[NeoFobric] Widened existing {}.self(){} to public", node.name.replace('/', '.'), desc);
                return true;
            }
        }
        // No method yet: add the trivial implementation. Branch-free, so no stack map frame is needed -
        // FML does not recompute frames for what a class processor adds.
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "self", desc, null, null);
        method.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, returnType));
        method.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
        method.maxStack = 1;
        method.maxLocals = 1;
        node.methods.add(method);
        LOGGER.info("[NeoFobric] Added public {}.self(){} so its interface default is reachable",
                node.name.replace('/', '.'), desc);
        return true;
    }

    private static boolean unshadowInterfaceMethods(ClassNode node, List<String> interfaces) {
        var changed = false;
        for (var iface : interfaces) {
            var interfaceMethods = interfaceMethodsOf(iface);
            if (interfaceMethods.isEmpty()) {
                continue;
            }
            for (var method : node.methods) {
                if ((method.access & Opcodes.ACC_PUBLIC) != 0 || (method.access & Opcodes.ACC_PRIVATE) == 0) {
                    continue;
                }
                if (interfaceMethods.contains(method.name + method.desc)) {
                    method.access = (method.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                            | Opcodes.ACC_PUBLIC;
                    changed = true;
                    LOGGER.info("[NeoFobric] Made shadowing {}.{}{} public so its interface default is reachable",
                            node.name.replace('/', '.'), method.name, method.desc);
                }
            }
        }
        return changed;
    }

    /** Cache of interface name to its "name + descriptor" method keys. */
    private static final Map<String, Set<String>> INTERFACE_METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@return the {@code name + descriptor} of every method the interface declares, or an empty set
     * when its class file cannot be read}
     *
     * <p>Read from the class file rather than reflection: this runs while classes are being transformed,
     * and loading an interface then can pull in classes that are still being defined.
     */
    private static Set<String> interfaceMethodsOf(String iface) {
        return INTERFACE_METHODS.computeIfAbsent(iface, key -> {
            try (var in = NeoFobricClassTweakerProcessor.class.getClassLoader()
                    .getResourceAsStream(key + ".class")) {
                if (in == null) {
                    return Set.of();
                }
                var probe = new ClassNode();
                new org.objectweb.asm.ClassReader(in.readAllBytes())
                        .accept(probe, org.objectweb.asm.ClassReader.SKIP_CODE
                                | org.objectweb.asm.ClassReader.SKIP_FRAMES);
                var methods = new java.util.HashSet<String>();
                for (var method : probe.methods) {
                    // "<init>" never comes from an interface, and a static initialiser, a static interface
                    // method or a private interface method is not a method an implementor provides. The
                    // previous check only dropped <init>/<clinit>, so a static interface method could be
                    // synthesised as an instance method on every implementor.
                    if ("<init>".equals(method.name) || "<clinit>".equals(method.name)
                            || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0) {
                        continue;
                    }
                    methods.add(method.name + method.desc);
                }
                return Set.copyOf(methods);
            } catch (Throwable t) {
                return Set.of();
            }
        });
    }

    private static boolean dropFinal(ClassNode node) {
        if ((node.access & Opcodes.ACC_FINAL) == 0) {
            return false;
        }
        node.access &= ~Opcodes.ACC_FINAL;
        LOGGER.info("[NeoFobric] Dropped ACC_FINAL from {} so Fabric can extend it",
                node.name.replace('/', '.'));
        return true;
    }

    private static boolean stubOut(MethodNode method, ClassNode node) {
        var body = new InsnList();
        body.add(new InsnNode(Opcodes.RETURN));
        method.instructions.clear();
        method.tryCatchBlocks = new java.util.ArrayList<>();
        method.localVariables = null;
        method.instructions.add(body);
        method.maxStack = 0;
        method.maxLocals = parameterSlotCount(method.access, method.desc);
        LOGGER.info("[NeoFobric] Suppressed {}{} so Fabric stops sending its own channel packet",
                node.name.replace('/', '.'), method.desc);
        return true;
    }

    private static boolean applyDuckFallback(ClassNode node, List<String> interfaces) {
        var changed = false;

        var recorded = ACCESSOR_FIELDS.get(node.name);
        if (recorded != null) {
            for (var entry : recorded.entrySet()) {
                var methodName = entry.getKey();
                var methodDesc = inferGetterDesc(methodName, entry.getValue()[1]);
                if (methodDesc == null || findMethod(node, methodName, methodDesc) != null) {
                    continue;
                }
                node.methods.add(accessorGetter(entry.getValue()[2], methodName, methodDesc,
                        entry.getValue()[0], entry.getValue()[1]));
                changed = true;
                LOGGER.info("[NeoFobric] Synthesised accessor {}#{} reading field {} of {}",
                        node.name.replace('/', '.'), methodName, entry.getValue()[0], entry.getValue()[2]);
            }
        }

        for (var iface : interfaces) {
            if (!node.interfaces.contains(iface)) {
                node.interfaces.add(iface);
                changed = true;
            }

            var ifaceBytes = readFromFabricJars(iface);
            if (ifaceBytes == null) {
                continue;
            }
            var ifaceNode = readClassNode(ifaceBytes);
            if (ifaceNode == null) {
                continue;
            }
            for (var method : ifaceNode.methods) {
                if ((method.access & Opcodes.ACC_ABSTRACT) == 0 || method.name.equals("<init>")) {
                    continue;
                }
                if (findMethod(node, method.name, method.desc) != null) {
                    continue;
                }
                var real = specialImplementation(iface, node, method);
                node.methods.add(real != null ? real : syntheticImplementation(method));
                changed = true;
            }
        }
        return changed;
    }

    private static MethodNode specialImplementation(String iface, ClassNode node, MethodNode method) {
        if (!FABRIC_RESOURCE_INTERFACE.equals(iface) || !"getFabricPackSource".equals(method.name)) {
            return null;
        }
        if (findMethod(node, "source", "()Lnet/minecraft/server/packs/PackResources;") == null) {
            return null;
        }

        var synthetic = new MethodNode(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                "getFabricPackSource",
                "()Lnet/minecraft/server/packs/repository/PackSource;",
                null, null);
        var body = new InsnList();
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,
                "net/minecraft/server/packs/resources/Resource",
                "source", "()Lnet/minecraft/server/packs/PackResources;", true));
        body.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                "net/fabricmc/fabric/impl/resource/PackSourceTracker",
                "getSource", "(Lnet/minecraft/server/packs/PackResources;)Lnet/minecraft/server/packs/repository/PackSource;",
                false));
        body.add(new InsnNode(Opcodes.ARETURN));
        synthetic.instructions = body;
        synthetic.maxStack = 1;
        synthetic.maxLocals = 1;
        LOGGER.info("[NeoFobric] Synthesised FabricResource#getFabricPackSource for {}", node.name.replace('/', '.'));
        return synthetic;
    }

    private static MethodNode syntheticImplementation(MethodNode method) {
        var synthetic = new MethodNode(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                method.name, method.desc, null, null);
        var body = new InsnList();
        var returnType = org.objectweb.asm.Type.getReturnType(method.desc);
        switch (returnType.getSort()) {
            case org.objectweb.asm.Type.VOID -> body.add(new InsnNode(Opcodes.RETURN));
            case org.objectweb.asm.Type.BOOLEAN, org.objectweb.asm.Type.BYTE,
                    org.objectweb.asm.Type.CHAR, org.objectweb.asm.Type.SHORT,
                    org.objectweb.asm.Type.INT -> {
                body.add(new InsnNode(Opcodes.ICONST_0));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case org.objectweb.asm.Type.LONG -> {
                body.add(new InsnNode(Opcodes.LCONST_0));
                body.add(new InsnNode(Opcodes.LRETURN));
            }
            case org.objectweb.asm.Type.FLOAT -> {
                body.add(new InsnNode(Opcodes.FCONST_0));
                body.add(new InsnNode(Opcodes.FRETURN));
            }
            case org.objectweb.asm.Type.DOUBLE -> {
                body.add(new InsnNode(Opcodes.DCONST_0));
                body.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                body.add(new InsnNode(Opcodes.ACONST_NULL));
                body.add(new InsnNode(Opcodes.ARETURN));
            }
        }
        synthetic.instructions = body;
        synthetic.maxStack = 2;
        synthetic.maxLocals = parameterSlotCount(Opcodes.ACC_PUBLIC, method.desc);
        return synthetic;
    }

    /** {@return the JVM slot count the parameters occupy, including the receiver for instance methods} */
    private static int parameterSlotCount(int access, String desc) {
        var slots = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (var arg : org.objectweb.asm.Type.getArgumentTypes(desc)) {
            slots += arg.getSize();
        }
        return slots;
    }

    private static MethodNode accessorGetter(String owner, String methodName, String methodDesc,
            String fieldName, String fieldDesc) {
        var node = new MethodNode(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                methodName, methodDesc, null, null);
        var body = new InsnList();
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new FieldInsnNode(Opcodes.GETFIELD, owner, fieldName, fieldDesc));
        body.add(new InsnNode(returnOpcode(fieldDesc)));
        node.instructions = body;
        // A long/double getter pushes two stack slots; a fixed maxStack of 1 fails verification for it.
        node.maxStack = Math.max(1, org.objectweb.asm.Type.getType(fieldDesc).getSize());
        node.maxLocals = 1;
        return node;
    }

    private static String inferGetterDesc(String methodName, String fieldDesc) {
        for (var prefix : new String[] { "get", "is" }) {
            if (methodName.length() > prefix.length() && methodName.startsWith(prefix)) {
                return "()" + fieldDesc;
            }
        }
        return null;
    }

    private static int returnOpcode(String fieldDesc) {
        return switch (fieldDesc) {
            case "J" -> Opcodes.LRETURN;
            case "D" -> Opcodes.DRETURN;
            case "F" -> Opcodes.FRETURN;
            case "I", "S", "B", "C", "Z" -> Opcodes.IRETURN;
            default -> Opcodes.ARETURN;
        };
    }

    private static String pendingResourceInterface(ClassNode node) {
        if (node.interfaces == null) {
            return null;
        }
        if (findMethod(node, "source", "()Lnet/minecraft/server/packs/PackResources;") == null) {
            return null;
        }
        for (var iface : node.interfaces) {
            if ("net/minecraft/server/packs/resources/Resource".equals(iface)
                    && !node.interfaces.contains(FABRIC_RESOURCE_INTERFACE)) {
                return FABRIC_RESOURCE_INTERFACE;
            }
        }
        return null;
    }

    private static String stripGenerics(String name) {
        int bracket = name.indexOf('<');
        return bracket >= 0 ? name.substring(0, bracket) : name;
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (var method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        return null;
    }

    private static byte[] readFromFabricJars(String internalName) {
        var path = internalName + ".class";
        for (var entry : FabricJarRegistry.getEntries().entrySet()) {
            try (var jar = JarContents.ofPath(entry.getKey())) {
                var bytes = jar.readFile(path);
                if (bytes != null) {
                    return bytes;
                }
            } catch (IOException e) {
                // try the next jar
            }
        }
        return null;
    }

    private static ClassNode readClassNode(byte[] bytes) {
        try {
            var node = new ClassNode();
            new org.objectweb.asm.ClassReader(bytes).accept(node,
                    org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_FRAMES);
            return node;
        } catch (Exception e) {
            return null;
        }
    }

    private static final String MOD_CONFIG_TYPE_OWNER = "net/neoforged/fml/config/ModConfig$Type";

    /**
     * Rewrites references to the {@code ModConfig.Type} constants FML 12 renamed: {@code COMMON} became
     * {@code LOCAL} and {@code SERVER} became {@code SYNCED}. The names are one-to-one and carry the same
     * meaning (LOCAL is the common config, SYNCED the server config that is synced to clients), so a mod
     * compiled against the older FML keeps working instead of dying on {@code NoSuchFieldError} at its first
     * config registration - which happens inside the main entrypoint and takes everything the mod registers
     * after it down with it.
     */
    private static boolean rewriteOldModConfigTypeConstants(org.objectweb.asm.tree.ClassNode node) {
        var renamed = 0;
        for (var method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            for (var insn : method.instructions) {
                if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field && MOD_CONFIG_TYPE_OWNER.equals(field.owner)) {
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
