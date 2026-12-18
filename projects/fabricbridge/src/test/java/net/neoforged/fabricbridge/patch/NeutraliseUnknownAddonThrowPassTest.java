package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

class NeutraliseUnknownAddonThrowPassTest {
    private static final String TARGET =
            "net/fabricmc/fabric/mixin/networking/ServerCommonPacketListenerImplMixin";

    private static byte[] targetWithThrow() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handle", "()V", null, null);
        method.instructions.add(new TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"));
        method.instructions.add(new InsnNode(Opcodes.DUP));
        method.instructions.add(new LdcInsnNode("Unknown addon"));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
                "<init>", "(Ljava/lang/String;)V", false));
        method.instructions.add(new InsnNode(Opcodes.ATHROW));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void replacesTheUnknownAddonThrowWithAReturn() {
        var out = NeutraliseUnknownAddonThrowPass.INSTANCE.apply(targetWithThrow(), TARGET + ".class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("handle")).findFirst().orElseThrow();
        var hasLdc = false;
        var hasAthrow = false;
        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LdcInsnNode ldc && "Unknown addon".equals(ldc.cst)) {
                hasLdc = true;
            }
            if (insn.getOpcode() == Opcodes.ATHROW) {
                hasAthrow = true;
            }
        }
        assertFalse(hasLdc, "the Unknown addon string should be gone");
        assertFalse(hasAthrow, "the throw should be replaced");
        assertTrue(method.instructions.toArray()[method.instructions.size() - 1].getOpcode() == Opcodes.RETURN);
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheMessage() {
        assertNull(NeutraliseUnknownAddonThrowPass.INSTANCE.apply(targetWithThrow(), "net/example/Other.class"));
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handle", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        assertNull(NeutraliseUnknownAddonThrowPass.INSTANCE.apply(AsmTestSupport.write(node), TARGET + ".class"));
    }
}
