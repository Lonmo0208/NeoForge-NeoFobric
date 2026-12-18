package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class StripCollidingDuckMembersPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/item/DataComponentMapBuilderMixin.class";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/DataComponentMapBuilderMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var get = new MethodNode(Opcodes.ACC_PUBLIC, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        get.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        get.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(get);
        var keep = new MethodNode(Opcodes.ACC_PUBLIC, "keep", "()V", null, null);
        keep.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(keep);
        return AsmTestSupport.write(node);
    }

    @Test
    void removesOnlyTheCollidingCandidateMethods() {
        var target = targetClass();
        var out = StripCollidingDuckMembersPass.INSTANCE.apply(
                mixinClass(), ENTRY, name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var names = AsmTestSupport.read(out).methods.stream().map(m -> m.name).toList();
        assertFalse(names.contains("get"));
        assertTrue(names.contains("keep"));
    }

    @Test
    void ignoresUnlistedEntriesAndMissingTargets() {
        assertNull(StripCollidingDuckMembersPass.INSTANCE.apply(mixinClass(), "test/Other.class", name -> null));
        assertNull(StripCollidingDuckMembersPass.INSTANCE.apply(mixinClass(), ENTRY, name -> null));
    }
}
