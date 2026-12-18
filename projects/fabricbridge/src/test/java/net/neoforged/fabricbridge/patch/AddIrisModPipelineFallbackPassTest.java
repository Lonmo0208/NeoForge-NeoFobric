package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class AddIrisModPipelineFallbackPassTest {
    private static final String ENTRY = "net/irisshaders/iris/pipeline/IrisPipelines.class";
    private static final String INTERNAL = "net/irisshaders/iris/pipeline/IrisPipelines";
    private static final String SHADER_KEY = "Lnet/irisshaders/iris/pipeline/programs/ShaderKey;";
    private static final String DESC = "(Lnet/minecraft/resources/ResourceLocation;" + SHADER_KEY + ")" + SHADER_KEY;

    private static byte[] pipelines(boolean withDelegate) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
        if (withDelegate) {
            var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getPipeline", DESC, null, null);
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.add(new InsnNode(Opcodes.ARETURN));
            node.methods.add(method);
        }
        return AsmTestSupport.write(node);
    }

    @Test
    void wrapsThePipelineLookupWithTheModFallback() {
        var out = AddIrisModPipelineFallbackPass.INSTANCE.apply(pipelines(true), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var methods = AsmTestSupport.read(out).methods;
        var wrapper = methods.stream().filter(m -> m.name.equals("getPipeline")).findFirst().orElseThrow();
        assertEquals(DESC, wrapper.desc);
        var delegate = methods.stream().filter(m -> m.name.equals("neofobric$getPipeline")).findFirst().orElseThrow();
        assertEquals(DESC, delegate.desc);
        var callsFallback = false;
        for (var insn = wrapper.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && "net/neoforged/fabricbridge/FabricBridgeHooks".equals(call.owner)
                    && "irisPipelineFallback".equals(call.name)) {
                callsFallback = true;
            }
        }
        org.junit.jupiter.api.Assertions.assertTrue(callsFallback);
    }

    @Test
    void ignoresOtherClassesAndAlreadyWrappedClasses() {
        assertNull(AddIrisModPipelineFallbackPass.INSTANCE.apply(pipelines(true), "test/Other.class"));
        assertNull(AddIrisModPipelineFallbackPass.INSTANCE.apply(pipelines(false), ENTRY));
        var once = AddIrisModPipelineFallbackPass.INSTANCE.apply(pipelines(true), ENTRY);
        assertNotNull(once);
        assertNull(AddIrisModPipelineFallbackPass.INSTANCE.apply(once, ENTRY));
    }
}
