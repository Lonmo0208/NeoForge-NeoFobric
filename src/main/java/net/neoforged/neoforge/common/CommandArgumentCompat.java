/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.common;

import com.mojang.brigadier.arguments.ArgumentType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Support code for the command-argument compatibility in {@code SerializableArgumentMixin}.
 *
 * <p>The mixin is an interface (the 26.4 command argument type is an interface), and interface mixins may not
 * declare fields - the logger lives here instead. See the mixin for what the greedy-string fallback is for.
 */
public final class CommandArgumentCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoFobric/Commands");

    private CommandArgumentCompat() {}

    public static void noteSerializedAsGreedyString(ArgumentType<?> argument) {
        LOGGER.debug("[NeoFobric] Command argument type {} has no 26.4 serializable equivalent;"
                + " serializing it as a greedy string", argument.getClass().getName());
    }
}
