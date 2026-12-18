package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;

class AddContextAwareWrapperCollectPartsPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/api/client/model/loading/v1/wrapper/WrapperBlockStateModel.class";
    private static final String INTERNAL =
            "net/fabricmc/fabric/api/client/model/loading/v1/wrapper/WrapperBlockStateModel";
    private static final String COLLECT_5ARG =
            "(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;"
                    + "Ljava/util/List;)V";

    private static byte[] wrapper() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "wrapped",
                "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;", null, null));
        return AsmTestSupport.write(node);
    }

    @Test
    void addsTheFiveArgumentCollectPartsDelegation() {
        var out = AddContextAwareWrapperCollectPartsPass.INSTANCE.apply(wrapper(), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("collectParts")).findFirst().orElseThrow();
        assertEquals(COLLECT_5ARG, method.desc);
        MethodInsnNode call = null;
        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode methodInsn && methodInsn.name.equals("collectParts")) {
                call = methodInsn;
                break;
            }
        }
        assertNotNull(call);
        assertEquals("net/minecraft/client/renderer/block/dispatch/BlockStateModel", call.owner);
        assertEquals(COLLECT_5ARG, call.desc);
    }

    @Test
    void ignoresWrongEntriesAndExistingDelegations() {
        assertNull(AddContextAwareWrapperCollectPartsPass.INSTANCE.apply(wrapper(), "test/Other.class"));
        var once = AddContextAwareWrapperCollectPartsPass.INSTANCE.apply(wrapper(), ENTRY);
        assertNotNull(once);
        assertNull(AddContextAwareWrapperCollectPartsPass.INSTANCE.apply(once, ENTRY));
    }
}
