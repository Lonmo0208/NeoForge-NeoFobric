package net.neoforged.fabricbridge.compbridlnk;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pointed compatibility for c2me: keep NeoForge's chunk lifecycle events firing under its chunk
 * system.
 *
 * <p>c2me replaces the vanilla chunk pipeline with its own scheduler. NeoForge posts
 * {@code ChunkEvent.Load} from {@code ChunkStatusTasks.full}, a method c2me never runs - it builds
 * its {@code LevelChunk} directly in {@code ServerAccessible#upgradeToThis}. As a result every
 * NeoForge listener of chunk load/unload silently stops seeing chunks while c2me is installed:
 * Lootr's conversion tracking (which queues containers and converts them once their chunk counts
 * as loaded) never fires, so loot chests stay vanilla chests.
 *
 * <p>c2me does invoke Fabric's {@code ServerChunkEvents} from its {@code LifecycleEventInvoker},
 * at exactly the moment a chunk becomes accessible and when it unloads. This patch prepends a
 * call to the platform's {@code ChunkEventBridge} to those two invocations, so NeoForge's events
 * fire with the same arguments at the same time. Vanilla's own post is left untouched: without
 * c2me this class does not exist, and with c2me that post does not run, so nothing fires twice.
 */
public final class C2meChunkEventsCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoFobric/Compat/C2meChunkEvents");

    private static final String INVOKER = "com/ishland/c2me/rewrites/chunksystem/common/fapi/LifecycleEventInvoker";
    private static final String BRIDGE = "net/neoforged/neoforge/event/level/ChunkEventBridge";
    private static final String LOAD_DESC = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Z)V";
    private static final String UNLOAD_DESC = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;)V";

    private C2meChunkEventsCompat() {}

    /**
     * {@return the class bytes with the NeoForge chunk-event call prepended, or {@code null} when
     * this is not c2me's chunk lifecycle invoker}
     */
    public static byte[] postNeoForgeChunkEvents(byte[] classBytes, String entryName) {
        var className = entryName.endsWith(".class")
                ? entryName.substring(0, entryName.length() - ".class".length())
                : entryName;
        if (!INVOKER.equals(className)) {
            return null;
        }
        try {
            var node = new ClassNode();
            try {
                new ClassReader(classBytes).accept(node, 0);
            } catch (Throwable t) {
                return null;
            }
            var patched = false;
            for (var method : node.methods) {
                if ("invokeChunkLoaded".equals(method.name) && LOAD_DESC.equals(method.desc)) {
                    method.instructions.insert(call("postLoad", LOAD_DESC, true));
                    patched = true;
                } else if ("invokeChunkUnload".equals(method.name) && UNLOAD_DESC.equals(method.desc)) {
                    method.instructions.insert(call("postUnload", UNLOAD_DESC, false));
                    patched = true;
                }
            }
            if (!patched) {
                return null;
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            LOGGER.info("[NeoFobric] c2me's chunk lifecycle invocations now also post NeoForge's ChunkEvent.Load/Unload");
            return writer.toByteArray();
        } catch (Throwable t) {
            // A failure here is advisory: without the call NeoForge's chunk listeners go silent, but
            // the launch must not lose c2me (and every other rewrite of the jar) over it.
            LOGGER.warn("[NeoFobric] Could not route c2me's chunk lifecycle into NeoForge's chunk events", t);
            return null;
        }
    }

    /**
     * Prepends {@code ChunkEventBridge.<name>(level, chunk[, newChunk])} to a static method whose
     * first three locals are the ServerLevel, the LevelChunk and (optionally) the new-chunk flag.
     */
    private static InsnList call(String name, String descriptor, boolean withNewChunk) {
        var insns = new InsnList();
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        if (withNewChunk) {
            insns.add(new VarInsnNode(Opcodes.ILOAD, 2));
        }
        insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE, name, descriptor, false));
        return insns;
    }
}
