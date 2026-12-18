package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Points Fabric API's vanilla tooltip order scan at {@code ItemStack#addDetailsToTooltipComponents}.
 *
 * <p>{@code VanillaTooltipProviderOrder} reads component field references out of
 * {@code ItemStack#addDetailsToTooltip}'s bytecode; NeoForge moved the vanilla list into the private
 * {@code addDetailsToTooltipComponents} method, which still carries the exact vanilla order.
 */
public final class TooltipOrderScanPass implements BytecodePass {
    public static final TooltipOrderScanPass INSTANCE = new TooltipOrderScanPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(TooltipOrderScanPass.class);
    private static final String FABRIC_TOOLTIP_ORDER_SCANNER = "net/fabricmc/fabric/impl/item/VanillaTooltipProviderOrder";

    private TooltipOrderScanPass() {}

    @Override
    public String id() {
        return "fabric-tooltip-order-scan";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!FABRIC_TOOLTIP_ORDER_SCANNER.equals(entryName.replace(".class", ""))) {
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
                if (insn instanceof LdcInsnNode ldc && "addDetailsToTooltip".equals(ldc.cst)) {
                    ldc.cst = "addDetailsToTooltipComponents";
                    changed = true;
                }
            }
        }

        if (!changed) {
            LOGGER.info("[NeoFobric] {} no longer names addDetailsToTooltip; the vanilla tooltip order scan"
                    + " needs checking against NeoForge's ItemStack", FABRIC_TOOLTIP_ORDER_SCANNER.replace('/', '.'));
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed Fabric API's vanilla tooltip order scan at ItemStack#addDetailsToTooltipComponents");
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
