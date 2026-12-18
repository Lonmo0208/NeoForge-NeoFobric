package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

class InjectContinuityProbePassTest {
    private static final String ENTRY = "test/CtmPropertiesLoader.class";

    private static byte[] loader() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/CtmPropertiesLoader", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadAll",
                "(Lnet/minecraft/server/packs/resources/ResourceManager;)V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void injectsTheLoggerProbeOnlyWhenTheDiagnosticOptionIsSet() {
        var previous = System.getProperty("neofobric.debugContinuity");
        try {
            System.clearProperty("neofobric.debugContinuity");
            assertNull(InjectContinuityProbePass.INSTANCE.apply(loader(), ENTRY));

            System.setProperty("neofobric.debugContinuity", "true");
            var out = InjectContinuityProbePass.INSTANCE.apply(loader(), ENTRY);
            assertNotNull(out);
            AsmTestSupport.assertVerifies(out);
            var first = AsmTestSupport.read(out).methods.get(0).instructions.getFirst();
            org.junit.jupiter.api.Assertions.assertTrue(first instanceof LdcInsnNode ldc && "NeoFobricCTM".equals(ldc.cst));
        } finally {
            if (previous == null) {
                System.clearProperty("neofobric.debugContinuity");
            } else {
                System.setProperty("neofobric.debugContinuity", previous);
            }
        }
    }

    @Test
    void ignoresClassesWithoutAProbePoint() {
        var previous = System.getProperty("neofobric.debugContinuity");
        try {
            System.setProperty("neofobric.debugContinuity", "true");
            assertNull(InjectContinuityProbePass.INSTANCE.apply(loader(), "test/Other.class"));
        } finally {
            if (previous == null) {
                System.clearProperty("neofobric.debugContinuity");
            } else {
                System.setProperty("neofobric.debugContinuity", previous);
            }
        }
    }
}
