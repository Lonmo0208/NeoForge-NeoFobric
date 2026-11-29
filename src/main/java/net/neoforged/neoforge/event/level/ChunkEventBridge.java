/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.event.level;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Entry point for Fabric chunk-system mods that replace vanilla's chunk pipeline.
 *
 * <p>c2me builds its own {@code LevelChunk} instances and never runs
 * {@code ChunkStatusTasks.full}, which is where NeoForge posts {@link ChunkEvent.Load}. It does
 * invoke Fabric's {@code ServerChunkEvents}, so the bridge routes those invocations here to keep
 * NeoForge's chunk lifecycle events firing with their usual meaning.
 */
public final class ChunkEventBridge {
    private ChunkEventBridge() {}

    public static void postLoad(ServerLevel level, LevelChunk chunk, boolean newChunk) {
        NeoForge.EVENT_BUS.post(new ChunkEvent.Load(chunk, newChunk));
    }

    public static void postUnload(ServerLevel level, LevelChunk chunk) {
        NeoForge.EVENT_BUS.post(new ChunkEvent.Unload(chunk));
    }
}
