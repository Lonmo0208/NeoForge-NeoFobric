package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fabric channel, payload type and mod namespace checks used by NeoForge networking hooks. */
final class FabricChannelHooks {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(FabricChannelHooks.class);

    private FabricChannelHooks() {}

    /**
     * Registers Fabric networking's own payload types when its entrypoint did not.
     *
     * <p>Checks the configuration-phase registry first: registering twice throws.
     */
    static void ensureFabricNetworkingPayloads() {
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                    .getTargetClassLoader();
            var registryClass = Reflect.loadInitialized("net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl", gameLoader);
            var configuration = registryClass.getField("CLIENTBOUND_CONFIGURATION").get(null);
            var packetTypesField = registryClass.getDeclaredField("packetTypes");
            packetTypesField.setAccessible(true);
            var packetTypes = (java.util.Map<?, ?>) packetTypesField.get(configuration);
            var identifier = Reflect.load("net.minecraft.resources.Identifier", gameLoader);
            var registerType = identifier.getMethod("parse", String.class).invoke(null, "minecraft:fabric_register");
            if (packetTypes.containsKey(registerType)) {
                return;
            }
            var networking = Reflect.loadInitialized("net.fabricmc.fabric.impl.networking.NetworkingImpl", gameLoader);
            networking.getMethod("init").invoke(null);
            var commonPackets = Reflect.loadInitialized("net.fabricmc.fabric.impl.networking.CommonPacketsImpl", gameLoader);
            commonPackets.getMethod("init").invoke(null);
            LOGGER.info("[NeoFobric] Fabric networking's payload types were not registered; ran its initializers");
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not ensure Fabric networking's payload types", t);
        }
    }

    /**
     * {@return whether this class belongs to a mod that was written for Fabric}
     *
     * <p>Fabric mods live in the game content layer the bridge registers for them
     * ({@link net.neoforged.fabricbridge.discovery.BridgeFabricModLocator#FABRIC_MODULE_NAME}), which is a
     * module of its own inside the game class loader - the one reliable mark that survives a class being
     * handed around as a {@code Class<?>}.
     */
    static boolean isFabricModClass(Class<?> clazz) {
        var module = clazz.getModule();
        return module != null
                && net.neoforged.fabricbridge.discovery.BridgeFabricModLocator.FABRIC_MODULE_NAME.equals(module.getName());
    }

    /**
     * {@return whether this channel is one of Fabric's modded payload types}
     *
     * <p>NeoForge refuses to let a mod send a custom payload to a peer that has not negotiated the channel
     * in <em>its</em> registration system, and it dies with
     * {@code "Payload x may not be sent to the client!"}. Fabric has no such membership test: a mod
     * registers its payload type with {@code PayloadTypeRegistry}, then it may send - the peer decodes it as
     * long as it registered the same type, and a receiver is not required for sending at all (Fabric API's
     * context test sends a payload whose handler is registered per connection, which no declaration ever
     * mentions). The set of registered payload types is therefore the right question to ask, and
     * {@code PayloadTypeRegistry} answers it on both sides. Fabric API asserts a payload type before it
     * accepts a receiver for it, so this set covers the receivers too.
     *
     * @param channelName the channel id as {@code namespace:path}
     */
    static boolean isFabricChannel(String channelName) {
        if (!FabricBridgeHooks.bridgeActive() || channelName == null) {
            return false;
        }

        if (FABRIC_CONTROL_CHANNELS.contains(channelName)) {
            return true;
        }

        if (channelName.startsWith("minecraft:")) {
            // Vanilla's own channels: Fabric API refuses to let a mod register a payload type in the
            // minecraft namespace, so nothing else can be in here.
            return false;
        }

        for (var isFabricType : fabricChannelTests()) {
            if (isFabricType.test(channelName)) {
                return true;
            }
        }

        // Fabric mods may also send payloads they never announced to fabric-networking at all - polymer
        // moves its handshake as a raw custom payload, exempting its own sends but not the peer's reply -
        // so a channel in the namespace of a loaded Fabric mod counts as a Fabric channel too.
        var colon = channelName.indexOf(':');
        if (colon > 0 && fabricModNamespaces().contains(channelName.substring(0, colon))) {
            return true;
        }
        return false;
    }

    /**
     * {@return whether Fabric should decode this channel itself, before NeoForge's decode path answers it}
     *
     * <p>Fabric's networking module prepends its own handler to vanilla's payload decode, but it only runs
     * while the payload is still an id: it looks the id up in {@code PayloadTypeRegistry} and decodes with
     * whatever codec it finds there. What it cannot recover from is vanilla having decoded the payload
     * already, and NeoForge's fallback answers "an unknown channel" for every id its registry does not know
     * - which includes every channel a Fabric mod registered. Those payloads therefore arrived as
     * {@code DiscardedPayload}, and Fabric's own receivers never saw them.
     *
     * <p>The fix is to throw from the vanilla decode path for exactly those ids: Fabric's mixin runs first
     * (it is prepended), decodes with its own codec and returns without calling on. Every other channel
     * behaves as before - a channel Fabric never registered propagates out of the mixin and is answered by
     * the ordinary fallback, and a NeoForge-registered channel has its codec there anyway.
     *
     * <p>This is the same set {@link #isFabricChannel} answers, so the two directions stay symmetric: what
     * NeoForge lets Fabric send is what NeoForge lets Fabric decode.
     *
     * @param channel the payload id being decoded, or null when there is none
     */
    static boolean letFabricDecode(Object channel) {
        return channel != null && isFabricChannel(channel.toString());
    }

    static boolean isFabricModNamespace(String namespace) {
        return namespace != null && fabricModNamespaces().contains(namespace);
    }

    static java.util.Set<String> fabricModNamespaces() {
        var resolved = fabricNamespaces;
        if (resolved != null) {
            return resolved;
        }

        var namespaces = new java.util.HashSet<String>();
        try {
            for (var mod : net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods()) {
                var id = mod.getMetadata().getId();

                // NeoFobric: the bridge's own exposure shells (neofobric-platform-<id>.jar, built by
                // BridgeFabricModLocator#exposePlatformMods) are NeoForge mods wearing a fabric.mod.json so
                // that isModLoaded probes answer true. They are not Fabric mods, and counting their
                // namespaces here made isFabricChannel claim every NeoForge mod's own payloads: modernfix's
                // optional load-finished sentinel was routed away from NeoForge's payload handling, its
                // client handler never ran, the integrated server's load suspension was never lifted and
                // all entity ticking stayed frozen for the whole session.
                if (isPlatformExposureShell(mod)) {
                    continue;
                }

                namespaces.add(id);
                // Mod families share a namespace that is the first segment of their ids: polymer-core
                // and polymer-networking send on "polymer", wover-core on "wover", c2me-base on "c2me".
                var dash = id.indexOf('-');
                if (dash > 0) {
                    namespaces.add(id.substring(0, dash));
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not list the Fabric mods for the channel check", t);
        }
        fabricNamespaces = namespaces;
        return namespaces;
    }

    static boolean isPlatformExposureShell(net.fabricmc.loader.api.ModContainer mod) {
        try {
            for (var path : mod.getOrigin().getPaths()) {
                var name = path.getFileName();
                if (name != null && name.toString().startsWith("neofobric-platform-")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // An origin that cannot list paths is not one of ours.
        }
        return false;
    }

    static java.util.List<java.util.function.Predicate<String>> fabricChannelTests() {
        var resolved = fabricChannelTests;
        if (resolved != null) {
            return resolved;
        }

        var tests = new java.util.ArrayList<java.util.function.Predicate<String>>(FABRIC_PAYLOAD_TYPE_REGISTRIES.length);
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var payloadTypeRegistry = Reflect.load("net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl", modsLoader);
            var identifier = Reflect.load("net.minecraft.resources.Identifier", modsLoader);
            var parseIdentifier = identifier.getMethod("tryParse", String.class);
            var get = payloadTypeRegistry.getMethod("get", identifier);

            for (var fieldName : FABRIC_PAYLOAD_TYPE_REGISTRIES) {
                java.lang.Object registry;
                try {
                    registry = payloadTypeRegistry.getField(fieldName).get(null);
                } catch (NoSuchFieldException e) {
                    continue;
                }
                if (registry == null) {
                    continue;
                }
                tests.add(name -> {
                    try {
                        var id = parseIdentifier.invoke(null, name);
                        return id != null && get.invoke(registry, id) != null;
                    } catch (Throwable t) {
                        return false;
                    }
                });
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not reach Fabric's payload type registries for the channel lookup", t);
        }

        resolved = java.util.List.copyOf(tests);
        fabricChannelTests = resolved;
        return resolved;
    }

    static final String[] FABRIC_PAYLOAD_TYPE_REGISTRIES = {
            "SERVERBOUND_CONFIGURATION", "CLIENTBOUND_CONFIGURATION", "SERVERBOUND_PLAY", "CLIENTBOUND_PLAY"
    };

    static volatile java.util.List<java.util.function.Predicate<String>> fabricChannelTests;

    static final java.util.Set<String> FABRIC_CONTROL_CHANNELS =
            java.util.Set.of("minecraft:fabric_register", "minecraft:fabric_unregister");

    static volatile java.util.Set<String> fabricNamespaces;

}