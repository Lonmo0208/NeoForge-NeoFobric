package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class MixinAnnotationRealignPassTest {
    private static final String OLD_TARGET =
            "run(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;"
                    + "Lnet/minecraft/client/gui/screens/LevelLoadingScreen$Reason;)V";
    private static final String NEW_TARGET =
            "run(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;"
                    + "Lnet/minecraft/client/gui/screens/LevelLoadingScreen$Reason;"
                    + "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)V";

    private static byte[] mixinClass(String target) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Mixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PRIVATE, "hook", "()V", null, null);
        var at = method.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/At;", true);
        at.visit("value", "INVOKE");
        at.visit("target", target);
        at.visitEnd();
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void rewritesStaleTargetDescriptorsInAnnotations() {
        var out = MixinAnnotationRealignPass.INSTANCE.apply(mixinClass(OLD_TARGET), "test/Mixin.class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var annotation = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        assertEquals(NEW_TARGET, annotation.values.get(annotation.values.indexOf("target") + 1));
    }

    @Test
    void returnsNullWhenNothingChanges() {
        assertNull(MixinAnnotationRealignPass.INSTANCE.apply(mixinClass("tick()V"), "test/Mixin.class"));
    }
}
