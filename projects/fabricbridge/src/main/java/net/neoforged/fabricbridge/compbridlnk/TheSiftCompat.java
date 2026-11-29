package net.neoforged.fabricbridge.compbridlnk;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Targeted compatibility patch for Mielon's The Sift.
 *
 * <p>The Sift's {@code SiftChunkSerializerMixin} keeps two ints
 * ({@code the_sift:terrain_generation}, {@code the_sift:surface_transition}) in its chunks' NBT so
 * its dimension can migrate partially generated chunks and re-apply surface transitions. They are
 * written in {@code parse}/{@code copyOf}/{@code write} and applied in {@code read}.
 *
 * <p>Its {@code read} handler ends with an unconditional
 * {@code CallbackInfoReturnable.setReturnValue(loaded)}. That injection is cancellable, so setting
 * the value cancels the injection point and skips every later RETURN handler on
 * {@code SerializableChunkData.read} - including ScalableLux's, which is what copies the saved
 * block/sky light back onto the chunk. The overworld only ever gets the same chunk back from
 * {@code SiftTerrainUpgrade.load}, yet the cancel still happens, so a re-entered world has no block
 * light until a block update relights the section.
 *
 * <p>The patch redirects that one call to a helper that sets the return value only when
 * {@code load} actually returned a different chunk. Same-dimension upgrades keep working, the
 * generation counters are still persisted, and outside {@code the_sift:the_sift} the injection no
 * longer cancels ScalableLux's light restore.
 */
public final class TheSiftCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoFobric/Compat/TheSift");

    private static final String MIXIN = "mielon/thesift/mixin/SiftChunkSerializerMixin";
    private static final String HANDLER = "theSift$readGeneration";
    private static final String HELPER = "theSift$setReturnValueIfChanged";
    private static final String CALLBACK = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
    private static final String HELPER_DESC = "(L" + CALLBACK + ";Ljava/lang/Object;)V";

    private TheSiftCompat() {}

    /**
     * {@return the class bytes with the unconditional {@code setReturnValue} redirected, or
     * {@code null} when this is not The Sift's serializer mixin}
     */
    public static byte[] keepLightRestoreHook(byte[] classBytes, String entryName) {
        var className = entryName.endsWith(".class")
                ? entryName.substring(0, entryName.length() - ".class".length())
                : entryName;
        if (!MIXIN.equals(className)) {
            return null;
        }
        var node = new org.objectweb.asm.tree.ClassNode();
        try {
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var redirected = false;
        for (var method : node.methods) {
            if (!HANDLER.equals(method.name)) {
                continue;
            }
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                        && CALLBACK.equals(call.owner)
                        && "setReturnValue".equals(call.name)
                        && "(Ljava/lang/Object;)V".equals(call.desc)) {
                    call.setOpcode(Opcodes.INVOKESTATIC);
                    call.owner = MIXIN;
                    call.name = HELPER;
                    call.desc = HELPER_DESC;
                    call.itf = false;
                    redirected = true;
                }
            }
        }
        if (!redirected) {
            return null;
        }
        node.methods.add(helper());
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        LOGGER.info("[NeoFobric] The Sift's chunk serializer now sets its return value only when it"
                + " actually replaced the chunk, so ScalableLux's light restore is not cancelled");
        return writer.toByteArray();
    }

    /**
     * {@return the helper that sets the value only on a real replacement}
     *
     * <p>Static because the injection's stack shape ({@code callback, value}) already matches a
     * {@code (CallbackInfoReturnable, Object)V} call, so the redirect changes one opcode instead of
     * rewriting the handler - and the handler keeps the frames it was verified with.
     */
    private static MethodNode helper() {
        var method = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                HELPER, HELPER_DESC, null, null);
        var end = new LabelNode();
        var insns = method.instructions;
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, CALLBACK, "getReturnValue",
                "()Ljava/lang/Object;", false));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IF_ACMPEQ, end));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, CALLBACK, "setReturnValue",
                "(Ljava/lang/Object;)V", false));
        insns.add(end);
        insns.add(new FrameNode(Opcodes.F_NEW, 2, new Object[] {CALLBACK, "java/lang/Object"},
                0, new Object[0]));
        insns.add(new InsnNode(Opcodes.RETURN));
        method.maxLocals = 2;
        return method;
    }
}
