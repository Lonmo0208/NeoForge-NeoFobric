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
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class WidenCallbackInfoPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String MIXIN = "net/example/TargetMixin";
    private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CALLBACK_RETURNABLE = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
    private static final String HANDLER = "(" + CALLBACK + ")V";
    private static final String HANDLER_WIDE = "(" + CALLBACK_RETURNABLE + ")V";

    private static byte[] targetClass(String returnDesc) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "foo", "()" + returnDesc, null, null);
        if ("V".equals(returnDesc)) {
            method.instructions.add(new InsnNode(Opcodes.RETURN));
        } else {
            method.instructions.add(new InsnNode(Opcodes.ICONST_1));
            method.instructions.add(new InsnNode(Opcodes.IRETURN));
        }
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(boolean cancels) {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
        var mixin = cls.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();

        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "onFoo", HANDLER, null, null);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of("foo"));
        var at = inject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "RETURN");
        at.visitEnd();
        inject.visitEnd();
        if (cancels) {
            handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1)); // CallbackInfo at slot 1
            handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "org/spongepowered/asm/mixin/injection/callback/CallbackInfo", "cancel", "()V", false));
        }
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        cls.methods.add(handler);
        return AsmTestSupport.write(cls);
    }

    @Test
    void widensCallbackInfoWhenEveryTargetOverloadReturnsAValue() {
        var target = targetClass("I");
        var out = WidenCallbackInfoPass.INSTANCE.apply(
                mixinClass(false), MIXIN + ".class", name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var handler = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("onFoo")).findFirst().orElseThrow();
        assertEquals(HANDLER_WIDE, handler.desc);
    }

    @Test
    void leavesVoidTargetsCancellingHandlersAndDescriptorsAlone() {
        var voidTarget = targetClass("V");
        assertNull(WidenCallbackInfoPass.INSTANCE.apply(
                mixinClass(false), MIXIN + ".class", name -> TARGET.equals(name) ? voidTarget : null));

        var intTarget = targetClass("I");
        assertNull(WidenCallbackInfoPass.INSTANCE.apply(
                mixinClass(true), MIXIN + ".class", name -> TARGET.equals(name) ? intTarget : null));

        assertNull(WidenCallbackInfoPass.INSTANCE.apply(
                mixinClass(false), MIXIN + ".class", name -> null));
    }
}
