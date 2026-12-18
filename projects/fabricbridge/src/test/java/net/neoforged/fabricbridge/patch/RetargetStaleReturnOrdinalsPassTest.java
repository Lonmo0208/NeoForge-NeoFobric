package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

class RetargetStaleReturnOrdinalsPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String MIXIN = "net/example/TargetMixin";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "foo", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(int ordinal) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var method = new MethodNode(Opcodes.ACC_PRIVATE, "hook", "()V", null, null);
        var inject = method.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of("foo"));
        var at = inject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "RETURN");
        at.visit("ordinal", ordinal);
        at.visitEnd();
        inject.visitEnd();
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void liftsAnOrdinalPastEveryReturnOntoTail() {
        var target = targetClass();
        var out = RetargetStaleReturnOrdinalsPass.INSTANCE.apply(
                mixinClass(5), MIXIN + ".class", name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var inject = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        var at = (AnnotationNode) inject.values.get(inject.values.indexOf("at") + 1);
        assertFalse(at.values.contains("ordinal"));
        assertEquals("TAIL", at.values.get(at.values.indexOf("value") + 1));
    }

    @Test
    void leavesValidOrdinalsAndUnresolvableTargetsAlone() {
        var target = targetClass();
        assertNull(RetargetStaleReturnOrdinalsPass.INSTANCE.apply(
                mixinClass(0), MIXIN + ".class", name -> TARGET.equals(name) ? target : null));
        assertNull(RetargetStaleReturnOrdinalsPass.INSTANCE.apply(
                mixinClass(5), MIXIN + ".class", name -> null));
    }
}
