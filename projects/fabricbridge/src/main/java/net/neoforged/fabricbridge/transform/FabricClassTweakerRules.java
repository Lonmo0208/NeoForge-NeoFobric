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

/** Applies Fabric access-widener rules and transitive injected interfaces to game classes. */
final class FabricClassTweakerRules {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricClassTweakerRules.class);

    private FabricClassTweakerRules() {}

    /**
     * {@return Fabric's class tweaker, or {@code null} when the loader is not reachable} The very same
     * instance is populated by {@code loadClassTweakers()}, so caching it before the rules are read is
     * safe.
     */
    static ClassTweaker fabricClassTweaker() {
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

    static boolean isFabricClassTweakerTarget(String internalName) {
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
    static boolean applyFabricClassTweaker(ClassNode node) {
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

    static FabricAccessRules fabricAccessRules() {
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
    static boolean applyFabricAccessRules(ClassNode node) {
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

    static Map<String, List<String>> transitiveInterfaces() {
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
                                var fileTweaker = ClassTweaker.newInstance();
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

    /**
     * The supertypes of the class being transformed, itself included.
     *
     * <p>The class's own parents come from the node; asking the bytecode provider for the class that is
     * being defined right now would re-enter its transformation, and that is exactly how a data-generation
     * bootstrap turned into "Could not load super class TagAppender" the first time this pass ran.
     */
    static Set<String> supertypes(ClassNode node) {
        var cached = SUPERTYPES.get(node.name);
        if (cached != null) {
            return cached;
        }
        var frozen = ClassTweakerHierarchy.supertypes(node, NeoFobricClassTweakerProcessor::rawClassBytes);
        SUPERTYPES.put(node.name, frozen);
        return frozen;
    }

    static boolean interfaceIsLoadable(String iface) {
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

    static boolean applyTransitiveInjectedInterfaces(ClassNode node) {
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
    static record FabricAccessRules(Set<String> extendableClasses,
            Map<String, Set<String>> mutableFields,
            Map<String, Set<String>> extendableMethods) {
        static final FabricAccessRules EMPTY = new FabricAccessRules(Set.of(), Map.of(), Map.of());

        boolean touches(String internalName) {
            return extendableClasses.contains(internalName) || mutableFields.containsKey(internalName)
                    || extendableMethods.containsKey(internalName);
        }
    }

    static volatile ClassTweaker fabricClassTweaker;

    static volatile net.neoforged.neoforgespi.transformation.BytecodeProvider bytecodeProvider;

    static volatile Map<String, List<String>> transitiveInterfaces;

    static boolean scanningTransitiveInterfaces;

    static volatile FabricAccessRules fabricAccessRules;

    static final Map<String, Set<String>> SUPERTYPES = new java.util.concurrent.ConcurrentHashMap<>();

    static final Set<String> REPORTED_TRANSITIVE = java.util.concurrent.ConcurrentHashMap.newKeySet();

}