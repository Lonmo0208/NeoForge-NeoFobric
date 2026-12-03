/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.common.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Compatibility view of {@link NeoForgeSyncedConfig} for mods compiled against NeoForge builds from
 * before the COMMON/SERVER -> LOCAL/SYNCED rename (#3384).
 *
 * <p>The old class exposed the same five values, so this shim forwards to the current instance
 * instead of creating a second config file. New code should use {@link NeoForgeSyncedConfig}.
 *
 * @deprecated use {@link NeoForgeSyncedConfig}
 */
@Deprecated
public final class NeoForgeServerConfig {
    public static final ModConfigSpec SPEC = NeoForgeSyncedConfig.SPEC;
    public static final NeoForgeServerConfig INSTANCE = new NeoForgeServerConfig();

    public final ModConfigSpec.BooleanValue removeErroringBlockEntities = NeoForgeSyncedConfig.INSTANCE.removeErroringBlockEntities;
    public final ModConfigSpec.BooleanValue removeErroringEntities = NeoForgeSyncedConfig.INSTANCE.removeErroringEntities;
    public final ModConfigSpec.BooleanValue fullBoundingBoxLadders = NeoForgeSyncedConfig.INSTANCE.fullBoundingBoxLadders;
    public final ModConfigSpec.ConfigValue<String> permissionHandler = NeoForgeSyncedConfig.INSTANCE.permissionHandler;
    public final ModConfigSpec.BooleanValue advertiseDedicatedServerToLan = NeoForgeSyncedConfig.INSTANCE.advertiseDedicatedServerToLan;

    private NeoForgeServerConfig() {}
}
