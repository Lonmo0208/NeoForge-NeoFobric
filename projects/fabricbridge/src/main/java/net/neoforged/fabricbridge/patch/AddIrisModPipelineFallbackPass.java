package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.neoforged.fabricbridge.config.BridgeOptions;

public final class AddIrisModPipelineFallbackPass implements BytecodePass {
    public static final AddIrisModPipelineFallbackPass INSTANCE = new AddIrisModPipelineFallbackPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(AddIrisModPipelineFallbackPass.class);

    private AddIrisModPipelineFallbackPass() {}

    @Override
    public String id() {
        return "add-iris-mod-pipeline-fallback";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_IRIS_MOD_PIPELINE_FALLBACK)
                || !"net/irisshaders/iris/pipeline/IrisPipelines.class".equals(entryName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        MethodNode pipelineMethod = null;
        for (var method : node.methods) {
            if (!"getPipeline".equals(method.name) || (method.access & Opcodes.ACC_STATIC) == 0) {
                continue;
            }
            var args = Type.getArgumentTypes(method.desc);
            if (args.length == 2 && method.desc.endsWith("Lnet/irisshaders/iris/pipeline/programs/ShaderKey;")) {
                pipelineMethod = method;
                break;
            }
        }
        if (pipelineMethod == null) {
            return null;
        }
        var delegateName = "neofobric$getPipeline";
        for (var method : node.methods) {
            if (delegateName.equals(method.name)) {
                return null;
            }
        }

        var desc = pipelineMethod.desc;
        var owner = node.name;
        var shaderKey = "net/irisshaders/iris/pipeline/programs/ShaderKey";
        pipelineMethod.name = delegateName;

        var wrapper = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getPipeline", desc,
                pipelineMethod.signature, pipelineMethod.exceptions == null ? null
                        : pipelineMethod.exceptions.toArray(new String[0]));
        var merge = new LabelNode();
        var code = wrapper.instructions;
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/neoforged/fabricbridge/FabricBridgeHooks",
                "irisPipelineFallback", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
        code.add(new TypeInsnNode(Opcodes.CHECKCAST, shaderKey));
        code.add(new VarInsnNode(Opcodes.ASTORE, 2));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(new JumpInsnNode(Opcodes.IFNULL, merge));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(new InsnNode(Opcodes.ARETURN));
        code.add(merge);
        // Locals at the merge: the two arguments plus the ShaderKey in slot 2, stack empty.
        code.add(new FrameNode(Opcodes.F_APPEND, 1, new Object[] { shaderKey }, 0, null));
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, delegateName, desc, false));
        code.add(new InsnNode(Opcodes.ARETURN));
        wrapper.maxStack = 2;
        wrapper.maxLocals = 3;
        node.methods.add(wrapper);
        LOGGER.info("[NeoFobric] Taught Iris's pipeline lookup about the mod pipelines the shader packs do not"
                + " describe (ShoulderSurfing's translucent armor)");
        return writeClass(node);
    }
}
