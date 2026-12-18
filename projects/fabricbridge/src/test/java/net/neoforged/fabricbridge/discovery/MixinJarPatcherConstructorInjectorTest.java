package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.neoforged.fabricbridge.patch.AsmTestSupport;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class MixinJarPatcherConstructorInjectorTest {
    private static final String TARGET = "net/minecraft/client/resources/model/geometry/BakedQuad";
    private static final String MIXIN = "net/example/BakedQuadMixin";
    private static final String OLD_DESC = "(Ljava/lang/Object;J)V";
    private static final String WIDE_DESC = "(Ljava/lang/Object;JLjava/lang/String;D)V";
    private static final String HANDLER_OLD = "(Ljava/lang/Object;JLorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";
    private static final String HANDLER_NEW = "(Ljava/lang/Object;JLjava/lang/String;DLorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);

        var narrow = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", OLD_DESC, null, null);
        narrow.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        narrow.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
        narrow.instructions.add(new VarInsnNode(Opcodes.LLOAD, 2));
        narrow.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        narrow.instructions.add(new InsnNode(Opcodes.DCONST_0));
        narrow.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, TARGET, "<init>", WIDE_DESC, false));
        narrow.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(narrow);

        var wide = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", WIDE_DESC, null, null);
        wide.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        wide.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        wide.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(wide);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);
        var mixin = cls.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();

        var ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        ctor.instructions.add(new InsnNode(Opcodes.RETURN));
        cls.methods.add(ctor);

        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "init", HANDLER_OLD, null, null);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of("<init>"));
        var at = inject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "RETURN");
        at.visitEnd();
        inject.visitEnd();
        handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 4)); // CallbackInfo at the old slot
        handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                "org/spongepowered/asm/mixin/injection/callback/CallbackInfo", "cancel", "()V", false));
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        cls.methods.add(handler);
        return AsmTestSupport.write(cls);
    }

    @Test
    void widensNarrowConstructorHandlerToTheDelegatedCanonicalConstructor() {
        var target = targetClass();
        var out = MixinJarPatcher.extendConstructorInjectorHandlers(
                mixinClass(), MIXIN + ".class", name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var handler = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("init")).findFirst().orElseThrow();
        assertEquals(HANDLER_NEW, handler.desc);
        var inject = handler.visibleAnnotations.stream()
                .filter(a -> a.desc.equals("Lorg/spongepowered/asm/mixin/injection/Inject;"))
                .findFirst().orElseThrow();
        assertEquals("<init>" + WIDE_DESC, valueOf(inject, "method"));

        var referencesCiAtOldSlot = false;
        var referencesCiAtNewSlot = false;
        for (var insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode varInsn && varInsn.getOpcode() == Opcodes.ALOAD) {
                if (varInsn.var == 4) {
                    referencesCiAtOldSlot = true;
                }
                if (varInsn.var == 7) {
                    referencesCiAtNewSlot = true;
                }
            }
        }
        // Slots: this=0, Object=1, J=2..3, String=4, D=5..6, CallbackInfo=7.
        assertTrue(!referencesCiAtOldSlot, "handler still reads CallbackInfo at the old slot");
        assertTrue(referencesCiAtNewSlot, "handler does not read CallbackInfo at the new slot");
        assertTrue(handler.maxLocals >= 8, "handler locals were not expanded");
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

    @Test
    void leavesHandlersAloneWithoutADelegatingConstructorOrResolvableTarget() {
        var mixin = mixinClass();
        assertNull(MixinJarPatcher.extendConstructorInjectorHandlers(mixin, MIXIN + ".class", name -> null));
        // A target whose only constructor has the same shape delegates nowhere.
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", OLD_DESC, null, null);
        ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        ctor.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(ctor);
        assertNull(MixinJarPatcher.extendConstructorInjectorHandlers(
                mixin, MIXIN + ".class", name -> TARGET.equals(name) ? AsmTestSupport.write(node) : null));
    }
}
