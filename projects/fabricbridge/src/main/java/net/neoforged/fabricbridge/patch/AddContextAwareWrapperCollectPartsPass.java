package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AddContextAwareWrapperCollectPartsPass implements BytecodePass {
    public static final AddContextAwareWrapperCollectPartsPass INSTANCE = new AddContextAwareWrapperCollectPartsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(AddContextAwareWrapperCollectPartsPass.class);

    private static final String COLLECT_PARTS_5ARG =
            "(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;"
                    + "Ljava/util/List;)V";

    private AddContextAwareWrapperCollectPartsPass() {}

    @Override
    public String id() {
        return "add-context-aware-wrapper-collect-parts";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/api/client/model/loading/v1/wrapper/WrapperBlockStateModel.class"
                .equals(entryName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        for (var method : node.methods) {
            if ("collectParts".equals(method.name) && COLLECT_PARTS_5ARG.equals(method.desc)) {
                return null;
            }
        }
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "collectParts", COLLECT_PARTS_5ARG, null, null);
        var insns = method.instructions;
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "wrapped",
                "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;"));
        for (var slot = 1; slot < 6; slot++) {
            insns.add(new VarInsnNode(Opcodes.ALOAD, slot));
        }
        insns.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,
                "net/minecraft/client/renderer/block/dispatch/BlockStateModel", "collectParts",
                COLLECT_PARTS_5ARG, true));
        insns.add(new InsnNode(Opcodes.RETURN));
        method.maxStack = 6;
        method.maxLocals = 6;
        node.methods.add(method);
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Made Fabric's block model wrapper pass the level-aware collectParts "
                + "call through to the wrapped model");
        return writer.toByteArray();
    }


}
