package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class LowerOptionalInjectorPrioritiesPassTest {
    private static final String TARGET = "net/example/Target";

    private static byte[] mixin(Integer priority, boolean optional) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/PolytoneMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        if (priority != null) {
            mixin.visit("priority", priority);
        }
        mixin.visitEnd();
        var method = new MethodNode(Opcodes.ACC_PRIVATE, "hook", "()V", null, null);
        if (optional) {
            var redirect = method.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Redirect;", true);
            redirect.visit("require", 0);
            redirect.visitEnd();
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void demotesMixinWithOnlyOptionalInjectorsToJustBelowDefault() {
        var out = LowerOptionalInjectorPrioritiesPass.INSTANCE.apply(mixin(null, true), "test/Mixin.class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var annotation = AsmTestSupport.read(out).visibleAnnotations.get(0);
        assertEquals("priority", annotation.values.get(annotation.values.size() - 2));
        assertEquals(999, annotation.values.get(annotation.values.size() - 1));

        var declared = LowerOptionalInjectorPrioritiesPass.INSTANCE.apply(mixin(1000, true), "test/Mixin.class");
        assertNotNull(declared);
        var declaredAnnotation = AsmTestSupport.read(declared).visibleAnnotations.get(0);
        assertEquals(999, declaredAnnotation.values.get(declaredAnnotation.values.indexOf("priority") + 1));
    }

    @Test
    void leavesRequiredAndAlreadyLowMixinsAlone() {
        assertNull(LowerOptionalInjectorPrioritiesPass.INSTANCE.apply(mixin(null, false), "test/Mixin.class"));
        assertNull(LowerOptionalInjectorPrioritiesPass.INSTANCE.apply(mixin(500, true), "test/Mixin.class"));
    }
}
