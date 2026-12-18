package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

class FabricChannelRenamePassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/impl/networking/CommonVersionPayload.class";

    private static byte[] payload(String literal) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Payload", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "channel", "()Ljava/lang/String;", null, null);
        method.instructions.add(new LdcInsnNode(literal));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void renamesTheVersionChannelLiteral() {
        var out = FabricChannelRenamePass.INSTANCE.apply(payload("c:version"), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.get(0);
        var ldc = (LdcInsnNode) method.instructions.getFirst();
        assertEquals("neofobric:version", ldc.cst);
    }

    @Test
    void leavesOtherClassesAndUnchangedPayloadsAlone() {
        var bytes = payload("c:version");
        assertSame(bytes, FabricChannelRenamePass.INSTANCE.apply(bytes, "test/Other.class"));
        var other = payload("c:other");
        assertEquals("c:other", ((LdcInsnNode) AsmTestSupport.read(
                FabricChannelRenamePass.INSTANCE.apply(other, ENTRY)).methods.get(0).instructions.getFirst()).cst);
    }
}
