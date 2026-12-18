package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetItemStackTooltipInjectionsPassTest {
    private static final String ENTRY = "net/fabricmc/fabric/mixin/item/ItemStackMixin.class";

    private static byte[] splitItemStack() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/minecraft/world/item/ItemStack", null,
                "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PRIVATE, "addDetailsToTooltipComponents", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/ItemStackMixin", null, "java/lang/Object", null);

        var tail = new MethodNode(Opcodes.ACC_PRIVATE, "tailHook", "()V", null, null);
        var tailInject = tail.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        tailInject.visit("method", List.of("addDetailsToTooltip"));
        var tailAt = tailInject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        tailAt.visit("target", "Lnet/minecraft/core/DefaultedRegistry;getKey(Ljava/lang/Object;)Lnet/minecraft/resources/Identifier;");
        tailAt.visitEnd();
        tailInject.visitEnd();
        tail.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(tail);

        var components = new MethodNode(Opcodes.ACC_PRIVATE, "componentsHook", "()V", null, null);
        var componentsInject = components.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        componentsInject.visit("method", List.of("addDetailsToTooltip"));
        var componentsAt = componentsInject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        componentsAt.visit("target", "Lnet/minecraft/world/item/ItemStack;isEmpty()Z");
        componentsAt.visitEnd();
        componentsInject.visitEnd();
        components.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(components);
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsTheTooltipInjectionsAtTheSplitMethods() {
        var target = splitItemStack();
        var out = RetargetItemStackTooltipInjectionsPass.INSTANCE.apply(
                mixinClass(), ENTRY, name -> "net/minecraft/world/item/ItemStack".equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var methods = AsmTestSupport.read(out).methods;
        assertEquals("addDetailsToTooltipTail", methodSelector(methods.get(0)));
        assertEquals("addDetailsToTooltipComponents", methodSelector(methods.get(1)));
    }

    @Test
    void ignoresOtherClasses() {
        assertNull(RetargetItemStackTooltipInjectionsPass.INSTANCE.apply(mixinClass(), "test/Other.class", name -> null));
    }

    private static String methodSelector(MethodNode method) {
        var annotation = method.visibleAnnotations.get(0);
        var value = annotation.values.get(annotation.values.indexOf("method") + 1);
        return value instanceof java.util.List<?> list ? String.valueOf(list.get(0)) : String.valueOf(value);
    }
}
