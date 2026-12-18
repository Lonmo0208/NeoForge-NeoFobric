package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetItemStackDamageHookPassTest {
    private static final String ENTRY = "net/fabricmc/fabric/mixin/item/ItemStackMixin.class";
    private static final String PLAYER =
            "Lnet/minecraft/world/entity/LivingEntity;hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/item/ItemStack;)V";
    private static final String ENTITY =
            "Lnet/minecraft/world/entity/LivingEntity;hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;)V";

    private static byte[] mixinClass(String target) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/ItemStackMixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "hook",
                "(Lnet/minecraft/server/level/ServerPlayer;)V", null, null);
        if (target != null) {
            var annotation = method.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/ModifyVariable;", true);
            var at = annotation.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
            at.visit("value", "INVOKE");
            at.visit("target", target);
            at.visitEnd();
            annotation.visitEnd();
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsTheDamageHookAtTheLivingEntityOverload() {
        var out = RetargetItemStackDamageHookPass.INSTANCE.apply(mixinClass(PLAYER), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.get(0);
        assertEquals("(Lnet/minecraft/world/entity/LivingEntity;)V", method.desc);
        var annotation = method.visibleAnnotations.get(0);
        var at = (org.objectweb.asm.tree.AnnotationNode) annotation.values.get(1);
        assertEquals(ENTITY, at.values.get(3));
    }

    @Test
    void ignoresOtherClassesAndNonMatchingTargets() {
        assertNull(RetargetItemStackDamageHookPass.INSTANCE.apply(mixinClass(PLAYER), "test/Other.class"));
        assertNull(RetargetItemStackDamageHookPass.INSTANCE.apply(
                mixinClass("Ljava/lang/Object;toString()Ljava/lang/String;"), ENTRY));
        assertNull(RetargetItemStackDamageHookPass.INSTANCE.apply(mixinClass(null), ENTRY));
    }
}
