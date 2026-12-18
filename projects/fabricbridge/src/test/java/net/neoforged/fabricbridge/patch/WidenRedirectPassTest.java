package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class WidenRedirectPassTest {
    private static final String OWNER = "net/example/Owner";
    private static final String MIXIN = "net/example/CallerRedirectMixin";
    private static final String TARGET = "L" + OWNER + ";wrapped(Ljava/lang/Object;I)V";

    private static byte[] ownerClass(boolean wide) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, OWNER, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "wrapped",
                wide ? "(Ljava/lang/Object;I)V" : "(Ljava/lang/Object;)V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(int maxLocals) {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "redirectWrapped", "(Ljava/lang/Object;)V", null, null);
        handler.maxLocals = maxLocals;
        handler.maxStack = 0;
        var redirect = handler.visitAnnotation(
                "Lorg/spongepowered/asm/mixin/injection/Redirect;", true);
        var at = redirect.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "INVOKE");
        at.visit("target", TARGET);
        at.visitEnd();
        redirect.visitEnd();
        if (maxLocals > 2) {
            handler.instructions.add(new InsnNode(Opcodes.ICONST_0));
            handler.instructions.add(new VarInsnNode(Opcodes.ISTORE, 2));
        }
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        cls.methods.add(handler);
        return AsmTestSupport.write(cls);
    }

    @Test
    void appendsTheRedirectedCallsMissingTrailingParameters() {
        var owner = ownerClass(true);
        var out = WidenRedirectPass.INSTANCE.apply(
                mixinClass(2), MIXIN + ".class", name -> OWNER.equals(name) ? owner : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var handler = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("redirectWrapped")).findFirst().orElseThrow();
        assertEquals("(Ljava/lang/Object;I)V", handler.desc);
        assertEquals(3, handler.maxLocals);
    }

    @Test
    void leavesUnresolvableNarrowOrDirtyHandlersAlone() {
        var owner = ownerClass(true);
        assertNull(WidenRedirectPass.INSTANCE.apply(
                mixinClass(2), MIXIN + ".class", name -> null));
        assertNull(WidenRedirectPass.INSTANCE.apply(
                mixinClass(3), MIXIN + ".class", name -> OWNER.equals(name) ? owner : null));
        var narrowOwner = ownerClass(false);
        assertNull(WidenRedirectPass.INSTANCE.apply(
                mixinClass(2), MIXIN + ".class", name -> OWNER.equals(name) ? narrowOwner : null));
    }
}
