package net.neoforged.fabricbridge.compbridlnk;

import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moves Fabric's transfer transactions onto the NeoForge transaction stack.
 *
 * <p>Fabric's transfer API runs its transactions on a thread-local stack of its own, while NeoForge runs
 * them on {@code net.neoforged.neoforge.transfer.transaction.Transaction}. Two stacks cannot both be
 * right: a Fabric storage rolls back through its transaction's close callbacks and a NeoForge handler
 * through its journals, so a transfer that touches both and then aborts would apply on one side and not
 * the other - duplicating or losing items. The four static entry points of Fabric's
 * {@code Transaction} are rewritten to the bridge's hooks, which hand out Fabric-shaped contexts over
 * NeoForge transactions; everything else in Fabric's transfer API goes through those entry points too
 * ({@code StorageUtil}'s simulate helpers included), so one stack serves both APIs.
 */
public final class TransferTransactionCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(TransferTransactionCompat.class);

    /** Fabric's transfer transactions, which this bridge moves onto the NeoForge transaction stack. */
    private static final String FABRIC_TRANSFER_TRANSACTION_CLASS =
            "net/fabricmc/fabric/api/transfer/v1/transaction/Transaction.class";

    /** Fabric's transaction entry point -> the hook that answers it instead. */
    private static final Map<String, String> FABRIC_TRANSFER_TRANSACTION_BRIDGES = Map.of(
            "openOuter()Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction;", "openOuter",
            "getLifecycle()Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction$Lifecycle;", "lifecycle",
            "getCurrentUnsafe()Lnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;", "currentUnsafe",
            "openNested(Lnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)Lnet/fabricmc/fabric/api/transfer/v1/transaction/Transaction;",
            "openNested");

    private static final String FABRIC_TRANSFER_HOOKS = "net/neoforged/fabricbridge/FabricTransferHooks";

    private TransferTransactionCompat() {}

    public static byte[] bridgeTransactions(byte[] classBytes, String entryName) {
        if (!FABRIC_TRANSFER_TRANSACTION_CLASS.equals(entryName)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                var hook = FABRIC_TRANSFER_TRANSACTION_BRIDGES.get(method.name + method.desc);
                if (hook == null) {
                    continue;
                }
                var argumentTypes = Type.getArgumentTypes(method.desc);
                var returnType = Type.getReturnType(method.desc);

                method.instructions.clear();
                method.tryCatchBlocks.clear();
                method.localVariables = null;
                method.visibleLocalVariableAnnotations = null;
                method.invisibleLocalVariableAnnotations = null;

                // The hook descriptor is all-Object, so a primitive parameter would be both loaded
                // with the wrong opcode and passed where a reference is expected.
                var allReferences = true;
                var isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
                var slotCursor = isStatic ? 0 : 1;
                for (var argumentType : argumentTypes) {
                    if (argumentType.getSort() < Type.ARRAY) {
                        allReferences = false;
                    }
                    slotCursor += argumentType.getSize();
                }
                if (!allReferences) {
                    continue;
                }
                var stack = 0;
                var slot = isStatic ? 0 : 1;
                for (var argumentType : argumentTypes) {
                    method.instructions.add(new VarInsnNode(argumentType.getOpcode(Opcodes.ILOAD), slot));
                    slot += argumentType.getSize();
                    stack += argumentType.getSize();
                }
                // The hooks answer in Object so the bridge can compile without the game and Fabric API on
                // its classpath; the verifier needs the cast back to Fabric's type spelled out.
                method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, FABRIC_TRANSFER_HOOKS, hook,
                        "(" + "Ljava/lang/Object;".repeat(argumentTypes.length) + ")Ljava/lang/Object;", false));
                method.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, returnType.getInternalName()));
                method.instructions.add(new InsnNode(returnType.getOpcode(Opcodes.IRETURN)));
                method.maxStack = Math.max(stack + 1, returnType.getSize());
                method.maxLocals = slotCursor;
                changed = true;
            }
            if (!changed) {
                return null;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Moved Fabric's transfer transactions onto the NeoForge transaction stack in {}",
                    entryName);
            return writer.toByteArray();
        } catch (Exception e) {
            LOGGER.warn("[NeoFobric] Failed to bridge Fabric's transfer transactions in {}", entryName, e);
            return null;
        }
    }
}
