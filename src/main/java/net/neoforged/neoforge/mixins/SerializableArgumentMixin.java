/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.mixins;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.StringArgument;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * NeoFobric: lets commands built with the pre-26.4 Brigadier argument types still be registered and sent.
 *
 * <p>26.4 changed command arguments from plain Brigadier {@link ArgumentType}s to
 * {@link SerializableArgument}s, because the command tree packet now serializes each argument through a codec.
 * {@link SerializableArgument#castOrThrow} is the gate: every argument that is not one of the new wrappers is
 * rejected, and the rejection surfaces as {@code UnsupportedOperationException: Invalid argument type} the
 * moment a mod adds the command node - the server cannot send a tree it cannot encode. Mods written before
 * 26.4 (and older parts of mods that were only partially updated) build their nodes with
 * {@code BoolArgumentType.bool()} and friends, which are exactly such plain types; on a stock NeoForge 26.4
 * they load fine and then take the command dispatcher down with them.
 *
 * <p>The six vanilla Brigadier argument types have serializable equivalents in 26.4, and their state is
 * recoverable: a bool is the singleton, the numeric types carry min/max, and string types carry one of the
 * three quoting modes. This mixin maps them onto those equivalents before the cast gives up, so the tree can
 * be encoded and the client parses the node exactly like it did before 26.4. The node on the server keeps the
 * mod's original type, so command execution is unchanged. Any other argument type cannot be expressed in the
 * packet at all; those travel as greedy strings, since a single unknown type would otherwise fail the whole
 * command tree and disconnect every joining player (see the fallback below).
 *
 * <p>Fabric's command API validates every {@code Commands.argument} call through this same method, so the
 * mapping also lets Fabric mods use the legacy types.
 */
@Mixin(SerializableArgument.class)
public interface SerializableArgumentMixin {
    @Inject(method = "castOrThrow", at = @At("HEAD"), cancellable = true)
    private static void neofobric$adaptLegacyArgument(ArgumentType<?> argument,
            CallbackInfoReturnable<SerializableArgument.BrigadierWrapper<?>> callback) {
        var adapted = neofobric$adapt(argument);
        if (adapted != null) {
            callback.setReturnValue(adapted);
        }
    }

    private static SerializableArgument.BrigadierWrapper<?> neofobric$adapt(ArgumentType<?> argument) {
        if (argument instanceof BoolArgumentType) {
            return neofobric$wrap(BooleanArgument.INSTANCE);
        }
        if (argument instanceof IntegerArgumentType integer) {
            return neofobric$wrap(new IntegerArgument(neofobric$bounds(
                    integer.getMinimum(), integer.getMaximum(), Integer.MIN_VALUE, Integer.MAX_VALUE)));
        }
        if (argument instanceof LongArgumentType longArgument) {
            return neofobric$wrap(new LongArgument(neofobric$bounds(
                    longArgument.getMinimum(), longArgument.getMaximum(), Long.MIN_VALUE, Long.MAX_VALUE)));
        }
        if (argument instanceof FloatArgumentType floatArgument) {
            return neofobric$wrap(new FloatArgument(neofobric$bounds(
                    floatArgument.getMinimum(), floatArgument.getMaximum(), -Float.MAX_VALUE, Float.MAX_VALUE)));
        }
        if (argument instanceof DoubleArgumentType doubleArgument) {
            return neofobric$wrap(new DoubleArgument(neofobric$bounds(
                    doubleArgument.getMinimum(), doubleArgument.getMaximum(), -Double.MAX_VALUE, Double.MAX_VALUE)));
        }
        if (argument instanceof StringArgumentType string) {
            return switch (string.getType()) {
                case SINGLE_WORD -> neofobric$wrap(StringArgument.Word.INSTANCE);
                case QUOTABLE_PHRASE -> neofobric$wrap(StringArgument.Quoted.INSTANCE);
                case GREEDY_PHRASE -> neofobric$wrap(StringArgument.Greedy.INSTANCE);
            };
        }
        // Anything else - a mod's own ArgumentType, which has no serializable equivalent here - still
        // cannot be encoded as itself. Failing the cast takes the whole command tree down: the packet is
        // built for every command at once, so one unknown type disconnects every player that joins, with
        // nothing but "network protocol error" on the client (fzzy_config's ValidScopesArgumentType did
        // exactly that). The node travels as a greedy string instead: the server keeps the mod's type and
        // parses and executes with it, while the client gets a permissive stand-in - its local parse of
        // that node matches anything, and the suggestions the server computes for it degrade to none.
        net.neoforged.neoforge.common.CommandArgumentCompat.noteSerializedAsGreedyString(argument);
        return neofobric$wrap(StringArgument.Greedy.INSTANCE);
    }

    /// Rebuilds the min/max pair the way the 26.4 argument classes encode it: an omitted bound means
    /// "unbounded on that side", and a fully unbounded range stays empty instead of spelling out both
    /// extremes (the Brigadier types report their full range as the default minimum and maximum).
    private static <T extends Comparable<T>> MinMaxBounds.Bounds<T> neofobric$bounds(
            T min, T max, T defaultMin, T defaultMax) {
        if (min.equals(defaultMin)) {
            return max.equals(defaultMax) ? MinMaxBounds.Bounds.any() : MinMaxBounds.Bounds.atMost(max);
        }
        return max.equals(defaultMax) ? MinMaxBounds.Bounds.atLeast(min) : MinMaxBounds.Bounds.between(min, max);
    }

    @SuppressWarnings("unchecked")
    private static <T> SerializableArgument.BrigadierWrapper<T> neofobric$wrap(SerializableArgument.ContextFree<T> argument) {
        return (SerializableArgument.BrigadierWrapper<T>) argument.toBrigadier();
    }
}
