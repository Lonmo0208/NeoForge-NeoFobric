package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GuardForeignPackOverlayConditionsPass implements BytecodePass {
    public static final GuardForeignPackOverlayConditionsPass INSTANCE = new GuardForeignPackOverlayConditionsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardForeignPackOverlayConditionsPass.class);

    private GuardForeignPackOverlayConditionsPass() {}

    @Override
    public String id() {
        return "guard-foreign-pack-overlay-conditions";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/mixin/resource/conditions/PackMixin.class".equals(entryName)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                if (!"applyOverlayConditions".equals(method.name)) {
                    continue;
                }
                for (var insn : method.instructions) {
                    if (!(insn instanceof MethodInsnNode call)) {
                        continue;
                    }
                    if ("getMetadataSection".equals(call.name)
                            && "(Lnet/minecraft/server/packs/metadata/MetadataSectionType;)Ljava/lang/Object;".equals(call.desc)) {
                        call.setOpcode(Opcodes.INVOKESTATIC);
                        call.owner = "net/neoforged/fabricbridge/PackOverlayGuard";
                        call.name = "getOverlaySection";
                        call.desc = "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
                        call.itf = false;
                        changed = true;
                    } else if ("java/util/List".equals(call.owner) && "copyOf".equals(call.name)
                            && "(Ljava/util/Collection;)Ljava/util/List;".equals(call.desc)) {
                        call.setOpcode(Opcodes.INVOKESTATIC);
                        call.owner = "net/neoforged/fabricbridge/PackOverlayGuard";
                        call.name = "copyOfOverlays";
                        call.itf = false;
                        changed = true;
                    }
                }
            }
            if (!changed) {
                return null;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Guarded foreign-build packs' Fabric overlay conditions in {}", entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not guard the Fabric overlay conditions in {}", entryName, t);
            return null;
        }
    }


}
