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
import org.objectweb.asm.tree.VarInsnNode;

class MergeRegistryListSwapPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/registry/sync/WorldLoaderMixin.class";
    private static final String EXPECTED = "getBootstrappingRegistries";

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/WorldLoaderMixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "modifyLoadedEntries",
                "(Ljava/util/List;)Ljava/util/List;", null, null);
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                "net/fabricmc/fabric/api/event/registry/DynamicRegistries", "getWorldRegistries",
                "()Ljava/util/List;", false));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void replacesTheDatapackRegistryListSwapWithAMerge() {
        var out = MergeRegistryListSwapPass.INSTANCE.apply(mixinClass(), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.get(0);
        var instructions = method.instructions;
        org.junit.jupiter.api.Assertions.assertTrue(instructions.getFirst() instanceof VarInsnNode);
        var listCall = (MethodInsnNode) instructions.get(1);
        assertEquals("DynamicRegistries", listCall.owner.substring(listCall.owner.lastIndexOf('/') + 1));
        assertEquals(EXPECTED, listCall.name);
        assertEquals("()Ljava/util/List;", listCall.desc);
        var mergeCall = (MethodInsnNode) instructions.get(2);
        assertEquals("net/neoforged/fabricbridge/RegistryListBridge", mergeCall.owner);
        assertEquals("merge", mergeCall.name);
    }

    @Test
    void ignoresOtherClasses() {
        assertNull(MergeRegistryListSwapPass.INSTANCE.apply(mixinClass(), "test/Other.class"));
    }
}
