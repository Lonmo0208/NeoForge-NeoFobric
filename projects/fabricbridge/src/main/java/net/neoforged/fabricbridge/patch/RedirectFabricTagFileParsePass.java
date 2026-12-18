package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RedirectFabricTagFileParsePass implements BytecodePass {
    public static final RedirectFabricTagFileParsePass INSTANCE = new RedirectFabricTagFileParsePass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RedirectFabricTagFileParsePass.class);

    private static final String FABRIC_CLIENT_TAG_LOADER = "net/fabricmc/fabric/impl/tag/client/ClientTagsLoader";

    private RedirectFabricTagFileParsePass() {}

    @Override
    public String id() {
        return "redirect-fabric-tag-file-parse";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!FABRIC_CLIENT_TAG_LOADER.equals(entryName.replace(".class", ""))) {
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
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKEINTERFACE
                        && "com/mojang/serialization/Codec".equals(call.owner)
                        && "parse".equals(call.name)
                        && "(Lcom/mojang/serialization/Dynamic;)Lcom/mojang/serialization/DataResult;".equals(call.desc)) {
                    call.setOpcode(Opcodes.INVOKESTATIC);
                    call.owner = "net/neoforged/neoforge/common/TagFileHooks";
                    call.name = "parseTagFile";
                    call.desc = "(Lcom/mojang/serialization/Codec;Lcom/mojang/serialization/Dynamic;)Lcom/mojang/serialization/DataResult;";
                    call.itf = false;
                    changed = true;
                }
            }
        }

        if (!changed) {
            LOGGER.info("[NeoFobric] Fabric's client tag loader no longer parses through Codec#parse; the"
                    + " fabric:remove redirect needs checking against it");
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed Fabric API's client tag loader at TagFileHooks for its tag file parse");
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }


}
