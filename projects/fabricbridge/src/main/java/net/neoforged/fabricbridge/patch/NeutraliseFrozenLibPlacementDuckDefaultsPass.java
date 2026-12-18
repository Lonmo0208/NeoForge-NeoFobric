package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class NeutraliseFrozenLibPlacementDuckDefaultsPass implements BytecodePass {
    public static final NeutraliseFrozenLibPlacementDuckDefaultsPass INSTANCE = new NeutraliseFrozenLibPlacementDuckDefaultsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(NeutraliseFrozenLibPlacementDuckDefaultsPass.class);

    private NeutraliseFrozenLibPlacementDuckDefaultsPass() {}

    @Override
    public String id() {
        return "neutralise-frozenlib-placement-duck-defaults";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (!"net/frozenblock/lib/levelgen/structure/impl/placement/StructureSetAndPlacementInterface"
                .equals(internalName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var patched = 0;
        for (var method : node.methods) {
            var isAdd = ("frozenLib$addGenerationConditions".equals(method.name)
                    || "frozenLib$addExclusions".equals(method.name))
                    && "(Ljava/util/List;)V".equals(method.desc);
            var isGet = "frozenLib$getGenerationConditions".equals(method.name)
                    && "()Ljava/util/List;".equals(method.desc);
            if (!isAdd && !isGet) {
                continue;
            }
            method.instructions.clear();
            if (method.tryCatchBlocks != null) {
                method.tryCatchBlocks.clear();
            }
            method.localVariables = null;
            if (isGet) {
                // List is an interface: the constant has to be an InterfaceMethodref, or the JVM rejects
                // the call with "Method 'java.util.List java.util.List.of()' must be InterfaceMethodref
                // constant" the first time the default is invoked (/locate structure, FrozenLib's
                // generation-condition read).
                method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/List", "of",
                        "()Ljava/util/List;", true));
                method.instructions.add(new InsnNode(Opcodes.ARETURN));
                method.maxStack = 1;
                method.maxLocals = 1;
            } else {
                method.instructions.add(new InsnNode(Opcodes.RETURN));
                method.maxStack = 0;
                method.maxLocals = 2;
            }
            patched++;
        }
        if (patched == 0) {
            return null;
        }
        LOGGER.info("[NeoFobric] Turned {} throwing default(s) of FrozenLib's placement duck interface into"
                + " no-ops - a placement the mixin does not reach (Twilight Forest's landmark grid) now has no"
                + " generation conditions instead of killing the world load", patched);
        return writeClass(node);
    }
}
