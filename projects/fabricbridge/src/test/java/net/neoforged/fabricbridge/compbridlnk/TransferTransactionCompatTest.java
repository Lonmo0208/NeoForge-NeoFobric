package net.neoforged.fabricbridge.compbridlnk;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.neoforged.fabricbridge.patch.AsmTestSupport;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

class TransferTransactionCompatTest {
    private static final String TRANSACTION =
            "net/fabricmc/fabric/api/transfer/v1/transaction/Transaction";

    private static byte[] transactionClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TRANSACTION, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "openOuter",
                "()L" + TRANSACTION + ";", null, null);
        method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void routesStaticEntryPointsToTheNeoForgeTransactionHooks() {
        var out = TransferTransactionCompat.bridgeTransactions(transactionClass(), TRANSACTION + ".class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.stream()
                .filter(m -> m.name.equals("openOuter")).findFirst().orElseThrow();
        var insns = method.instructions.toArray();
        assertTrue(insns[0] instanceof MethodInsnNode call
                && call.getOpcode() == Opcodes.INVOKESTATIC
                && call.owner.equals("net/neoforged/fabricbridge/FabricTransferHooks")
                && call.name.equals("openOuter")
                && call.desc.equals("()Ljava/lang/Object;"));
        assertTrue(insns[1] instanceof TypeInsnNode cast
                && cast.getOpcode() == Opcodes.CHECKCAST
                && cast.desc.equals(TRANSACTION));
        assertTrue(insns[2].getOpcode() == Opcodes.ARETURN);
    }

    @Test
    void ignoresOtherClasses() {
        assertNull(TransferTransactionCompat.bridgeTransactions(transactionClass(), "net/example/Other.class"));
    }
}
