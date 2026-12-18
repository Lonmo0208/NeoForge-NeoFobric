package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetRegistryParseReceiverPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/resource/conditions/RegistryLoadTaskPendingRegistrationMixin.class";
    private static final String DECODER =
            "Lcom/mojang/serialization/Decoder;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;";
    private static final String CODEC =
            "Lcom/mojang/serialization/Codec;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;";

    private static byte[] mixinClass(String anchor) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Mixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "hook", "()V", null, null);
        var annotation = method.visitAnnotation("Ltest/Injector;", true);
        annotation.visit("target", anchor);
        annotation.visitEnd();
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void swapsTheDecoderAnchorForTheCodecAnchor() {
        var out = RetargetRegistryParseReceiverPass.INSTANCE.apply(mixinClass(DECODER), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var annotation = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        assertEquals(CODEC, annotation.values.get(1));
    }

    @Test
    void ignoresOtherClassesAndMissingAnchors() {
        assertNull(RetargetRegistryParseReceiverPass.INSTANCE.apply(mixinClass(DECODER), "test/Other.class"));
        assertNull(RetargetRegistryParseReceiverPass.INSTANCE.apply(mixinClass("somethingElse"), ENTRY));
    }
}
