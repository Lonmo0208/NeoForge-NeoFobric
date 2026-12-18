package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetLevelChunkBlockEntityRemovalPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/event/lifecycle/server/LevelChunkMixin.class";

    private static byte[] mixinClass(String target) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/LevelChunkMixin", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "redirectRemove",
                "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        if (target != null) {
            var redirect = method.visitAnnotation(
                    "Lorg/spongepowered/asm/mixin/injection/Redirect;", true);
            var at = redirect.visitAnnotation("at", "Lorg/spongepowered/asm/mixin/injection/At;");
            at.visit("value", "INVOKE");
            at.visit("target", target);
            at.visitEnd();
            redirect.visitEnd();
        }
        method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void addsThePendingMapFieldSliceToTheMapRemoveRedirect() {
        var out = RetargetLevelChunkBlockEntityRemovalPass.INSTANCE.apply(
                mixinClass("Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var annotation = AsmTestSupport.read(out).methods.get(0).visibleAnnotations.get(0);
        assertTrue(annotation.values.contains("slice"));
        var slice = (AnnotationNode) annotation.values.get(annotation.values.indexOf("slice") + 1);
        assertTrue(slice.values.contains("to"));
        var to = (AnnotationNode) slice.values.get(slice.values.indexOf("to") + 1);
        assertTrue(to.values.contains("Lnet/minecraft/world/level/chunk/LevelChunk;pendingBlockEntities:Ljava/util/Map;"));
    }

    @Test
    void ignoresOtherClassesAndNonMatchingRedirects() {
        assertNull(RetargetLevelChunkBlockEntityRemovalPass.INSTANCE.apply(
                mixinClass("Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"), "test/Other.class"));
        assertNull(RetargetLevelChunkBlockEntityRemovalPass.INSTANCE.apply(
                mixinClass("Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"), ENTRY));
        assertNull(RetargetLevelChunkBlockEntityRemovalPass.INSTANCE.apply(mixinClass(null), ENTRY));
    }
}
