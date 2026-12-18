package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class GuardForeignPackOverlayConditionsPassTest {
    private static final String ENTRY = "net/fabricmc/fabric/mixin/resource/conditions/PackMixin.class";

    private static byte[] packMixin(boolean withCalls) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/PackMixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "applyOverlayConditions",
                "(Ljava/util/Collection;Lnet/minecraft/server/packs/metadata/MetadataSectionType;)V", null, null);
        if (withCalls) {
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                    "getMetadataSection",
                    "(Lnet/minecraft/server/packs/metadata/MetadataSectionType;)Ljava/lang/Object;", false));
            method.instructions.add(new InsnNode(Opcodes.POP));
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/List", "copyOf",
                    "(Ljava/util/Collection;)Ljava/util/List;", true));
            method.instructions.add(new InsnNode(Opcodes.POP));
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void redirectsTheMetadataReadAndTheImmutableCopy() {
        var out = GuardForeignPackOverlayConditionsPass.INSTANCE.apply(packMixin(true), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        List<MethodInsnNode> calls = new ArrayList<>();
        for (var insn : AsmTestSupport.read(out).methods.get(0).instructions) {
            if (insn instanceof MethodInsnNode call) {
                calls.add(call);
            }
        }
        assertEquals(2, calls.size());
        assertEquals("net/neoforged/fabricbridge/PackOverlayGuard", calls.get(0).owner);
        assertEquals("getOverlaySection", calls.get(0).name);
        assertEquals(Opcodes.INVOKESTATIC, calls.get(0).getOpcode());
        assertFalse(calls.get(0).itf);
        assertEquals("net/neoforged/fabricbridge/PackOverlayGuard", calls.get(1).owner);
        assertEquals("copyOfOverlays", calls.get(1).name);
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheHandler() {
        assertNull(GuardForeignPackOverlayConditionsPass.INSTANCE.apply(packMixin(true), "test/Other.class"));
        assertNull(GuardForeignPackOverlayConditionsPass.INSTANCE.apply(packMixin(false), ENTRY));
    }
}
