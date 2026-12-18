package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class AccessorCollisionRenamePassTest {
    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/AccessorMixin", null, "java/lang/Object", null);
        var thing = new MethodNode(Opcodes.ACC_PUBLIC, "getThing", "()I", null, null);
        var explicit = thing.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", true);
        explicit.visit("value", "thing");
        explicit.visitEnd();
        thing.instructions.add(new InsnNode(Opcodes.ICONST_0));
        thing.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(thing);

        var foo = new MethodNode(Opcodes.ACC_PUBLIC, "getFoo", "()I", null, null);
        foo.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", true).visitEnd();
        foo.instructions.add(new InsnNode(Opcodes.ICONST_0));
        foo.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(foo);
        return AsmTestSupport.write(node);
    }

    @Test
    void renamesPlannedAccessorsAndPinsDerivedMemberNames() {
        var plan = Map.of(
                "getThing()I", "neofobric$getThing",
                "getFoo()I", "neofobric$getFoo");
        var out = AccessorCollisionRenamePass.apply(
                mixinClass(), "test/AccessorMixin.class", Map.of("test/AccessorMixin", plan));
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var methods = AsmTestSupport.read(out).methods;
        assertEquals("neofobric$getThing", methods.get(0).name);
        assertEquals("neofobric$getFoo", methods.get(1).name);
        var annotation = methods.get(1).visibleAnnotations.get(0);
        assertEquals("value", annotation.values.get(0));
        assertEquals("foo", annotation.values.get(1));
    }

    @Test
    void ignoresEmptyPlansAndClassesWithoutAPlan() {
        assertNull(AccessorCollisionRenamePass.apply(mixinClass(), "test/AccessorMixin.class", Map.of()));
        assertNull(AccessorCollisionRenamePass.apply(
                mixinClass(), "test/AccessorMixin.class", Map.of("test/Other", Map.of("getFoo()I", "x"))));
    }
}
