package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import org.objectweb.asm.tree.ClassNode;

public final class RedirectFabricModResourceLookupPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedirectFabricModResourceLookupPass.class);

    private RedirectFabricModResourceLookupPass() {}

    public static byte[] apply(byte[] classBytes, Path jarPath) {
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        var changed = false;
        for (var method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)
                        || call.getOpcode() != Opcodes.INVOKEVIRTUAL) {
                    continue;
                }
                String hook;
                String desc;
                switch (call.owner + "#" + call.name + call.desc) {
                    case "java/lang/ClassLoader#getResources(Ljava/lang/String;)Ljava/util/Enumeration;" -> {
                        hook = "fabricModResources";
                        desc = "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/String;)Ljava/util/Enumeration;";
                    }
                    case "java/lang/ClassLoader#getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;" -> {
                        hook = "fabricModResourceStream";
                        desc = "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/String;)Ljava/io/InputStream;";
                    }
                    case "java/lang/Class#getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;" -> {
                        hook = "fabricModResourceStream";
                        desc = "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Ljava/io/InputStream;";
                    }
                    case "java/lang/Class#getResource(Ljava/lang/String;)Ljava/net/URL;" -> {
                        hook = "fabricModResource";
                        desc = "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;";
                    }
                    default -> {
                        continue;
                    }
                }
                // The receiver and the name are already on the stack; the jar path goes on top of them.
                method.instructions.insertBefore(call, new org.objectweb.asm.tree.LdcInsnNode(jarPath.toString()));
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.owner = "net/neoforged/neoforge/common/FabricResourceHooks";
                call.name = hook;
                call.desc = desc;
                call.itf = false;
                // The rewrite pushes one more reference than the virtual call consumed: at the call the
                // stack now holds (receiver, name, path) where it held (receiver, name) before, and the
                // static call replaces all three. maxStack must grow by at least that one slot. Raised
                // here directly: it is exact, offline, and keeps this pass from relying on the writer's
                // frame machinery. Raising per rewrite can overshoot when one method rewrites twice; a
                // larger maxStack than needed is always legal.
                method.maxStack += 1;
                changed = true;
            }
        }

        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed the resource lookups in {} at FabricResourceHooks", jarPath.getFileName());
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
