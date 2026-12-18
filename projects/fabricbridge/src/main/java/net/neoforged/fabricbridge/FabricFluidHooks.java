package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.minecraft.Hooks;

/** Bridges Fabric fluid-behaviour declarations onto NeoForge fluid types and movement. */
final class FabricFluidHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricFluidHooks.class);

    private FabricFluidHooks() {}

    /**
     * {@return what Fabric's fluid-behaviour registry declares for this fluid, or {@code null} when it
     * declares nothing about it}
     *
     * <p>The lookup is built once from the registry's fluid tags, because Fabric keys the declaration by tag
     * while NeoForge keys everything by fluid: each tracked tag's behavior is copied onto every fluid the tag
     * contains. Fluids whose behavior is a plain {@code FluidBehavior} implementation - anything not built
     * through Fabric's own builder - cannot be described in these terms and are reported as unknown, which
     * leaves them on NeoForge's empty type as before.
     */
    static FabricBridgeHooks.FabricFluidBehavior fabricFluidBehavior(Object fluid) {
        var resolved = fabricFluidBehaviors;
        if (resolved == null) {
            long now = System.nanoTime();
            if (now - lastFabricFluidBehaviorScanNanos < 1_000_000_000L) {
                return null;
            }
            lastFabricFluidBehaviorScanNanos = now;
            var scan = collectFabricFluidBehaviors();
            // An empty result is only trusted once the scan is final: fluid tags are bound by the first
            // data-pack load, and a lookup that ran before that (or while the registry was being filled)
            // must not be remembered. Retrying it per fluid query is far too expensive - the worldgen
            // neighbour checks ask for a fluid type on every block state.
            if (scan.finalResult()) {
                fabricFluidBehaviors = scan.behaviors();
            }
            resolved = scan.behaviors();
        }
        return resolved.get(fluid);
    }

    static FabricFluidBehaviorScan collectFabricFluidBehaviors() {
        var byFluid = new java.util.IdentityHashMap<Object, FabricBridgeHooks.FabricFluidBehavior>();
        boolean trackedFluids = false;
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var registry = Reflect.load("net.fabricmc.fabric.api.registry.fluid.EntityFluidInteractionRegistry", modsLoader);
            var tagKey = Reflect.load("net.minecraft.tags.TagKey", modsLoader);
            var getFluidBehavior = registry.getMethod("getFluidBehavior", tagKey);
            var waterLike = Reflect.load("net.fabricmc.fabric.api.registry.fluid.FluidBehavior", modsLoader)
                    .getField("WATER_LIKE").get(null);
            var fluidRegistry = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", modsLoader)
                    .getField("FLUID").get(null);
            var getTagOrEmpty = fluidRegistry.getClass().getMethod("getTagOrEmpty", tagKey);
            var getTags = fluidRegistry.getClass().getMethod("getTags");
            var holderValue = Reflect.load("net.minecraft.core.Holder", modsLoader).getMethod("value");

            for (var tag : (Iterable<?>) registry.getMethod("getCustomInteractableFluids").invoke(null)) {
                trackedFluids = true;
                var behavior = getFluidBehavior.invoke(null, tag);
                if (behavior == null) {
                    continue;
                }
                var described = describeFabricFluidBehavior(behavior, tag, behavior == waterLike);
                if (described == null) {
                    continue;
                }

                for (var holder : (Iterable<?>) getTagOrEmpty.invoke(fluidRegistry, tag)) {
                    byFluid.put(holderValue.invoke(holder), described);
                }
            }

            // No tracked fluids means no mod declared a behaviour: that registry is filled during mod
            // initialisation, so the empty answer is final. With tracked fluids, an empty map is only
            // final once the fluid tags have actually been bound (water and lava alone guarantee a
            // non-empty tag stream once a data pack has loaded).
            boolean tagsBound = false;
            if (trackedFluids) {
                try (var tags = (java.util.stream.Stream<?>) getTags.invoke(fluidRegistry)) {
                    tagsBound = tags.findAny().isPresent();
                }
            }
            return new FabricFluidBehaviorScan(byFluid, !trackedFluids || !byFluid.isEmpty() || tagsBound);
        } catch (ClassNotFoundException e) {
            // fabric-content-registries-v0 is not in this mod set
            return new FabricFluidBehaviorScan(byFluid, true);
        } catch (ReflectiveOperationException e) {
            // The API is present but not shaped the way this scan expects; retrying would only repeat
            // the same failure, so remember the empty answer instead of burning CPU on every query.
            LOGGER.warn("[NeoFobric] Could not read Fabric's fluid behaviour registry", e);
            return new FabricFluidBehaviorScan(byFluid, true);
        }
    }

    static FabricBridgeHooks.FabricFluidBehavior describeFabricFluidBehavior(Object behavior, Object tag, boolean waterLike) {
        var type = behavior.getClass();
        try {
            return new FabricBridgeHooks.FabricFluidBehavior(
                    behavior,
                    tag,
                    waterLike,
                    (boolean) type.getMethod("allowSwimming").invoke(behavior),
                    (boolean) type.getMethod("drowning").invoke(behavior),
                    (double) type.getMethod("flowingPushScale").invoke(behavior) != 0,
                    (boolean) type.getMethod("allowBoats").invoke(behavior),
                    (double) type.getMethod("flowingPushScale").invoke(behavior),
                    (float) type.getMethod("fallDistanceMultiplier").invoke(behavior));
        } catch (NoSuchMethodException e) {
            // Not one of Fabric's own behaviours (its builder's record); nothing to translate.
            return null;
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not read a Fabric fluid behaviour", e);
            return null;
        }
    }

    /**
     * Runs the movement Fabric declared for one of its fluids.
     *
     * <p>NeoForge hands movement in a modded fluid to the fluid type ({@code FluidType#move}), and everything a
     * Fabric mod declared about that movement - its gravity multiplier, its speed and slowdown, whether mobs
     * float in it - lives in its behaviour, so the two are joined here: a fluid NeoForge built a type for runs
     * Fabric's method, and the entity is moved exactly as it would be on Fabric.
     *
     * <p>{@code isFalling} and {@code oldY} are the two values Fabric's method takes that NeoForge's hook does
     * not pass. They are recomputed here from the entity at the same point {@code LivingEntity#travelInFluid}
     * computes its own, which is where the hook is called from, so the method sees what it would see there.
     *
     * @return whether Fabric handled the movement
     */
    static boolean moveInFabricFluid(Object behavior, Object tag, Object entity, Object movementVector,
            double gravity, boolean isFalling, double oldY) {
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var behaviorInterface = Reflect.load("net.fabricmc.fabric.api.registry.fluid.FluidBehavior", modsLoader);
            // Resolved on the interface rather than on the implementation: Fabric's behaviours are often
            // package-private records or lambdas, and a public method of a non-public class cannot be called
            // from here - only the interface is reachable.
            var travelInFluid = behaviorInterface.getMethod("travelInFluid",
                    Reflect.load("net.minecraft.tags.TagKey", modsLoader),
                    Reflect.load("net.minecraft.world.entity.LivingEntity", modsLoader),
                    Reflect.load("net.minecraft.world.phys.Vec3", modsLoader),
                    double.class,
                    boolean.class,
                    double.class);
            travelInFluid.invoke(behavior, tag, entity, movementVector, gravity, isFalling, oldY);
            return true;
        } catch (ClassNotFoundException e) {
            // fabric-content-registries-v0 is not in this mod set
            return false;
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not run a Fabric fluid behaviour for {}", entity, e);
            return false;
        }
    }

    static record FabricFluidBehaviorScan(java.util.Map<Object, FabricBridgeHooks.FabricFluidBehavior> behaviors, boolean finalResult) {}

    static volatile java.util.Map<Object, FabricBridgeHooks.FabricFluidBehavior> fabricFluidBehaviors;

    static volatile long lastFabricFluidBehaviorScanNanos;

}