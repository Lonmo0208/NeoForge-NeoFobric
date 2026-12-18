package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.neoforged.fabricbridge.config.BridgeOptions;

public final class InjectContinuityProbePass implements BytecodePass {
    public static final InjectContinuityProbePass INSTANCE = new InjectContinuityProbePass();

    private static final Logger LOGGER = LoggerFactory.getLogger(InjectContinuityProbePass.class);

    private InjectContinuityProbePass() {}

    @Override
    public String id() {
        return "inject-continuity-probe";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!BridgeOptions.system().enabled(BridgeOptions.Option.DEBUG_CONTINUITY)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Exception e) {
            return null;
        }
        var injected = false;
        for (var method : node.methods) {
            var message = probeMessage(entryName, method.name, method.desc);
            if (message == null) {
                continue;
            }
            var probe = new org.objectweb.asm.tree.InsnList();
            probe.add(new org.objectweb.asm.tree.LdcInsnNode("NeoFobricCTM"));
            probe.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "org/slf4j/LoggerFactory", "getLogger",
                    "(Ljava/lang/String;)Lorg/slf4j/Logger;", false));
            probe.add(new org.objectweb.asm.tree.LdcInsnNode(message));
            probe.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,
                    "org/slf4j/Logger", "info", "(Ljava/lang/String;)V", true));
            method.instructions.insert(probe);
            // The injected logger call peaks at two stack slots (logger factory result plus message).
            // ClassWriter(0) does not recompute maxStack, and without this every probe target whose
            // original maxStack was 1 fails verification with "Operand stack overflow" - which is
            // exactly what killed CtmQuadTransform.isActive and every chunk build that reached it.
            method.maxStack = Math.max(method.maxStack, 2);
            injected = true;
        }
        if (!injected) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Injected the CTM probe into {}", entryName);
        return writer.toByteArray();
    }

    private static String probeMessage(String entryName, String methodName, String methodDesc) {
        if (entryName.endsWith("CtmPropertiesLoader.class")) {
            return methodName.equals("loadAll") && methodDesc.contains("ResourceManager")
                    ? "probe: CTM scan entry reached" : null;
        }
        if (entryName.endsWith("CtmPropertiesLoader$LoadingContainer.class")) {
            return methodName.equals("<init>") ? "probe: one CTM definition parsed" : null;
        }
        if (entryName.endsWith("CtmBlockStateModel$CtmQuadTransform.class")) {
            return switch (methodName) {
                case "prepare" -> "probe: CTM transform prepared";
                case "transform" -> "probe: CTM quad transform called";
                case "isActive" -> "probe: CTM isActive queried";
                case "transformOnce" -> "probe: CTM transformOnce";
                default -> null;
            };
        }
        if (entryName.endsWith("CtmBlockStateModel.class")) {
            if (methodName.equals("<init>")) {
                return "probe: one block model wrapped for CTM";
            }
            return methodName.equals("emitQuads") ? "probe: CTM emitQuads reached" : null;
        }
        if (entryName.endsWith("ModelLoadingPluginManager.class")) {
            return methodName.equals("preparePlugins") ? "probe: model loading plugins are being prepared" : null;
        }
        if (entryName.endsWith("ModelLoadingEventDispatcher.class")) {
            if (methodName.equals("<init>")) {
                return "probe: model loading dispatcher constructed";
            }
            return methodName.equals("modifyBlockModel") ? "probe: dispatcher per-model bake modifier ran" : null;
        }
        if (entryName.endsWith("ModelBakeryMixin.class")) {
            if (methodName.equals("onReturnInit")) {
                return "probe: bakery init hook ran (dispatcher attach)";
            }
            return methodName.equals("wrapBlockModelBake") ? "probe: bakery per-model bake hook ran" : null;
        }
        if (entryName.endsWith("object/builder/BlockEntityTypeMixin.class")) {
            return methodName.equals("mutableBlocks") ? "probe: BlockEntityType validBlocks made mutable" : null;
        }
        if (entryName.endsWith("datagen/client/ModelProviderMixin.class")) {
            return methodName.equals("init") ? "probe: datagen model provider hook ran" : null;
        }
        if (entryName.endsWith("core/model/quad/BakedQuadMixin.class")) {
            return methodName.equals("init") ? "probe: sodium baked quad hook ran" : null;
        }
        return null;
    }

}
