package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.minecraft.Hooks;

/** Decodes and encodes Fabric custom ingredients for the platform recipe codec. */
final class FabricIngredientHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricIngredientHooks.class);

    private FabricIngredientHooks() {}

    /**
     * Evaluates a data file's {@code fabric:load_conditions}, exactly as
     * {@code fabric-resource-conditions-api-v1} would, for the platform's
     * {@code FabricResourceConditions} hook.
     *
     * <p>The module filters files by wrapping the parse call inside
     * {@code SimpleJsonResourceReloadListener.scanDirectory}. NeoForge's recipe loading uses
     * {@code scanDirectoryWithModifier}, a copy of that scan the module does not wrap, so a Fabric recipe
     * whose conditions are false was handed to the parser anyway and failed on its missing serializer.
     *
     * <p>Reflection because this module cannot compile against Fabric API (or the serialization library):
     * the codec is parsed through Fabric's own {@code ResourceCondition.CONDITION_CODEC} and tested with
     * the loader's registry lookup, which is what the module does. A file whose conditions cannot be
     * evaluated is allowed - Fabric's own implementation keeps those too.
     *
     * @param file the data file's root object
     * @param type the loader's resource type, for diagnostics
     * @param id   the resource id, for diagnostics
     * @param ops  the ops the loader parses with; a {@code RegistryOps} carries the registry lookup
     */
    /**
     * Parses a Fabric custom ingredient ({@code {"fabric:type": "fabric:any", ...}}) for the platform's
     * ingredient codec.
     *
     * <p>Fabric's recipe API swaps {@code Ingredient.CODEC} for a codec that also understands its own
     * types, but it does that from a mixin into {@code Ingredient}'s class initialiser - and a class
     * loaded before the Fabric mixin configs are registered never sees it. That is the usual case for
     * {@code Ingredient}: the platform's registry bootstrap touches it. The platform's codec then only
     * knows NeoForge's own ingredient types and vanilla shapes, so every Fabric recipe using
     * {@code fabric:any}/{@code fabric:components}/... failed to parse ("Unknown custom ingredient
     * serializer: fabric:any") and the recipe was dropped - Twilight Forest's traveller's gear
     * modifiers and a pile of compat recipes among them.
     *
     * <p>Called from {@code IngredientCodecs}, which cannot reference Fabric classes itself.
     *
     * @param ops  the ops the recipe is parsed with
     * @param json the ingredient element
     * @return the parsed {@code Ingredient}, or null when this is not a Fabric custom ingredient
     */
    static Object decodeFabricIngredient(Object ops, Object json) {
        if (!FabricBridgeHooks.bridgeActive() || ops == null) {
            return null;
        }
        String type;
        if (json instanceof com.google.gson.JsonObject object) {
            var typeElement = object.get("fabric:type");
            if (typeElement == null || !typeElement.isJsonPrimitive()) {
                return null;
            }
            type = typeElement.getAsString();
        } else {
            return null;
        }
        try {
            var classes = fabricIngredientClasses();
            if (classes == null) {
                return null;
            }
            var identifier = classes.identifierParse().invoke(null, type);
            var serializer = classes.getSerializer().invoke(null, identifier);
            if (serializer == null) {
                // The built-in serializers are registered by the module's own main entrypoint. When that
                // registration is missing (the same class of failure as the resource condition types),
                // run the module's initializer once and ask again.
                FabricBridgeHooks.runCustomIngredientInitializer();
                serializer = classes.getSerializer().invoke(null, identifier);
            }
            if (serializer == null) {
                // A Fabric build of a mod that is not installed: same as an unknown NeoForge type.
                return null;
            }
            var mapCodec = classes.getCodec().invoke(serializer);
            var parsed = (Object) classes.decode().invoke(mapCodec, ops, json);
            var result = (java.util.Optional<?>) classes.dataResultResult().invoke(parsed);
            if (result.isEmpty()) {
                return null;
            }
            return classes.customIngredientConstructor().newInstance(result.get());
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not parse the Fabric custom ingredient of type {}", type, t);
            return null;
        }
    }

    /**
     * Encodes an {@code Ingredient} that came from a Fabric custom ingredient back to JSON.
     *
     * @return the encoded element, or null when the ingredient is not a Fabric custom one
     */
    static Object encodeFabricIngredient(Object ingredient, Object ops) {
        if (!FabricBridgeHooks.bridgeActive() || ingredient == null || ops == null) {
            return null;
        }
        try {
            var classes = fabricIngredientClasses();
            if (classes == null || !classes.customIngredientImpl().isInstance(ingredient)) {
                return null;
            }
            var custom = classes.getCustomIngredient().invoke(ingredient);
            var serializer = classes.customIngredientGetSerializer().invoke(custom);
            var mapCodec = classes.getCodec().invoke(serializer);
            var encoded = (Object) classes.encode().invoke(mapCodec, custom, ops, classes.empty().invoke(ops));
            var result = (java.util.Optional<?>) classes.dataResultResult().invoke(encoded);
            return result.orElse(null);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not encode a Fabric custom ingredient", t);
            return null;
        }
    }

    static FabricIngredientClasses fabricIngredientClasses() {
        if (fabricIngredientClassesResolved) {
            return fabricIngredientClasses;
        }
        synchronized (FabricBridgeHooks.class) {
            if (fabricIngredientClassesResolved) {
                return fabricIngredientClasses;
            }
            try {
                var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
                var impl = Reflect.loadInitialized("net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientImpl", gameLoader);
                var customIngredient = Reflect.loadInitialized("net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredient", gameLoader);
                var serializer = Reflect.loadInitialized("net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredientSerializer", gameLoader);
                var identifier = Reflect.loadInitialized("net.minecraft.resources.Identifier", gameLoader);
                var mapCodec = Reflect.load("com.mojang.serialization.MapCodec", gameLoader);
                var dataResult = Reflect.load("com.mojang.serialization.DataResult", gameLoader);
                var dynamicOps = Reflect.load("com.mojang.serialization.DynamicOps", gameLoader);
                fabricIngredientClasses = new FabricIngredientClasses(
                        impl,
                        impl.getConstructor(customIngredient),
                        identifier.getMethod("parse", String.class),
                        impl.getMethod("getSerializer", identifier),
                        serializer.getMethod("getCodec"),
                        mapCodec.getMethod("decode", dynamicOps, Object.class),
                        mapCodec.getMethod("encode", Object.class, dynamicOps, Object.class),
                        dynamicOps.getMethod("empty"),
                        dataResult.getMethod("result"),
                        impl.getMethod("getCustomIngredient"),
                        customIngredient.getMethod("getSerializer"));
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Fabric's custom ingredient API is not available; ingredient parsing "
                        + "stays on the platform codec", t);
                fabricIngredientClasses = null;
            }
            fabricIngredientClassesResolved = true;
            return fabricIngredientClasses;
        }
    }

    static record FabricIngredientClasses(Class<?> customIngredientImpl, java.lang.reflect.Constructor<?> customIngredientConstructor,
            java.lang.reflect.Method identifierParse, java.lang.reflect.Method getSerializer, java.lang.reflect.Method getCodec,
            java.lang.reflect.Method decode, java.lang.reflect.Method encode, java.lang.reflect.Method empty,
            java.lang.reflect.Method dataResultResult, java.lang.reflect.Method getCustomIngredient,
            java.lang.reflect.Method customIngredientGetSerializer) {}

    static volatile FabricIngredientClasses fabricIngredientClasses;

    static volatile boolean fabricIngredientClassesResolved;

}