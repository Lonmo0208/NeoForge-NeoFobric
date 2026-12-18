package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

class TooltipOrderScanPassTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/impl/item/VanillaTooltipProviderOrder.class";

    private static byte[] scanner(String literal) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Scanner", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "scan", "()Ljava/lang/String;", null, null);
        method.instructions.add(new LdcInsnNode(literal));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsTheTooltipScanAtTheNeoForgeComponentMethod() {
        var out = TooltipOrderScanPass.INSTANCE.apply(scanner("addDetailsToTooltip"), ENTRY);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var ldc = (LdcInsnNode) AsmTestSupport.read(out).methods.get(0).instructions.getFirst();
        assertEquals("addDetailsToTooltipComponents", ldc.cst);
    }

    @Test
    void ignoresOtherClassesAndMissingStrings() {
        assertNull(TooltipOrderScanPass.INSTANCE.apply(scanner("addDetailsToTooltip"), "test/Other.class"));
        assertNull(TooltipOrderScanPass.INSTANCE.apply(scanner("somethingElse"), ENTRY));
    }
}
