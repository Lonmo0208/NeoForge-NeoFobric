package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class NeutralizeProvidedAccessorsPassTest {
    private static final String TARGET = "net/example/Target";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "getThing", "()I", null, null);
        method.instructions.add(new InsnNode(Opcodes.ICONST_1));
        method.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                "test/AccessorMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var accessor = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "getThing", "()I", null, null);
        var annotation = accessor.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", true);
        annotation.visit("value", "thing");
        annotation.visitEnd();
        node.methods.add(accessor);
        return AsmTestSupport.write(node);
    }

    @Test
    void stripsAccessorAnnotationsForMethodsTheTargetAlreadyDeclares() {
        var previous = System.getProperty("neofobric.neutralizeAccessors");
        try {
            System.setProperty("neofobric.neutralizeAccessors", "true");
            var target = targetClass();
            var out = NeutralizeProvidedAccessorsPass.INSTANCE.apply(
                    mixinClass(), "test/AccessorMixin.class", name -> TARGET.equals(name) ? target : null);
            assertNotNull(out);
            var method = AsmTestSupport.read(out).methods.get(0);
            assertTrue(method.visibleAnnotations == null || method.visibleAnnotations.isEmpty());
        } finally {
            if (previous == null) {
                System.clearProperty("neofobric.neutralizeAccessors");
            } else {
                System.setProperty("neofobric.neutralizeAccessors", previous);
            }
        }
    }

    @Test
    void doesNothingWhenTheOptionIsOff() {
        var previous = System.getProperty("neofobric.neutralizeAccessors");
        try {
            System.clearProperty("neofobric.neutralizeAccessors");
            assertNull(NeutralizeProvidedAccessorsPass.INSTANCE.apply(mixinClass(), "test/AccessorMixin.class", name -> null));
        } finally {
            if (previous != null) {
                System.setProperty("neofobric.neutralizeAccessors", previous);
            }
        }
    }
}
