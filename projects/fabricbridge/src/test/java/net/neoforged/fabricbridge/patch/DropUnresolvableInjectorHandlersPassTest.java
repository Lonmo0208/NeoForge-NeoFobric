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

class DropUnresolvableInjectorHandlersPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String MIXIN = "net/example/mixin/TargetMixin.class";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "present", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/TargetMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        for (var selector : List.of("present", "absent")) {
            var handler = new MethodNode(Opcodes.ACC_PRIVATE, "on" + selector, "()V", null, null);
            var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
            inject.visit("method", List.of(selector));
            inject.visitEnd();
            handler.instructions.add(new InsnNode(Opcodes.RETURN));
            node.methods.add(handler);
        }
        return AsmTestSupport.write(node);
    }

    @Test
    void dropsOnlyHandlersWhoseTargetMethodIsAbsent() {
        var target = targetClass();
        var out = DropUnresolvableInjectorHandlersPass.INSTANCE.apply(
                mixinClass(), MIXIN, name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var names = AsmTestSupport.read(out).methods.stream().map(m -> m.name).toList();
        assertTrue(names.contains("onpresent"));
        assertFalse(names.contains("onabsent"));
    }

    @Test
    void ignoresOtherEntries() {
        assertNull(DropUnresolvableInjectorHandlersPass.INSTANCE.apply(mixinClass(), "test/Other.class", name -> null));
    }
}
