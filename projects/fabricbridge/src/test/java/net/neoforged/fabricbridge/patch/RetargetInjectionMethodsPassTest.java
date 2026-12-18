package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetInjectionMethodsPassTest {
    private static final String ENTRY = "net/fabricmc/fabric/mixin/item/AnvilMenuMixin.class";

    private static byte[] mixinClass(String selector) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/AnvilMenuMixin", null, "java/lang/Object", null);
        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "hook", "()V", null, null);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", selector);
        inject.visitEnd();
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(handler);
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsAnvilMenuInjectionsAtTheMovedMethod() {
        var out = RetargetInjectionMethodsPass.INSTANCE.apply(
                mixinClass("createResult"), ENTRY, name -> null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var annotation = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        assertEquals("createResultInternal", annotation.values.get(annotation.values.indexOf("method") + 1));
    }

    @Test
    void ignoresUnlistedClassesAndUnknownSelectors() {
        assertNull(RetargetInjectionMethodsPass.INSTANCE.apply(mixinClass("createResult"), "test/Other.class", name -> null));
        assertNull(RetargetInjectionMethodsPass.INSTANCE.apply(mixinClass("other"), ENTRY, name -> null));
    }
}
