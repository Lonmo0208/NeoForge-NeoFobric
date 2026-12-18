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

class RetargetMovedAnchorsPassTest {
    private static final String TARGET = "test/Target";
    private static final String MIXIN = "test/TargetMixin.class";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var selected = new MethodNode(Opcodes.ACC_PUBLIC, "selected", "()V", null, null);
        selected.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, TARGET, "host", "()V", false));
        selected.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(selected);
        var host = new MethodNode(Opcodes.ACC_PUBLIC, "host", "()V", null, null);
        host.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "test/Anchor", "foo", "()V", false));
        host.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(host);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/TargetMixin", null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "hook",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", List.of("selected"));
        var at = inject.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "INVOKE");
        at.visit("target", "Ltest/Anchor;foo()V");
        at.visitEnd();
        inject.visitEnd();
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(handler);
        return AsmTestSupport.write(node);
    }

    @Test
    void movesTheSelectorOntoTheMethodCarryingTheAnchor() {
        var target = targetClass();
        var out = RetargetMovedAnchorsPass.INSTANCE.apply(
                mixinClass(), MIXIN, name -> TARGET.equals(name) ? target : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var inject = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        var value = inject.values.get(inject.values.indexOf("method") + 1);
        var selector = value instanceof List<?> list ? String.valueOf(list.get(0)) : String.valueOf(value);
        assertEquals("host()V", selector);
    }

    @Test
    void leavesUnresolvableTargetsAlone() {
        assertNull(RetargetMovedAnchorsPass.INSTANCE.apply(mixinClass(), MIXIN, name -> null));
    }
}
