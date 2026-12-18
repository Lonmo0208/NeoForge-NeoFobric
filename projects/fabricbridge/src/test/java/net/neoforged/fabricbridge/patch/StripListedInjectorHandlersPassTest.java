package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class StripListedInjectorHandlersPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/item/AbstractFurnaceBlockEntityMixin.class";
    private static final String INTERNAL =
            "net/fabricmc/fabric/mixin/item/AbstractFurnaceBlockEntityMixin";

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
        var ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        ctor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
                Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        ctor.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(ctor);
        var listed = new MethodNode(Opcodes.ACC_PRIVATE, "getCraftingRemainder", "()V", null, null);
        listed.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(listed);
        var keep = new MethodNode(Opcodes.ACC_PRIVATE, "keepMe", "()V", null, null);
        keep.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(keep);
        return AsmTestSupport.write(node);
    }

    @Test
    void removesOnlyAllowListedHandlers() {
        var out = StripListedInjectorHandlersPass.INSTANCE.apply(mixinClass(), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var names = AsmTestSupport.read(out).methods.stream().map(m -> m.name).toList();
        assertFalse(names.contains("getCraftingRemainder"));
        assertTrue(names.contains("keepMe"));
    }

    @Test
    void ignoresUnlistedClassesAndClassesWithoutListedHandlers() {
        assertNull(StripListedInjectorHandlersPass.INSTANCE.apply(mixinClass(), "test/Other.class"));
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "other", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        assertNull(StripListedInjectorHandlersPass.INSTANCE.apply(AsmTestSupport.write(node), ENTRY));
    }
}
