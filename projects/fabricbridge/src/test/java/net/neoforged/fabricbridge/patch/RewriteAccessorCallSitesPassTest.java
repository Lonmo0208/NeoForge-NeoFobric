package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class RewriteAccessorCallSitesPassTest {
    private static byte[] caller() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Caller", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call", "()V", null, null);
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "test/Target", "foo", "()V", false));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void renamesAccessorCallSitesAccordingToThePlan() {
        var out = RewriteAccessorCallSitesPass.apply(caller(),
                Map.of("test/Target", Map.of("foo()V", "neofobric$foo")), "test/Caller.class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var call = (MethodInsnNode) AsmTestSupport.read(out).methods.get(0).instructions.getFirst();
        assertEquals("neofobric$foo", call.name);
    }

    @Test
    void ignoresEmptyPlansAndUnlistedOwners() {
        assertNull(RewriteAccessorCallSitesPass.apply(caller(), Map.of(), "test/Caller.class"));
        assertNull(RewriteAccessorCallSitesPass.apply(caller(),
                Map.of("test/Other", Map.of("foo()V", "neofobric$foo")), "test/Caller.class"));
    }
}
