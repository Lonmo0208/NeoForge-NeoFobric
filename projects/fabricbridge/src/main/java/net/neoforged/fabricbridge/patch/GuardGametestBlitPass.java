package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Guards the client gametest API's framebuffer-blit wrap against the early-display handoff.
 *
 * <p>The wrap copies frames for the API's screenshot assertions and also runs during the loading-screen
 * handoff, where {@code Minecraft.gameRenderer} does not exist yet. The handler then dereferences null,
 * throws, and aborts the handoff; the window never finishes coming up and a game test that asks for a
 * world waits on a screen that never closes. A null check before the rest of the handler returns the
 * method's default value (void for OpenGL, {@code null} for Vulkan's VkImageBlit.Buffer wrapper).
 */
public final class GuardGametestBlitPass implements BytecodePass {
    public static final GuardGametestBlitPass INSTANCE = new GuardGametestBlitPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardGametestBlitPass.class);
    private static final String GL_WRAPPER = "net/fabricmc/fabric/mixin/client/gametest/input/GlCommandEncoderMixin";
    private static final String VULKAN_WRAPPER = "net/fabricmc/fabric/mixin/client/gametest/input/VulkanGpuSurfaceMixin";

    private GuardGametestBlitPass() {}

    @Override
    public String id() {
        return "gametest-blit-early-display-guard";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (!GL_WRAPPER.equals(internalName) && !VULKAN_WRAPPER.equals(internalName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var patched = 0;
        for (var method : node.methods) {
            if (!"blitFrameBuffer".equals(method.name) || method.instructions == null) {
                continue;
            }
            var first = method.instructions.getFirst();
            if (first == null) {
                continue;
            }
            var start = new LabelNode();
            var guard = new InsnList();
            guard.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/minecraft/client/Minecraft", "getInstance",
                    "()Lnet/minecraft/client/Minecraft;", false));
            guard.add(new FieldInsnNode(Opcodes.GETFIELD, "net/minecraft/client/Minecraft",
                    "gameRenderer", "Lnet/minecraft/client/renderer/GameRenderer;"));
            guard.add(new JumpInsnNode(Opcodes.IFNONNULL, start));
            var returnType = Type.getReturnType(method.desc);
            switch (returnType.getSort()) {
                case Type.VOID -> guard.add(new InsnNode(Opcodes.RETURN));
                case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                    guard.add(new InsnNode(Opcodes.ICONST_0));
                    guard.add(new InsnNode(Opcodes.IRETURN));
                }
                case Type.LONG -> {
                    guard.add(new InsnNode(Opcodes.LCONST_0));
                    guard.add(new InsnNode(Opcodes.LRETURN));
                }
                case Type.FLOAT -> {
                    guard.add(new InsnNode(Opcodes.FCONST_0));
                    guard.add(new InsnNode(Opcodes.FRETURN));
                }
                case Type.DOUBLE -> {
                    guard.add(new InsnNode(Opcodes.DCONST_0));
                    guard.add(new InsnNode(Opcodes.DRETURN));
                }
                default -> {
                    guard.add(new InsnNode(Opcodes.ACONST_NULL));
                    guard.add(new InsnNode(Opcodes.ARETURN));
                }
            }
            guard.add(start);
            // The IFNONNULL target is inside the method, not at offset 0: class file version >= 50
            // requires a stack map frame at every branch target. The guard changes no locals.
            guard.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insertBefore(first, guard);
            patched++;
            break;
        }
        if (patched == 0) {
            return null;
        }
        LOGGER.info("[NeoFobric] Guarded the client gametest blit against the early-display handoff");
        return writeClass(node);
    }

    private static byte[] writeClass(ClassNode node) {
        // The guard adds one stack value at method entry; COMPUTE_MAXS also covers tiny synthetic
        // handlers whose original max_stack did not account for the inserted Minecraft lookup.
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }
}
