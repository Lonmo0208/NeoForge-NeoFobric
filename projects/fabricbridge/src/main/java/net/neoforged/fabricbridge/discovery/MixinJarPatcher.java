/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.discovery;

import net.neoforged.fabricbridge.reflect.Reflect;

import net.neoforged.fabricbridge.config.BridgeOptions;
import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.neoforged.fml.jarcontents.CompositeJarContents;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fabricbridge.transform.MixinHandlerDescriptorFixer;
import net.neoforged.fabricbridge.transform.NeoFobricClassTweakerProcessor;

/**
 * Rewrites the class entries of a Fabric mod jar through an ordered pipeline of compatibility passes.
 *
 * <p>The rewrites have to reach the bytes sponge-mixin reads. FML's mixin service resolves those
 * through {@code ClassLoader.getResourceAsStream}, i.e. straight from the jar entry, and FML's
 * {@code FMLLoader#getBasePaths} only understands its own {@code JarContents} implementations - a
 * custom overlay makes FML abort at startup with "Don't know how to handle ...". Patching the jar
 * entry is therefore the layer that actually works, and it is also what nested jars already get:
 * the locator extracts them into {@code .neofobric/processedMods} before the game layer is built.
 *
 * <p>The ordered pass chains live in {@link MixinPassPlan}: every class runs through the common
 * chain, then either the plain-class chain or the mixin chain. The passes feed one another in that
 * order (annotation realignment before the descriptor fixer, the fixer before the handler wideners,
 * the duck-interface guard last), so the chain is kept declarative and covered by an ordering test.
 * Patching is idempotent: once every handler matches its target the chain reports no change and the
 * jar is left untouched, letting FML's own diagnostics report anything that still cannot resolve.
 */
public final class MixinJarPatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(MixinJarPatcher.class);

    private MixinJarPatcher() {}

    /**
     * Moves Fabric's common-version channel off {@code c:version}.
     *
     * <p>Fabric and NeoForge both run a configuration-phase version handshake. NeoForge uses
     * {@code minecraft:version} while Fabric uses {@code c:version}, and both sides resolve a payload
     * purely by id - so when NeoForge's {@code CommonVersionPayload} reaches Fabric's registered codec
     * the cast fails with {@code ClassCastException: neoforged...CommonVersionPayload cannot be cast to
     * fabric...CommonVersionPayload}, which aborts the connection before a world can load.
     *
     * <p>Renaming the literal keeps Fabric's handshake working and makes the two protocols disjoint:
     * both endpoints of this game are bridged, so the new id is consistent, and a mod that talks to a
     * pure Fabric server is unaffected because retransforming only happens here.
     *
     * @return the class bytes with the literal replaced, or the original when it does not contain it
     */

    private static final String FABRIC_TRANSFER_TRANSACTION_CLASS =
            "net/fabricmc/fabric/api/transfer/v1/transaction/Transaction.class";

    /** The rendering mixin config the 26w14aCp26 gate filters (see RenderingV1Compat). */
    private static final String RENDERING_MIXINS = "fabric-rendering-v1.mixins.json";

    /** Fabric's transaction entry point -> the hook that answers it instead. */
    private static final Map<String, String> FABRIC_TRANSFER_TRANSACTION_BRIDGES = Map.of(
            "openOuter()Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction;", "openOuter",
            "getLifecycle()Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction$Lifecycle;", "lifecycle",
            "getCurrentUnsafe()Lnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;", "currentUnsafe",
            "openNested(Lnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction;",
            "openNested");

    private static final String FABRIC_TRANSFER_HOOKS = "net/neoforged/fabricbridge/FabricTransferHooks";

    /**
     * Fabric's transfer API runs its transactions on a thread-local stack of its own, while NeoForge runs
     * them on {@code net.neoforged.neoforge.transfer.transaction.Transaction}. Two stacks cannot both be
     * right: a Fabric storage rolls back through its transaction's close callbacks and a NeoForge handler
     * through its journals, so a transfer that touches both and then aborts would apply on one side and
     * not the other - duplicating or losing items. The four static entry points of Fabric's
     * {@code Transaction} are therefore rewritten to the bridge's hooks, which hand out Fabric-shaped
     * contexts over NeoForge transactions; everything else in Fabric's transfer API goes through those
     * entry points too ({@code StorageUtil}'s simulate helpers included), so one stack serves both APIs.
     *
     * <p>Nothing else in the Fabric API touches Fabric's own manager: its implementation classes are
     * referenced from this entry point alone, which is what makes the swap complete.
     *
     * @return the class bytes with the entry points routed to the bridge, or null when this is not that class
     */
    /** Where a shaded platform-namespace class of a Fabric jar is moved to. */
    private static final String SHADED_PREFIX = "neofobric/shaded/";

    /**
     * {@return the platform-namespace classes of this jar that have to be shaded, and the name each gets}
     *
     * <p>Some Fabric mods ship their own copy of a {@code net.neoforged} (or old {@code cpw.mods}) class,
     * because they either provide a NeoForge API to Fabric or extend one beyond what this NeoForge has.
     * Those classes cannot stay where they are: the platform owns that namespace, and
     * {@code platformProvidedPackages} hides the copies so the two module layers do not export the same
     * package. For a library that <em>back-ports</em> an API the platform does not have - ForgeConfigAPIPort
     * carries the config API, Fuzs' data extensions carry a whole Fabric port of the data map subsystem -
     * hiding the copy means nobody provides the API at all.
     *
     * <p>So the copies are shaded out of the platform's namespace instead, together with every reference to
     * them (see {@link #remapPlatformNamespaceReferences}), which leaves a self-consistent implementation
     * for the Fabric layer while the platform keeps its own.
     *
     * <p>Only classes the platform does not have at all qualify. That is the back-port case - the library
     * carries an API this NeoForge never got - and it is also the safe line to draw: a jar that ships its
     * own copy of a class the platform <em>does</em> have is reimplementing that API for Fabric, which is
     * what ForgeConfigAPIPort does, and those copies have to keep being shadowed by the platform (with the
     * bridge redirecting the call sites it needs) or the two forks end up half-used and neither works.
     */
    private static Map<String, String> platformNamespaceShadingPlan(ZipFile zip,
            TargetResolver resolver) {
        var plan = new java.util.LinkedHashMap<String, String>();
        var it = zip.entries();
        while (it.hasMoreElements()) {
            var entry = it.nextElement();
            var name = entry.getName();
            if (entry.isDirectory() || !name.endsWith(".class")) {
                continue;
            }
            var internalName = name.substring(0, name.length() - ".class".length());
            if (!internalName.startsWith("net/neoforged/") && !internalName.startsWith("cpw/mods/")) {
                continue;
            }
            if (!resolver.platformClassNames().contains(internalName)) {
                plan.put(internalName, SHADED_PREFIX + internalName);
                continue;
            }
            // The platform does have this class, but the jar's copy may declare more than it - that is how
            // these libraries add their own accessors beside NeoForge's (Fuzs' data extensions extend the
            // registry interfaces with their own data map getters). Their mixins and their code are written
            // against the enhanced copy, so it has to be shaded too; a plain duplicate stays shadowed by the
            // platform, which is what keeps ForgeConfigAPIPort's reimplementation lined up with the redirects.
            try {
                var platformBytes = resolver.platformClassBytes(internalName);
                if (platformBytes != null && platformBytes.length > 0
                        && extendsBeyondPlatform(platformBytes, readEntry(zip, entry))) {
                    plan.put(internalName, SHADED_PREFIX + internalName);
                }
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Could not compare {} with the platform's copy", internalName, t);
            }
        }
        return plan;
    }

    /** {@return whether the jar's copy of a class declares anything the platform's copy does not} */
    private static boolean extendsBeyondPlatform(byte[] platformBytes, byte[] jarBytes) {
        var platform = new ClassNode();
        new ClassReader(platformBytes).accept(platform, ClassReader.SKIP_CODE);
        var jar = new ClassNode();
        new ClassReader(jarBytes).accept(jar, ClassReader.SKIP_CODE);
        for (var method : jar.methods) {
            if (!declaresMethod(platform.methods, method.name, method.desc)) {
                return true;
            }
        }
        for (var field : jar.fields) {
            if (!declaresField(platform.fields, field.name, field.desc)) {
                return true;
            }
        }
        if (jar.superName != null && !jar.superName.equals(platform.superName)) {
            return true;
        }
        for (var iface : jar.interfaces) {
            if (!platform.interfaces.contains(iface)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresMethod(List<MethodNode> methods, String name, String desc) {
        for (var method : methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresField(List<org.objectweb.asm.tree.FieldNode> fields, String name, String desc) {
        for (var field : fields) {
            if (field.name.equals(name) && field.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }

 

    /**
     * Points Fabric's custom-fluid travel wrap at the overload that actually contains the lava call.
     *
     * <p>Fabric's {@code @WrapWithCondition} on {@code travelInLava} names its host with the bare selector
     * {@code travelInFluid}; vanilla 26.1.2 has one such method, but NeoForge split it into a one-argument
     * delegate and the {@code travelInFluid(Vec3, FluidState)} body. A name-only selector resolves to the
     * delegate, where the wrapped call does not exist, so the injection silently did nothing and a modded
     * fluid's own physics (gravity multiplier, slowdown, swim rules) never ran - the entity simply kept
     * vanilla's non-water branch. Naming the two-argument overload puts the wrap back on the live body.
     */
    private static byte[] alignFluidTravelSelector(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/mixin/content/registry/fluid/LivingEntityMixin".equals(entryName.replace(".class", ""))) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var changed = false;
        for (var method : node.methods) {
            for (var annotation : allAnnotationsOf(method)) {
                if ("travelInFluid".equals(readStringValue(annotation, "method"))) {
                    writeStringValue(annotation, "method",
                            "travelInFluid(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/level/material/FluidState;)V");
                    changed = true;
                }
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Pointed Fabric's custom-fluid travel wrap at the two-argument travelInFluid");
        return writer.toByteArray();
    }

    /**
     * Adds the parameter 26.1.2's {@code lambda$load$2} captures in front of Fabric's gametest handler.
     *
     * <p>NeoForge's registry load carries {@code fromResources} into the freeze lambda, so the lambda takes
     * a leading {@code boolean}; Fabric's {@code beforeFreeze} handler was written against a lambda without
     * it. Mixin compares a handler's leading parameters with the target's and rejects the injection
     * ("Invalid descriptor ... Expected (ZLjava/util/List;...) but found (Ljava/util/List;...)"), and the
     * generic widening pass appends trailing parameters only - appending the lambda's last parameter here
     * produced "(List, Map, Void, Void, CallbackInfoReturnable)", which Mixin rejected as well.
     *
     * <p>A leading parameter shifts every local slot by one, so this pass inserts it in the descriptor and
     * moves every variable reference up by one slot. The boolean is not read by the handler: it only gates
     * the test-registry detection in the lambda.
     */
    private static byte[] alignGametestBeforeFreezeHandler(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/mixin/gametest/RegistryDataLoaderMixin".equals(entryName.replace(".class", ""))) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var plainDesc = "(Ljava/util/List;Ljava/util/Map;Ljava/lang/Void;"
                + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V";
        var changed = false;
        for (var method : node.methods) {
            if (!"beforeFreeze".equals(method.name) || !plainDesc.equals(method.desc)) {
                continue;
            }
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode varInsn) {
                    varInsn.var += 1;
                } else if (insn instanceof IincInsnNode iinc) {
                    iinc.var += 1;
                }
            }
            if (method.localVariables != null) {
                for (var local : method.localVariables) {
                    local.index += 1;
                }
            }
            method.desc = "(ZLjava/util/List;Ljava/util/Map;Ljava/lang/Void;"
                    + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V";
            method.signature = null;
            method.maxLocals += 1;
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Gave Fabric's gametest beforeFreeze handler the leading boolean its target captures");
        return writer.toByteArray();
    }

    /**
     * {@return whether NeoForge's ItemStack split its tooltip body into the components/tail methods}
     *
     * <p>26.2 did; 26.1.2 still has the vanilla single method. The two rewrites below exist only for the
     * split shape, and running them against the unsplit method sends Fabric's scan and injections at a
     * method that does not exist ("No addDetailsToTooltip method in ItemStack", and injections that find
     * no target at all).
     */
    private static boolean hasSplitItemStackTooltip(java.util.function.Function<String, byte[]> resolver) {
        var cached = splitItemStackTooltip;
        if (cached != null) {
            return cached;
        }
        var split = false;
        try {
            var bytes = resolver.apply("net/minecraft/world/item/ItemStack");
            if (bytes != null) {
                var node = new ClassNode();
                new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (var method : node.methods) {
                    if ("addDetailsToTooltipComponents".equals(method.name)) {
                        split = true;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not read ItemStack to tell the tooltip shape", t);
        }
        splitItemStackTooltip = split;
        return split;
    }

    private static volatile Boolean splitItemStackTooltip;

    /** Suffix of the realigned copy that the game layer is pointed at instead of the original. */
    public static final String PATCHED_SUFFIX = ".neofobric-realigned.jar";

    /** Subdirectory of the mods folder the bridge keeps its generated copies in. */
    public static final String CACHE_DIR_NAME = ".neofobric";

    /**
     * {@return where the realigned copy of {@code jarPath} is written}
     *
     * <p>A jar sitting at the top level of the mods folder gets its copy under
     * {@code mods/.neofobric/} rather than next to the original. FML's own mods-folder locator lists
     * that folder - top level only, non-recursively - and read a sibling copy as a second mod, which
     * greeted the player with a red
     * "File mods/foo.jar.neofobric-realigned.jar is a Fabric mod and cannot be loaded" warning
     * ({@code IncompatibleModReason.FABRIC}) before the main menu. A subdirectory is not listed, so
     * the copies stay invisible to it. Nested jars already live in the bridge cache directory where
     * nothing scans them, so their copies stay next to them.
     */
    /** The patched copy of a jar lives in the mods folder own cache directory, so the loader never mistakes it for a mod. */
    static Path realignedPath(Path jarPath) {
        var fileName = jarPath.getFileName().toString();
        var parent = jarPath.toAbsolutePath().normalize().getParent();
        Path modsDir;
        try {
            modsDir = FMLPaths.MODSDIR.get().toAbsolutePath().normalize();
        } catch (Throwable t) {
            // Unit tests and tooling can invoke the patcher without an initialized FML environment.
            modsDir = parent;
        }
        if (modsDir.equals(parent)) {
            return modsDir.resolve(CACHE_DIR_NAME).resolve(fileName + PATCHED_SUFFIX);
        }
        return jarPath.resolveSibling(fileName + PATCHED_SUFFIX);
    }

    /**
     * Resolves Mixin target classes for one discovery pass, with the classpath jars held open and
     * results memoized.
     *
     * <p>Every jar patched in a pass resolves the same handful of hot targets (Minecraft,
     * LivingEntity, ...) repeatedly, and the access scan resolves hundreds of classes per jar. Doing
     * that with a fresh {@code JarContents.ofPath} per lookup meant reopening - and re-parsing the
     * central directory of - the same multi-megabyte game jar thousands of times, and a miss fell
     * back to walking the whole mods folder once per lookup. One resolver per pass turns all of that
     * into one open per jar plus a built-once index of the other Fabric jars.
     *
     * <p>Not thread-safe by itself in the sense of coordinate work, but every mutable field is a
     * concurrent collection, so it is safe to share if patching is ever parallelized.
     */
    public static final class TargetResolver implements net.neoforged.fabricbridge.patch.TargetSession, AutoCloseable {
        /** Sentinel for a memoized miss. */
        private static final byte[] MISS = new byte[0];
        private static final int MEMO_ENTRY_LIMIT = 512 * 1024;
        private static final long MEMO_BYTE_BUDGET = 64L * 1024 * 1024;

        private final List<Path> gameContent;
        private final List<Path> extraJars;
        private final Map<Path, JarContents> openJars = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, byte[]> memo = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicLong memoBytes = new java.util.concurrent.atomic.AtomicLong();
        private volatile Map<String, Path> extraIndex;
        private final Map<String, Object> sessionMemo = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> T memo(String key, java.util.function.Supplier<T> loader) {
            var cached = sessionMemo.get(key);
            if (cached != null) {
                return (T) cached;
            }
            var value = java.util.Objects.requireNonNull(loader.get());
            var raced = sessionMemo.putIfAbsent(key, value);
            return (T) (raced != null ? raced : value);
        }
        /** Target class to overwritten method names, read from the FML side's jars once per pass. */
        private volatile Map<String, java.util.Set<String>> platformOverwrites;
        private volatile String modSetStampCache;

        /**
         * @param gameContent classpath entries (directories or jars) that expose the Minecraft classes
         * @param extraJars the Fabric jars of this pass, searched as a fallback for targets that live in
         *            another Fabric mod
         */
        public TargetResolver(List<Path> gameContent, java.util.Collection<Path> extraJars) {
            this.gameContent = List.copyOf(gameContent);
            this.extraJars = List.copyOf(extraJars);
        }

        @Override
        public byte[] apply(String internalName) {
            var cached = memo.get(internalName);
            if (cached != null) {
                return cached == MISS ? null : cached;
            }
            var bytes = load(internalName);
            if (bytes == null) {
                memo.put(internalName, MISS);
            } else if (bytes.length <= MEMO_ENTRY_LIMIT && memoBytes.get() < MEMO_BYTE_BUDGET) {
                memoBytes.addAndGet(bytes.length);
                memo.put(internalName, bytes);
            }
            return bytes;
        }

        /** {@return a key for the whole set of mod jars this pass is running over} */
        String modSetStamp() {
            var cached = modSetStampCache;
            if (cached != null) {
                return cached;
            }
            var builder = new StringBuilder();
            var names = new ArrayList<>(extraJars);
            names.sort(java.util.Comparator.comparing(Path::toString));
            for (var jar : names) {
                try {
                    // The modification time belongs in the key: the accessor-collision plan is global, so
                    // replacing another jar with a same-sized build changes how this one is patched. Size
                    // alone left the cached copy from the previous build in place.
                    builder.append(jar.getFileName()).append(':').append(Files.size(jar)).append(':')
                            .append(Files.getLastModifiedTime(jar).toMillis()).append(';');
                } catch (Throwable t) {
                    builder.append(jar.getFileName()).append(":?;");
                }
            }
            modSetStampCache = builder.toString();
            return modSetStampCache;
        }

        /**
         * {@return a key for the game content this resolver worked against, for the patch cache}
         */
        public String stamp() {
            var cached = contentStamp;
            if (cached != null) {
                return cached;
            }
            var builder = new StringBuilder();
            for (var root : gameContent) {
                try {
                    builder.append(contentEntryStamp(root)).append(',');
                } catch (Throwable t) {
                    builder.append("?,");
                }
            }
            contentStamp = builder.toString();
            return contentStamp;
        }

        private static String contentEntryStamp(Path root) throws IOException {
            if (!Files.isDirectory(root)) {
                return Files.size(root) + ":" + Files.getLastModifiedTime(root).toMillis();
            }
            long total = 0;
            long latest = 0;
            try (var files = Files.walk(root)) {
                for (var file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                    total += Files.size(file);
                    latest = Math.max(latest, Files.getLastModifiedTime(file).toMillis());
                }
            }
            return "exploded:" + total + ":" + latest;
        }

        private volatile String contentStamp;

        /**
         * {@return every class name the platform itself ships}
         *
         * <p>Unlike {@link #apply}, which answers "can this class be resolved from the game content", this is
         * an exact inventory: the shading pass uses it to tell a class the platform really has (which stays
         * the platform's) from one only mods carry.
         */
        public java.util.Set<String> platformClassNames() {
            var known = platformClasses;
            if (known != null) {
                return known;
            }
            var names = new java.util.HashSet<String>();
            for (var root : gameContent) {
                try {
                    if (Files.isDirectory(root)) {
                        try (var walk = Files.walk(root)) {
                            walk.filter(Files::isRegularFile).forEach(file -> {
                                var relative = root.relativize(file).toString().replace('\\', '/');
                                if (relative.endsWith(".class")) {
                                    names.add(relative.substring(0, relative.length() - ".class".length()));
                                }
                            });
                        }
                    } else if (Files.isRegularFile(root)) {
                        try (var contents = JarContents.ofPath(root)) {
                            contents.visitContent((relativePath, resource) -> {
                                if (relativePath.endsWith(".class")) {
                                    names.add(relativePath.substring(0, relativePath.length() - ".class".length()));
                                }
                            });
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.debug("[NeoFobric] Failed to index the classes of {}", root, t);
                }
            }
            platformClasses = names;
            return names;
        }

        private volatile java.util.Set<String> platformClasses;

        /** {@return the platform's own bytes for a class, ignoring the mod jars} */
        public byte[] platformClassBytes(String internalName) {
            return load(internalName);
        }

        private byte[] load(String internalName) {
            var path = internalName + ".class";
            for (var root : gameContent) {
                try {
                    if (Files.isDirectory(root)) {
                        var candidate = root.resolve(path);
                        if (Files.isRegularFile(candidate)) {
                            return Files.readAllBytes(candidate);
                        }
                    } else if (Files.isRegularFile(root)) {
                        var jar = open(root);
                        if (jar != null) {
                            var bytes = jar.readFile(path);
                            if (bytes != null) {
                                return bytes;
                            }
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[NeoFobric] Failed to read {} from {}", path, root, e);
                }
            }

            var owner = extraIndex().get(path);
            if (owner == null) {
                return null;
            }
            var jar = open(owner);
            if (jar == null) {
                return null;
            }
            try {
                return jar.readFile(path);
            } catch (Exception e) {
                return null;
            }
        }

        /** Opens a jar once and keeps it open for the rest of the pass. */
        private JarContents open(Path root) {
            var existing = openJars.get(root);
            if (existing != null) {
                return existing;
            }
            try {
                var created = JarContents.ofPath(root);
                var raced = openJars.putIfAbsent(root, created);
                if (raced != null) {
                    created.close();
                    return raced;
                }
                return created;
            } catch (Exception e) {
                LOGGER.debug("[NeoFobric] Failed to open {} while resolving Mixin targets", root, e);
                return null;
            }
        }

        /**
         * {@return every class entry of the other Fabric jars, indexed once}
         *
         * <p>This replaces the previous per-lookup walk of the mods folder, which opened and probed
         * every jar in it (nested jars included) for each class the game content did not have.
         */
        private Map<String, Path> extraIndex() {
            var index = extraIndex;
            if (index != null) {
                return index;
            }
            synchronized (this) {
                if (extraIndex != null) {
                    return extraIndex;
                }
                var built = new HashMap<String, Path>();
                for (var jarPath : extraJars) {
                    var jar = open(jarPath);
                    if (jar == null) {
                        continue;
                    }
                    try {
                        jar.visitContent((name, resource) -> {
                            if (name.endsWith(".class")) {
                                built.putIfAbsent(name, jarPath);
                            }
                        });
                    } catch (Throwable t) {
                        LOGGER.debug("[NeoFobric] Failed to index {} for Mixin targets", jarPath, t);
                    }
                }
                extraIndex = built;
                return built;
            }
        }

        @Override
        public void close() {
            for (var jar : openJars.values()) {
                try {
                    jar.close();
                } catch (Exception ignored) {
                    // Closing is best effort; the pass is over either way.
                }
            }
            openJars.clear();
        }
    }

    /**
     * @param jarPath the mod jar to inspect
     * @param gameContent classpath entries (directories or jars) that expose the Minecraft classes
     * @return the jar the game layer should load: the original when nothing changed, otherwise a
     *         realigned copy next to it
     */
    public static Path patchJar(Path jarPath, List<Path> gameContent) {
        try (var resolver = new TargetResolver(gameContent, List.of())) {
            return patchJar(jarPath, resolver, Map.of());
        }
    }

    /**
     * @param jarPath the mod jar to inspect
     * @param resolver the shared target resolver of this discovery pass
     * @return the jar the game layer should load: the original when nothing changed, otherwise a
     *         realigned copy next to it
     */
    public static Path patchJar(Path jarPath, TargetResolver resolver) {
        return patchJar(jarPath, resolver, Map.of());
    }

    /**
     * @param jarPath the mod jar to inspect
     * @param resolver the shared target resolver of this discovery pass
     * @param accessorRenames the colliding-accessor renames of the whole pass, see
     *            {@link #scanAccessorCollisions}
     * @return the jar the game layer should load: the original when nothing changed, otherwise a
     *         realigned copy next to it
     */
    /**
     * {@return the members the <em>platform</em> side's mixins overwrite, keyed by target class}
     *
     * <p>The access scan below widens game members for the Fabric side's handlers, and a member some
     * <em>NeoForge</em> mod overwrites privately cannot be widened either - its own {@code @Overwrite} is then
     * refused ("cannot reduce visibility"). The bridge never reads those jars for anything else, so their mixin
     * classes are collected here, once, from the mods folder next to the Fabric jars.
     */
    private static Map<String, java.util.Set<String>> platformOverwrites(Path jarPath, TargetResolver resolver) {
        var cached = resolver.platformOverwrites;
        if (cached != null) {
            return cached;
        }
        // The mods folder itself, not the jar's parent: a nested jar sits under .neofobric/processedMods.
        Path modsDir;
        try {
            modsDir = FMLPaths.MODSDIR.get();
        } catch (Throwable t) {
            modsDir = jarPath.getParent();
        }
        var collected = new ArrayList<byte[]>();
        var jars = 0;
        try (var listing = Files.list(modsDir)) {
            for (var path : (Iterable<Path>) listing::iterator) {
                if (!Files.isRegularFile(path)
                        || !path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                try (var zip = new ZipFile(path.toFile())) {
                    if (zip.getEntry("META-INF/neoforge.mods.toml") == null) {
                        // A Fabric jar: the scan below already sees those, through the locator.
                        continue;
                    }
                    jars++;
                    for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                        var entry = entries.nextElement();
                        var name = entry.getName();
                        if (!name.endsWith(".class") || !name.contains("mixin")) {
                            continue;
                        }
                        try (var in = zip.getInputStream(entry)) {
                            collected.add(in.readAllBytes());
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[NeoFobric] Could not read the mixin classes of {}", path, e);
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not list {} for the platform overwrite check", modsDir, e);
        }
        var overwrites = 0;
        Map<String, java.util.Set<String>> result;
        try {
            result = net.neoforged.fabricbridge.transform.MixinAccessScanner.overwritesOf(collected);
            overwrites = result.values().stream().mapToInt(java.util.Set::size).sum();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not read the FML side's overwrites", t);
            result = Map.of();
        }
        LOGGER.info("[NeoFobric] Read {} mixin class(es) from {} NeoForge jar(s): {} class(es)/{} member(s) are overwritten and stay private",
                collected.size(), jars, result.size(), overwrites);
        if (jars > 0) {
            // Only a real answer is cached: an empty listing (a jar whose parent is not the mods folder) must
            // be retried, or the first nested jar would decide for the whole run.
            resolver.platformOverwrites = result;
        }
        return result;
    }

    public static Path patchJar(Path jarPath, TargetResolver resolver,
            Map<String, Map<String, String>> accessorRenames) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_JAR_PATCHER)) {
            return jarPath;
        }
        var patchedPath = realignedPath(jarPath);
        // Patching is pure bytecode work on one jar, so its result can be kept and reused: the same mod
        // jar, the same game content and the same bridge always produce the same patched copy. Reusing it
        // skips the whole pass - which is the bridge's longest startup phase - and is what makes a restart
        // as fast as the platform's own start. The stamp covers the jar itself, the game content (a
        // platform update changes what has to be patched) and the bridge (a bridge update changes how).
        // Delete the cache directory or pass -Dneofobric.noPatchCache=true to force a rebuild.
        var stamp = PatchCache.patchCacheStamp(jarPath, resolver);
        var cached = PatchCache.readPatchCache(jarPath, stamp);
        if (cached != null) {
            return cached;
        }
        var entries = new ArrayList<String>();
        var patched = new HashMap<String, byte[]>();
        // Every class in this jar. Fabric reaches private Minecraft members from ordinary
        // implementation classes too (ModPackResourcesUtil calls PackMetadataSection.codecForPackType),
        // so the access scan has to look at all of them, not only the mixins.
        var allClasses = new ArrayList<byte[]>();
        // Types this jar's stack map frames mention; the ones that exist nowhere get a stub, see
        // writeFrameTypeStubs.
        var frameStubCandidates = new java.util.HashSet<String>();
        // Mixin classes only, for the rewrites below.
        var mixinClasses = new ArrayList<byte[]>();
        try (var zip = new ZipFile(jarPath.toFile())) {
            // Classes of this jar that live in a platform namespace and have to be shaded out of it, because
            // the platform either has no such API at all or a smaller version of it (see the method).
            // Off by default: the pass shades correctly, but for a jar that is nested inside another mod
            // (Fuzs' data extensions ride inside IllagerInvasion) fabric-loader still unpacks and loads the
            // copy from the parent jar, so the shaded classes never reach the classpath and the mod keeps
            // failing on exactly the class this was meant to provide. Finishing that needs the patched nested
            // jar written back into its parent's realigned copy; until then the feature stays behind this
            // switch so it cannot change the behaviour of packs that work.
            var platformShading = BridgeOptions.system().enabled(BridgeOptions.Option.SHADE_PLATFORM_COPIES)
                    ? platformNamespaceShadingPlan(zip, resolver)
                    : java.util.Map.<String, String>of();
            if (!platformShading.isEmpty()) {
                LOGGER.info("[NeoFobric] Shading {} platform-namespace class(es) of {} - the platform does not provide "
                        + "those (or provides less), so the jar's own copies are kept under {}: {}",
                        platformShading.size(), jarPath.getFileName(), SHADED_PREFIX,
                        platformShading.keySet().stream().limit(4).map(n -> n + " -> " + SHADED_PREFIX + n)
                                .collect(java.util.stream.Collectors.joining(", "))
                                + (platformShading.size() > 4 ? ", ..." : ""));
            }
            // Interfaces declared in this jar. Fabric mods cast objects to their own "access" (duck)
            // interfaces inside mixin handlers, and whether that cast succeeds depends on a companion
            // mixin having woven the interface onto its target - which is never a given here, see
            // guardDuckInterfaceCasts.
            var jarInterfaces = new java.util.HashSet<String>();
            {
                var scan = zip.entries();
                while (scan.hasMoreElements()) {
                    var scanned = scan.nextElement();
                    if (scanned.isDirectory() || !scanned.getName().endsWith(".class")) {
                        continue;
                    }
                    try {
                        var parsed = new ClassNode();
                        new ClassReader(readEntry(zip, scanned)).accept(parsed, 0);
                        if ((parsed.access & Opcodes.ACC_INTERFACE) != 0) {
                            jarInterfaces.add(parsed.name);
                        }
                    } catch (Exception ignored) {
                        // A class that cannot be parsed here contributes no interface; the passes below
                        // report their own, more specific errors for it.
                    }
                }
            }
            var jarContext = new net.neoforged.fabricbridge.patch.PassContext(
                    jarPath, resolver, jarInterfaces, accessorRenames, platformShading, currentEnvironmentName(),
                    allClasses::add,
                    classBytes -> net.neoforged.fabricbridge.patch.FrameTypeStubPlanner.collectFrameTypes(classBytes, frameStubCandidates),
                    (path, content) -> {
                        if (!patched.containsKey(path)) {
                            entries.add(path);
                            patched.put(path, content);
                        }
                    });
            var it = zip.entries();
            while (it.hasMoreElements()) {
                var entry = it.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                if (JarEntryPolicy.shouldDropPartialDefaultFont(jarPath, zip, entry)) {
                    continue;
                }
                entries.add(entry.getName());
                JarEntryPolicy.applyResourceCompat(jarPath, zip, entry, entries, patched);
                JarEntryPolicy.applyShadedTextRewrite(zip, entry, platformShading, patched);
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                var bytes = readEntry(zip, entry);
                var context = jarContext.forEntry(entry.getName());
                var common = MixinPassPlan.COMMON.apply(bytes, context);
                if (context.entryMoved()) {
                    var movedName = context.entryName();
                    patched.put(movedName, common.bytes());
                    entries.add(movedName);
                    entries.remove(entry.getName());
                    continue;
                }
                var commonBytes = common.bytes();
                if (!looksLikeMixinClass(entry.getName())) {
                    var plain = MixinPassPlan.PLAIN.apply(commonBytes, context);
                    if (common.changed() || plain.changed()) {
                        patched.put(entry.getName(), plain.bytes());
                    }
                    continue;
                }
                mixinClasses.add(commonBytes);
                var mixin = MixinPassPlan.MIXIN.apply(commonBytes, context);
                if (common.changed() || mixin.changed()) {
                    patched.put(entry.getName(), mixin.bytes());
                }
            }
        } catch (IOException e) {
            // Returning the original here loaded the mod with none of the rewrites this jar needed - the
            // crash then happened far away (or not at all, as a silently missing feature). Fail the patch;
            // the discovery pass turns collected failures into a startup error with this cause.
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to inspect " + jarPath + " for Mixin handler drift", e);
        }

        // Report any member these mixins reach that this tree keeps private. Fabric covers those with
        // its own access wideners; NeoForge's access transformer covers a different set, and a gap
        // surfaces as an IllegalAccessError while the class loads. Scanning here means the whole set is
        // known after one startup instead of one member per attempt. Failures are never fatal - the
        // worst case is that a gap is reported later, at runtime, as before.
        try {
            var found = net.neoforged.fabricbridge.transform.MixinAccessScanner.findPrivateMembers(allClasses, resolver,
                    platformOverwrites(jarPath, resolver));
            var members = found.values().stream().mapToInt(java.util.Set::size).sum();
            LOGGER.info("[NeoFobric] Access scan of {}: {} classes ({}, mixins), {} class(es)/{} member(s) to widen",
                    jarPath.getFileName(), allClasses.size(), mixinClasses.size(), found.size(), members);
            if (!found.isEmpty()) {
                NeoFobricClassTweakerProcessor.registerWidenedMembers(found);
            }
        } catch (Throwable t) {
            // A registration that fails halfway silently loses every owner the scan found after the
            // throw point - the game then dies with IllegalAccessError far away, or a handler rewrite
            // reads a member that was never widened. Do not continue with a partial scan.
            throw new RuntimeException(
                    "NeoFobric failed to register the access-scan findings of " + jarPath, t);
        }

        // Stubs are a patch too: a jar whose frames mention a type that exists nowhere needs them even
        // when nothing else changed. Generating them after the empty check returned the original jar,
        // and Mixin still failed with "Cannot find class" at frame computation.
        net.neoforged.fabricbridge.patch.FrameTypeStubPlanner.writeFrameTypeStubs(jarPath, resolver, frameStubCandidates, entries, patched);
        if (patched.isEmpty()) {
            // Nothing to realign: drop a stale copy from an earlier run so the game layer goes back
            // to the untouched jar.
            deleteQuietly(patchedPath);
            PatchCache.writePatchCache(jarPath, stamp, false);
            return jarPath;
        }

        // The realigned copy is never written over the original: on Windows the mod jar may still be
        // held open, and replacing a file the game layer is about to read is not worth the risk. The
        // original stays byte-identical for the user, and the copy lives in the bridge's own cache
        // directory (see realignedPath).
        try {
            Files.createDirectories(patchedPath.getParent());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to create the realigned-copy directory for " + jarPath, e);
        }
        // Write to a temporary file and move it into place only once it is complete. Writing the cache
        // copy in place left a truncated jar behind when the process died mid-write, and the stamp from
        // the previous successful run could still name it - the next launch then loaded a broken jar.
        Path temporary;
        try {
            temporary = Files.createTempFile(patchedPath.getParent(), patchedPath.getFileName().toString(), ".tmp");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to create a temporary realigned copy for " + jarPath, e);
        }
        try {
            try (var zip = new ZipFile(jarPath.toFile());
                    var out = new ZipOutputStream(Files.newOutputStream(temporary))) {
            // A patched class no longer matches the digests its manifest carries, and Mixin refuses to apply
            // a mixin whose digest does not check out ("SHA-384 digest error for ...", measured with
            // ferritecore's Fabric build, whose jar lists one for every entry). The signature files describe
            // the unpatched jar as well, so they go too - a patched copy cannot be verified either way.
            var signaturesStale = !patched.isEmpty();
            for (var name : entries) {
                if (signaturesStale && JarEntryPolicy.isSignatureEntry(name)) {
                    continue;
                }
                var entry = zip.getEntry(name);
                var replacement = patched.get(name);
                if (signaturesStale && replacement == null && "META-INF/MANIFEST.MF".equals(name) && entry != null) {
                    replacement = JarEntryPolicy.stripManifestDigests(zip, entry);
                }
                var outEntry = new ZipEntry(name);
                if (entry != null && entry.getMethod() == ZipEntry.STORED && replacement == null) {
                    // Keep stored entries exactly as they are (size and CRC are mandatory then).
                    outEntry.setMethod(ZipEntry.STORED);
                    outEntry.setSize(entry.getSize());
                    outEntry.setCompressedSize(entry.getSize());
                    outEntry.setCrc(entry.getCrc());
                }
                out.putNextEntry(outEntry);
                if (replacement != null) {
                    out.write(replacement);
                } else if (entry != null) {
                    try (var in = zip.getInputStream(entry)) {
                        in.transferTo(out);
                    }
                }
                out.closeEntry();
            }
            }
            try {
                Files.move(temporary, patchedPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException
                    | java.nio.file.FileAlreadyExistsException e) {
                // Some Windows filesystems reject ATOMIC_MOVE when the target exists; a plain replace
                // still completes before the cache stamp is written.
                try {
                    Files.move(temporary, patchedPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AccessDeniedException denied) {
                    patchedPath = moveAside(temporary, patchedPath);
                }
            } catch (java.nio.file.AccessDeniedException denied) {
                // The previous realigned copy is still open somewhere in this process (Windows then
                // refuses to replace it). Writing the fully patched copy next to it keeps the launch
                // going; this is the normal state after a bridge update, when every cache entry is
                // rebuilt at once.
                patchedPath = moveAside(temporary, patchedPath);
            }
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to write the realigned copy of " + jarPath, e);
        }

        for (var name : patched.keySet()) {
            LOGGER.info("[NeoFobric] Realigned Mixin handler(s) in {} of {}", name, jarPath.getFileName());
        }
        if (patchedPath.equals(realignedPath(jarPath))) {
            PatchCache.writePatchCache(jarPath, stamp, true);
        } else {
            // The copy landed beside the canonical path because the previous one is open in this
            // process. Claiming the canonical path is patched would hand the next launch the stale,
            // locked file - the one without this pass output - so no stamp is written and the next
            // launch patches again, when the file is no longer open.
            deleteQuietly(PatchCache.patchCacheFile(jarPath));
        }
        return patchedPath;
    }

    /** The Fabric environment name for this run, or {@code null} when it cannot be told. */
    static String currentEnvironmentName() {
        try {
            return net.neoforged.fabricbridge.FabricBridge.toEnvType(net.neoforged.fml.loading.FMLEnvironment.getDist()).name();
        } catch (Throwable t) {
            return null;
        }
    }

    static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Failed to delete {}", path, e);
        }
    }

    /**
     * Moves a freshly patched jar to a name that is not open, when its canonical cache path is.
     *
     * <p>On Windows a file held open by this process cannot be replaced, and the discovery layer keeps
     * the realigned jars it registered open. A bridge update invalidates every cache entry at once, so
     * the canonical path is locked exactly then. Landing the new copy beside it keeps the launch going;
     * the stale file is replaced by a later launch that starts without it open.
     */
    static Path moveAside(Path temporary, Path target) throws IOException {
        var alternative = target.resolveSibling(target.getFileName() + ".next");
        try {
            Files.move(temporary, alternative, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AccessDeniedException e) {
            alternative = target.resolveSibling(target.getFileName() + "." + System.nanoTime() + ".jar");
            Files.move(temporary, alternative, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        LOGGER.info("[NeoFobric] {} is open in this process; the patched copy landed as {}",
                target.getFileName(), alternative.getFileName());
        return alternative;
    }
    public static void invalidatePatchCache(Path jarPath) {
        PatchCache.invalidatePatchCache(jarPath);
    }

}