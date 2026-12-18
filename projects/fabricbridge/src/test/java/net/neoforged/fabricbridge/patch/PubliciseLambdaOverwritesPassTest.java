package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class PubliciseLambdaOverwritesPassTest {
    private static final String ENTRY = "net/example/mixin/FooMixin.class";

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/FooMixin", null, "java/lang/Object", null);

        var overwrite = new MethodNode(Opcodes.ACC_PRIVATE, "lambda$foo$0", "()V", null, null);
        overwrite.visitAnnotation("Lorg/spongepowered/asm/mixin/Overwrite;", true).visitEnd();
        overwrite.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(overwrite);

        var plain = new MethodNode(Opcodes.ACC_PRIVATE, "lambda$bar$1", "()V", null, null);
        plain.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(plain);

        var alreadyPublic = new MethodNode(Opcodes.ACC_PUBLIC, "lambda$baz$2", "()V", null, null);
        alreadyPublic.visitAnnotation("Lorg/spongepowered/asm/mixin/Overwrite;", true).visitEnd();
        alreadyPublic.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(alreadyPublic);
        return AsmTestSupport.write(node);
    }

    @Test
    void raisesPrivateAnnotatedLambdaOverwritesToPublic() {
        var out = PubliciseLambdaOverwritesPass.INSTANCE.apply(mixinClass(), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var methods = AsmTestSupport.read(out).methods;
        var foo = methods.stream().filter(m -> m.name.equals("lambda$foo$0")).findFirst().orElseThrow();
        var bar = methods.stream().filter(m -> m.name.equals("lambda$bar$1")).findFirst().orElseThrow();
        assertEquals(Opcodes.ACC_PUBLIC, foo.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_PUBLIC));
        assertEquals(Opcodes.ACC_PRIVATE, bar.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_PUBLIC));
    }

    @Test
    void ignoresNonMixinEntriesAndClassesWithoutAnnotatedLambdas() {
        assertNull(PubliciseLambdaOverwritesPass.INSTANCE.apply(mixinClass(), "test/Other.class"));
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/EmptyMixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PRIVATE, "lambda$x$0", "()V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        assertNull(PubliciseLambdaOverwritesPass.INSTANCE.apply(AsmTestSupport.write(node), ENTRY));
    }
}
