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

class RetargetAmbiguousConstructorSelectorsPassTest {
    private static final String TARGET = "net/example/Target";
    private static final String MIXIN = "net/example/mixin/TargetMixin.class";
    private static final String WIDE = "(Ljava/lang/Object;I)V";
    private static final String SHELL = "(Ljava/lang/Object;)V";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var shell = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", SHELL, null, null);
        shell.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        shell.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
        shell.instructions.add(new InsnNode(Opcodes.ICONST_0));
        shell.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, TARGET, "<init>", WIDE, false));
        shell.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(shell);
        var wide = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", WIDE, null, null);
        wide.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        wide.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        wide.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(wide);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(String handlerDesc) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/TargetMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "onInit", handlerDesc, null, null);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of("<init>"));
        inject.visitEnd();
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(handler);
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsBareConstructorSelectorsAtTheDelegatedConstructor() {
        var target = targetClass();
        var out = RetargetAmbiguousConstructorSelectorsPass.INSTANCE.apply(
                mixinClass("(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"),
                MIXIN, name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var inject = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        var value = inject.values.get(inject.values.indexOf("method") + 1);
        var selector = value instanceof List<?> list ? String.valueOf(list.get(0)) : String.valueOf(value);
        assertEquals("<init>" + WIDE, selector);
    }

    @Test
    void leavesArgumentPinnedHandlersAlone() {
        var target = targetClass();
        assertNull(RetargetAmbiguousConstructorSelectorsPass.INSTANCE.apply(
                mixinClass("(Ljava/lang/Object;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"),
                MIXIN, name -> TARGET.equals(name) ? target : null));
        assertNull(RetargetAmbiguousConstructorSelectorsPass.INSTANCE.apply(
                mixinClass("(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"),
                MIXIN, name -> null));
    }
}
