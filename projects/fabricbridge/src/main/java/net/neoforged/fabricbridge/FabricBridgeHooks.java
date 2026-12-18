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

    /** Cached Fabric {@code FabricFluid#canEntityDrownInFluid} lookup; null once resolved as absent. */
    private static volatile boolean fabricFluidDrowningResolved;
    private static volatile java.lang.reflect.Method fabricFluidCanDrownIn;

    /** Cached Fabric creative-tab page button constructor and enum values; null once resolved as absent. */
    private static volatile boolean fabricCreativeButtonsResolved;
    private static volatile java.lang.reflect.Constructor<?> fabricCreativeButtonCtor;
    private static volatile Object fabricCreativePreviousType;
    private static volatile Object fabricCreativeNextType;

    /**
     * Creates Fabric's creative-tab page arrow buttons for {@code screen}, or returns {@code null}
     * when Fabric's creative-tab module is absent and the platform should keep its own buttons.
     *
     * <p>NeoFobric routes Fabric's creative-tab page API onto the platform's page manager and does not
     * register Fabric's client creative-screen mixin, which would install a second, disagreeing page
     * model. Fabric-facing code (and Fabric's own client gametest) still recognizes Fabric's
     * {@code CreativeModeTabButton} instances, and those buttons drive the page API through the
     * bridged interface defaults, so the platform uses them for its page arrows whenever available.
     */
    public static Object[] createFabricCreativePageButtons(Object screen, int previousX, int previousY, int nextX, int nextY) {
        try {
            if (!fabricCreativeButtonsResolved) {
                synchronized (FabricBridgeHooks.class) {
                    if (!fabricCreativeButtonsResolved) {
                        try {
                            var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                                    .getTargetClassLoader();
                            var buttonClass = Reflect.load("net.fabricmc.fabric.impl.client.creativetab.FabricCreativeGuiComponents$CreativeModeTabButton", loader);
                            var typeClass = Reflect.load("net.fabricmc.fabric.impl.client.creativetab.FabricCreativeGuiComponents$Type", loader);
                            @SuppressWarnings({"unchecked", "rawtypes"})
                            var previous = Enum.valueOf((Class) typeClass, "PREVIOUS");
                            @SuppressWarnings({"unchecked", "rawtypes"})
                            var next = Enum.valueOf((Class) typeClass, "NEXT");
                            for (var candidate : buttonClass.getConstructors()) {
                                var parameters = candidate.getParameterTypes();
                                if (parameters.length == 4 && parameters[0] == int.class
                                        && parameters[1] == int.class && parameters[2] == typeClass
                                        && parameters[3].isInstance(screen)) {
                                    fabricCreativeButtonCtor = candidate;
                                    break;
                                }
                            }
                            if (fabricCreativeButtonCtor != null) {
                                fabricCreativePreviousType = previous;
                                fabricCreativeNextType = next;
                            }
                        } catch (ClassNotFoundException | LinkageError | RuntimeException absent) {
                            fabricCreativeButtonCtor = null;
                        }
                        fabricCreativeButtonsResolved = true;
                    }
                }
            }
            var constructor = fabricCreativeButtonCtor;
            if (constructor == null) {
                return null;
            }
            return new Object[] {
                    constructor.newInstance(previousX, previousY, fabricCreativePreviousType, screen),
                    constructor.newInstance(nextX, nextY, fabricCreativeNextType, screen)
            };
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            LOGGER.debug("[NeoFobric] Could not create Fabric's creative-tab page buttons", e);
            return null;
        }
    }

    /**
     * Asks Fabric's fluid API whether {@code entity} can drown in {@code fluid}. Returns null when
     * Fabric API's block module is absent or the fluid does not carry its extension interface, so the
     * caller keeps the platform's own answer.
     *
     * <p>Fabric keeps its drowning switch on {@code Fluid.Properties} ({@code canDrownIn()}, false by
     * default and true on water), while NeoForge's own extended properties default to drowning in any
     * custom fluid. Without this hand-off a Fabric fluid that deliberately did not opt into drowning
     * hurts submerged entities through the platform's breathing hook.
     */
    public static Boolean fabricFluidCanDrownIn(Object fluid, Object entity) {
        try {
            if (!fabricFluidDrowningResolved) {
                synchronized (FabricBridgeHooks.class) {
                    if (!fabricFluidDrowningResolved) {
                        try {
                            ClassLoader loader = fluid.getClass().getClassLoader();
                            if (loader == null) {
                                loader = FabricBridgeHooks.class.getClassLoader();
                            }
                            Class<?> fabricFluid = Reflect.load("net.fabricmc.fabric.api.block.v1.fluid.FabricFluid", loader);
                            for (java.lang.reflect.Method candidate : fabricFluid.getMethods()) {
                                if (candidate.getName().equals("canEntityDrownInFluid")
                                        && candidate.getParameterCount() == 1) {
                                    fabricFluidCanDrownIn = candidate;
                                    break;
                                }
                            }
                        } catch (ClassNotFoundException | RuntimeException absent) {
                            fabricFluidCanDrownIn = null;
                        }
                        fabricFluidDrowningResolved = true;
                    }
                }
            }
            java.lang.reflect.Method method = fabricFluidCanDrownIn;
            if (method == null || !method.getDeclaringClass().isInstance(fluid)) {
                return null;
            }
            Object result = method.invoke(fluid, entity);
            return result instanceof Boolean answer ? answer : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.debug("[NeoFobric] Could not ask Fabric's fluid API whether {} drowns entities", fluid, e);
            return null;
        }
    }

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
        // Safety net for the registry window: the freeze is normally closed by the tail hook on
        // Bootstrap.bootStrap(), which Fabric API re-runs from its Minecraft-constructor mixin. A path
        // that never takes that second bootstrap (the client gametest harness is one) used to leave the
        // window open, so no frozen registry snapshot existed and quitting to the title screen died with
        // "Cannot invoke Map.forEach(...) because snapshots is null" (RegistryManager.revertToFrozen).
        // By the first tick every constructor is through, so closing here is always safe; once the window
        // has been closed the check below keeps this off the tick path.
        if (FabricRegistryHooks.pendingFabricWindow != null) {
            freezeRegistriesAfterBootstrap();
        }
        FabricRenderHooks.ensureBlockStateCaches();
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
     * Stands in for the built-in registry bootstrap's own freeze call (see the bootstrap processor): it
     * runs that call, unless {@link #shouldDeferBuiltInRegistriesFreeze} says a Fabric client window is
     * going to close the registries later.
     *
     * <p>The call is replaced rather than guarded by a branch so the injected code keeps the stack shape
     * of the call it replaces - since 26.4 the freeze is an instance call with its receiver on the stack.
     *
     * @param owner the object the replaced call was made on, or its {@link Class} for a static call
     */
    public static void freezeBuiltInRegistriesUnlessDeferred(Object owner) {
        if (shouldDeferBuiltInRegistriesFreeze()) {
            return;
        }
        try {
            boolean staticCall = owner instanceof Class<?>;
            var ownerType = staticCall ? (Class<?>) owner : owner.getClass();
            var freeze = findMethod(ownerType, "freeze");
            if (freeze == null) {
                throw new NoSuchMethodException(ownerType.getName() + "#freeze()");
            }
            freeze.invoke(staticCall ? null : owner);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("[NeoFobric] Could not run the built-in registry freeze", e);
        }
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

    public static void registerParticleProvider(Object resources, Object type, Object provider) {
        FabricRenderHooks.registerParticleProvider(resources, type, provider);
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

    public static Object irisPipelineFallback(Object pipeline) {
        return FabricRenderHooks.irisPipelineFallback(pipeline);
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

    public static boolean isFabricRegistrySynced(Object registryKey) {
        return FabricRegistryHooks.isFabricRegistrySynced(registryKey);
    }

    public static void runFabricMainEntrypoints() {
        FabricRegistryHooks.runFabricMainEntrypoints();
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

    public static boolean shouldDeferBuiltInRegistriesFreeze() {
        return FabricRegistryHooks.shouldDeferBuiltInRegistriesFreeze();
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