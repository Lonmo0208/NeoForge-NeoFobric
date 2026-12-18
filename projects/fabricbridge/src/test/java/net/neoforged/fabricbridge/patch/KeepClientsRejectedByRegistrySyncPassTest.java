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

class KeepClientsRejectedByRegistrySyncPassTest {
    private static final String ENTRY = "net/fabricmc/fabric/impl/registry/sync/RegistrySyncManager.class";
    private static final String LISTENER = "net/minecraft/server/network/ServerConfigurationPacketListenerImpl";
    private static final String COMPONENT = "net/minecraft/network/chat/Component";

    private static byte[] manager(boolean withDisconnect) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Sync", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "configure", "("
                + "L" + LISTENER + ";L" + COMPONENT + ";)V", null, null);
        if (withDisconnect) {
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, LISTENER,
                    "disconnect", "(L" + COMPONENT + ";)V", false));
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void redirectsTheDisconnectCallToTheKeepHook() {
        var out = KeepClientsRejectedByRegistrySyncPass.INSTANCE.apply(manager(true), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var call = (MethodInsnNode) AsmTestSupport.read(out).methods.get(0).instructions.get(2);
        assertEquals(Opcodes.INVOKESTATIC, call.getOpcode());
        assertEquals("net/neoforged/neoforge/network/registration/FabricRegistrySyncHooks", call.owner);
        assertEquals("keepInsteadOfDisconnecting", call.name);
        assertEquals("(L" + LISTENER + ";L" + COMPONENT + ";)V", call.desc);
        assertFalse(call.itf);
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheDisconnect() {
        assertNull(KeepClientsRejectedByRegistrySyncPass.INSTANCE.apply(manager(true), "test/Other.class"));
        assertNull(KeepClientsRejectedByRegistrySyncPass.INSTANCE.apply(manager(false), ENTRY));
    }
}
