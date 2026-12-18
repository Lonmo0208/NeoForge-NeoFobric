package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.minecraft.Hooks;

/** Handles Fabric recipe tolerance, resource conditions and loader-folder filtering for NeoForge data loaders. */
final class FabricRecipeHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricRecipeHooks.class);

    private FabricRecipeHooks() {}

    static boolean tolerateUnparseableRecipe(String id, Throwable error) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return false;
        }
        if (SKIPPED_RECIPES.add(id)) {
            LOGGER.warn("[NeoFobric] Skipping the recipe {} - it could not be parsed here ({}); the rest of "
                    + "the pack loads", id, error.toString());
        }
        return true;
    }

    static boolean allowFabricResourceConditions(com.google.gson.JsonObject file, String type, String id, Object ops) {
        if (!FabricBridgeHooks.bridgeActive() || !resolveFabricConditions()) {
            return true;
        }
        var element = file.get("fabric:load_conditions");
        if (element == null) {
            return true;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var codecClass = Reflect.load("com.mojang.serialization.Codec", gameLoader);
            var opsClass = Reflect.load("com.mojang.serialization.DynamicOps", gameLoader);
            var parsed = codecClass.getMethod("parse", opsClass, Object.class)
                    .invoke(fabricConditionCodec, fabricConditionJsonOps, element);
            var result = (java.util.Optional<?>) Reflect.load("com.mojang.serialization.DataResult", gameLoader)
                    .getMethod("result").invoke(parsed);
            if (result.isEmpty()) {
                // An unregistered condition type (its mod is not installed): Fabric keeps the file and
                // logs the parse error, so the same file is kept here and reported once.
                reportUnresolvedCondition(type, id);
                return true;
            }
            var lookup = registryInfoLookup(ops, gameLoader);
            return (Boolean) fabricConditionTest.invoke(result.get(), lookup);
        } catch (Throwable t) {
            reportUnresolvedCondition(type, id);
            LOGGER.debug("[NeoFobric] Could not evaluate the fabric:load_conditions of {} ({}); loading it", id, type, t);
            return true;
        }
    }

    static Object registryInfoLookup(Object ops, ClassLoader gameLoader) {
        if (ops == null) {
            return null;
        }
        try {
            var registryOps = Reflect.load("net.minecraft.resources.RegistryOps", gameLoader);
            return registryOps.isInstance(ops) ? registryOps.getField("lookupProvider").get(ops) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean resolveFabricConditions() {
        var state = fabricConditionState;
        if (state != 0) {
            return state == 1;
        }
        synchronized (FabricBridgeHooks.class) {
            if (fabricConditionState != 0) {
                return fabricConditionState == 1;
            }
            try {
                var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
                // Belt and braces: if a data file arrives before the entrypoint hand-off ran the
                // module's initializer, register the built-in types first - the codec cannot resolve
                // `fabric:all_mods_loaded` without them.
                FabricBridgeHooks.ensureBuiltInResourceConditionTypes();
                var condition = Reflect.load("net.fabricmc.fabric.api.resource.conditions.v1.ResourceCondition", gameLoader);
                fabricConditionCodec = condition.getField("CONDITION_CODEC").get(null);
                fabricConditionTest = condition.getMethod("test",
                        Reflect.load("net.minecraft.resources.RegistryOps$RegistryInfoLookup", gameLoader));
                fabricConditionJsonOps = Reflect.load("com.mojang.serialization.JsonOps", gameLoader)
                        .getField("INSTANCE").get(null);
                fabricConditionState = 1;
                LOGGER.info("[NeoFobric] fabric:load_conditions are evaluated for NeoForge's data loaders too"
                        + " (recipes use a scan copy the module does not wrap)");
            } catch (Throwable t) {
                fabricConditionState = 2;
                LOGGER.debug("[NeoFobric] fabric-resource-conditions-api-v1 is unavailable;"
                        + " data files load unconditionally", t);
            }
            return fabricConditionState == 1;
        }
    }

    static void reportUnresolvedCondition(String type, String id) {
        if (fabricConditionReported.add(type + "/" + id)) {
            LOGGER.debug("[NeoFobric] Kept {} ({}) - its fabric:load_conditions could not be evaluated", id, type);
        }
    }

    /**
     * {@return whether a NeoForge-only loader should skip this file}
     *
     * <p>NeoForge's loot modifier manager reads {@code data/<namespace>/loot_modifiers/*.json} with a
     * Forge-shaped codec. Fabric's loot API is code-based and never reads that folder, so a Fabric mod that
     * ships such files (Alex's Mobs' Forge-compatibility leftovers) only produces parse errors here. Files
     * from namespaces the bridge loaded as Fabric mods are left out; everything else is untouched.
     *
     * @param folder    the loader's resource type with a trailing slash
     * @param namespace the data namespace of the file
     */
    static boolean shouldSkipFabricLoaderData(String folder, String namespace) {
        if (!FabricBridgeHooks.bridgeActive() || folder == null || namespace == null || !folder.startsWith("loot_modifiers")) {
            return false;
        }
        var namespaces = fabricModNamespaces;
        if (namespaces == null) {
            synchronized (FabricBridgeHooks.class) {
                if (fabricModNamespaces == null) {
                    var set = new java.util.HashSet<String>();
                    for (var info : net.neoforged.fabricbridge.discovery.FabricJarRegistry.getEntries().values()) {
                        set.add(info.modId());
                    }
                    fabricModNamespaces = java.util.Set.copyOf(set);
                }
                namespaces = fabricModNamespaces;
            }
        }
        return namespaces.contains(namespace);
    }

    static volatile int fabricConditionState;

    static volatile Object fabricConditionCodec;

    static volatile java.lang.reflect.Method fabricConditionTest;

    static volatile Object fabricConditionJsonOps;

    static final java.util.Set<String> fabricConditionReported = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final java.util.Set<String> SKIPPED_RECIPES =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    static volatile java.util.Set<String> fabricModNamespaces;

}