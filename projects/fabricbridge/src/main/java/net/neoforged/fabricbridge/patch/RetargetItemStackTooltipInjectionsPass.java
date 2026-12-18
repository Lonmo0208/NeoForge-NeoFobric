package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetItemStackTooltipInjectionsPass implements TargetAwarePass {
    public static final RetargetItemStackTooltipInjectionsPass INSTANCE = new RetargetItemStackTooltipInjectionsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetItemStackTooltipInjectionsPass.class);

    private RetargetItemStackTooltipInjectionsPass() {}

    @Override
    public String id() {
        return "retarget-item-stack-tooltip-injections";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (!"net/fabricmc/fabric/mixin/item/ItemStackMixin".equals(entryName.replace(".class", ""))) {
            return null;
        }
        if (!hasSplitItemStackTooltip(resolver)) {
            // 26.1.2: the vanilla method is still there, so the annotations already name it.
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
            for (var annotation : allAnnotationsOf(method)) {
                var target = readStringValue(annotation, "method");
                if (!"addDetailsToTooltip".equals(target)) {
                    continue;
                }
                var at = readAnnotationValue(annotation, "at");
                var anchor = at == null ? null : readStringValue(at, "target");
                var movedTo = anchor != null && anchor.contains("DefaultedRegistry;getKey")
                        ? "addDetailsToTooltipTail"
                        : "addDetailsToTooltipComponents";
                writeStringValue(annotation, "method", movedTo);
                changed = true;
            }
        }

        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Pointed Fabric's tooltip injections at the methods NeoForge split them into");
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static boolean hasSplitItemStackTooltip(java.util.function.Function<String, byte[]> resolver) {
        var split = false;
        try {
            var bytes = resolver.apply("net/minecraft/world/item/ItemStack");
            if (bytes != null) {
                var node = new ClassNode();
                new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (var method : node.methods) {
                    if ("addDetailsToTooltipComponents".equals(method.name)) {
                        split = true;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not read ItemStack to tell the tooltip shape", t);
        }
        return split;
    }

}
