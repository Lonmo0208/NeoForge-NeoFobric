package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

class RedirectFabricTagFileParsePassTest {
    private static final String ENTRY = "net/fabricmc/fabric/impl/tag/client/ClientTagsLoader.class";

    private static byte[] loader(boolean withParse) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Loader", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", "()V", null, null);
        if (withParse) {
            method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "com/mojang/serialization/Codec",
                    "parse", "(Lcom/mojang/serialization/Dynamic;)Lcom/mojang/serialization/DataResult;", true));
            method.instructions.add(new InsnNode(Opcodes.POP));
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void redirectsTheCodecParseCallToTagFileHooks() {
        var out = RedirectFabricTagFileParsePass.INSTANCE.apply(loader(true), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var call = findCall(AsmTestSupport.read(out));
        assertEquals(Opcodes.INVOKESTATIC, call.getOpcode());
        assertEquals("net/neoforged/neoforge/common/TagFileHooks", call.owner);
        assertEquals("parseTagFile", call.name);
        assertEquals("(Lcom/mojang/serialization/Codec;Lcom/mojang/serialization/Dynamic;)Lcom/mojang/serialization/DataResult;", call.desc);
        assertFalse(call.itf);
    }

    @Test
    void ignoresOtherClassesAndClassesWithoutTheCall() {
        assertNull(RedirectFabricTagFileParsePass.INSTANCE.apply(loader(true), "test/Other.class"));
        assertNull(RedirectFabricTagFileParsePass.INSTANCE.apply(loader(false), ENTRY));
    }

    private static MethodInsnNode findCall(ClassNode node) {
        for (var insn : node.methods.get(0).instructions) {
            if (insn instanceof MethodInsnNode call) {
                return call;
            }
        }
        throw new AssertionError("no call");
    }
}
