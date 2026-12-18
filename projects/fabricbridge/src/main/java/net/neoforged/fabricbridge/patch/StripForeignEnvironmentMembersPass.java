package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies Fabric's environment stripping at bridge patch time. */
public final class StripForeignEnvironmentMembersPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(StripForeignEnvironmentMembersPass.class);

    private static final String ENVIRONMENT_DESCRIPTOR = "Lnet/fabricmc/api/Environment;";

    private static final String ENVIRONMENT_INTERFACE_DESCRIPTOR = "Lnet/fabricmc/api/EnvironmentInterface;";

    private static final String ENVIRONMENT_INTERFACES_DESCRIPTOR = "Lnet/fabricmc/api/EnvironmentInterfaces;";

    private StripForeignEnvironmentMembersPass() {}

    public static byte[] apply(byte[] classBytes, String entryName, String environment) {
        if (environment == null || !entryName.endsWith(".class")) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        if (declaredForOtherEnvironment(node.visibleAnnotations, environment)
                || declaredForOtherEnvironment(node.invisibleAnnotations, environment)) {
            // Fabric refuses the class outright on the wrong side: FabricTransformer throws
            // "Cannot load class X in environment type Y". The bridge cannot refuse at patch time -
            // the class may never be loaded - so the class carries the same failure into the game and
            // throws it from its initialiser the moment it is really used. Removing only its members,
            // as before, left a hollow class that failed far away with NoSuchMethodError.
            makeUnloadable(node, environment, entryName);
            return writeClass(node);
        }
        var fields = new ArrayList<String>();
        var methods = new ArrayList<String>();
        for (var field : node.fields) {
            if (declaredForOtherEnvironment(field.visibleAnnotations, environment)
                    || declaredForOtherEnvironment(field.invisibleAnnotations, environment)) {
                // name+desc: two fields may share a name with different descriptors after remapping,
                // and Fabric's own stripper keys the initialiser rewrite the same way.
                fields.add(field.name + field.desc);
            }
        }
        for (var method : node.methods) {
            if (declaredForOtherEnvironment(method.visibleAnnotations, environment)
                    || declaredForOtherEnvironment(method.invisibleAnnotations, environment)) {
                methods.add(method.name + method.desc);
            }
        }
        var interfaces = new ArrayList<String>();
        collectForeignEnvironmentInterfaces(node.visibleAnnotations, environment, interfaces);
        collectForeignEnvironmentInterfaces(node.invisibleAnnotations, environment, interfaces);
        if (fields.isEmpty() && methods.isEmpty() && interfaces.isEmpty()) {
            return null;
        }
        node.fields.removeIf(field -> fields.contains(field.name + field.desc));
        node.methods.removeIf(method -> methods.contains(method.name + method.desc));
        if (!interfaces.isEmpty()) {
            node.interfaces.removeAll(interfaces);
        }
        // Fabric's ClassStripper also removes the initialiser stores for a stripped field: leaving the
        // PUTFIELD/PUTSTATIC in <init>/<clinit> makes the class throw NoSuchFieldError the moment it is
        // initialised or constructed. Pop the value (and the receiver for PUTFIELD) instead.
        if (!fields.isEmpty()) {
            var strippedFields = new java.util.HashSet<>(fields);
            for (var method : node.methods) {
                var isClinit = "<clinit>".equals(method.name);
                if (!isClinit && !"<init>".equals(method.name)) {
                    continue;
                }
                for (var insn = method.instructions.getFirst(); insn != null; ) {
                    var next = insn.getNext();
                    if (insn instanceof FieldInsnNode store
                            && store.owner.equals(node.name)
                            && ((isClinit && store.getOpcode() == Opcodes.PUTSTATIC)
                                    || (!isClinit && store.getOpcode() == Opcodes.PUTFIELD))
                            && strippedFields.contains(store.name + store.desc)) {
                        var wide = org.objectweb.asm.Type.getType(store.desc).getSize() == 2;
                        var pop = new InsnNode(wide ? Opcodes.POP2 : Opcodes.POP);
                        method.instructions.set(store, pop);
                        if (store.getOpcode() == Opcodes.PUTFIELD) {
                            method.instructions.insert(pop, new InsnNode(Opcodes.POP));
                        }
                    }
                    insn = next;
                }
            }
        }
        LOGGER.info("[NeoFobric] Stripped {} field(s), {} method(s) and {} interface(s) declared for the {} side in {} - Fabric's loader removes them here too",
                fields.size(), methods.size(), interfaces.size(), environment.equals("CLIENT") ? "server" : "client",
                entryName.replace('/', '.'));
        return writeClass(node);
    }

    private static boolean declaredForOtherEnvironment(List<AnnotationNode> annotations, String environment) {
        if (annotations == null) {
            return false;
        }
        for (var annotation : annotations) {
            if (!ENVIRONMENT_DESCRIPTOR.equals(annotation.desc) || annotation.values == null) {
                continue;
            }
            for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
                if (!"value".equals(annotation.values.get(i))) {
                    continue;
                }
                if (annotation.values.get(i + 1) instanceof String[] enumValue && enumValue.length == 2) {
                    return !environment.equals(enumValue[1]);
                }
            }
        }
        return false;
    }
    private static void collectForeignEnvironmentInterfaces(List<AnnotationNode> annotations, String environment, List<String> out) {
        if (annotations == null) {
            return;
        }
        for (var annotation : annotations) {
            if (annotation.values == null) {
                continue;
            }
            if (ENVIRONMENT_INTERFACES_DESCRIPTOR.equals(annotation.desc)) {
                for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
                    if (!"value".equals(annotation.values.get(i)) || !(annotation.values.get(i + 1) instanceof List<?> nested)) {
                        continue;
                    }
                    for (var entry : nested) {
                        if (entry instanceof AnnotationNode nestedAnnotation) {
                            collectForeignEnvironmentInterfaces(List.of(nestedAnnotation), environment, out);
                        }
                    }
                }
                continue;
            }
            if (!ENVIRONMENT_INTERFACE_DESCRIPTOR.equals(annotation.desc)) {
                continue;
            }
            String itf = null;
            var mismatch = false;
            for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
                var value = annotation.values.get(i + 1);
                if ("value".equals(annotation.values.get(i)) && value instanceof String[] enumValue && enumValue.length == 2) {
                    mismatch = !environment.equals(enumValue[1]);
                } else if ("itf".equals(annotation.values.get(i)) && value instanceof Type type) {
                    itf = type.getInternalName();
                }
            }
            if (mismatch && itf != null) {
                out.add(itf);
            }
        }
    }
    private static void makeUnloadable(ClassNode node, String environment, String entryName) {
        var message = "Cannot load class " + node.name.replace('/', '.') + " in environment type "
                + ("CLIENT".equals(environment) ? "SERVER" : "CLIENT");
        MethodNode clinit = null;
        for (var method : node.methods) {
            if ("<clinit>".equals(method.name)) {
                clinit = method;
                break;
            }
        }
        if (clinit == null) {
            clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            node.methods.add(clinit);
        }
        var thrower = new InsnList();
        thrower.add(new TypeInsnNode(Opcodes.NEW, "java/lang/RuntimeException"));
        thrower.add(new InsnNode(Opcodes.DUP));
        thrower.add(new org.objectweb.asm.tree.LdcInsnNode(message));
        thrower.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>",
                "(Ljava/lang/String;)V", false));
        thrower.add(new InsnNode(Opcodes.ATHROW));
        clinit.instructions.insert(thrower);
        clinit.maxStack = Math.max(clinit.maxStack, 2);
        LOGGER.info("[NeoFobric] {} is declared for the other environment - loading it now fails the way Fabric refuses it",
                entryName.replace('/', '.'));
    }

}
