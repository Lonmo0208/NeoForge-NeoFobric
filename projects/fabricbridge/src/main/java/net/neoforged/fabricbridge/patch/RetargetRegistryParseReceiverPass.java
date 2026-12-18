package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetRegistryParseReceiverPass implements BytecodePass {
    public static final RetargetRegistryParseReceiverPass INSTANCE = new RetargetRegistryParseReceiverPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetRegistryParseReceiverPass.class);

    /** The vanilla shape of the dynamic-registry element parse Fabric's condition hook anchors on. */
    private static final String DECODER_PARSE_ANCHOR =
            "Lcom/mojang/serialization/Decoder;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;";
    /** The shape the same call compiles to once the platform's conditional wrapper owns the receiver. */
    private static final String CODEC_PARSE_ANCHOR =
            "Lcom/mojang/serialization/Codec;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;";

    private RetargetRegistryParseReceiverPass() {}

    @Override
    public String id() {
        return "retarget-registry-parse-receiver";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/mixin/resource/conditions/RegistryLoadTaskPendingRegistrationMixin.class".equals(entryName)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                changed |= rewriteAnchorValues(method.visibleAnnotations);
                changed |= rewriteAnchorValues(method.invisibleAnnotations);
            }
            if (!changed) {
                return null;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Pointed the registry-load parse anchor at the Codec receiver in {}", entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not point the registry-load parse anchor in {}", entryName, t);
            return null;
        }
    }

    private static boolean rewriteAnchorValues(java.util.List<org.objectweb.asm.tree.AnnotationNode> annotations) {
        if (annotations == null) {
            return false;
        }
        var changed = false;
        for (var annotation : annotations) {
            changed |= rewriteAnchorElements(annotation.values);
        }
        return changed;
    }
    private static boolean rewriteAnchorElements(java.util.List<Object> values) {
        if (values == null) {
            return false;
        }
        var changed = false;
        for (var i = 0; i < values.size(); i++) {
            var value = values.get(i);
            if (DECODER_PARSE_ANCHOR.equals(value)) {
                values.set(i, CODEC_PARSE_ANCHOR);
                changed = true;
            } else if (value instanceof org.objectweb.asm.tree.AnnotationNode nested) {
                changed |= rewriteAnchorElements(nested.values);
            } else if (value instanceof java.util.List<?> nestedList) {
                changed |= rewriteAnchorElements((java.util.List<Object>) nestedList);
            }
        }
        return changed;
    }

}
