/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.transform;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Internal names of types that Fabric mods' stack map frames mention although no mod or game jar
 * provides them, and that {@link FrameTypeStubProcessor} should hand to the platform's frame
 * computation as an inert {@code Object} subclass.
 *
 * <p>These used to be written into the patched jar copies as stub class entries. That made them
 * visible to classpath resource lookups ({@code getResource} returns them), which mods use to
 * detect what is installed: PolyCompose refuses to start when it sees any
 * {@code org/jetbrains/skia/Canvas.class}, and the stub generated for Compose's absent Skia frame
 * types triggered exactly that check. Keeping the names here instead of in the jars leaves the
 * classpath clean; the bytecode provider still resolves them while computing frames because
 * {@link FrameTypeStubProcessor} runs before frame computation.
 */
public final class FrameTypeStubs {
    private static final Set<String> INTERNAL_NAMES = ConcurrentHashMap.newKeySet();

    private FrameTypeStubs() {}

    /** {@return whether this internal name was seen as an absent frame type} */
    public static boolean contains(String internalName) {
        return INTERNAL_NAMES.contains(internalName);
    }

    /**
     * Records an absent frame type.
     *
     * @return {@code true} if this is the first time this name was recorded, so the caller can log it
     */
    public static boolean register(String internalName) {
        return INTERNAL_NAMES.add(internalName);
    }

    /** {@return a snapshot of all recorded internal names, for diagnostics} */
    public static Set<String> snapshot() {
        return Set.copyOf(INTERNAL_NAMES);
    }
}
