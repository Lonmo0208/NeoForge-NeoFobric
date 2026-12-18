package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bridges Fabric rendering, HUD, extended-menu and resource-lookup hooks. */
final class FabricRenderHooks {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(FabricRenderHooks.class);

    private FabricRenderHooks() {}

    /**
     * Registers a blockstate model type with Fabric API's own registry, on behalf of the platform.
     *
     * <p>Fabric's blockstate model types live in its {@code CustomUnbakedBlockStateModel} registry, and mods
     * reach it through that interface's static {@code register}. The platform's own dispatch is fed from the
     * same call (the bridge points it here, see {@code MixinJarPatcher}); keeping Fabric's registry up to
     * date as well means Fabric's own lookups - its composite models and its plugins - still see the type.
     *
     * <p>Reflection because this module cannot compile against Fabric API: the arguments are handed through
     * as objects.
     */
    static void registerFabricBlockStateModelType(Object id, Object codec) {
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var api = Reflect.load("net.fabricmc.fabric.api.client.model.loading.v1.CustomUnbakedBlockStateModel", gameLoader);
            var register = api.getMethod("register",
                    Reflect.load("net.minecraft.resources.Identifier", gameLoader),
                    Reflect.load("com.mojang.serialization.MapCodec", gameLoader));
            register.invoke(null, id, codec);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not register the blockstate model type {} with Fabric API", id, t);
        }
    }

    /**
     * Registers one of Fabric's particle providers with the platform's particle resources.
     *
     * <p>Fabric's {@code ParticleProviderRegistryImpl} writes {@code ParticleResources.providers} itself, as an
     * {@code Int2ObjectMap} keyed by the particle type's numeric id - vanilla 26.3's field. NeoForge 26.3 keys
     * that map by {@code Identifier} instead, so the direct write is a {@code NoSuchFieldError} at the first
     * provider the client registers and the game never finishes starting. The bridge's jar patcher turns that
     * write into a call here ({@code MixinJarPatcher#retargetParticleProviderField}); the type is looked up and
     * put into the platform's map, which is what every reader of it expects.
     */
    static void registerParticleProvider(Object resources, Object type, Object provider) {
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var builtIn = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", gameLoader);
            var particleTypes = builtIn.getField("PARTICLE_TYPE").get(null);
            var key = particleTypes.getClass().getMethod("getKey", Object.class).invoke(particleTypes, type);
            var providers = resources.getClass().getMethod("getProviders").invoke(resources);
            ((java.util.Map<Object, Object>) providers).put(key, provider);
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not register a Fabric particle provider", t);
        }
    }

    /**
     * Asks a model for a material flag the way the renderer API does, and hands back the platform's own answer
     * for every model that does not implement the Fabric interface.
     *
     * <p>The renderer API injects {@code FabricBlockStateModel} as a super-interface of
     * {@code BlockStateModel} and declares a five-argument {@code hasMaterialFlag(level, pos, state, random, flag)}
     * there, beside a {@code materialFlags(...)}. The platform's extraction and moving-block paths call their
     * own four-argument form instead, so a Fabric model's override would never be consulted on those two paths;
     * they ask here now. A model that does not override the five-argument method keeps the platform's answer,
     * which is what the interface's default implementation would have produced anyway.
     *
     * @param vanilla the flag the platform's own lookup returned
     */
    static boolean fabricMaterialFlag(Object model, int flag, Object level, Object pos, Object state, Object random, boolean vanilla) {
        if (!FabricBridgeHooks.bridgeActive() || model == null) {
            return vanilla;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var modelInterface = Reflect.load("net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModel", gameLoader);
            if (!modelInterface.isInstance(model)) {
                return vanilla;
            }
            var method = model.getClass().getMethod("hasMaterialFlag",
                    Reflect.load("net.minecraft.client.renderer.block.BlockAndTintGetter", gameLoader),
                    Reflect.load("net.minecraft.core.BlockPos", gameLoader),
                    Reflect.load("net.minecraft.world.level.block.state.BlockState", gameLoader),
                    Reflect.load("net.minecraft.util.RandomSource", gameLoader),
                    int.class);
            if (method.getDeclaringClass() == modelInterface) {
                // Not overridden: the interface's default is the platform's own answer.
                return vanilla;
            }
            return (boolean) method.invoke(model, level, pos, state, random, flag);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not ask {} for its material flag", model, t);
            return vanilla;
        }
    }

    /**
     * Picks the GUI texture for a sign edit screen the way Fabric does, and returns it for the screen to use.
     *
     * <p>A wood type whose name carries a namespace is one a mod registered, and Fabric reads that sign's
     * texture from the mod's own namespace ({@code mymod:textures/gui/signs/custom.png}) rather than from
     * {@code minecraft:}. The platform builds the identifier from {@code Identifier.parse} plus
     * {@code withPrefix} now, so the injection Fabric used could not match any more; the screens ask here
     * instead, and the vanilla identifier they computed themselves is what comes back for every vanilla wood
     * type - this only ever replaces it.
     *
     * @param prefix  the folder the screen uses, e.g. {@code textures/gui/signs/}
     * @param vanilla the identifier the platform would have used
     */
    static Object fabricSignScreenTexture(Object woodType, String prefix, Object vanilla) {
        if (!FabricBridgeHooks.bridgeActive() || woodType == null) {
            return vanilla;
        }
        try {
            var name = (String) woodType.getClass().getMethod("name").invoke(woodType);
            var colon = name == null ? -1 : name.indexOf(':');
            if (colon < 0) {
                return vanilla;
            }
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var identifier = Reflect.load("net.minecraft.resources.Identifier", gameLoader);
            var path = name.substring(colon + 1);
            if (path.endsWith(".png")) {
                path = path.substring(0, path.length() - ".png".length());
            }
            return identifier.getMethod("parse", String.class).invoke(null,
                    name.substring(0, colon) + ":" + prefix + path + ".png");
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not build a namespaced sign texture for {}", woodType, t);
            return vanilla;
        }
    }

    /**
     * Re-runs {@code BlockStateBase.initCache()} for any registered state whose cache is still missing.
     *
     * <p>Vanilla bakes every state's cache right after {@code Blocks} finishes registering, and that pass
     * covers the states a mod creates by extending an existing block's {@code StateDefinition} while the
     * block is constructed. A mod that adds a property to an existing block in a later phase leaves its
     * extra states in the registry without {@code occlusionShape} / {@code occlusionShapesByFace}. The
     * vanilla renderer never asked for the per-face shape on those states, but Sodium 0.9.4's meshing does
     * ({@code AbstractBlockRenderContext.shouldDrawSide}) and NPEs on the first chunk containing one.
     * The first client tick is after every mod has initialised and before any level is rendered, so one
     * repair pass there restores the invariant both renderers assume.
     */
    static void ensureBlockStateCaches() {
        if (blockStateCachesEnsured) {
            return;
        }
        blockStateCachesEnsured = true;
        try {
            var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var builtInRegistries = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", loader);
            var blockStates = Reflect.load("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase", loader);
            var initCache = blockStates.getMethod("initCache");
            java.lang.reflect.Field faceShapes = null;
            try {
                faceShapes = blockStates.getDeclaredField("occlusionShapesByFace");
                if (!faceShapes.trySetAccessible()) {
                    faceShapes = null;
                }
            } catch (ReflectiveOperationException ignored) {
                // The field stays null when it cannot be read; every state is re-initialised below.
            }
            var repaired = 0;
            var failed = 0;
            var states = 0;
            for (var block : (Iterable<?>) builtInRegistries.getField("BLOCK").get(null)) {
                var definition = block.getClass().getMethod("getStateDefinition").invoke(block);
                for (var state : (Iterable<?>) definition.getClass().getMethod("getPossibleStates").invoke(definition)) {
                    states++;
                    if (faceShapes != null && faceShapes.get(state) != null) {
                        continue;
                    }
                    try {
                        initCache.invoke(state);
                        repaired++;
                    } catch (ReflectiveOperationException e) {
                        failed++;
                    }
                }
            }
            if (faceShapes == null) {
                LOGGER.debug("[NeoFobric] Re-initialised all {} registered BlockState(s); the state cache field"
                        + " could not be read", states);
            } else if (repaired > 0) {
                LOGGER.info("[NeoFobric] Rebuilt the state cache of {} of {} registered BlockState(s): a mod"
                        + " extended an existing block after its states had been baked", repaired, states);
            }
            if (failed > 0) {
                LOGGER.warn("[NeoFobric] {} registered BlockState(s) still have no state cache", failed);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not verify the registered BlockState caches", t);
        }
    }

    /**
     * {@return Fabric's own identifier for one of its HUD element ids, or {@code null} when it has no constant
     * with that value}
     *
     * <p>Resolved through Fabric's constants rather than parsed from the string on purpose: the registry is
     * keyed by identity, so a freshly parsed identifier finds nothing.
     */
    static Object fabricElementId(String id, ClassLoader modsLoader, Class<?> identifierType) throws ReflectiveOperationException {
        var constants = Reflect.load("net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements", modsLoader);
        for (var field : constants.getFields()) {
            var value = field.get(null);
            if (value != null && identifierType.isInstance(value) && value.toString().equals(id)) {
                return value;
            }
        }
        return null;
    }

    /**
     * {@return the Fabric HUD elements registered around one vanilla HUD layer, run around {@code vanilla}, or
     * {@code null} when the Fabric side has nothing registered there}
     *
     * <p>Fabric's HUD API is organised around the vanilla layers: a mod attaches its element before or after
     * one of them, or replaces it, and Fabric wraps the vanilla render call to run them. That wrapping is done
     * by a mixin into {@code Hud#extractRenderState}, which no longer calls the layers individually - NeoForge
     * renders them through {@code GuiLayerManager} - so this side of the bridge hands the same information
     * over one layer at a time instead, and the caller passes the layer's own render in as the element Fabric
     * registered its own around.
     *
     * <p>The vanilla render is wrapped in a proxy implementing Fabric's element interface, so a replacement
     * registered through Fabric's API composes with it the same way it does on the Fabric side.
     */
    static FabricBridgeHooks.FabricHudElements fabricHudElements(String fabricElementId, FabricBridgeHooks.HudRenderCallback vanilla) {
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var identifierType = Reflect.load("net.minecraft.resources.Identifier", modsLoader);
            var elementType = Reflect.load("net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement", modsLoader);
            var layerType = Reflect.load("net.fabricmc.fabric.impl.client.rendering.hud.HudLayer", modsLoader);
            var registry = Reflect.load("net.fabricmc.fabric.impl.client.rendering.hud.HudElementRegistryImpl", modsLoader);
            var id = fabricElementId(fabricElementId, modsLoader, identifierType);
            if (id == null) {
                return null;
            }
            var root = registry.getMethod("getRoot", identifierType).invoke(null, id);
            if (root == null) {
                return null;
            }

            var vanillaElement = java.lang.reflect.Proxy.newProxyInstance(modsLoader, new Class<?>[] { elementType },
                    (proxy, method, args) -> {
                        // 26.3 and earlier hand the element the graphics and the tick delta; 26.4 moved the
                        // delta to a separate update pass, and the element gets the graphics alone.
                        if (method.getName().equals("extractRenderState") && args != null && args.length == 2) {
                            vanilla.render(args[0], args[1]);
                        } else if (method.getName().equals("extractRenderState") && args != null && args.length == 1) {
                            vanilla.render(args[0], null);
                        }
                        return null;
                    });

            // A root starts out holding just the vanilla layer, and holds one layer per registered element -
            // so a root whose single layer still hands back exactly the element it was given, and is not
            // removed, has nothing to run. Resolved on the interface: the layers are anonymous classes.
            var layers = (java.util.List<?>) root.getClass().getMethod("layers").invoke(root);
            if (layers.size() == 1) {
                var onlyLayer = layers.get(0);
                var isRemoved = (boolean) layerType.getMethod("isRemoved").invoke(onlyLayer);
                var passedThrough = layerType.getMethod("element", elementType).invoke(onlyLayer, vanillaElement);
                if (!isRemoved && passedThrough == vanillaElement) {
                    return null;
                }
            }

            var graphicsType = Reflect.load("net.minecraft.client.gui.GuiGraphicsExtractor", modsLoader);
            java.lang.reflect.Method extractRenderState;
            boolean takesDeltaTracker;
            try {
                extractRenderState = root.getClass().getMethod("extractRenderState", graphicsType,
                        Reflect.load("net.minecraft.client.DeltaTracker", modsLoader), elementType);
                takesDeltaTracker = true;
            } catch (NoSuchMethodException movedToAnUpdatePass) {
                extractRenderState = root.getClass().getMethod("extractRenderState", graphicsType, elementType);
                takesDeltaTracker = false;
            }
            final var rootExtract = extractRenderState;
            final var withDeltaTracker = takesDeltaTracker;
            return (graphics, deltaTracker) -> {
                try {
                    if (withDeltaTracker) {
                        rootExtract.invoke(root, graphics, deltaTracker, vanillaElement);
                    } else {
                        rootExtract.invoke(root, graphics, vanillaElement);
                    }
                } catch (ReflectiveOperationException e) {
                    LOGGER.warn("[NeoFobric] Could not render Fabric's HUD elements for {}", fabricElementId, e);
                }
            };
        } catch (ClassNotFoundException e) {
            // fabric-rendering-v1 is not in this mod set
            return null;
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not read Fabric's HUD element registry", e);
            return null;
        }
    }

    /**
     * {@return the parts an entity reports, safe to iterate} The platform's {@code Entity#getParts()} returns
     * {@code PartEntity[]}, and NeoForge's own tracking code walks that array whenever
     * {@code isMultipartEntity()} says yes. A Fabric mod's multipart entity overrides the <em>vanilla</em> shape
     * of that method, {@code Entity[]} - which cannot override the platform's, and so is never the method the
     * platform call lands on: it gets the interface default, {@code null}, and reads {@code null.length} into a
     * crash. Twilight Forest's boss spawner walks straight into that on every boss it spawns.
     *
     * <p>So this asks the entity's own class for the vanilla-shaped method by descriptor and returns whatever it
     * holds, as objects; the caller keeps only the parts the platform's type actually accepts. An entity with
     * neither shape, or a throwing one, yields an empty array - the tracking code then registers nothing, which
     * is what a Fabric multipart entity got before this existed, minus the crash.
     */
    static Object[] entityParts(Object entity) {
        if (!FabricBridgeHooks.bridgeActive() || entity == null) {
            return EMPTY_PARTS;
        }
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var entityClass = Reflect.load("net.minecraft.world.entity.Entity", gameLoader);
            for (var type = entity.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    var method = type.getDeclaredMethod("getParts");
                    var parts = method.invoke(entity);
                    if (parts == null) {
                        continue;
                    }
                    if (parts instanceof Object[] array) {
                        return array;
                    }
                } catch (NoSuchMethodException notHere) {
                    // keep walking up
                }
            }
            return EMPTY_PARTS;
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not read the parts of {}", entity, t);
            return EMPTY_PARTS;
        }
    }

    /**
     * Supplies Iris with a shader key for a mod pipeline Iris has no mapping for.
     *
     * <p>Iris's {@code IrisPipelines} maps vanilla render pipelines to its shader programs. A mod that
     * builds its own pipeline gets no entry, and Iris logs "Missing program &lt;location&gt; in override
     * list ... could lead to weird rendering" and draws it through the vanilla program. ShoulderSurfing
     * builds the two translucent armor pipelines it renders the player's armor with when the camera is
     * inside the player; the entity translucent programs are the matching pair (the glint variant for
     * enchanted armor).
     *
     * <p>Called from the patched start of {@code IrisPipelines.getPipeline} (see MixinJarPatcher), so the
     * lookup stays in Iris and only the unknown locations are answered here. Reflection because this
     * module cannot compile against Iris.
     */
    static Object irisPipelineFallback(Object pipeline) {
        if (!FabricBridgeHooks.bridgeActive() || pipeline == null) {
            return null;
        }
        try {
            var location = pipeline.getClass().getMethod("getLocation").invoke(pipeline);
            if (location == null) {
                return null;
            }
            var idClass = location.getClass();
            if (!"shouldersurfing".equals(idClass.getMethod("getNamespace").invoke(location))) {
                return null;
            }
            var path = (String) idClass.getMethod("getPath").invoke(location);
            var keyName = switch (path) {
                case "pipeline/armor_translucent_no_cull" -> "ENTITIES_TRANSLUCENT";
                case "pipeline/armor_translucent_no_cull_glint" -> "ENTITIES_TRANSLUCENT_GLINT";
                default -> null;
            };
            if (keyName == null) {
                return null;
            }
            var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var shaderKeys = Reflect.loadInitialized("net.irisshaders.iris.pipeline.programs.ShaderKey", loader);
            return shaderKeys.getField(keyName).get(null);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not map the Iris pipeline {}", pipeline, t);
            return null;
        }
    }

    /**
     * Writes an extended provider's opening data into the platform's extra-data buffer, when the menu is one of
     * Fabric's extended types.
     *
     * <p>Called from the platform's own {@code ServerPlayer#openMenu} right where it builds that buffer.
     * Nothing happens - not even a log line - when Fabric's menu API, or an extended menu, is not in play.
     */
    static void writeFabricExtendedMenuData(Object provider, Object menu, Object player, Object buffer) {
        try {
            var factory = fabricExtendedProvider(provider);
            var type = menu == null ? null : publicMethod(menu.getClass(), "getType", 0).invoke(menu);
            if (factory == null || menu == null || buffer == null || player == null || !isFabricExtendedMenuType(type)) {
                return;
            }
            LOGGER.debug(
                    "[NeoFobric] Writing an extended menu's opening data: provider={} factory={} type={}",
                    provider.getClass().getName(), factory.getClass().getName(), type.getClass().getName());
            // The lookups stay on the runtime classes, and the method the class actually declares wins: the
            // interesting ones sit in anonymous or lambda-generated classes (TechReborn's factory is a
            // GuiType$1, an encoded codec a StreamCodec$7), whose only declaration is the override itself.
            // publicMethod opens that one when it has to, which the module system allows because mod and game
            // classes live in an unnamed module.
            var data = publicMethod(factory.getClass(), "getScreenOpeningData", 1).invoke(factory, player);
            var codec = publicMethod(type.getClass(), "getStreamCodec", 0).invoke(type);
            publicMethod(codec.getClass(), "encode", 2).invoke(codec, buffer, data);
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not write an extended menu's opening data", t);
        }
    }

    static java.lang.reflect.Method publicMethod(Class<?> owner, String name, int arity) throws Exception {
        java.lang.reflect.Method hidden = null;
        for (var method : owner.getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != arity) {
                continue;
            }
            if (java.lang.reflect.Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                return method;
            }
            // An anonymous or lambda implementation declares the override in a class that is not public,
            // and that declaration is the only one getMethods finds; invoking it needs it opened, which is
            // always allowed for a mod or game class because those live in an unnamed module.
            if (hidden == null) {
                hidden = method;
            }
        }
        if (hidden != null && hidden.trySetAccessible()) {
            return hidden;
        }
        throw new NoSuchMethodException(owner.getName() + "." + name + "/" + arity);
    }

    /**
     * {@return the menu Fabric's extended opening data describes, or {@code null} when the type is not one}
     *
     * <p>Called from the platform's own advanced-open-screen handler before it falls back to the vanilla
     * create, which for an extended type is the very call Fabric's menu API rejects.
     */
    static Object createFabricExtendedMenu(Object menuType, int windowId, Object inventory, Object buffer) {
        try {
            if (!isFabricExtendedMenuType(menuType) || buffer == null) {
                return null;
            }
            // Runtime classes only, and the method the class actually declares - the same rule as when writing.
            var codec = publicMethod(menuType.getClass(), "getStreamCodec", 0).invoke(menuType);
            var data = publicMethod(codec.getClass(), "decode", 1).invoke(codec, buffer);
            return publicMethod(menuType.getClass(), "create", 3).invoke(menuType, windowId, inventory, data);
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not create an extended menu", t);
        }
        return null;
    }

    static Object fabricExtendedProvider(Object provider) {
        if (provider == null) {
            return null;
        }
        if (typeImplements(provider.getClass(), FABRIC_EXTENDED_MENU_PROVIDER)) {
            return provider;
        }
        // A plain MenuProvider can still hide the real factory in a SimpleMenuProvider's constructor field;
        // the field is found by name because the bridge compiles without the game on its classpath.
        for (var cls = provider.getClass(); cls != null; cls = cls.getSuperclass()) {
            try {
                var field = cls.getDeclaredField("menuConstructor");
                field.setAccessible(true);
                var inner = field.get(provider);
                if (inner != null && typeImplements(inner.getClass(), FABRIC_EXTENDED_MENU_PROVIDER)) {
                    return inner;
                }
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Could not read a provider's menu factory", t);
                break;
            }
        }
        return null;
    }

    static boolean isFabricExtendedMenuType(Object type) {
        if (type == null) {
            return false;
        }
        for (var cls = type.getClass(); cls != null; cls = cls.getSuperclass()) {
            if (FABRIC_EXTENDED_MENU_TYPE.equals(cls.getName())) {
                return true;
            }
        }
        return false;
    }

    static boolean typeImplements(Class<?> type, String interfaceName) {
        if (type == null) {
            return false;
        }
        if (interfaceName.equals(type.getName())) {
            return true;
        }
        for (var itf : type.getInterfaces()) {
            if (typeImplements(itf, interfaceName)) {
                return true;
            }
        }
        var superclass = type.getSuperclass();
        return superclass != null && !superclass.equals(Object.class) && typeImplements(superclass, interfaceName);
    }

    /**
     * {@return the path of the Fabric mod jar holding {@code entry}, or {@code null} when none does}
     *
     * <p>Fabric lets any mod read any other mod's files, because every mod sits on one class path there. Here
     * the Fabric jars are merged into a single game module instead, so a lookup that starts from a
     * <em>platform</em> class cannot reach them at all: WorldWeaver asks
     * {@code MinecraftServer.class.getResourceAsStream("/data/betternether/structure/...")} for its city
     * templates, and BetterNether's own jar is what has them. The bridge searches all of them, which is what
     * {@code FabricResourceHooks} falls back to once the original lookup came back empty.
     */
    static String fabricModResourceJar(String entry) {
        if (entry == null || entry.isEmpty() || entry.startsWith("/")) {
            return null;
        }
        var index = fabricResourceIndex;
        if (index == null) {
            synchronized (FabricBridgeHooks.class) {
                if (fabricResourceIndex == null) {
                    fabricResourceIndex = indexFabricResources();
                }
                index = fabricResourceIndex;
            }
        }
        return index.get(entry);
    }

    static java.util.Map<String, String> indexFabricResources() {
        var index = new java.util.HashMap<String, String>();
        for (var path : net.neoforged.fabricbridge.discovery.FabricJarRegistry.getPaths()) {
            try (var jar = net.neoforged.fml.jarcontents.JarContents.ofPath(path)) {
                var jarPath = path.toString();
                jar.visitContent((relativePath, resource) -> {
                    if (!relativePath.endsWith("/")) {
                        // First jar in registration order wins, the same way the class path would answer.
                        index.putIfAbsent(relativePath, jarPath);
                    }
                });
            } catch (Throwable t) {
                // A jar that cannot be read contributes nothing; the others still answer.
            }
        }
        LOGGER.debug("[NeoFobric] Indexed {} resource entries across {} Fabric jar(s)",
                index.size(), net.neoforged.fabricbridge.discovery.FabricJarRegistry.getPaths().size());
        return index;
    }

    static boolean blockStateCachesEnsured;

    static final Object[] EMPTY_PARTS = new Object[0];

    static final String FABRIC_EXTENDED_MENU_PROVIDER = "net.fabricmc.fabric.api.menu.v1.ExtendedMenuProvider";

    static final String FABRIC_EXTENDED_MENU_TYPE = "net.fabricmc.fabric.api.menu.v1.ExtendedMenuType";

    static volatile java.util.Map<String, String> fabricResourceIndex;

}