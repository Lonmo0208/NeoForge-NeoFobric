package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class RedirectFabricBlockStateModelTypesPassTest {
    private static byte[] registrant(boolean withRegister) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Registrant", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "register",
                "(Lnet/minecraft/resources/Identifier;Lcom/mojang/serialization/MapCodec;)V", null, null);
        if (withRegister) {
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "net/fabricmc/fabric/api/client/model/loading/v1/CustomUnbakedBlockStateModel", "register",
                    "(Lnet/minecraft/resources/Identifier;Lcom/mojang/serialization/MapCodec;)V", true));
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void redirectsTheModelTypeRegistrationCall() {
        var out = RedirectFabricBlockStateModelTypesPass.INSTANCE.apply(registrant(true), "test/Any.class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var call = (MethodInsnNode) AsmTestSupport.read(out).methods.get(0).instructions.get(2);
        assertEquals("net/neoforged/neoforge/client/model/block/BlockStateModelHooks", call.owner);
        assertEquals("registerFabricModelType", call.name);
        assertFalse(call.itf);
    }

    @Test
    void ignoresClassesWithoutTheRegistrationCall() {
        assertNull(RedirectFabricBlockStateModelTypesPass.INSTANCE.apply(registrant(false), "test/Any.class"));
    }
}
