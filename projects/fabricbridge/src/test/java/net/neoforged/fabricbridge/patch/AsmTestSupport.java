package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/** Shared ASM helpers for pass unit tests. */
public final class AsmTestSupport {
    private AsmTestSupport() {}

    public static ClassNode read(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    public static byte[] write(ClassNode node) {
        var writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * Checks that every concrete method passes ASM's stack/local type analysis. This catches the
     * "VerifyError later in the game" class of bug without needing the Minecraft class hierarchy.
     */
    public static void assertVerifies(byte[] bytes) {
        var node = read(bytes);
        for (var method : node.methods) {
            if ((method.access & Opcodes.ACC_ABSTRACT) != 0 || method.instructions == null
                    || method.instructions.size() == 0) {
                continue;
            }
            assertNotNull(analyze(node, method), "analysis returned no result");
        }
    }

    private static Object analyze(ClassNode owner, MethodNode method) {
        try {
            var result = new Analyzer<>(new BasicVerifier()).analyze(owner.name, method);
            assertNotNull(result, () -> "analysis failed for " + owner.name + "#" + method.name + method.desc);
            return result;
        } catch (Exception e) {
            throw new AssertionError("bytecode failed analysis for " + owner.name + "#" + method.name + method.desc, e);
        }
    }
}
