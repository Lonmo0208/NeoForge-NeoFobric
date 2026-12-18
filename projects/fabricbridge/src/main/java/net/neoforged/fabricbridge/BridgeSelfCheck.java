/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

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

/**
 * A built-in acceptance check for the bridge's content layer: it registers the same mix of Fabric
 * events the manual probe used to, watches whether they actually fire while the game runs, sends one
 * canary payload over the network, and prints a one-line verdict.
 *
 * <p>Why this exists: the failures this checks for are invisible in logs. When NeoForge moves a call
 * site a Fabric event is injected at, the injection is silently skipped and the event simply never
 * fires - the block-break AFTER event did that for months. And when a play-phase payload reaches the
 * wrong handler, the player is disconnected with an error that names neither the payload nor the
 * bridge; that is how a newly added NeoForge mod (Jade) made its world unenterable. Both classes are
 * only detectable by "register a listener, do the thing, see whether it fires", which is exactly what
 * this check does on every start.
 *
 * <p>Everything is done through reflection: this module is compiled without fabric-api on its
 * classpath (the bridge runs on the bootstrap layer), so the event holders and payload classes are
 * looked up from the game layer at runtime. The check never changes game state - the canary payload
 * is a vanilla {@code minecraft:brand} packet the server ignores - and it can be turned off with
 * {@code -Dneofobric.selfCheck=false}.
 */
public final class BridgeSelfCheck {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeSelfCheck.class);

    /** label -> whether the listener fired (null = registration failed, the event holder was missing). */
    private static final Map<String, Boolean> fired = new java.util.concurrent.ConcurrentHashMap<>();
    /** Labels whose holder class is absent. Written at install time, read from the report thread. */
    private static final List<String> unavailable = new java.util.concurrent.CopyOnWriteArrayList<>();

    static volatile ClassLoader gameLoader;
    private static volatile boolean installed;
    private static volatile int ticksInWorld;
    private static volatile boolean canarySent;
    private static volatile int canarySentAtTick = -1;
    /** Set when this tree refuses a second brand payload, so the canary is reported as skipped. */
    private static volatile boolean canaryUnsupported;
    /** The player the JOIN listener saw, for the dedicated-server half of the negotiation readout. */
    static volatile Object lastJoinedPlayer;
    private static volatile boolean reported;
    /** Dedicated servers have no client tick to report from, so their verdict rides the server tick instead. */
    private static volatile int ticksWithPlayer;
    /**
     * Counts server ticks before a player has ever joined, so a dedicated server reports even when nobody
     * does. Arming the checks and then staying silent for its whole life was the one gap the self-check had
     * left (a dedicated server without players never printed a verdict).
     */
    private static volatile int ticksWithoutPlayer;
    /** The labels whose events only ever fire on a client - everything else is the server side's business. */
    private static final java.util.Set<String> CLIENT_SIDE_EVENTS =
            java.util.Set.of("ClientLifecycle.CLIENT_STARTED", "ClientTick.END_CLIENT_TICK");

    /** One row of the event-bridge inventory (docs/NEOFOBRIC_HANDOFF.md, "阶段 60"): what the bridge promises. */
    private record InventoryRow(String label, boolean selfArmed, String note) {}

    /**
     * The canonical inventory, kept next to the checks so a run reports it row by row instead of as a bare
     * "N/M wired" - and so the rows a player's own actions trigger are visibly by-design rather than missing.
     * A new event gets a row here and in the handoff document together.
     */
    private static final List<InventoryRow> INVENTORY = List.of(
            new InventoryRow("ServerLifecycle.SERVER_STARTED", true, ""),
            new InventoryRow("ServerTick.END_SERVER_TICK", true, "drives the dedicated server's report"),
            new InventoryRow("ServerLevel.LOAD", true, ""),
            new InventoryRow("ServerChunk.CHUNK_LOAD", true, ""),
            new InventoryRow("ServerEntity.ENTITY_LOAD", true, ""),
            new InventoryRow("ServerBlockEntity.BLOCK_ENTITY_LOAD", true, ""),
            new InventoryRow("ServerPlayConnection.JOIN", true, "the dedicated report counts from this row"),
            new InventoryRow("CommandRegistration.EVENT", true, ""),
            new InventoryRow("LootTable.ALL_LOADED", true, ""),
            new InventoryRow("ClientLifecycle.CLIENT_STARTED", true, "client side"),
            new InventoryRow("ClientTick.END_CLIENT_TICK", true, "client side, drives the client report"),
            new InventoryRow("PlayerBlockBreak.BEFORE/AFTER", false, "a Fabric test mod, or a one-off probe"),
            new InventoryRow("ServerEntity.ENTITY_UNLOAD / ServerBlockEntity.BLOCK_ENTITY_UNLOAD", false,
                    "leaving the area, or a server stop"),
            new InventoryRow("ItemEvents.USE_ON / MODIFY_SLEEPING_DIRECTION / bed occupation", false,
                    "a player interaction"),
            new InventoryRow("PlayerPickItemEvents.BLOCK", false, "a player pick-block, or the call-site probe"));

    private BridgeSelfCheck() {}

    static boolean enabled() {
        return BridgeOptions.system().enabled(BridgeOptions.Option.SELF_CHECK);
    }

    /**
     * Registers the acceptance listeners once. Safe to call repeatedly; only files if Fabric mods are
     * loaded (its event classes come from fabric-api).
     */
    public static void install() {
        if (installed || !enabled() || !FabricBridge.hasFabricMods()) {
            return;
        }
        synchronized (BridgeSelfCheck.class) {
            if (installed) {
                return;
            }
            installed = true;
            // The event holders live in the game layer (fabric-api modules), so resolve them through
            // the launcher's target loader - the bridge itself sits on the bootstrap layer and cannot
            // see them.
            try {
                gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            } catch (Throwable t) {
                gameLoader = null;
            }
            if (gameLoader == null) {
                gameLoader = Thread.currentThread().getContextClassLoader();
            }

            BridgeSelfCheckInventory.logEntrypointInventory();

            // Server side: lifecycle, ticks, world/chunk/entity/block-entity loading, player join,
            // command registration and loot table loading all happen naturally when a world opens.
            register("ServerLifecycle.SERVER_STARTED", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents", "SERVER_STARTED");
            register("ServerTick.END_SERVER_TICK", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents", "END_SERVER_TICK");
            register("ServerLevel.LOAD", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents", "LOAD");
            register("ServerChunk.CHUNK_LOAD", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents", "CHUNK_LOAD");
            register("ServerEntity.ENTITY_LOAD", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents", "ENTITY_LOAD");
            register("ServerBlockEntity.BLOCK_ENTITY_LOAD", "net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents", "BLOCK_ENTITY_LOAD");
            register("ServerPlayConnection.JOIN", "net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents", "JOIN");
            register("CommandRegistration.EVENT", "net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback", "EVENT");
            register("LootTable.ALL_LOADED", "net.fabricmc.fabric.api.loot.v3.LootTableEvents", "ALL_LOADED");

            // Client side: enough to prove the client event wiring and to drive the run ticks below.
            register("ClientLifecycle.CLIENT_STARTED", "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents", "CLIENT_STARTED");
            register("ClientTick.END_CLIENT_TICK", "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents", "END_CLIENT_TICK");

            LOGGER.info("[NeoFobric] Self-check armed: {} event(s) registered, {} unavailable",
                    fired.size(), unavailable.size());
        }
    }

    /**
     * Registers a proxy listener for one Fabric event field. The listener records that it fired; the
     * client-tick one additionally drives the reporting (it is the only event that fires often enough
     * to time the checks from without another hook).
     */
    private static void register(String label, String holderClassName, String fieldName) {
        try {
            var holder = Reflect.load(holderClassName, gameLoader);
            var field = holder.getField(fieldName);
            var event = field.get(null);
            var listenerType = (Class<?>) ((ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];

            InvocationHandler handler = (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> label + " self-check listener";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == (args == null || args.length == 0 ? null : args[0]);
                        default -> null;
                    };
                }
                fired.put(label, Boolean.TRUE);
                if (label.endsWith(".JOIN") && args != null && args.length > 0) {
                    // ServerPlayConnectionEvents.Join hands the packet listener; its player field answers
                    // for the per-player channel negotiation on a dedicated run.
                    lastJoinedPlayer = BridgeSelfCheckInventory.playerOf(args[0]);
                }
                if (label.endsWith(".END_CLIENT_TICK")) {
                    progress();
                } else if (label.endsWith(".END_SERVER_TICK")) {
                    progressServer();
                }
                return defaultValue(method.getReturnType());
            };

            var proxy = Proxy.newProxyInstance(gameLoader, new Class<?>[] { listenerType }, handler);
            var eventInterface = Reflect.load("net.fabricmc.fabric.api.event.Event", gameLoader);
            eventInterface.getMethod("register", Object.class).invoke(event, proxy);
            fired.put(label, Boolean.FALSE);
        } catch (ClassNotFoundException | NoSuchFieldException e) {
            unavailable.add(label);
        } catch (Throwable t) {
            unavailable.add(label);
            LOGGER.debug("[NeoFobric] Self-check could not register {}", label, t);
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) return Boolean.FALSE;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return (char) 0;
        return null;
    }

    /**
     * The dedicated-server half of {@link #progress()}: no client tick exists there and the canary is a
     * client-to-server packet, so once a player has been online long enough for chunks, entities and loot
     * tables to load, the wiring verdict is reported without it. A client's integrated server keeps the
     * client path, which counts the same way and knows the canary's outcome.
     */
    private static void progressServer() {
        if (reported || gameLoader == null || !isDedicatedServer()) {
            return;
        }
        try {
            if (!Boolean.TRUE.equals(fired.get("ServerPlayConnection.JOIN"))) {
                // A dedicated server may never see a player. Report after a grace period anyway, with the
                // join row marked unexercised, so the inventory still reaches a log. The grace is raised with
                // -Dneofobric.selfCheckServerTicks=<n> when a client is expected to connect a little later.
                if (++ticksWithoutPlayer >= serverGraceTicks()) {
                    reported = true;
                    report(null, false);
                }
                return;
            }
            if (++ticksWithPlayer < 200) {
                return;
            }
            reported = true;
            report(null, true);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Self-check server progress failed", t);
        }
    }

    /** {@return how long a dedicated server waits for a player before reporting anyway} */
    private static int serverGraceTicks() {
        try {
            return BridgeOptions.system().integer(BridgeOptions.Option.SELF_CHECK_SERVER_TICKS);
        } catch (Throwable t) {
            return 400;
        }
    }

    /** {@return whether this JVM is a dedicated server} Never throws: the check must not be able to break a run. */
    private static boolean isDedicatedServer() {
        try {
            return net.neoforged.fml.loading.FMLEnvironment.getDist() == net.neoforged.api.distmarker.Dist.DEDICATED_SERVER;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Runs from the client tick listener: counts ticks spent with a player in a world, sends the
     * network canary shortly after joining and prints the verdict once enough ticks have passed for
     * everything (chunks, entities, loot tables) to have loaded.
     */
    private static void progress() {
        if (reported || gameLoader == null) {
            return;
        }
        try {
            var minecraft = Reflect.load("net.minecraft.client.Minecraft", gameLoader);
            var instance = minecraft.getMethod("getInstance").invoke(null);
            if (instance == null) {
                return;
            }
            var player = minecraft.getField("player").get(instance);
            if (player == null) {
                return;
            }
            ticksInWorld++;

            BridgeSchematicProbe.schematicProgressProbe(instance);

            if (!canarySent && ticksInWorld == 20) {
                canarySent = true;
                canarySentAtTick = ticksInWorld;
                sendCanary(instance);
            }

            // The fabric-channel payload probe rides the same first seconds of the world; its verdict is
            // printed with the report below.
            if (ticksInWorld == 30) {
                BridgePayloadProbe.sendProbeIfReady();
            }

            if (ticksInWorld == 200) {
                reported = true;
                report(instance, true);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Self-check progress failed", t);
        }
    }

    /**
     * Sends one vanilla {@code minecraft:brand} payload from the client. It travels the exact path a
     * NeoForge-native mod's payload takes (serverbound custom payload in the play phase), and the
     * server ignores its content - so the only observable outcome is whether the connection survives,
     * which is what the report checks. Before the bridge handled play-phase payload routing, any such
     * payload disconnected the player with "Unknown addon".
     */
    private static void sendCanary(Object minecraft) {
        try {
            // 26.4 grew ClientDebugInfo, which remembers the brand and throws "Brand already set" when a
            // second brand payload arrives - vanilla itself sends one during login, so the canary is no
            // longer a harmless second copy: it would disconnect the probe's own connection. The marker
            // payload the bridge watches for is exercised by BridgePayloadProbe instead; the canary is
            // simply skipped on such a tree and reported as such.
            try {
                Reflect.load("net.minecraft.server.network.ClientDebugInfo", gameLoader);
                canarySent = false;
                canaryUnsupported = true;
                return;
            } catch (ClassNotFoundException noBrandGuard) {
                // older tree: the second brand payload is harmless there
            }
            var packetClass = Reflect.load("net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket", gameLoader);
            var brandClass = Reflect.load("net.minecraft.network.protocol.common.custom.BrandPayload", gameLoader);
            var brand = brandClass.getConstructor(String.class).newInstance("neofobric/self-check");
            var packet = packetClass.getConstructor(Reflect.load("net.minecraft.network.protocol.common.custom.CustomPacketPayload", gameLoader)).newInstance(brand);

            var connection = minecraft.getClass().getMethod("getConnection").invoke(minecraft);
            if (connection == null) {
                canarySent = false;
                return;
            }
            connection.getClass().getMethod("send", Reflect.load("net.minecraft.network.protocol.Packet", gameLoader)).invoke(connection, packet);
            LOGGER.debug("[NeoFobric] Self-check canary payload sent");
        } catch (Throwable t) {
            canarySent = false;
            LOGGER.debug("[NeoFobric] Self-check could not send the canary payload", t);
        }
    }

    private static void report(Object minecraft, boolean playerSeen) {
        BridgeSelfCheckInventory.logNegotiation();
        var payloadVerdict = BridgePayloadProbe.verdict();
        if (payloadVerdict != null) {
            if (payloadVerdict.contains("ok")) {
                LOGGER.info("[NeoFobric] {}", payloadVerdict);
            } else {
                // A payload that never arrives is exactly the silent failure this bridge keeps hunting for.
                LOGGER.warn("[NeoFobric] {}", payloadVerdict);
            }
        }
        var silent = new ArrayList<String>();
        var wired = 0;
        for (var entry : fired.entrySet()) {
            if (Boolean.TRUE.equals(entry.getValue())) {
                wired++;
            } else {
                silent.add(entry.getKey());
            }
        }

        // A client talking to a server it does not host never sees the server side's events, and that is
        // not the silent wiring this check is looking for - keep the two apart or the warning below cries
        // wolf on every multiplayer join.
        var remoteOnly = new ArrayList<String>();
        if (minecraft != null) {
            try {
                var hosts = (boolean) minecraft.getClass().getMethod("hasSingleplayerServer").invoke(minecraft);
                if (!hosts) {
                    silent.removeIf(label -> {
                        if (CLIENT_SIDE_EVENTS.contains(label)) {
                            return false;
                        }
                        remoteOnly.add(label);
                        return true;
                    });
                }
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Self-check could not tell whether this client hosts its server", t);
            }
        }

        // The client-only rows are not this side's business on a dedicated server, and without a player the
        // join row is simply not exercised. Neither may read as a silent wiring failure.
        var notApplicable = new ArrayList<String>(remoteOnly);
        var unexercised = new ArrayList<String>();
        if (minecraft == null) {
            notApplicable.addAll(CLIENT_SIDE_EVENTS);
        }
        if (!playerSeen) {
            unexercised.add("ServerPlayConnection.JOIN");
            // A player-less server may simply never load (or unload) anything, so these rows are no evidence
            // of a broken hook either. The with-player comparison does show them all firing (9/9 wired on a
            // dedicated server with a client attached).
            unexercised.add("ServerChunk.CHUNK_LOAD");
            unexercised.add("ServerEntity.ENTITY_LOAD");
            unexercised.add("ServerBlockEntity.BLOCK_ENTITY_LOAD");
        }
        silent.removeIf(label -> notApplicable.contains(label) || unexercised.contains(label));

        // The inventory view: every row the bridge promises, with the state it is in for this run.
        var rows = new ArrayList<String>();
        var selfArmed = 0;
        var selfFired = 0;
        var playerDriven = 0;
        for (var row : INVENTORY) {
            if (!row.selfArmed()) {
                playerDriven++;
                rows.add("  player-driven  " + row.label() + (row.note().isEmpty() ? "" : " (" + row.note() + ")"));
                continue;
            }
            if (notApplicable.contains(row.label())) {
                rows.add("  n/a            " + row.label());
                continue;
            }
            selfArmed++;
            if (Boolean.TRUE.equals(fired.get(row.label()))) {
                selfFired++;
                rows.add("  fired          " + row.label());
            } else if (unavailable.contains(row.label())) {
                rows.add("  absent         " + row.label());
            } else if (unexercised.contains(row.label())) {
                rows.add("  unexercised    " + row.label());
            } else {
                rows.add("  SILENT         " + row.label());
            }
        }

        var canary = minecraft == null ? "not applicable (dedicated server)" : "not sent";
        try {
            if (minecraft != null) {
                var connection = minecraft.getClass().getMethod("getConnection").invoke(minecraft);

                var player = minecraft.getClass().getField("player").get(minecraft);
                if (canaryUnsupported) {
                    canary = "skipped (this tree refuses a second brand payload; BridgePayloadProbe covers the path)";
                } else if (canarySent) {
                    canary = connection != null && player != null
                            ? "ok (" + (ticksInWorld - canarySentAtTick) + " ticks after sending, still connected)"
                            : "FAILED (disconnected after the canary payload)";
                }
            }
        } catch (Throwable t) {
            canary = "unavailable";
        }

        LOGGER.info("[NeoFobric] Self-check: events {}/{} wired{}, network canary {}",
                wired, fired.size(),
                remoteOnly.isEmpty() ? "" : " (" + remoteOnly.size() + " of the rest belong to the server joined)",
                canary);
        LOGGER.info("[NeoFobric] Self-check inventory: {} row(s) - {} self-armed on this side ({} fired), "
                + "{} player-driven, {} not applicable here",
                INVENTORY.size(), selfArmed, selfFired, playerDriven, notApplicable.size());
        if (!unexercised.isEmpty()) {
            LOGGER.info("[NeoFobric] Self-check: no player joined, so these rows were not exercised: {}",
                    String.join(", ", unexercised));
        }
        if (!silent.isEmpty()) {
            LOGGER.warn("[NeoFobric] Self-check silent event(s): {}. A Fabric event that never fires means the call site "
                    + "NeoForge moved is still missed - see docs/NEOFOBRIC_HANDOFF.md ('调用点搬家').", String.join(", ", silent));
        }
        if (!remoteOnly.isEmpty()) {
            LOGGER.info("[NeoFobric] Self-check: {} event(s) belong to the server this client joined, so they are not "
                    + "expected to fire here: {}", remoteOnly.size(), String.join(", ", remoteOnly));
        }
        if (!unavailable.isEmpty()) {
            LOGGER.info("[NeoFobric] Self-check skipped event(s) whose holder class is absent: {}", String.join(", ", unavailable));
        }

        // The game's log config does not carry this logger's output into latest.log (the same appender
        // behaviour that swallowed the manual probe's output), so the verdict is also written to a file
        // of our own, next to the mod list manifest - that one is always readable after a run.
        try {
            var file = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve(".neofobric").resolve("self-check.txt");
            java.nio.file.Files.createDirectories(file.getParent());
            var text = new StringBuilder();
            text.append("NeoFobric self-check ").append(java.time.LocalDateTime.now()).append('\n')
                    .append("events: ").append(wired).append('/').append(fired.size()).append(" wired\n")
                    .append("inventory: ").append(INVENTORY.size()).append(" row(s) - ")
                    .append(selfArmed).append(" self-armed on this side, ").append(selfFired).append(" fired, ")
                    .append(playerDriven).append(" player-driven, ").append(notApplicable.size())
                    .append(" not applicable\n");
            for (var line : rows) {
                text.append(line).append('\n');
            }
            if (!unexercised.isEmpty()) {
                text.append("unexercised (no player): ").append(String.join(", ", unexercised)).append('\n');
            }
            text.append("network canary: ").append(canary).append('\n');
            java.nio.file.Files.writeString(file, text.toString(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Self-check could not write its report file", t);
        }
    }
    public static void logNetworkingInventory() {
        BridgeSelfCheckInventory.logNetworkingInventory();
    }

}