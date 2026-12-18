package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fabricbridge.config.BridgeOptions;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Logs the Fabric entrypoint, networking payload and channel negotiation inventory for the bridge self-check. */
final class BridgeSelfCheckInventory {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeSelfCheckInventory.class);

    private BridgeSelfCheckInventory() {}

    /**
     * Logs how many entrypoints each stage has, once, at boot.
     *
     * <p>This is the cheap answer to "is a whole loader feature missing": fabric-api's server-side game
     * tests are declared through the {@code fabric-gametest} entrypoint, and a count of zero there means the
     * test server runs vanilla's single smoke test and nothing else, with no warning anywhere.
     */
    static void logEntrypointInventory() {
        var inventory = new StringBuilder("[NeoFobric] Fabric entrypoints:");
        for (var key : new String[] { "preLaunch", "main", "client", "server", "fabric-gametest", "fabric-client-gametest" }) {
            try {
                var count = net.fabricmc.loader.impl.FabricLoaderImpl.INSTANCE
                        .getEntrypointContainers(key, Object.class).size();
                inventory.append(' ').append(key).append('=').append(count);
            } catch (Throwable t) {
                inventory.append(' ').append(key).append("=?");
            }
        }
        LOGGER.info(inventory.toString());
    }

    /**
     * Logs what Fabric's networking layer ended up holding: the payload types mods declared per direction,
     * and how many global channel receivers are registered on each side.
     *
     * <p>This is the networking half of the entrypoint inventory, and it belongs after the entrypoints have
     * run - at boot the payloads are not registered yet, so every count would read zero. Callers invoke it
     * once the mod-initializer stage is done ({@code FabricBridge#invokeEntrypoints}) and again after the
     * client stage, so the second line shows what the client entrypoints added.
     *
     * <p>What it proves: a mod whose networking setup silently never ran - the failure mode that cost a
     * whole day on Jade, where the packets only blew up at play time - shows up here as a smaller count or
     * a zero, instead of as a stack trace in the middle of a session.
     */
    static void logNetworkingInventory() {
        if (!BridgeSelfCheck.enabled() || !FabricBridge.hasFabricMods()) {
            return;
        }
        if (BridgeSelfCheck.gameLoader == null) {
            try {
                BridgeSelfCheck.gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            } catch (Throwable t) {
                BridgeSelfCheck.gameLoader = Thread.currentThread().getContextClassLoader();
            }
        }
        var parts = new ArrayList<String>();

        // The per-direction payload type counts live in an internal map; the loader's own API has no count,
        // and a missing field here (a fabric-api release that renames it) must not break anything.
        for (var field : new String[] { "SERVERBOUND_PLAY", "CLIENTBOUND_PLAY", "SERVERBOUND_CONFIGURATION", "CLIENTBOUND_CONFIGURATION" }) {
            try {
                var registryClass = Reflect.load("net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl", BridgeSelfCheck.gameLoader);
                var registry = registryClass.getField(field).get(null);
                var packetTypes = registryClass.getDeclaredField("packetTypes");
                packetTypes.setAccessible(true);
                parts.add(field.toLowerCase(java.util.Locale.ROOT) + "=" + ((Map<?, ?>) packetTypes.get(registry)).size());
            } catch (Throwable t) {
                parts.add(field.toLowerCase(java.util.Locale.ROOT) + "=?");
            }
        }

        for (var side : new String[] { "serverbound", "clientbound" }) {
            var holderName = "serverbound".equals(side)
                    ? "net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking"
                    : "net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking";
            try {
                var holder = Reflect.load(holderName, BridgeSelfCheck.gameLoader);
                var receivers = (java.util.Set<?>) holder.getMethod("getGlobalReceivers").invoke(null);
                parts.add(side + " receivers=" + receivers.size());
            } catch (Throwable t) {
                parts.add(side + " receivers=?");
            }
        }

        LOGGER.info("[NeoFobric] Fabric networking: {}", String.join(", ", parts));
    }

    /**
     * Logs what the per-connection channel negotiation produced, on both halves, and names every channel
     * this side holds a receiver for that the other side did not negotiate - that is the shape of "the mod
     * is installed on both sides and its payload silently never arrives".
     *
     * <p>The readout is also the proof that the negotiation itself ran: Fabric moves it over its own
     * payload channels, so non-empty sets mean those travelled through NeoForge's handshake in both
     * directions. Client side that is a singleplayer join into the integrated server just as much as a
     * multiplayer one; a dedicated run has no client half and answers from the player the JOIN listener
     * saw.
     */
    static void logNegotiation() {
        if (!BridgeSelfCheck.enabled() || !FabricBridge.hasFabricMods()) {
            return;
        }
        if (BridgeSelfCheck.gameLoader == null) {
            try {
                BridgeSelfCheck.gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            } catch (Throwable t) {
                return;
            }
        }

        // Client half: `player` exists once the client is in a world.
        try {
            var minecraft = Reflect.load("net.minecraft.client.Minecraft", BridgeSelfCheck.gameLoader);
            var instance = minecraft.getMethod("getInstance").invoke(null);
            var player = instance == null ? null : minecraft.getField("player").get(instance);
            if (player != null) {
                var holder = Reflect.load("net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking", BridgeSelfCheck.gameLoader);
                var received = (java.util.Set<?>) holder.getMethod("getReceived").invoke(null);
                var sendable = (java.util.Set<?>) holder.getMethod("getSendable").invoke(null);
                var receivers = (java.util.Set<?>) holder.getMethod("getGlobalReceivers").invoke(null);
                LOGGER.info("[NeoFobric] Fabric negotiation (client): received={}, sendable={}, receivers here={}",
                        received.size(), sendable.size(), receivers.size());
                warnUnnegotiated("the server", receivers, received, sendable);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Self-check could not read the client-side channel negotiation", t);
        }

        // Server half: the player the JOIN listener saw (integrated servers report through the client half
        // above, which shows the same connection from the other end).
        var player = BridgeSelfCheck.lastJoinedPlayer;
        if (player != null) {
            try {
                var holder = Reflect.load("net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking", BridgeSelfCheck.gameLoader);
                var received = (java.util.Set<?>) invokePerPlayer(holder, "getReceived", player);
                var sendable = (java.util.Set<?>) invokePerPlayer(holder, "getSendable", player);
                var receivers = (java.util.Set<?>) holder.getMethod("getGlobalReceivers").invoke(null);
                if (received != null && sendable != null) {
                    LOGGER.info("[NeoFobric] Fabric negotiation (server): received={}, sendable={}, receivers here={}",
                            received.size(), sendable.size(), receivers.size());
                    warnUnnegotiated("the client", receivers, received, sendable);
                }
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Self-check could not read the server-side channel negotiation", t);
            }
        }
    }

    /**
     * {@return what the per-player overload of {@code name} answers for this player, or null}
     *
     * <p>Its parameter type is looked up by {@code isInstance} rather than by the player's exact class:
     * the holder declares the overload for the server player and the one for the packet listener.
     */
    static Object invokePerPlayer(Class<?> holder, String name, Object player) {
        for (var method : holder.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isInstance(player)) {
                try {
                    return method.invoke(null, player);
                } catch (Throwable t) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Names every receiver channel that appears in neither negotiated set. Whichever way the two sets map
     * to directions, a channel in neither was not agreed on with the other side, so a payload on it cannot
     * arrive - and saying so beats letting the sending mod time out silently.
     */
    static void warnUnnegotiated(String otherSide, java.util.Set<?> receivers, java.util.Set<?> setA, java.util.Set<?> setB) {
        for (var id : receivers) {
            if (!setA.contains(id) && !setB.contains(id)) {
                LOGGER.warn("[NeoFobric] Channel {} has a receiver here but {} did not negotiate it - payloads on it will not arrive", id, otherSide);
            }
        }
    }

    static Object playerOf(Object packetListener) {
        try {
            return packetListener.getClass().getField("player").get(packetListener);
        } catch (Throwable t) {
            return null;
        }
    }

}