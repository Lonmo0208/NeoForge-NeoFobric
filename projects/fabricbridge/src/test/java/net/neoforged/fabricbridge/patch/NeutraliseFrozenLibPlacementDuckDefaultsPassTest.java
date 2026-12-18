package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class NeutraliseFrozenLibPlacementDuckDefaultsPassTest {
    private static final String ENTRY =
            "net/frozenblock/lib/levelgen/structure/impl/placement/StructureSetAndPlacementInterface.class";
    private static final String INTERNAL =
            "net/frozenblock/lib/levelgen/structure/impl/placement/StructureSetAndPlacementInterface";

    private static byte[] iface(boolean withMethods) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE, INTERNAL,
                null, "java/lang/Object", null);
        if (withMethods) {
            var add = new MethodNode(Opcodes.ACC_PUBLIC, "frozenLib$addGenerationConditions",
                    "(Ljava/util/List;)V", null, null);
            add.instructions.add(new InsnNode(Opcodes.RETURN));
            node.methods.add(add);
            var get = new MethodNode(Opcodes.ACC_PUBLIC,
                    "frozenLib$getGenerationConditions", "()Ljava/util/List;", null, null);
            get.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            get.instructions.add(new InsnNode(Opcodes.ARETURN));
            node.methods.add(get);
        }
        return AsmTestSupport.write(node);
    }

    @Test
    void turnsTheThrowingDefaultsIntoNoOpsAndEmptyLists() {
        var out = NeutraliseFrozenLibPlacementDuckDefaultsPass.INSTANCE.apply(iface(true), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var methods = AsmTestSupport.read(out).methods;
        var add = methods.stream().filter(m -> m.name.equals("frozenLib$addGenerationConditions")).findFirst().orElseThrow();
        assertEquals(Opcodes.RETURN, add.instructions.getFirst().getOpcode());
        var get = methods.stream().filter(m -> m.name.equals("frozenLib$getGenerationConditions")).findFirst().orElseThrow();
        var first = get.instructions.getFirst();
        org.junit.jupiter.api.Assertions.assertTrue(first instanceof MethodInsnNode call
                && "java/util/List".equals(call.owner) && "of".equals(call.name) && call.itf);
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheDefaults() {
        assertNull(NeutraliseFrozenLibPlacementDuckDefaultsPass.INSTANCE.apply(iface(true), "test/Other.class"));
        assertNull(NeutraliseFrozenLibPlacementDuckDefaultsPass.INSTANCE.apply(iface(false), ENTRY));
    }
}
