package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetItemStackDamageHookPass implements BytecodePass {
    public static final RetargetItemStackDamageHookPass INSTANCE = new RetargetItemStackDamageHookPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetItemStackDamageHookPass.class);

    private RetargetItemStackDamageHookPass() {}

    @Override
    public String id() {
        return "retarget-item-stack-damage-hook";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!"net/fabricmc/fabric/mixin/item/ItemStackMixin".equals(entryName.replace(".class", ""))) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        var playerOverload = "hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/server/level/ServerPlayer;";
        var entityOverload = "hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;";
        var changed = false;
        for (var method : node.methods) {
            for (var annotation : allAnnotationsOf(method)) {
                var at = readAnnotationValue(annotation, "at");
                var target = at == null ? null : readStringValue(at, "target");
                if (target == null || !target.contains(playerOverload)) {
                    continue;
                }
                writeStringValue(at, "target", target.replace(playerOverload, entityOverload));
                changed |= retypeParameter(method, "net/minecraft/server/level/ServerPlayer", "net/minecraft/world/entity/LivingEntity");
            }
        }

        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed Fabric's item damage hook at the overload NeoForge routes damage through");
        // The parameter type changed; existing StackMapTable frames still name the old type.
        var writer = frameWriter();
        node.accept(writer);
        return writer.toByteArray();
    }
}
