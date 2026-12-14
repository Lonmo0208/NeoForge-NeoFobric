/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.mixins;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * NeoFobric: lets commands carry suggestions written the pre-26.4 way again.
 *
 * <p>26.4 wrapped command suggestions in {@link CustomSuggestion} for the same reason it wrapped
 * arguments: the command tree packet has to encode them. {@link CustomSuggestion#castOrThrow} is the
 * gate, and mods written before 26.4 pass a plain Brigadier {@link SuggestionProvider} (or nothing
 * at all) to {@code suggests(...)}: on a stock NeoForge 26.4 the call throws
 * {@code UnsupportedOperationException: Invalid suggestion type} while the command tree is built -
 * during datapack reload, which fails the whole level load ("Failed to load level data or
 * datapacks", the save cannot be opened at all). Fabric's command API also validates every
 * {@code suggests} call through this same method, so its validator killed female_gender_mod's
 * mannequin command that way.
 *
 * <p>A non-wrapper suggestion travels as a server-only suggestion: the server keeps the mod's own
 * provider and tab completion keeps working there, while clients get the "ask the server" marker.
 * A null suggestion degrades to an always-empty provider - the node still encodes, and the loss is
 * that node's completions on the client.
 */
@Mixin(CustomSuggestion.class)
public interface CustomSuggestionMixin {
    @Inject(method = "castOrThrow", at = @At("HEAD"), cancellable = true)
    private static void neofobric$adaptLegacySuggestion(SuggestionProvider<?> original,
            CallbackInfoReturnable<CustomSuggestion.BrigadierWrapper<?>> callback) {
        if (original instanceof CustomSuggestion.BrigadierWrapper<?> wrapper) {
            return;
        }
        var adapted = original == null ? neofobric$empty() : neofobric$serverOnly(original);
        callback.setReturnValue(new CustomSuggestion.BrigadierWrapper<>(adapted));
    }

    @SuppressWarnings("unchecked")
    private static ServerOnlyCustomSuggestion neofobric$serverOnly(SuggestionProvider<?> original) {
        return (server, context, builder) -> original.getSuggestions(
                (CommandContext) context, builder);
    }

    private static ServerOnlyCustomSuggestion neofobric$empty() {
        return (server, context, builder) -> builder.buildFuture();
    }
}
