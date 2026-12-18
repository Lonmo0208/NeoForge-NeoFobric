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
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

class WidenWrapOperationPassTest {
    private static final String TARGET = "net/example/Owner";
    private static final String MIXIN = "net/example/CallerMixin";
    private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    private static final String OPERATION_INTERNAL = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
    private static final String HANDLER_OLD = "(Ljava/lang/Object;" + OPERATION + ")Ljava/lang/Object;";
    private static final String HANDLER_NEW = "(Ljava/lang/Object;I" + OPERATION + ")Ljava/lang/Object;";

    private static byte[] ownerClass(boolean widened) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "wrapped",
                widened ? "(Ljava/lang/Object;I)V" : "(Ljava/lang/Object;)V", null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinClass(String targetDescriptor) {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MIXIN, null, "java/lang/Object", null);

        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "wrapWrapped", HANDLER_OLD, null, null);
        handler.maxLocals = 3;
        handler.maxStack = 4;
        var wrap = handler.visitAnnotation(
                "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", true);
        var at = wrap.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
        at.visit("value", "INVOKE");
        at.visit("target", targetDescriptor);
        at.visitEnd();
        wrap.visitEnd();

        // operation.call(new Object[]{prefix})
        handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2)); // Operation (old slot)
        handler.instructions.add(new InsnNode(Opcodes.ICONST_1));
        handler.instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        handler.instructions.add(new InsnNode(Opcodes.DUP));
        handler.instructions.add(new InsnNode(Opcodes.ICONST_0));
        handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1)); // prefix Object
        handler.instructions.add(new InsnNode(Opcodes.AASTORE));
        handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION_INTERNAL,
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", true));
        handler.instructions.add(new InsnNode(Opcodes.ARETURN));
        cls.methods.add(handler);
        return AsmTestSupport.write(cls);
    }

    @Test
    void appendsMissingWrappedParametersAndGrowsTheOperationCallArray() {
        var owner = ownerClass(true);
        var descriptor = "L" + TARGET + ";wrapped(Ljava/lang/Object;I)V";
        var out = WidenWrapOperationPass.INSTANCE.apply(
                mixinClass(descriptor), MIXIN + ".class", name -> TARGET.equals(name) ? owner : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var handler = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("wrapWrapped")).findFirst().orElseThrow();
        assertEquals(HANDLER_NEW, handler.desc);

        var arraySize = -1;
        var loadsAppendedInt = false;
        for (var insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.ICONST_2) {
                var next = insn.getNext();
                if (next instanceof TypeInsnNode typeInsn && "java/lang/Object".equals(typeInsn.desc)) {
                    arraySize = 2;
                }
            }
            if (insn instanceof VarInsnNode varInsn && varInsn.getOpcode() == Opcodes.ILOAD
                    && varInsn.var == 2) {
                loadsAppendedInt = true;
            }
        }
        assertEquals(2, arraySize, "Operation.call argument array was not grown");
        org.junit.jupiter.api.Assertions.assertTrue(loadsAppendedInt, "appended int was not loaded from its slot");
    }

    @Test
    void leavesNarrowOwnersAndUnresolvableOwnersAlone() {
        var descriptor = "L" + TARGET + ";wrapped(Ljava/lang/Object;)V";
        var narrowOwner = ownerClass(false);
        assertNull(WidenWrapOperationPass.INSTANCE.apply(
                mixinClass(descriptor), MIXIN + ".class", name -> TARGET.equals(name) ? narrowOwner : null));
        assertNull(WidenWrapOperationPass.INSTANCE.apply(
                mixinClass(descriptor), MIXIN + ".class", name -> null));
    }
}
