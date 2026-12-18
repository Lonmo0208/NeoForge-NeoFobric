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
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PubliciseLambdaOverwritesPass implements BytecodePass {
    public static final PubliciseLambdaOverwritesPass INSTANCE = new PubliciseLambdaOverwritesPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(PubliciseLambdaOverwritesPass.class);

    private PubliciseLambdaOverwritesPass() {}

    @Override
    public String id() {
        return "publicise-lambda-overwrites";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!entryName.endsWith(".class") || !entryName.contains("mixin")) {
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
            if ((method.access & Opcodes.ACC_PRIVATE) == 0
                    || !method.name.startsWith("lambda$")
                    || findAnnotation(method, "Lorg/spongepowered/asm/mixin/Overwrite;") == null) {
                continue;
            }
            method.access = (method.access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
            changed = true;
            LOGGER.info("[NeoFobric] Raised the private lambda overwrite {}#{} to public so the visibility conformance cannot refuse it",
                    node.name.replace('/', '.'), method.name);
        }

        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
