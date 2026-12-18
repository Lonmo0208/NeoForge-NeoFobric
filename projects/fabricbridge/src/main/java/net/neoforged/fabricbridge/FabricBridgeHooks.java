/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;

import static net.neoforged.fabricbridge.reflect.Reflect.*;

import net.neoforged.fabricbridge.config.BridgeOptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The hand-off points between NeoForge/Minecraft and the fabric-loader runtime.
 *
 * <p>{@link #runFabricEntrypoints()} is called by NeoForge's mod loader
 * ({@code CommonModLoader#begin}) inside the registry-initialization window, where the registries
 * are open, so Fabric mods can register content exactly like they do in a pure Fabric
 * environment. On a client run the whole Fabric window - the entrypoints, the attribute pass
 * behind them and the registry freeze - moves to {@link #attachGameInstance(Object)} instead:
 * Fabric entrypoints may use the client, and Fabric itself runs them from inside the Minecraft
 * constructor. NeoForge hands that window over with {@link #deferFabricWindow(Runnable, Runnable)}.
 * The remaining methods are invoked from small runtime patches the bridge applies to Minecraft
 * classes (game instance hand-off and server branding).
 */
public final class FabricBridgeHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricBridgeHooks.class);

    private FabricBridgeHooks() {}

    /**
     * {@return whether the bridge has discovered Fabric mods and should inject itself into the game}
     */
    public static boolean bridgeActive() {
        return FabricBridge.hasFabricMods();
    }

    /**
     * Called once per client tick from the injection in {@code Minecraft#tick()}.
     *
     * <p>Some compat work cannot run at the entrypoint hand-off: the NeoForge build of Sodium installs
     * its config mod-info lookup from the {@code Minecraft} constructor, after the hand-off, so replacing
     * it has to wait for a later point - and the first tick is early enough, because Sodium assembles its
     * config pages at the end of the loading overlay. This deliberately does not use Fabric API's tick
     * events: the bridge does not bundle Fabric API, and a minimal install may not have it.
     */
    public static void clientTick() {
        net.neoforged.fabricbridge.compbridlnk.SodiumConfigApiLink.clientTick();
    }

    static void traceFabricPaths() {
        if (!BridgeOptions.system().enabled(BridgeOptions.Option.TRACE_TAGS)) {
            return;
        }

        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var fabricLoader = Reflect.load("net.fabricmc.loader.api.FabricLoader", modsLoader);
            var getInstance = fabricLoader.getMethod("getInstance").invoke(null);
            var optionalContainer = fabricLoader.getMethod("getModContainer", String.class).invoke(getInstance, "minecraft");
            var modContainer = optionalContainer.getClass().getMethod("orElseThrow").invoke(optionalContainer);
            var getRootPaths = Reflect.load("net.fabricmc.loader.api.ModContainer", modsLoader).getMethod("getRootPaths");
            var findPath = Reflect.load("net.fabricmc.loader.api.ModContainer", modsLoader).getMethod("findPath", String.class);
            LOGGER.info("[NeoFobric] minecraft mod content roots: {}", getRootPaths.invoke(modContainer));
            LOGGER.info("[NeoFobric] minecraft mod content roots (walked now): {}", BridgedGameProvider.minecraftPaths());
            for (var file : new String[] {
                    "data/minecraft/tags/block/diamond_ores.json",
                    "data/c/tags/block/ores.json",
                    "data/c/tags/block/ores/diamond.json" }) {
                LOGGER.info("[NeoFobric] findPath({}) = {}", file, findPath.invoke(modContainer, file));
            }
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not trace the minecraft mod's paths", e);
        }
    }

    /**
     * What Fabric's fluid-behaviour registry says about one fluid.
     *
     * <p>Fabric declares a fluid's physics as a {@code FluidBehavior} registered against a fluid tag, and keeps
     * it to itself: nothing in Minecraft reads it. NeoForge reads the same physics off a {@code FluidType}, so
     * a fluid a Fabric mod registered is described here for NeoForge to build that type from.
     *
     * @param behavior             Fabric's own behaviour object, handed back to {@link #moveInFabricFluid} when
     *                             the physics it describes has to run
     * @param tag                  the fluid tag that behaviour was registered against, likewise handed back
     * @param waterLike            whether the fluid was registered as water-like, in which case NeoForge's own
     *                             water type describes it exactly and is reused
     * @param canSwim              whether entities can swim in it
     * @param canDrown             whether entities drown in it
     * @param canPushEntity        whether its current pushes entities along
     * @param supportsBoating      whether boats float on it
     * @param motionScale          how strongly that current pulls, as Fabric spells it
     * @param fallDistanceModifier what it multiplies an entity's fall distance by
     */
    public record FabricFluidBehavior(Object behavior, Object tag, boolean waterLike, boolean canSwim, boolean canDrown,
            boolean canPushEntity, boolean supportsBoating, double motionScale, float fallDistanceModifier) {}

    /**
     * Applies Fabric API's fuel events to a fuel table NeoForge assembled from its own data map, in Fabric's
     * own order.
     *
     * <p>Fabric fires them from inside {@code FuelValues#vanillaBurnTimes}: the build callbacks add fuels,
     * then vanilla excludes the non-flammable wood tag, then the exclusion callbacks run. NeoForge builds
     * that table from the furnace-fuel data map instead (which is why the exclusions the Fabric side expects
     * are replayed here too), and a Fabric mod has no way to write a data map at runtime - so without this
     * its fuels would never burn and its exclusions never apply.
     *
     * <p>The base smelt time is passed in because Fabric's callbacks scale their values by it and the data
     * map path has no equivalent parameter of its own.
     */
    /**
     * Answers c2me's shutdown wait with a bound.
     *
     * <p>c2me spins on {@code TheChunkSystem.itemCount()} while a level closes and only stops once the
     * count is zero. Any mod with a background chunk loader defeats that: MCA's structure locator keeps
     * generating chunks during the shutdown ({@code Sync load chunk ... create=true} on its
     * {@code MCA-Structure-Locator} worker), the count hovers around twenty, and "save and quit" hangs for
     * good. The count is reported as-is until {@code neofobric.chunkUnloadWaitMs} (default 30 s) has passed,
     * then reported as zero so the server can close; a stop that starts over a minute later arms itself
     * again.
     */
    private static final long CHUNK_UNLOAD_WAIT_MS = Long.getLong("neofobric.chunkUnloadWaitMs", 30_000L);
    private static volatile long chunkUnloadDeadline;

    public static int boundedChunkCount(Object chunkSystem) {
        int pending;
        try {
            pending = (int) chunkSystem.getClass().getMethod("itemCount").invoke(chunkSystem);
        } catch (ReflectiveOperationException e) {
            return 0;
        }
        if (pending <= 0) {
            chunkUnloadDeadline = 0L;
            return pending;
        }
        long now = System.currentTimeMillis();
        long deadline = chunkUnloadDeadline;
        if (deadline != 0L && now > deadline + 60_000L) {
            deadline = 0L; // A stop that runs a minute later is a new one; give it its own window.
        }
        if (deadline == 0L) {
            deadline = now + CHUNK_UNLOAD_WAIT_MS;
            chunkUnloadDeadline = deadline;
        }
        if (now > deadline) {
            LOGGER.warn("[NeoFobric] Stopped waiting for {} chunk(s) to unload after {} ms: something is still"
                    + " loading chunks while the server stops (MCA's structure locator does this)",
                    pending, CHUNK_UNLOAD_WAIT_MS);
            return 0;
        }
        return pending;
    }

    /** Renders one HUD layer; Fabric's elements are run around it. */
    @FunctionalInterface
    public interface HudRenderCallback {
        void render(Object graphics, Object deltaTracker);
    }
    /** A chain of Fabric HUD elements, ready to render around one layer. */
    @FunctionalInterface
    public interface FabricHudElements {
        void render(Object graphics, Object deltaTracker);
    }

    // ---- Fabric's extended menus -------------------------------------------------
    //
    // Fabric's menu API opens a menu *with data*; NeoForge has the same idea - an AdvancedOpenScreenPayload
    // carrying an extra-data buffer, with the menu type expected to answer IContainerFactory.
    // ForgifiedFabricAPI marries the two and never needs Fabric's own three ServerPlayer injections (the ones
    // NeoForge's wider openMenu overload displaced): the server writes Fabric's opening data into NeoForge's
    // buffer, and NeoForge's own client path hands that buffer back to the menu type's three-argument create.
    // These two hooks are that marriage; without them an extended menu reaches the client as a plain vanilla
    // open-screen packet, whose two-argument create Fabric's menu API rejects on purpose - which disconnects
    // the client. Every Fabric mod with a block screen (TechReborn, Create, bclib, ...) uses that API.

    /** Fabric's loot mixin keeps a map from the ops it created to the lookup provider; resolved once. */
    private static volatile java.lang.reflect.Field fabricLootOpsWrappers;
    private static volatile boolean fabricLootOpsUnavailable;

    /**
     * NeoFobric: keeps Fabric's loot events seeing their registry lookup when NeoForge wraps the ops.
     *
     * <p>Fabric's loot module wraps {@code HolderLookup.Provider#createSerializationContext} in
     * {@code ReloadableServerRegistries#reload} and remembers the provider against the ops it produced in a
     * {@code WeakHashMap}; the loot events later look the provider up by the ops they are handed. NeoForge
     * wraps that ops in a {@code ConditionalOps} before the loot tables are loaded (so datapack conditions
     * can be evaluated), which makes the lookup miss: the provider came back null and Fabric's own loot
     * test threw from its event handler while the vanilla datapack was loading. Registering the wrapper as
     * an alias of the ops it wraps restores the lookup without touching either loader's code.
     *
     * @param originalOps the ops Fabric registered the provider against
     * @param wrappedOps  the wrapper handed to the loaders instead
     */
    public static void aliasFabricLootOps(Object originalOps, Object wrappedOps) {
        if (!bridgeActive() || originalOps == null || wrappedOps == null) {
            return;
        }
        try {
            var field = fabricLootOpsWrappers;
            if (field == null) {
                if (fabricLootOpsUnavailable) {
                    return;
                }
                var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
                field = Reflect.load("net.fabricmc.fabric.mixin.loot.ReloadableServerRegistriesMixin", loader)
                        .getDeclaredField("WRAPPERS");
                field.setAccessible(true);
                fabricLootOpsWrappers = field;
            }
            Object wrappers = field.get(null);
            if (wrappers instanceof java.util.Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                var typed = (java.util.Map<Object, Object>) map;
                synchronized (typed) {
                    var provider = typed.get(originalOps);
                    if (provider != null) {
                        typed.put(wrappedOps, provider);
                    }
                }
            }
        } catch (ClassNotFoundException | NoSuchFieldException e) {
            // Fabric's loot module is not in this run; nothing to alias.
            fabricLootOpsUnavailable = true;
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not alias the loot registry ops for Fabric's loot events", t);
        }
    }
    public static FabricFluidBehavior fabricFluidBehavior(Object fluid) {
        return FabricFluidHooks.fabricFluidBehavior(fluid);
    }

    public static boolean moveInFabricFluid(Object behavior, Object tag, Object entity, Object movementVector,
            double gravity, boolean isFalling, double oldY) {
        return FabricFluidHooks.moveInFabricFluid(behavior, tag, entity, movementVector, gravity, isFalling, oldY);
    }

    public static void registerFabricComponentContents(Object contentTypes) {
        FabricComponentReplay.registerFabricComponentContents(contentTypes);
    }

    public static boolean tolerateUnparseableRecipe(String id, Throwable error) {
        return FabricRecipeHooks.tolerateUnparseableRecipe(id, error);
    }

    public static boolean allowFabricResourceConditions(com.google.gson.JsonObject file, String type, String id, Object ops) {
        return FabricRecipeHooks.allowFabricResourceConditions(file, type, id, ops);
    }

    public static boolean shouldSkipFabricLoaderData(String folder, String namespace) {
        return FabricRecipeHooks.shouldSkipFabricLoaderData(folder, namespace);
    }

    public static Object fabricPayloadCodec(Object id, Object protocol, Object flow) {
        return FabricNetworkingHooks.fabricPayloadCodec(id, protocol, flow);
    }

    public static boolean encodeFabricPayload(Object output, Object payload) {
        return FabricNetworkingHooks.encodeFabricPayload(output, payload);
    }

    public static Object decodeFabricIngredient(Object ops, Object json) {
        return FabricIngredientHooks.decodeFabricIngredient(ops, json);
    }

    public static Object encodeFabricIngredient(Object ingredient, Object ops) {
        return FabricIngredientHooks.encodeFabricIngredient(ingredient, ops);
    }

    public static boolean isFabricModClass(Class<?> clazz) {
        return FabricChannelHooks.isFabricModClass(clazz);
    }

    public static boolean isFabricChannel(String channelName) {
        return FabricChannelHooks.isFabricChannel(channelName);
    }

    public static boolean letFabricDecode(Object channel) {
        return FabricChannelHooks.letFabricDecode(channel);
    }

    public static boolean isFabricModNamespace(String namespace) {
        return FabricChannelHooks.isFabricModNamespace(namespace);
    }

    public static void pushDestroyAction(long pos, java.util.function.BooleanSupplier action) {
        FabricEventHooks.pushDestroyAction(pos, action);
    }

    public static void popDestroyAction() {
        FabricEventHooks.popDestroyAction();
    }

    public static boolean hasDestroyAction(long pos) {
        return FabricEventHooks.hasDestroyAction(pos);
    }

    public static boolean runDestroyAction(long pos) {
        return FabricEventHooks.runDestroyAction(pos);
    }

    public static Object fireFabricItemUseOn(Object useOnContext) {
        return FabricEventHooks.fireFabricItemUseOn(useOnContext);
    }

    public static Object fireFabricPickItemFromBlock(Object player, Object pos, Object state, boolean includeDataForEvent, Object vanilla) {
        return FabricEventHooks.fireFabricPickItemFromBlock(player, pos, state, includeDataForEvent, vanilla);
    }

    public static Object fireFabricModifySleepingDirection(Object entity, Object sleepingPos, Object sleepingDirection) {
        return FabricEventHooks.fireFabricModifySleepingDirection(entity, sleepingPos, sleepingDirection);
    }

    public static boolean fireFabricSetBedOccupationState(Object sleeper, Object bedPos, Object bedState, boolean occupied) {
        return FabricEventHooks.fireFabricSetBedOccupationState(sleeper, bedPos, bedState, occupied);
    }

    public static void applyFabricFuelEvents(Object builder, Object registries, Object features, int baseSmeltTime) {
        FabricEventHooks.applyFabricFuelEvents(builder, registries, features, baseSmeltTime);
    }

    public static void noteDuplicatePoiType(Object blockState, Object previous, Object replacement) {
        FabricEventHooks.noteDuplicatePoiType(blockState, previous, replacement);
    }

    public static Object strippedStateFromFabric(Object state) {
        return FabricEventHooks.strippedStateFromFabric(state);
    }

    public static void registerFabricBlockStateModelType(Object id, Object codec) {
        FabricRenderHooks.registerFabricBlockStateModelType(id, codec);
    }

    public static boolean fabricMaterialFlag(Object model, int flag, Object level, Object pos, Object state, Object random, boolean vanilla) {
        return FabricRenderHooks.fabricMaterialFlag(model, flag, level, pos, state, random, vanilla);
    }

    public static Object fabricSignScreenTexture(Object woodType, String prefix, Object vanilla) {
        return FabricRenderHooks.fabricSignScreenTexture(woodType, prefix, vanilla);
    }

    public static FabricHudElements fabricHudElements(String fabricElementId, HudRenderCallback vanilla) {
        return FabricRenderHooks.fabricHudElements(fabricElementId, vanilla);
    }

    public static Object[] entityParts(Object entity) {
        return FabricRenderHooks.entityParts(entity);
    }

    public static void writeFabricExtendedMenuData(Object provider, Object menu, Object player, Object buffer) {
        FabricRenderHooks.writeFabricExtendedMenuData(provider, menu, player, buffer);
    }

    public static Object createFabricExtendedMenu(Object menuType, int windowId, Object inventory, Object buffer) {
        return FabricRenderHooks.createFabricExtendedMenu(menuType, windowId, inventory, buffer);
    }

    public static String fabricModResourceJar(String entry) {
        return FabricRenderHooks.fabricModResourceJar(entry);
    }

    public static boolean isFabricRegistrySynced(Object registry) {
        return FabricRegistryHooks.isFabricRegistrySynced(registry);
    }

    public static void runFabricEntrypoints() {
        FabricRegistryHooks.runFabricEntrypoints();
    }

    static void runCustomIngredientInitializer() {
        FabricRegistryHooks.runCustomIngredientInitializer();
    }

    static void ensureBuiltInResourceConditionTypes() {
        FabricRegistryHooks.ensureBuiltInResourceConditionTypes();
    }

    public static boolean deferFabricWindow(Runnable freezeAction, Runnable rebaseAttributesAction) {
        return FabricRegistryHooks.deferFabricWindow(freezeAction, rebaseAttributesAction);
    }

    public static void attachGameInstance(Object gameInstance) {
        FabricRegistryHooks.attachGameInstance(gameInstance);
    }

    public static void freezeRegistriesAfterBootstrap() {
        FabricRegistryHooks.freezeRegistriesAfterBootstrap();
    }

    public static void markBuiltInRegistriesSynced() {
        FabricRegistryHooks.markBuiltInRegistriesSynced();
    }

    public static void setServerGameInstance(Object gameInstance) {
        FabricRegistryHooks.setServerGameInstance(gameInstance);
    }

    public static String insertBranding(String brand) {
        return FabricRegistryHooks.insertBranding(brand);
    }

}