package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class KeepClientsRejectedByRegistrySyncPass implements BytecodePass {
    public static final KeepClientsRejectedByRegistrySyncPass INSTANCE = new KeepClientsRejectedByRegistrySyncPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(KeepClientsRejectedByRegistrySyncPass.class);

    private static final String FABRIC_REGISTRY_SYNC_MANAGER =
            "net/fabricmc/fabric/impl/registry/sync/RegistrySyncManager";

    private KeepClientsRejectedByRegistrySyncPass() {}

    @Override
    public String id() {
        return "keep-clients-rejected-by-registry-sync";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!FABRIC_REGISTRY_SYNC_MANAGER.equals(entryName.replace(".class", ""))) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var changed = false;
        for (var method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof MethodInsnNode call)
                        || !"net/minecraft/server/network/ServerConfigurationPacketListenerImpl".equals(call.owner)
                        || !"disconnect".equals(call.name)
                        || !"(Lnet/minecraft/network/chat/Component;)V".equals(call.desc)) {
                    continue;
                }
                // The receiver (the listener) and the reason are both on the stack already, which is
                // exactly the shape the hook takes, so only the call target changes.
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.owner = "net/neoforged/neoforge/network/registration/FabricRegistrySyncHooks";
                call.name = "keepInsteadOfDisconnecting";
                call.desc = "(Lnet/minecraft/server/network/ServerConfigurationPacketListenerImpl;"
                        + "Lnet/minecraft/network/chat/Component;)V";
                call.itf = false;
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Fabric API's registry-sync screen now keeps the client and warns the"
                + " player in chat instead of disconnecting");
        return writer.toByteArray();
    }


}
