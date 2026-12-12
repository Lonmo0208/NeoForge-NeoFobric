/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client.gui;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderHudLayerEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.NeoForgeMod;

/**
 * NeoFobric: runs Fabric's HUD elements around the vanilla HUD layers they were attached to.
 *
 * <p>Fabric's HUD API is layered the same way this one is, but its elements are attached around a vanilla
 * <em>render call</em> - a mixin wraps the individual layer calls in {@code Hud#extractRenderState} so that a
 * Fabric element renders before, after or instead of one of them. This tree renders the layers through
 * {@link HudLayerManager} instead, so those call sites are gone, and with them every Fabric element attached to
 * them (Fabric's own HUD test mod draws markers into the layers and asserts they appear).
 *
 * <p>The layers themselves are still there, under the ids in {@link VanillaHudLayers}, and this class maps
 * Fabric's element ids onto them: for a layer Fabric has elements around, the layer is taken over in
 * {@link RenderHudLayerEvent.Pre} - cancelled, Fabric's elements run with the layer's own render passed in as
 * the vanilla pass-through, and the corresponding {@link RenderHudLayerEvent.Post} posted by hand so listeners
 * see the layer as rendered.
 *
 * <p>Everything Fabric-side is reached through the bridge, so this class does nothing when the renderer API is
 * not in the mod set.
 */
@EventBusSubscriber(value = Dist.CLIENT, modid = NeoForgeMod.MOD_ID)
public final class FabricHudLayers {
    /**
     * The vanilla layers Fabric's element registry is organised around, each with the Fabric element id whose
     * elements render around it.
     *
     * <p>Fabric's ids predate this tree's layer ids and are its own names for the same layers, so the mapping
     * is by layer, not by name. The one the mapping cannot express is left out: a Fabric element attached to
     * the spectator menu, which this tree renders inside the hotbar layer on the spectator branch.
     */
    private static final Map<Identifier, String> FABRIC_ELEMENT_IDS = Map.ofEntries(
            Map.entry(VanillaHudLayers.CAMERA_OVERLAYS, "minecraft:misc_overlays"),
            Map.entry(VanillaHudLayers.CROSSHAIR, "minecraft:crosshair"),
            Map.entry(VanillaHudLayers.HOTBAR, "minecraft:hotbar"),
            Map.entry(VanillaHudLayers.PLAYER_HEALTH, "minecraft:health_bar"),
            Map.entry(VanillaHudLayers.ARMOR_LEVEL, "minecraft:armor_bar"),
            Map.entry(VanillaHudLayers.FOOD_LEVEL, "minecraft:food_bar"),
            Map.entry(VanillaHudLayers.AIR_LEVEL, "minecraft:air_bar"),
            Map.entry(VanillaHudLayers.VEHICLE_HEALTH, "minecraft:mount_health"),
            Map.entry(VanillaHudLayers.CONTEXTUAL_INFO_BAR_BACKGROUND, "minecraft:info_bar"),
            Map.entry(VanillaHudLayers.EXPERIENCE_LEVEL, "minecraft:experience_level"),
            Map.entry(VanillaHudLayers.CONTEXTUAL_INFO_BAR, "minecraft:info_bar_foreground"),
            Map.entry(VanillaHudLayers.SELECTED_ITEM_NAME, "minecraft:held_item_tooltip"),
            Map.entry(VanillaHudLayers.SPECTATOR_TOOLTIP, "minecraft:spectator_tooltip"),
            Map.entry(VanillaHudLayers.EFFECTS, "minecraft:mob_effects"),
            Map.entry(VanillaHudLayers.BOSS_OVERLAY, "minecraft:boss_bar"),
            Map.entry(VanillaHudLayers.SLEEP_OVERLAY, "minecraft:sleep"),
            Map.entry(VanillaHudLayers.DEMO_OVERLAY, "minecraft:demo_timer"),
            Map.entry(VanillaHudLayers.SCOREBOARD_SIDEBAR, "minecraft:scoreboard"),
            Map.entry(VanillaHudLayers.OVERLAY_MESSAGE, "minecraft:overlay_message"),
            Map.entry(VanillaHudLayers.TITLE, "minecraft:title_and_subtitle"),
            Map.entry(VanillaHudLayers.CHAT, "minecraft:chat"),
            Map.entry(VanillaHudLayers.TAB_LIST, "minecraft:player_list"),
            Map.entry(VanillaHudLayers.SUBTITLE_OVERLAY, "minecraft:subtitles"));

    /** A layer Fabric renders itself: the chain of elements, and the layer it was built around. */
    private record Bridge(HudLayer vanilla, net.neoforged.fabricbridge.FabricBridgeHooks.FabricHudElements elements) {}

    /** Stands for "Fabric registered nothing around this layer" - one lookup per layer, not one per frame. */
    private static final Bridge NONE = new Bridge(null, null);

    private static final Map<Identifier, Bridge> BRIDGES = new ConcurrentHashMap<>();

    private FabricHudLayers() {}

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    @SubscribeEvent
    public static void onRenderHudLayerPre(RenderHudLayerEvent.Pre event) {
        var fabricElementId = FABRIC_ELEMENT_IDS.get(event.getName());
        if (fabricElementId == null) {
            return;
        }

        var bridged = BRIDGES.compute(event.getName(), (name, existing) -> {
            if (existing == NONE || (existing != null && existing.vanilla() == event.getLayer())) {
                return existing;
            }

            var vanilla = event.getLayer();
            // The layer takes the graphics only since 26.4 - the tick delta moved to Hud#update - so the
            // bridge's second argument is empty and is dropped here.
            var elements = net.neoforged.fabricbridge.FabricBridgeHooks.fabricHudElements(fabricElementId,
                    (graphics, deltaTracker) -> vanilla.render((GuiGraphicsExtractor) graphics));
            LOGGER.debug("[NeoFobric] HUD layer {} takes Fabric's {} elements", name, fabricElementId);
            return elements == null ? NONE : new Bridge(vanilla, elements);
        });
        if (bridged == NONE) {
            return;
        }

        event.setCanceled(true);
        bridged.elements().render(event.getGuiGraphics(), null);
        // The manager only posts this when it rendered the layer itself, and listeners should not be able to
        // tell the difference.
        NeoForge.EVENT_BUS.post(new RenderHudLayerEvent.Post(event.getGuiGraphics(), event.getName(), event.getLayer()));
    }
}
