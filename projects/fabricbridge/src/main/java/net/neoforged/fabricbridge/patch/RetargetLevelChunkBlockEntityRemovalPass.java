package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetLevelChunkBlockEntityRemovalPass implements BytecodePass {
    public static final RetargetLevelChunkBlockEntityRemovalPass INSTANCE = new RetargetLevelChunkBlockEntityRemovalPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetLevelChunkBlockEntityRemovalPass.class);

    private RetargetLevelChunkBlockEntityRemovalPass() {}

    @Override
    public String id() {
        return "retarget-level-chunk-block-entity-removal";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        // Both sides carry the same redirect: the server module keeps the load/unload pair in its event package,
        // while the client module has a module of its own for the same trick, and each needs the same re-bounding.
        var internal = entryName.replace(".class", "");
        if (!"net/fabricmc/fabric/mixin/event/lifecycle/server/LevelChunkMixin".equals(internal)
                && !"net/fabricmc/fabric/mixin/event/lifecycle/client/LevelChunkMixin".equals(internal)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        // The redirect on the pending map, as Fabric compiles it: (Map, Object)Object.
        var removed = false;
        for (var method : node.methods) {
            if (!"(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;".equals(method.desc)) {
                continue;
            }
            for (var annotation : allAnnotationsOf(method)) {
                var at = readAnnotationValue(annotation, "at");
                var target = at == null ? null : readStringValue(at, "target");
                if (target == null || !target.startsWith("Ljava/util/Map;remove(")) {
                    continue;
                }
                var slice = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Slice;");
                var to = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
                to.visit("value", "FIELD");
                to.visit("target", "Lnet/minecraft/world/level/chunk/LevelChunk;pendingBlockEntities:Ljava/util/Map;");
                to.visit("opcode", org.objectweb.asm.Opcodes.GETFIELD);
                slice.visit("to", to);
                writeAnnotationValue(annotation, "slice", slice);
                removed = true;
            }
        }

        if (!removed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Re-bounded Fabric's block-entity unload hook to the pending block entity map");
        return writeClass(node);
    }
}
