package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns fabric-networking's "Unknown addon" throw into an early return.
 *
 * <p>The base listener's custom-payload router expects the play-phase listener to answer for its own
 * payloads and throws {@code IllegalStateException("Unknown addon")} when it is not a configuration
 * listener. NeoForge's own patch adds a {@code super.handleCustomPayload(packet)} call to the play
 * listener, so the router runs for play traffic and killed the connection with the first Fabric payload
 * after login. Removing the whole handler would also stop the configuration-phase router that every
 * join goes through, so only the throw is replaced: the configuration path keeps answering and a play
 * payload falls through to the play-phase handler and then to NeoForge's own handling.
 */
public final class NeutraliseUnknownAddonThrowPass implements BytecodePass {
    public static final NeutraliseUnknownAddonThrowPass INSTANCE = new NeutraliseUnknownAddonThrowPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(NeutraliseUnknownAddonThrowPass.class);
    private static final String TARGET =
            "net/fabricmc/fabric/mixin/networking/ServerCommonPacketListenerImplMixin";

    private NeutraliseUnknownAddonThrowPass() {}

    @Override
    public String id() {
        return "fabric-networking-unknown-addon-throw";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (!TARGET.equals(internalName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var patched = 0;
        for (var method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof LdcInsnNode ldc) || !"Unknown addon".equals(ldc.cst)) {
                    continue;
                }
                // Walk back to the exception construction and forward to its ATHROW.
                var start = insn;
                for (int i = 0; i < 4 && start != null; i++) {
                    start = start.getPrevious();
                    if (start instanceof TypeInsnNode) {
                        break;
                    }
                }
                var end = insn;
                while (end != null && end.getOpcode() != Opcodes.ATHROW) {
                    end = end.getNext();
                }
                if (start == null || end == null) {
                    continue;
                }
                // Every instruction from the exception construction up to the throw becomes a no-op,
                // and the throw itself becomes the method's return. Keeping the instruction nodes in
                // place (instead of deleting them) leaves labels and line numbers where the debug
                // table expects them.
                for (var victim = start; victim != null; ) {
                    var after = victim.getNext();
                    if (victim.getOpcode() >= 0) {
                        method.instructions.set(victim,
                                victim == end ? new InsnNode(Opcodes.RETURN) : new InsnNode(Opcodes.NOP));
                    }
                    if (victim == end) {
                        break;
                    }
                    victim = after;
                }
                patched++;
                break;
            }
        }
        if (patched == 0) {
            return null;
        }
        LOGGER.info("[NeoFobric] Let a play-phase Fabric payload fall through instead of failing the connection");
        return writeClass(node);
    }

    private static byte[] writeClass(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
