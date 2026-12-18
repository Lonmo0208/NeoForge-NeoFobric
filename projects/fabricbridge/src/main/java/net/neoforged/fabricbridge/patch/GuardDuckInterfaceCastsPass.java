package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Set;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.TypeInsnNode;

public final class GuardDuckInterfaceCastsPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardDuckInterfaceCastsPass.class);

    private GuardDuckInterfaceCastsPass() {}

    public static byte[] apply(byte[] classBytes, String entryName, Set<String> jarInterfaces) {
        if (jarInterfaces.isEmpty() || BridgeOptions.system().enabled(BridgeOptions.Option.NO_DUCK_CAST_GUARD)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var guarded = 0;
            for (var method : node.methods) {
                if (method.name.startsWith("<") || !Type.getReturnType(method.desc).equals(Type.VOID_TYPE)) {
                    continue;
                }
                // The catch handler has to exit through the method's void return; a handler that always
                // throws has no valid exit for a skipped invocation. ASM keeps labels and line numbers
                // after the return, so the real instruction is found by skipping those.
                AbstractInsnNode lastReal = null;
                for (var cursor = method.instructions.getLast(); cursor != null; cursor = cursor.getPrevious()) {
                    if (cursor instanceof LabelNode || cursor instanceof FrameNode
                            || cursor instanceof org.objectweb.asm.tree.LineNumberNode) {
                        continue;
                    }
                    lastReal = cursor;
                    break;
                }
                if (!(lastReal instanceof InsnNode last) || last.getOpcode() != Opcodes.RETURN) {
                    continue;
                }
                var hasDuckCast = false;
                for (var insn : method.instructions) {
                    if (insn instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST
                            && jarInterfaces.contains(cast.desc)) {
                        hasDuckCast = true;
                        break;
                    }
                }
                if (!hasDuckCast) {
                    continue;
                }
                var bodyStart = new LabelNode();
                var bodyEnd = new LabelNode();
                var catchEntry = new LabelNode();
                method.instructions.insertBefore(method.instructions.getFirst(), bodyStart);
                method.instructions.insertBefore(last, bodyEnd);
                var catchPath = new InsnList();
                catchPath.add(catchEntry);
                // The handler is entered with the caught exception as the only stack operand.
                catchPath.add(new InsnNode(Opcodes.POP));
                catchPath.add(new InsnNode(Opcodes.RETURN));
                method.instructions.insert(last, catchPath);
                method.tryCatchBlocks.add(new org.objectweb.asm.tree.TryCatchBlockNode(
                        bodyStart, bodyEnd, catchEntry, "java/lang/ClassCastException"));
                guarded++;
            }
            if (guarded == 0) {
                return null;
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String type1, String type2) {
                    if (type1.equals(type2)) {
                        return type1;
                    }
                    // Never load classes here: this runs on the bootstrap layer, outside the game layer.
                    return "java/lang/Object";
                }
            };
            node.accept(writer);
            LOGGER.info("[NeoFobric] Gave {} handler(s) in {} a ClassCastException exit for companions that cannot weave", guarded, entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not guard the duck-interface casts in {}", entryName, t);
            return null;
        }
    }
}
