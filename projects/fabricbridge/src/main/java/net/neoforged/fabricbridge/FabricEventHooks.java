package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bridges Fabric event hooks for item use, pick-block, sleeping, fuel and block removal. */
final class FabricEventHooks {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(FabricEventHooks.class);

    private FabricEventHooks() {}

    static void pushDestroyAction(long pos, java.util.function.BooleanSupplier action) {
        destroyAction.set(new PendingDestroy(pos, action));
    }

    static void popDestroyAction() {
        destroyAction.remove();
    }

    static boolean hasDestroyAction(long pos) {
        var pending = destroyAction.get();
        return pending != null && pending.pos() == pos;
    }

    /**
     * {@return what the platform's block removal answered}
     *
     * <p>Cleared before the action runs, because the platform's removal reaches back into {@code Level#removeBlock}
     * through its own extension path - a beehive's drops do. With the action still waiting there, that inner call
     * would run the whole removal again, and again: the Fabric test suite caught it as a stack overflow
     * ({@code fake_player_tests_test_fake_player_break_beehive}). Cleared, the inner call takes the plain path,
     * which is exactly what it would take without this bridge.
     */
    static boolean runDestroyAction(long pos) {
        var pending = destroyAction.get();
        if (pending == null || pending.pos() != pos) {
            return false;
        }
        destroyAction.remove();
        return pending.action().getAsBoolean();
    }

    /**
     * Fires Fabric's item-use-on-block event and hands back whatever a listener asked for, or null when
     * nobody overrode the item's own behaviour.
     *
     * <p>Fabric fires this event by wrapping the {@code Item#useOn} call that sits inside
     * {@code ItemStack#useOn}. NeoForge spread that one call site over two places - a lambda in
     * {@code ItemStack#useOn} for the logical client and {@code CommonHooks#onPlaceItemIntoWorld} for the
     * logical server - so Fabric's wrap cannot find an anchor anywhere (and, failing, took the rest of its
     * mixin with it). The platform therefore asks Fabric here, at both call sites, before running the item;
     * the bridge removes Fabric's own wrap (see {@code MixinJarPatcher}).
     *
     * <p>Reflection because this module cannot compile against Fabric API: the context and the result are
     * handed through as objects. Fabric's content layer is an automatic module, so reaching its
     * package-private callback interface is allowed.
     *
     * @return the {@code InteractionResult} a listener returned, or null when none did
     */
    static Object fireFabricItemUseOn(Object useOnContext) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return null;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var events = Reflect.load("net.fabricmc.fabric.api.event.player.ItemEvents", gameLoader);
            var event = Reflect.load("net.fabricmc.fabric.api.event.Event", gameLoader);
            var callback = Reflect.load("net.fabricmc.fabric.api.event.player.ItemEvents$UseOnCallback", gameLoader);
            var useOn = callback.getMethod("useOn", Reflect.load("net.minecraft.world.item.context.UseOnContext", gameLoader));
            useOn.setAccessible(true);
            var invoker = event.getMethod("invoker").invoke(events.getField("USE_ON").get(null));
            return useOn.invoke(invoker, useOnContext);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not fire Fabric's item use-on event", t);
            return null;
        }
    }

    /**
     * Offers a pick-block result to Fabric's {@code PlayerPickItemEvents.BLOCK} and returns what should
     * actually be picked. Called from {@code ServerGamePacketListenerImpl#handlePickItemFromBlock}, where the
     * platform computes the vanilla stack and where Fabric's own injection cannot reach any more: NeoForge
     * calls {@code BlockState#getCloneItemStack(BlockPos, LevelReader, boolean, Player)} rather than the
     * three-argument form Fabric's handler wraps.
     *
     * <p>The contract is Fabric's own: a listener returning {@code null} or an empty stack means "keep the
     * vanilla result", anything else replaces it (that is exactly what the injection this replaces did).
     *
     * @param includeDataForEvent the flag the packet carried, which is what Fabric passes on - the platform's
     *                            own copy has already been narrowed by the player's infinite-materials mode
     * @param vanilla             the stack the platform would have picked
     */
    static Object fireFabricPickItemFromBlock(Object player, Object pos, Object state, boolean includeDataForEvent, Object vanilla) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return vanilla;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var events = Reflect.load("net.fabricmc.fabric.api.event.player.PlayerPickItemEvents", gameLoader);
            var event = Reflect.load("net.fabricmc.fabric.api.event.Event", gameLoader);
            var callback = Reflect.load("net.fabricmc.fabric.api.event.player.PlayerPickItemEvents$PickItemFromBlock", gameLoader);
            var pick = callback.getMethod("onPickItemFromBlock",
                    Reflect.load("net.minecraft.server.level.ServerPlayer", gameLoader),
                    Reflect.load("net.minecraft.core.BlockPos", gameLoader),
                    Reflect.load("net.minecraft.world.level.block.state.BlockState", gameLoader),
                    boolean.class);
            pick.setAccessible(true);
            var invoker = event.getMethod("invoker").invoke(events.getField("BLOCK").get(null));
            var result = pick.invoke(invoker, player, pos, state, includeDataForEvent);
            if (result == null) {
                return vanilla;
            }
            // This class compiles without Minecraft on its own classpath, so "empty means keep vanilla" is
            // asked of the stack itself rather than spelled as an ItemStack call.
            var stackClass = Reflect.load("net.minecraft.world.item.ItemStack", gameLoader);
            if (Boolean.TRUE.equals(stackClass.getMethod("isEmpty").invoke(result))) {
                return vanilla;
            }
            return result;
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not fire Fabric's pick-block event", t);
            return vanilla;
        }
    }

    /**
     * Asks Fabric what sleeping direction a sleeping entity should face, and hands back the answer.
     *
     * <p>Fabric fires this event by wrapping the {@code BedBlock#getBedOrientation} call inside
     * {@code LivingEntity#getBedOrientation}. NeoForge's bed support goes through
     * {@code BlockState#isBed}/{@code BlockState#getBedDirection} instead, so that call - and with it Fabric's
     * wrap - is gone; the platform asks here instead, and the bridge removes the wrap (see
     * {@code MixinJarPatcher}). This is the one sleep event a Fabric bed that is not a {@code BedBlock}
     * cannot do without.
     *
     * <p>Reflection because this module cannot compile against Fabric API: the arguments are handed through
     * as objects.
     *
     * @return the direction Fabric decided on, which is the one passed in when nothing modified it
     */
    static Object fireFabricModifySleepingDirection(Object entity, Object sleepingPos, Object sleepingDirection) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return sleepingDirection;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var events = Reflect.load("net.fabricmc.fabric.api.event.entity.v1.EntitySleepEvents", gameLoader);
            var event = Reflect.load("net.fabricmc.fabric.api.event.Event", gameLoader);
            var callback = Reflect.load("net.fabricmc.fabric.api.event.entity.v1.EntitySleepEvents$ModifySleepingDirection", gameLoader);
            var modify = callback.getMethod("modifySleepDirection",
                    Reflect.load("net.minecraft.world.entity.LivingEntity", gameLoader),
                    Reflect.load("net.minecraft.core.BlockPos", gameLoader),
                    Reflect.load("net.minecraft.core.Direction", gameLoader));
            modify.setAccessible(true);
            var invoker = event.getMethod("invoker").invoke(events.getField("MODIFY_SLEEPING_DIRECTION").get(null));
            return modify.invoke(invoker, entity, sleepingPos, sleepingDirection);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not fire Fabric's sleeping direction event", t);
            return sleepingDirection;
        }
    }

    /**
     * Asks Fabric whether a mod wants to take over writing a bed's occupied state, and reports its answer.
     *
     * <p>Fabric fires this event by redirecting the {@code Level#setBlock} call that used to mark a bed
     * occupied; NeoForge's bed support runs through {@code BlockState#setBedOccupied} instead, so the redirect -
     * and with it the event - is gone. The platform asks here instead, from inside that method, and stops when
     * Fabric says the write is handled (see {@code MixinJarPatcher}, which drops Fabric's redirect).
     *
     * <p>Reflection because this module cannot compile against Fabric API: the arguments are handed through
     * as objects.
     *
     * @return whether a mod handled the write, in which case the platform must not write the state itself
     */
    static boolean fireFabricSetBedOccupationState(Object sleeper, Object bedPos, Object bedState, boolean occupied) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return false;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var events = Reflect.load("net.fabricmc.fabric.api.event.entity.v1.EntitySleepEvents", gameLoader);
            var event = Reflect.load("net.fabricmc.fabric.api.event.Event", gameLoader);
            var callback = Reflect.load("net.fabricmc.fabric.api.event.entity.v1.EntitySleepEvents$SetBedOccupationState", gameLoader);
            var setOccupied = callback.getMethod("setBedOccupationState",
                    Reflect.load("net.minecraft.world.entity.LivingEntity", gameLoader),
                    Reflect.load("net.minecraft.core.BlockPos", gameLoader),
                    Reflect.load("net.minecraft.world.level.block.state.BlockState", gameLoader),
                    boolean.class);
            setOccupied.setAccessible(true);
            var invoker = event.getMethod("invoker").invoke(events.getField("SET_BED_OCCUPATION_STATE").get(null));
            return Boolean.TRUE.equals(setOccupied.invoke(invoker, sleeper, bedPos, bedState, occupied));
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not fire Fabric's bed occupation event", t);
            return false;
        }
    }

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
    static void applyFabricFuelEvents(Object builder, Object registries, Object features, int baseSmeltTime) {
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var events = Reflect.load("net.fabricmc.fabric.api.registry.FuelValueEvents", modsLoader);
            var context = Reflect.load("net.fabricmc.fabric.impl.content.registry.FuelRegistryEventsContextImpl", modsLoader)
                    .getConstructor(
                            Reflect.load("net.minecraft.core.HolderLookup$Provider", modsLoader),
                            Reflect.load("net.minecraft.world.flag.FeatureFlagSet", modsLoader),
                            int.class)
                    .newInstance(registries, features, baseSmeltTime);

            callEvent(events.getField("BUILD").get(null), "build", builder, context);
            builder.getClass().getMethod("remove", Reflect.load("net.minecraft.tags.TagKey", modsLoader))
                    .invoke(builder, Reflect.load("net.minecraft.tags.ItemTags", modsLoader)
                            .getField("NON_FLAMMABLE_WOOD").get(null));
            callEvent(events.getField("EXCLUSIONS").get(null), "buildExclusions", builder, context);
        } catch (ClassNotFoundException e) {
            // fabric-content-registries-v0 is not in this mod set
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not apply Fabric API's fuel events", e);
        }
    }

    static void callEvent(Object event, String methodName, Object... args) throws ReflectiveOperationException {
        var invoker = event.getClass().getMethod("invoker").invoke(event);
        // Resolved on the callback interface rather than on the implementation: Fabric's events are backed by
        // lambdas, and a public method of a lambda's (non-public) class cannot be called from here.
        for (var type : invoker.getClass().getInterfaces()) {
            for (var method : type.getMethods()) {
                if (method.getName().equals(methodName) && method.getParameterCount() == args.length) {
                    method.invoke(invoker, args);
                    return;
                }
            }
        }
        throw new NoSuchMethodException(methodName);
    }

    /**
     * Keeps a block that a mod maps to two point-of-interest types from failing the class that registers it.
     *
     * <p>Vanilla only runs this check while it builds its own types; NeoForge runs the same registration for
     * every modded POI type, so a mod that maps one block to two types - which vanilla's own
     * {@code TYPE_BY_STATE.put} silently lets the later one win - dies with an {@code IllegalStateException}
     * inside that mod's static initializer. The class is then unusable, and so is everything that touches it:
     * Better End's {@code EndPoiTypes} took its carvers and features with it, and the world's data packs
     * failed to bind. The later type wins here, like vanilla, and the pair is reported once.
     */
    static void noteDuplicatePoiType(Object blockState, Object previous, Object replacement) {
        if (REPORTED_POI_CONFLICTS.add(String.valueOf(blockState))) {
            LOGGER.warn("[NeoFobric] {} is mapped to two point-of-interest types ({} and {}); keeping the later "
                    + "one, the way vanilla does", blockState, previous, replacement);
        }
    }

    /**
     * {@return the state a Fabric mod registered as this state's stripped form, or {@code null} when the
     * Fabric side has nothing registered for it}
     *
     * <p>Fabric keeps a stripping transformer per block instead of a plain block, because a registration can
     * ask for the original state's properties to be copied. Its own call site sits in
     * {@code AxeItem#getStripped}, a method NeoForge's tree no longer calls, so it has to be asked for the
     * result explicitly.
     */
    static Object strippedStateFromFabric(Object state) {
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var registry = Reflect.load("net.fabricmc.fabric.impl.content.registry.StrippableBlockRegistryImpl", modsLoader);
            var blockState = Reflect.load("net.minecraft.world.level.block.state.BlockState", modsLoader);
            return registry.getMethod("getStrippedBlockState", blockState).invoke(null, state);
        } catch (ClassNotFoundException e) {
            // fabric-content-registries-v0 is not in this mod set
            return null;
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not ask Fabric's strippable-block registry for {}", state, e);
            return null;
        }
    }

    /**
     * The block-removal step the game-mode class would take, carried to the vanilla-shaped call it made.
     *
     * <p>NeoForge's break path removes the block through a private helper of its own, which took the call the
     * vanilla API made - and the comment right beside that code records why it matters: a Fabric mixin injects
     * at that call site, and once it moves the injection fails silently. So the call goes back where vanilla had
     * it, and this carries the platform's own removal to it: {@code Level#removeBlock} runs what the site pushed
     * when the site is the caller, and keeps its ordinary behaviour for every other caller. The value is a
     * {@link java.util.function.BooleanSupplier} because the platform's removal needs the block state, the tool
     * and the drop decision, none of which fit the vanilla two-argument shape.
     *
     * <p>The pending entry remembers its position (packed as {@code BlockPos#asLong}), and only that position
     * may claim it. A mod's mixin at the head of {@code Level#removeBlock} that removes *another* block (a
     * door's other half, a support block) re-enters the method before the original call reaches it; without
     * the position check that inner call would consume the carried removal for the wrong block - the original
     * block would go through the plain path with its drops lost, while the inner caller would be told the
     * platform removed a block it never touched.
     */
    static record PendingDestroy(long pos, java.util.function.BooleanSupplier action) {}

    static final ThreadLocal<PendingDestroy> destroyAction = new ThreadLocal<>();

    static final java.util.Set<String> REPORTED_POI_CONFLICTS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

}