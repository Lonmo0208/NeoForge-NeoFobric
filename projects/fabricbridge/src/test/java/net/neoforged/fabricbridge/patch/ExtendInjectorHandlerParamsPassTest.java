package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class ExtendInjectorHandlerParamsPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String MIXIN = "net/example/TargetMixin";
    private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String HANDLER_OLD = "(Ljava/lang/Object;" + CALLBACK + ")V";
    private static final String HANDLER_NEW = "(Ljava/lang/Object;I" + CALLBACK + ")V";

    private static byte[] targetClass(boolean widened) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var shim = new MethodNode(Opcodes.ACC_PUBLIC, "foo", "(Ljava/lang/Object;)V", null, null);
        shim.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(shim);
        if (widened) {
            var wide = new MethodNode(Opcodes.ACC_PUBLIC, "foo", "(Ljava/lang/Object;I)V", null, null);
            wide.instructions.add(new InsnNode(Opcodes.RETURN));
            node.methods.add(wide);
        }
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(String selector) {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
        var mixin = cls.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();

        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "onFoo", HANDLER_OLD, null, null);
        handler.maxLocals = 3;
        handler.maxStack = 1;
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of(selector));
        inject.visitEnd();
        handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2)); // CallbackInfo after Object
        handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                "org/spongepowered/asm/mixin/injection/callback/CallbackInfo", "cancel", "()V", false));
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        cls.methods.add(handler);
        return AsmTestSupport.write(cls);
    }

    @Test
    void appendsTheWidenedTargetsMissingTrailingParameters() {
        var target = targetClass(true);
        var out = ExtendInjectorHandlerParamsPass.INSTANCE.apply(
                mixinClass("foo"), MIXIN + ".class", name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var handler = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("onFoo")).findFirst().orElseThrow();
        assertEquals(HANDLER_NEW, handler.desc);
        var inject = handler.visibleAnnotations.stream()
                .filter(a -> a.desc.equals("Lorg/spongepowered/asm/mixin/injection/Inject;"))
                .findFirst().orElseThrow();
        assertEquals("foo(Ljava/lang/Object;I)V", valueOf(inject, "method"));
        var readsCallbackAtShiftedSlot = false;
        for (var insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode varInsn && varInsn.getOpcode() == Opcodes.ALOAD
                    && varInsn.var == 3) {
                readsCallbackAtShiftedSlot = true;
            }
        }
        assertTrue(readsCallbackAtShiftedSlot, "CallbackInfo slot was not shifted past the appended int");
    }

    @Test
    void leavesHandlersAloneWhenTheTargetHasNoWiderOverloadOrIsUnresolvable() {
        var shimOnly = targetClass(false);
        assertNull(ExtendInjectorHandlerParamsPass.INSTANCE.apply(
                mixinClass("foo"), MIXIN + ".class", name -> TARGET.equals(name) ? shimOnly : null));
        assertNull(ExtendInjectorHandlerParamsPass.INSTANCE.apply(
                mixinClass("missing"), MIXIN + ".class", name -> null));
    }

    private static String valueOf(AnnotationNode annotation, String key) {
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (key.equals(annotation.values.get(i))) {
                var value = annotation.values.get(i + 1);
                if (value instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof String s) {
                    return s;
                }
                return String.valueOf(value);
            }
        }
        return null;
    }
}
