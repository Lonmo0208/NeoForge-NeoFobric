package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class GuardGametestBlitPassTest {
    private static byte[] wrapper(String name, String desc) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        var ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        ctor.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(ctor);
        var blit = new MethodNode(Opcodes.ACC_PRIVATE, "blitFrameBuffer", desc, null, null);
        if (desc.endsWith(")V")) {
            blit.instructions.add(new InsnNode(Opcodes.RETURN));
        } else {
            blit.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            blit.instructions.add(new InsnNode(Opcodes.ARETURN));
        }
        node.methods.add(blit);
        return AsmTestSupport.write(node);
    }

    @Test
    void guardsOpenGlVoidBlit() {
        var name = "net/fabricmc/fabric/mixin/client/gametest/input/GlCommandEncoderMixin";
        var out = GuardGametestBlitPass.INSTANCE.apply(wrapper(name, "(I)V"), name + ".class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("blitFrameBuffer")).findFirst().orElseThrow();
        var insns = method.instructions.toArray();
        assertTrue(insns[0] instanceof MethodInsnNode call && call.name.equals("getInstance"));
        assertTrue(insns[1] instanceof FieldInsnNode field && field.name.equals("gameRenderer"));
        assertTrue(insns[2] instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNONNULL);
        assertEquals(Opcodes.RETURN, insns[3].getOpcode());
    }

    @Test
    void guardsVulkanObjectReturningBlitWithNullReturn() {
        var name = "net/fabricmc/fabric/mixin/client/gametest/input/VulkanGpuSurfaceMixin";
        var desc = "()Lorg/lwjgl/vulkan/VkImageBlit$Buffer;";
        var out = GuardGametestBlitPass.INSTANCE.apply(wrapper(name, desc), name + ".class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("blitFrameBuffer")).findFirst().orElseThrow();
        var insns = method.instructions.toArray();
        assertTrue(insns[2] instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNONNULL);
        assertEquals(Opcodes.ACONST_NULL, insns[3].getOpcode());
        assertEquals(Opcodes.ARETURN, insns[4].getOpcode());
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheHandler() {
        var other = "net/example/OtherMixin";
        assertNull(GuardGametestBlitPass.INSTANCE.apply(wrapper(other, "(I)V"), other + ".class"));
        assertEquals(null, GuardGametestBlitPass.INSTANCE.apply(new byte[] {1, 2, 3}, "x.class"));
    }
}
