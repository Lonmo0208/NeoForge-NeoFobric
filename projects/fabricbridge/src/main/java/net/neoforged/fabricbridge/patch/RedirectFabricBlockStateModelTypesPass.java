package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RedirectFabricBlockStateModelTypesPass implements BytecodePass {
    public static final RedirectFabricBlockStateModelTypesPass INSTANCE = new RedirectFabricBlockStateModelTypesPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RedirectFabricBlockStateModelTypesPass.class);

    private RedirectFabricBlockStateModelTypesPass() {}

    @Override
    public String id() {
        return "redirect-fabric-blockstate-model-types";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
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
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "net/fabricmc/fabric/api/client/model/loading/v1/CustomUnbakedBlockStateModel".equals(call.owner)
                        && "register".equals(call.name)
                        && "(Lnet/minecraft/resources/Identifier;Lcom/mojang/serialization/MapCodec;)V".equals(call.desc)) {
                    call.owner = "net/neoforged/neoforge/client/model/block/BlockStateModelHooks";
                    call.name = "registerFabricModelType";
                    call.itf = false;
                    changed = true;
                }
            }
        }

        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed Fabric's blockstate model type registration at BlockStateModelHooks");
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }


}
