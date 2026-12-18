package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.minecraft.Hooks;

/** Resolves Fabric payload codecs and encodes Fabric payloads across the NeoForge networking bridge. */
final class FabricNetworkingHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricNetworkingHooks.class);

    private FabricNetworkingHooks() {}

    /**
     * {@return Fabric's codec for this payload id, or NeoForge's own lookup when Fabric has none}
     *
     * <p>Fabric and NeoForge both claim {@code minecraft:register}, but with different payload classes -
     * Fabric's {@code RegistrationPayload} versus NeoForge's {@code MinecraftRegisterPayload}. Without
     * this, NeoForge's encoder resolves the id to its own class and the cast fails with
     * {@code ClassCastException}, killing the connection in the configuration phase so that no world can
     * be entered, singleplayer included.
     *
     * <p>The fallback re-enters {@code NetworkRegistry#getCodec}, which has been redirected here; the
     * flag makes that second entry run NeoForge's original logic. Both sides are reached reflectively so
     * this class keeps no compile-time dependency on either, and any failure just falls back to NeoForge.
     */
    static Object fabricPayloadCodec(Object id, Object protocol, Object flow) {
        if (FabricBridgeHooks.bridgeActive() && !IN_CODEC_LOOKUP.get()) {
            IN_CODEC_LOOKUP.set(Boolean.TRUE);
            try {
                var fromFabric = lookupFabricCodec(id, protocol, flow);
                if (fromFabric != null) {
                    return fromFabric;
                }
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Fabric payload codec lookup failed for {}", id, t);
            } finally {
                IN_CODEC_LOOKUP.set(Boolean.FALSE);
            }
            // Not a Fabric payload: hand the lookup back to NeoForge, which now runs unredirected.
            return lookupNeoForgeCodec(id, protocol, flow);
        }
        if (FabricBridgeHooks.bridgeActive() && IN_CODEC_LOOKUP.get()) {
            return lookupNeoForgeCodec(id, protocol, flow);
        }
        return null;
    }

    static Object lookupNeoForgeCodec(Object id, Object protocol, Object flow) {
        try {
            return Reflect.loadInitialized("net.neoforged.neoforge.network.registration.NetworkRegistry")
                    .getMethod("getCodec",
                            Reflect.loadInitialized("net.minecraft.resources.Identifier"),
                            Reflect.loadInitialized("net.minecraft.network.ConnectionProtocol"),
                            Reflect.loadInitialized("net.minecraft.network.protocol.PacketFlow"))
                    .invoke(null, id, protocol, flow);
        } catch (Throwable t) {
            return null;
        }
    }

    static Object lookupFabricCodec(Object id, Object protocol, Object flow) throws Exception {
        var registries = Reflect.loadInitialized("net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl");
        var protocolName = String.valueOf(protocol);
        var flowName = String.valueOf(flow);

        String field;
        if (protocolName.endsWith("CONFIGURATION")) {
            field = flowName.endsWith("SERVERBOUND") ? "SERVERBOUND_CONFIGURATION" : "CLIENTBOUND_CONFIGURATION";
        } else if (protocolName.endsWith("PLAY")) {
            field = flowName.endsWith("SERVERBOUND") ? "SERVERBOUND_PLAY" : "CLIENTBOUND_PLAY";
        } else {
            return null;
        }

        var registry = registries.getField(field).get(null);
        var typeAndCodec = registry.getClass()
                .getMethod("get", Reflect.loadInitialized("net.minecraft.resources.Identifier"))
                .invoke(registry, id);
        if (typeAndCodec == null) {
            return null;
        }
        var codec = typeAndCodec.getClass().getMethod("codec").invoke(typeAndCodec);
        // Widen the payload type: it was registered as StreamCodec<B, T>, while NeoForge asks for
        // StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload>.
        return codec.getClass()
                .getMethod("map", java.util.function.Function.class, java.util.function.Function.class)
                .invoke(codec, java.util.function.Function.identity(), java.util.function.Function.identity());
    }

    /**
     * {@return whether a recipe that failed to parse may be skipped instead of failing the registry load}
     *
     * <p>A Fabric mod's recipe can be written in Fabric's ingredient shapes ({@code fabric:any},
     * {@code fabric:components}, ...). The platform's ingredient codec does not understand them yet -
     * Fabric replaces that codec from a mixin that a class loaded during the platform's bootstrap never
     * sees - and one such recipe used to fail the whole {@code minecraft:recipe} registry load, which
     * the game reports as "current data packs contain errors" before refusing to open the world. Fabric
     * itself keeps loading when a mod ships a recipe it cannot parse, so the bridge does the same: the
     * recipe is dropped with one warning and everything else loads.
     */
    /**
     * Encodes a Fabric payload with the codec Fabric registered for its channel.
     *
     * <p>The platform's payload codec resolves a channel against its own registry and otherwise answers
     * "unknown channel" with the discard codec. A payload Fabric's networking API sends - its own join
     * channel registration first - then fails to encode ("RegistrationPayload cannot be cast to
     * DiscardedPayload") and the client is kicked during the configuration phase. The bridge keeps
     * Fabric's payload registries in reach, so it encodes those channels itself.
     *
     * @param output  the buffer being written
     * @param payload the payload
     * @return whether the payload was encoded here
     */
    static boolean encodeFabricPayload(Object output, Object payload) {
        if (payload == null || output == null || !payload.getClass().getName().startsWith("net.fabricmc.")) {
            return false;
        }
        try {
            var classes = fabricNetworkingPayloads();
            if (classes == null) {
                return false;
            }
            var type = payload.getClass().getMethod("type").invoke(payload);
            var id = type.getClass().getMethod("id").invoke(type);
            for (var registry : classes.registries()) {
                var types = (java.util.Map<?, ?>) classes.packetTypes().get(registry);
                if (types == null) {
                    continue;
                }
                var typeAndCodec = types.get(id);
                if (typeAndCodec == null) {
                    continue;
                }
                var codec = typeAndCodec.getClass().getMethod("codec").invoke(typeAndCodec);
                codec.getClass().getMethod("encode", Object.class, Object.class).invoke(codec, output, payload);
                return true;
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not encode a Fabric payload with Fabric's own codec", t);
        }
        return false;
    }

    static FabricNetworkingPayloads fabricNetworkingPayloads() {
        var cached = fabricNetworkingPayloads;
        if (cached != null) {
            return cached;
        }
        synchronized (FabricBridgeHooks.class) {
            if (fabricNetworkingPayloads != null) {
                return fabricNetworkingPayloads;
            }
            try {
                var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                        .getTargetClassLoader();
                var registryClass = Reflect.loadInitialized("net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl", gameLoader);
                var packetTypes = registryClass.getDeclaredField("packetTypes");
                packetTypes.setAccessible(true);
                var registries = new java.util.ArrayList<Object>(4);
                for (var name : new String[] { "CLIENTBOUND_CONFIGURATION", "CLIENTBOUND_PLAY",
                        "SERVERBOUND_CONFIGURATION", "SERVERBOUND_PLAY" }) {
                    registries.add(registryClass.getField(name).get(null));
                }
                fabricNetworkingPayloads = new FabricNetworkingPayloads(packetTypes, registries);
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Fabric's networking payload registries are not reachable", t);
                fabricNetworkingPayloads = null;
            }
            return fabricNetworkingPayloads;
        }
    }

    static record FabricNetworkingPayloads(java.lang.reflect.Field packetTypes, java.util.List<Object> registries) {}

    static final ThreadLocal<Boolean> IN_CODEC_LOOKUP = ThreadLocal.withInitial(() -> Boolean.FALSE);

    static volatile FabricNetworkingPayloads fabricNetworkingPayloads;

}