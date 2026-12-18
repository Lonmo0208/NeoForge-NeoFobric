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

/** Synthesises Fabric duck-interface and accessor members onto transformed classes. */
final class FabricDuckInterfaceSupport {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricDuckInterfaceSupport.class);

    private FabricDuckInterfaceSupport() {}

    static boolean applyDuckFallback(ClassNode node, List<String> interfaces) {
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

    static MethodNode specialImplementation(String iface, ClassNode node, MethodNode method) {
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

    static MethodNode syntheticImplementation(MethodNode method) {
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

    static int parameterSlotCount(int access, String desc) {
        var slots = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (var arg : org.objectweb.asm.Type.getArgumentTypes(desc)) {
            slots += arg.getSize();
        }
        return slots;
    }

    static MethodNode accessorGetter(String owner, String methodName, String methodDesc,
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

    static String inferGetterDesc(String methodName, String fieldDesc) {
        for (var prefix : new String[] { "get", "is" }) {
            if (methodName.length() > prefix.length() && methodName.startsWith(prefix)) {
                return "()" + fieldDesc;
            }
        }
        return null;
    }

    static int returnOpcode(org.objectweb.asm.Type type) {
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

    static int returnOpcode(String fieldDesc) {
        return switch (fieldDesc) {
            case "J" -> Opcodes.LRETURN;
            case "D" -> Opcodes.DRETURN;
            case "F" -> Opcodes.FRETURN;
            case "I", "S", "B", "C", "Z" -> Opcodes.IRETURN;
            default -> Opcodes.ARETURN;
        };
    }

    static String pendingResourceInterface(ClassNode node) {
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

    static String stripGenerics(String name) {
        int bracket = name.indexOf('<');
        return bracket >= 0 ? name.substring(0, bracket) : name;
    }

    static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (var method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        return null;
    }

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
    static boolean injectMissingInterfaces(ClassNode node, List<String> interfaces) {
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
     * Ensures the class declares a public {@code self()} returning its own type, either by widening an
     * existing one or by adding the trivial {@code return (Type) this;}.
     */
    static boolean ensurePublicSelf(ClassNode node, String returnType) {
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
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, returnType));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        method.maxStack = 1;
        method.maxLocals = 1;
        node.methods.add(method);
        LOGGER.info("[NeoFobric] Added public {}.self(){} so its interface default is reachable",
                node.name.replace('/', '.'), desc);
        return true;
    }

    static boolean unshadowInterfaceMethods(ClassNode node, List<String> interfaces) {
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

    /**
     * {@return the {@code name + descriptor} of every method the interface declares, or an empty set
     * when its class file cannot be read}
     *
     * <p>Read from the class file rather than reflection: this runs while classes are being transformed,
     * and loading an interface then can pull in classes that are still being defined.
     */
    static Set<String> interfaceMethodsOf(String iface) {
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

    static boolean dropFinal(ClassNode node) {
        if ((node.access & Opcodes.ACC_FINAL) == 0) {
            return false;
        }
        node.access &= ~Opcodes.ACC_FINAL;
        LOGGER.info("[NeoFobric] Dropped ACC_FINAL from {} so Fabric can extend it",
                node.name.replace('/', '.'));
        return true;
    }

    static boolean stubOut(MethodNode method, ClassNode node) {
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

    static byte[] readFromFabricJars(String internalName) {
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

    static ClassNode readClassNode(byte[] bytes) {
        try {
            var node = new ClassNode();
            new org.objectweb.asm.ClassReader(bytes).accept(node,
                    org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_FRAMES);
            return node;
        } catch (Exception e) {
            return null;
        }
    }

    static final Map<String, List<String>> DUCK_FALLBACKS = new java.util.concurrent.ConcurrentHashMap<>();

    static final Map<String, Map<String, String[]>> ACCESSOR_FIELDS = new java.util.concurrent.ConcurrentHashMap<>();

    static final String FABRIC_RESOURCE_INTERFACE = "net/fabricmc/fabric/api/resource/v1/FabricResource";

    static final Map<String, String> SELF_IMPLEMENTATIONS = Map.of(
            "net/minecraft/world/entity/LivingEntity", "net/minecraft/world/entity/LivingEntity");

    static final Map<String, Set<String>> INTERFACE_METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();

}