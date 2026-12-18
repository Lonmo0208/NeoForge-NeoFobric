package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetRenamedModConfigTypesPass implements BytecodePass {
    public static final RetargetRenamedModConfigTypesPass INSTANCE = new RetargetRenamedModConfigTypesPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetRenamedModConfigTypesPass.class);

    private static final String MOD_CONFIG_TYPE_OWNER = "net/neoforged/fml/config/ModConfig$Type";

    private RetargetRenamedModConfigTypesPass() {}

    @Override
    public String id() {
        return "retarget-renamed-mod-config-types";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (classBytes == null || !containsAscii(classBytes, MOD_CONFIG_TYPE_OWNER)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var renamed = 0;
            for (var method : node.methods) {
                for (var insn : method.instructions) {
                    if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field && MOD_CONFIG_TYPE_OWNER.equals(field.owner)) {
                        switch (field.name) {
                            case "COMMON" -> {
                                field.name = "LOCAL";
                                renamed++;
                            }
                            case "SERVER" -> {
                                field.name = "SYNCED";
                                renamed++;
                            }
                            default -> {
                            }
                        }
                    }
                }
            }
            if (renamed == 0) {
                return null;
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            LOGGER.info("[NeoFobric] Renamed {} old ModConfig.Type constant reference(s) in {}", renamed, entryName);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not rename the old ModConfig.Type constants in {}", entryName, t);
            return null;
        }
    }
}
