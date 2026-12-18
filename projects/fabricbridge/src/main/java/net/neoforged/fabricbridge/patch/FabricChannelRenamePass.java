package net.neoforged.fabricbridge.patch;

import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Moves Fabric's configuration-phase version channels off the ids NeoForge uses. */
public final class FabricChannelRenamePass implements BytecodePass {
    public static final FabricChannelRenamePass INSTANCE = new FabricChannelRenamePass();

    private static final Logger LOGGER = LoggerFactory.getLogger(FabricChannelRenamePass.class);
    private static final Map<String, Map<String, String>> FABRIC_CHANNEL_RENAMES = Map.of(
            "net/fabricmc/fabric/impl/networking/CommonVersionPayload.class",
            Map.of("c:version", "neofobric:version"),
            "net/fabricmc/fabric/impl/networking/CommonRegisterPayload.class",
            Map.of("c:register", "neofobric:register"));

    private FabricChannelRenamePass() {}

    @Override
    public String id() {
        return "fabric-version-channel-rename";
    }

    @Override
    public byte[] apply(byte[] bytes, String entryName) {
        var renames = FABRIC_CHANNEL_RENAMES.get(entryName);
        if (renames == null) {
            return bytes;
        }
        try {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                for (var insn : method.instructions) {
                    if (insn instanceof LdcInsnNode ldc
                            && ldc.cst instanceof String text
                            && renames.containsKey(text)) {
                        ldc.cst = renames.get(text);
                        changed = true;
                    }
                }
            }
            if (!changed) {
                return bytes;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Moved Fabric channels {} in {}", renames.keySet(), entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not move Fabric channels in {}", entryName, t);
            return bytes;
        }
    }
}
