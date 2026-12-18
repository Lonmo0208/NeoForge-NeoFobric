package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Map;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

public final class RewriteAccessorCallSitesPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(RewriteAccessorCallSitesPass.class);

    private RewriteAccessorCallSitesPass() {}

    public static byte[] apply(byte[] classBytes, Map<String, Map<String, String>> renames, String entryName) {
        if (renames.isEmpty()) {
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
            for (var insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode call)) {
                    continue;
                }
                var plan = renames.get(call.owner);
                if (plan == null) {
                    continue;
                }
                var newName = plan.get(call.name + call.desc);
                if (newName != null) {
                    call.name = newName;
                    changed = true;
                }
            }
        }
        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Moved the call site(s) of a renamed accessor member in {}", entryName);
        return writeClass(node);
    }
}
