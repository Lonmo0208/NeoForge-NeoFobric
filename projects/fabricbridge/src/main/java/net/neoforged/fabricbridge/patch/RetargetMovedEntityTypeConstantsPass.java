package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Moves references to EntityType constants onto EntityTypes where the platform relocated them. */
public final class RetargetMovedEntityTypeConstantsPass implements TargetAwarePass {
    public static final RetargetMovedEntityTypeConstantsPass INSTANCE = new RetargetMovedEntityTypeConstantsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetMovedEntityTypeConstantsPass.class);

    /**
     * @param bytes the class bytes
     * @param entryName the jar entry path
     * @return the class bytes with the channel literal replaced, or the original when it is not one of
     *         the affected classes
     */

    private static final String MOVED_ENTITY_TYPE_OWNER = "net/minecraft/world/entity/EntityType";

    private static final String ENTITY_TYPES_OWNER = "net/minecraft/world/entity/EntityTypes";

    private RetargetMovedEntityTypeConstantsPass() {}

    @Override
    public String id() {
        return "retarget-moved-entity-type-constants";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (classBytes == null || !containsAscii(classBytes, MOVED_ENTITY_TYPE_OWNER)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                for (var insn : method.instructions) {
                    if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field
                            && MOVED_ENTITY_TYPE_OWNER.equals(field.owner)
                            && movedEntityTypeConstant(field.name, field.desc, resolver)) {
                        field.owner = ENTITY_TYPES_OWNER;
                        changed = true;
                    }
                }
            }
            if (!changed) {
                return null;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Retargeted the moved entity type constants in {}", entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not retarget the moved entity type constants in {}", entryName, t);
            return null;
        }
    }

    private static boolean movedEntityTypeConstant(String name, String desc, Function<String, byte[]> resolver) {
        return desc.equals(entityTypeConstants(resolver).get(name));
    }

    private static java.util.Map<String, String> entityTypeConstants(Function<String, byte[]> resolver) {
        java.util.function.Supplier<java.util.Map<String, String>> loader = () -> {
            var map = new java.util.HashMap<String, String>();
            var bytes = resolver.apply(ENTITY_TYPES_OWNER);
            if (bytes != null) {
                try {
                    var node = new ClassNode();
                    new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE);
                    for (var field : node.fields) {
                        map.put(field.name, field.desc);
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[NeoFobric] Could not read the entity type constants from the game classes", t);
                }
            }
            return map;
        };
        return resolver instanceof TargetSession session ? session.memo("entityTypeConstants", loader) : loader.get();
    }
}
