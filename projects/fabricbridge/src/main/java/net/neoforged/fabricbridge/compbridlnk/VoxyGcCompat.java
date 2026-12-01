/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.compbridlnk;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pointed compatibility for Voxy: keep its forced full GC from stalling the render thread.
 *
 * <p>Voxy recreates its render engine whenever the level extractor refreshes (entering a world,
 * changing render distance, reloading resources, changing dimension). Its
 * {@code VoxyRenderSystem.<init>} unconditionally calls {@code System.gc()} first. On a mod-heavy
 * instance (several gigabytes of live objects) that full GC blocks the render thread for tens of
 * seconds: our thread dumps caught 27-32 second frames parked in
 * {@code Runtime.gc -> VoxyRenderSystem.<init>}. It is not a memory emergency - the heap is around
 * half full - so the collection only costs time.
 *
 * <p>This patch redirects that one call to {@link #maybeGc()}, which still collects when the heap is
 * actually under pressure but leaves the common case alone.
 */
public final class VoxyGcCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoFobric/Compat/Voxy");
    private static final String TARGET = "me/cortex/voxy/client/core/VoxyRenderSystem";
    private static final String OWNER = "net/neoforged/fabricbridge/compbridlnk/VoxyGcCompat";
    /** Only force a collection when more than this fraction of the heap is live. */
    private static final double PRESSURE_THRESHOLD = 0.85D;

    private VoxyGcCompat() {}

    /** Drop-in replacement for {@code System.gc()} in Voxy's renderer construction. */
    public static void maybeGc() {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        if (used > (long) (runtime.maxMemory() * PRESSURE_THRESHOLD)) {
            System.gc();
        }
    }

    /**
     * {@return the class bytes with Voxy's forced {@code System.gc()} redirected, or {@code null}
     * when this is not Voxy's render system}
     */
    public static byte[] replaceForcedGc(byte[] classBytes, String entryName) {
        String className = entryName.endsWith(".class")
                ? entryName.substring(0, entryName.length() - ".class".length())
                : entryName;
        if (!TARGET.equals(className)) {
            return null;
        }
        ClassNode node = new ClassNode();
        try {
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        boolean patched = false;
        for (MethodNode method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESTATIC
                        && "java/lang/System".equals(call.owner)
                        && "gc".equals(call.name)
                        && "()V".equals(call.desc)) {
                    method.instructions.set(call,
                            new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "maybeGc", "()V", false));
                    patched = true;
                }
            }
        }
        if (!patched) {
            return null;
        }
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Voxy's forced System.gc() in VoxyRenderSystem now runs only under heap pressure");
        return writer.toByteArray();
    }
}
