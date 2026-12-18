package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import static net.neoforged.fabricbridge.reflect.Reflect.*;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.game.minecraft.Hooks;

/** Bridges Fabric entrypoints, registry sync/freeze and server/client bootstrap hooks. */
final class FabricRegistryHooks {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(FabricRegistryHooks.class);

    private FabricRegistryHooks() {}

    /**
     * {@return whether Fabric API flags the registry as {@code RegistryAttribute.SYNCED}}
     *
     * <p>Fabric mods declare ID syncing with Fabric's registry attributes, not with NeoForge's
     * {@code RegistryBuilder.sync}. NeoForge's payload codecs refuse to encode a built-in registry by
     * numeric id unless it is flagged synced, so a Fabric registry that is explicitly meant to be
     * synced (FrozenLib's {@code wind_disturbance_type} is marked exactly that way) made the
     * attachment sync payload fail with "Cannot use ID syncing for non-synced built-in registry" and
     * took the connection down. Both sides run the same Fabric mods, so the numerical ids line up the
     * way they do on Fabric.
     */
    static boolean isFabricRegistrySynced(Object registryKey) {
        if (registryKey == null || !FabricBridgeHooks.bridgeActive()) {
            return false;
        }
        try {
            var attributes = fabricRegistryAttributes();
            if (attributes == null) {
                return false;
            }
            var holder = attributes.getHolder().invoke(null, registryKey);
            return holder != null && (boolean) attributes.hasAttribute().invoke(holder, attributes.synced());
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not read Fabric's registry attributes", t);
            return false;
        }
    }

    static FabricRegistryAttributes fabricRegistryAttributes() {
        if (fabricRegistryAttributesResolved) {
            return fabricRegistryAttributes;
        }
        synchronized (FabricBridgeHooks.class) {
            if (fabricRegistryAttributesResolved) {
                return fabricRegistryAttributes;
            }
            try {
                var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                        .getTargetClassLoader();
                var holderClass = Reflect.loadInitialized("net.fabricmc.fabric.api.event.registry.RegistryAttributeHolder", gameLoader);
                var attributeClass = Reflect.loadInitialized("net.fabricmc.fabric.api.event.registry.RegistryAttribute", gameLoader);
                var resourceKeyClass = Reflect.loadInitialized("net.minecraft.resources.ResourceKey", gameLoader);
                var synced = java.lang.Enum.valueOf(attributeClass.asSubclass(java.lang.Enum.class), "SYNCED");
                fabricRegistryAttributes = new FabricRegistryAttributes(
                        holderClass.getMethod("get", resourceKeyClass),
                        holderClass.getMethod("hasAttribute", attributeClass),
                        synced);
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Fabric's registry attributes are not reachable", t);
                fabricRegistryAttributes = null;
            }
            fabricRegistryAttributesResolved = true;
            return fabricRegistryAttributes;
        }
    }

    static void runFabricMainEntrypoints() {
        if (!FabricBridgeHooks.bridgeActive()) {
            return;
        }
        FabricBridge.bootIfNeeded();
        reopenRootRegistryForEntrypoints();
        net.neoforged.fabricbridge.transform.FabricBootstrapProcessor.prepareBeforeEntrypoints();
        FabricBridge.invokeEntrypoints();
    }

    /**
     * Reopens {@code BuiltInRegistries.REGISTRY} in front of the Fabric entrypoints when the platform has
     * already closed it.
     *
     * <p>Fabric mods create their own registries from their {@code main} entrypoints:
     * {@code FabricRegistryBuilder.buildAndRegister} writes the new registry straight into the root
     * registry, and Fabric API's object builder creates its {@code tracked_data_handler} registry on
     * first use. Fabric never freezes the root during mod initialisation, so a mod initialiser expects
     * that write to succeed - but this platform closes the registries more than once while the client
     * boots, and a path that closes them in front of the deferred Fabric window leaves the entrypoints
     * writing into a frozen root ("Registry is already frozen (trying to add key
     * ResourceKey[minecraft:root / &lt;mod&gt;:&lt;registry&gt;])"). Reopening the root restores what
     * Fabric's initialisers see; NeoForge itself deliberately keeps the root open after
     * {@code NewRegistryEvent} (see {@code NewRegistryEvent#fill}), so this is not fighting a
     * legitimate later close.
     */
    static void reopenRootRegistryForEntrypoints() {
        try {
            var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var builtInRegistries = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", loader);
            var root = builtInRegistries.getField("REGISTRY").get(null);
            var mappedRegistry = Reflect.load("net.minecraft.core.MappedRegistry", loader);
            if (!mappedRegistry.isInstance(root)) {
                return;
            }
            var isFrozen = findMethod(mappedRegistry, "isFrozen");
            var unfreeze = findMethod(mappedRegistry, "unfreeze", boolean.class);
            if (isFrozen == null || unfreeze == null) {
                return;
            }
            var frozen = Boolean.TRUE.equals(isFrozen.invoke(root));
            LOGGER.debug("[NeoFobric] Root registry frozen before the Fabric entrypoints: {}", frozen);
            if (!frozen) {
                return;
            }
            unfreeze.invoke(root, true);
            LOGGER.warn("[NeoFobric] The root registry was frozen in front of the Fabric entrypoints;"
                    + " reopened it so Fabric mods can create their registries");
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not reopen the root registry before the Fabric entrypoints", t);
        }
    }

    static void runFabricEntrypoints() {
        if (!FabricBridgeHooks.bridgeActive()) {
            return;
        }

        FabricBridge.bootIfNeeded();
        reopenRootRegistryForEntrypoints();
        net.neoforged.fabricbridge.transform.FabricBootstrapProcessor.prepareBeforeEntrypoints();
        FabricBridge.invokeEntrypoints();
        // Name-specific compat links live in the compbridlnk package (see its package docs): handing a Fabric
        // mod's Sodium settings page to the NeoForge build of Sodium is the first of them, and each link is a
        // no-op whenever the mod it links to is absent.
        net.neoforged.fabricbridge.compbridlnk.SodiumConfigApiLink.linkSodiumConfigEntryPoints();
        net.neoforged.fabricbridge.compbridlnk.ModMenuConfigLink.linkModMenuConfigScreens();
        // Fabric API's resource-conditions module registers its built-in condition types from its own
        // `main` entrypoint (`fabric:all_mods_loaded` and friends). When that registration has not
        // happened by now, every conditioned data file fails to parse later ("Unknown resource
        // condition key: fabric:all_mods_loaded") and is skipped - a set that way lost 227 recipes, 35
        // worldgen modifiers and the overworld dimension override. Running the initializer here makes
        // the types exist regardless of how the entrypoint was dispatched.
        ensureBuiltInResourceConditionTypes();
        // The same check for Fabric's custom ingredient serializers: `fabric:any`/`fabric:components`
        // are registered by the recipe API's main entrypoint, and when that registration is missing
        // every Fabric-shaped recipe fails to parse and the world refuses to open ("current data packs
        // contain errors").
        ensureFabricCustomIngredientSerializersEarly();
        // Fabric API's biome API registers `fabric:biome_modifier` as a synced dynamic registry from
        // its own main entrypoint. Without it the integrated server dies while finalising worldgen:
        // "Missing registry: minecraft:root / fabric:biome_modifier" - the world never starts.
        ensureFabricBiomeModifierRegistry();
        // Fabric's own channel-registration payload (`minecraft:fabric_register`) is registered by the
        // networking module's main entrypoint. Without that registration the server encodes it with the
        // platform's fallback "unknown channel" codec and the join dies with
        // "RegistrationPayload cannot be cast to DiscardedPayload" while the client is kicked in the
        // configuration phase.
        FabricChannelHooks.ensureFabricNetworkingPayloads();
        runHooksTheGameReachesTooEarly();
        FabricBridgeHooks.traceFabricPaths();
    }

    /**
     * Registers Fabric's {@code fabric:biome_modifier} datapack registry when its entrypoint did not.
     *
     * <p>Checks the platform's synced-registry list first: registering twice throws.
     */
    static void ensureFabricBiomeModifierRegistry() {
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                    .getTargetClassLoader();
            var loaderClass = Reflect.load("net.minecraft.resources.RegistryDataLoader", gameLoader);
            var synced = (java.util.List<?>) loaderClass.getField("SYNCHRONIZED_REGISTRIES").get(null);
            for (var data : synced) {
                if (data != null && data.toString().contains("fabric:biome_modifier")) {
                    return;
                }
            }
            var impl = Reflect.loadInitialized("net.fabricmc.fabric.impl.biome.modification.data.BiomeModifiersImpl", gameLoader);
            impl.getMethod("onInitialize").invoke(impl.getConstructor().newInstance());
            LOGGER.info("[NeoFobric] fabric:biome_modifier was not registered; ran the biome API's initializer");
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not ensure the fabric:biome_modifier registry", t);
        }
    }

    /**
     * Registers Fabric's built-in custom-ingredient serializers when their entrypoint did not.
     *
     * <p>Checks a known built-in id first: registering twice throws.
     */
    static void ensureFabricCustomIngredientSerializersEarly() {
        try {
            var classes = FabricIngredientHooks.fabricIngredientClasses();
            if (classes == null) {
                return;
            }
            var any = classes.identifierParse().invoke(null, "fabric:any");
            if (classes.getSerializer().invoke(null, any) != null) {
                return;
            }
            runCustomIngredientInitializer();
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not check the custom ingredient serializers", t);
        }
    }

    static void runCustomIngredientInitializer() {
        synchronized (FabricBridgeHooks.class) {
            if (fabricCustomIngredientInitRan) {
                return;
            }
            fabricCustomIngredientInitRan = true;
            try {
                var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                        .getTargetClassLoader();
                var init = Reflect.loadInitialized("net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientInit", gameLoader);
                init.getMethod("onInitialize").invoke(init.getConstructor().newInstance());
                LOGGER.info("[NeoFobric] The custom ingredient serializers had not been registered; ran the "
                        + "recipe API's initializer so Fabric-shaped ingredients parse");
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Could not run the custom ingredient initializer", t);
            }
        }
    }

    /**
     * Registers Fabric API's built-in resource condition types when the module's own entrypoint did not.
     *
     * <p>Registration throws on a duplicate, so this only runs when a known built-in id does not resolve.
     */
    static void ensureBuiltInResourceConditionTypes() {
        try {
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher()
                    .getTargetClassLoader();
            var identifier = Reflect.load("net.minecraft.resources.Identifier", gameLoader);
            var conditions = Reflect.load("net.fabricmc.fabric.api.resource.conditions.v1.ResourceConditions", gameLoader);
            var probe = identifier.getMethod("parse", String.class).invoke(null, "fabric:all_mods_loaded");
            if (conditions.getMethod("getConditionType", identifier).invoke(null, probe) != null) {
                return;
            }
            var impl = Reflect.loadInitialized("net.fabricmc.fabric.impl.resource.conditions.ResourceConditionsImpl", gameLoader);
            impl.getMethod("onInitialize").invoke(impl.getConstructor().newInstance());
            LOGGER.info("[NeoFobric] The resource-conditions module had not registered its built-in condition "
                    + "types; ran its initializer so conditioned data files parse");
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not ensure the built-in resource condition types", t);
        }
    }

    /**
     * Re-runs the Fabric API hooks the game reaches before the Fabric entrypoints have registered their
     * listeners.
     *
     * <p>Fabric API hangs some of its bulk registration work off moments FML gets to while it is still loading
     * mods. fabric-object-builder-api-v1 emits its {@code ModifyDefaultAttribute} event from the head of
     * {@code BuiltInRegistries.freeze()}, and the vanilla bootstrap - which FML runs before the mod
     * initialisers - reaches that freeze long before these entrypoints, so the listener list is still empty at
     * that moment and every modification a Fabric mod registers is skipped ("Pig does not have test
     * attribute"). Replaying the hook now that the listeners exist applies them.
     *
     * <p>Must run after the entrypoints and before NeoForge's attribute pass
     * ({@code CommonHooks.modifyAttributes}), which copies the vanilla map - the one Fabric writes into - over.
     * Repeating it is harmless: the event rebuilds a supplier from the one already registered.
     */
    static void runHooksTheGameReachesTooEarly() {
        try {
            var modsLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var registry = Reflect.load("net.fabricmc.fabric.impl.object.builder.FabricDefaultAttributeRegistryImpl", modsLoader);
            registry.getMethod("invokeModify").invoke(null);
        } catch (ClassNotFoundException e) {
            // fabric-object-builder-api-v1 is not in this mod set
        } catch (ReflectiveOperationException e) {
            LOGGER.warn("[NeoFobric] Could not replay Fabric API's default-attribute modification", e);
        }
    }

    /**
     * Takes the Fabric window over for a client run: the entrypoints, the attribute pass that belongs
     * directly behind them and the registry freeze they need kept back.
     *
     * <p>Fabric mods register content from both entrypoint sets (particle types are the classic case
     * for the client ones), but NeoForge closes the registries while the game is still loading, long
     * before any entrypoints that may use the client can run. Fabric's own registry sync arrives at
     * the same place from the other side: it moves the registry freeze to after the mod initialisers.
     * The bridge therefore takes the window here, has both entrypoint sets run from
     * {@link #attachGameInstance(Object)} ({@link #runFabricEntrypoints()} first, matching Fabric's
     * main-then-client order), and closes it once they are through.
     *
     * <p>The actions are NeoForge's own {@code GameData.freezeData} and
     * {@code CommonHooks.rebaseAttributesAfterFabricEntrypoints}, passed as callbacks to keep this
     * module free of compile-time neoforge dependencies; being lambdas of NeoForge's class loader,
     * they also act on the registries the game actually uses, whatever class loader the bridge
     * itself was defined in.
     *
     * @param freezeAction what NeoForge would have run at the end of its registry window
     * @param rebaseAttributesAction the attribute pass NeoForge runs directly behind the Fabric
     *        entrypoints, so the fabric-written vanilla attribute map is copied over
     * @return whether the window was taken over; {@code false} means the caller keeps it and runs
     *         everything as it always did
     */
    static boolean deferFabricWindow(Runnable freezeAction, Runnable rebaseAttributesAction) {
        if (!FabricBridgeHooks.bridgeActive() || BridgeOptions.system().enabled(BridgeOptions.Option.NO_CLIENT_ENTRYPOINTS)) {
            return false;
        }

        deferredFabricWindow = new DeferredFabricWindow(rebaseAttributesAction, freezeAction);
        LOGGER.info("[NeoFobric] The Fabric entrypoints and the registries move to the client window");
        return true;
    }

    /**
     * Drops the intrusive holders a Fabric mod built but never registered, before the registry window
     * closes, then runs the freeze the window held back.
     *
     * <p>Minecraft's registries with intrusive-holder support ({@code BuiltInRegistries.BLOCK},
     * {@code ITEM}, {@code BLOCK_ENTITY_TYPE}, {@code ENTITY_TYPE}, {@code FLUID}) remember every value
     * whose constructor asked for a built-in holder, and {@code MappedRegistry#freeze} refuses to close
     * a registry that still has one - the safety net for a NeoForge mod that forgot to register a value.
     *
     * <p>A Fabric entrypoint that fails halfway (the bridge isolates such failures on purpose, see
     * {@code FabricBridge.invokeEntrypoints}) can leave holders behind exactly like that, and then the
     * safety net turns an already-reported entrypoint error into a fatal crash for the whole game.
     * Twilight Forest does it: its client entrypoint dies on a payload it cannot register yet, and the
     * block entity types built before that never reach the registry. Dropping the leftovers keeps the
     * consequence where the bridge already put it - one skipped entrypoint - instead of killing the
     * game at startup.
     */
    static void dropUnregisteredIntrusiveHolders() {
        try {
            // Minecraft lives in the game layer, not in this class's own loader.
            var gameLoader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var registries = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", gameLoader)
                    .getField("REGISTRY")
                    .get(null);
            var registryClass = Reflect.load("net.minecraft.core.Registry", gameLoader);
            var dropped = new java.util.ArrayList<String>();
            for (var registry : (Iterable<?>) (registries instanceof Iterable<?> iterable ? iterable : java.util.List.of())) {
                if (!registryClass.isInstance(registry)) {
                    continue;
                }
                var field = findField(registry.getClass(), "unregisteredIntrusiveHolders");
                if (field == null) {
                    continue;
                }
                field.setAccessible(true);
                if (!(field.get(registry) instanceof java.util.Map<?, ?> holders) || holders.isEmpty()) {
                    continue;
                }
                // Only the values are needed for the report; the keys are the holders themselves.
                for (var value : holders.values()) {
                    dropped.add(String.valueOf(value));
                }
                ((java.util.Map<?, ?>) holders).clear();
            }
            if (!dropped.isEmpty()) {
                LOGGER.warn("[NeoFobric] Dropped {} unregistered intrusive holder(s) left behind by a Fabric"
                        + " entrypoint - those values are not in their registry: {}", dropped.size(), dropped);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not check the intrusive holders before freezing", t);
        }
    }

    /**
     * Hands the constructed game instance to the fabric-loader runtime and, on the client, runs the
     * Fabric window NeoForge handed over: the main entrypoints, the attribute pass behind them and
     * the client entrypoints, then closes the registries.
     *
     * <p>Both entrypoint sets have to run here rather than in {@link #runFabricEntrypoints()}: the
     * main ones may legitimately use the client (a Fabric mod reads {@code Minecraft.getInstance()}
     * in its class initialiser, Sodium's config builder reads {@code Minecraft.getInstance().getWindow()}),
     * and that point has no game instance yet. They equally cannot wait until after the constructor,
     * because Sodium's {@code Minecraft#setFullscreen} mixin reads the client config <em>during</em>
     * the same constructor - so the entrypoint that registers it must already have run. This
     * insertion point sits after the game instance is assigned and before the window is created,
     * which satisfies all of it; it is also the point fabric-loader itself uses, and it runs the
     * main set first, matching Fabric's order.
     *
     * <p>Because NeoForge's registries stay open until exactly this point on a client run
     * ({@link #deferFabricWindow}), the attribute rebase and the freeze run here too, directly
     * behind the entrypoints.
     */
    static void attachGameInstance(Object gameInstance) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return;
        }

        if (!BridgeOptions.system().enabled(BridgeOptions.Option.NO_PREPARE_MOD_INIT)) {
            try {
                FabricBridge.bootIfNeeded();
                FabricLoaderImpl.INSTANCE.prepareModInit(net.neoforged.fml.loading.FMLPaths.GAMEDIR.get(), gameInstance);
            } catch (Throwable t) {
                LOGGER.error("[NeoFobric] Failed to attach the game instance to Fabric Loader", t);
            }
        }

        var fabricWindow = deferredFabricWindow;
        if (fabricWindow != null) {
            deferredFabricWindow = null;
            try {
                runFabricEntrypoints();
            } catch (Throwable t) {
                LOGGER.error("[NeoFobric] Failed to run the Fabric entrypoints", t);
            }
            try {
                fabricWindow.rebaseAttributes().run();
            } catch (Throwable t) {
                LOGGER.error("[NeoFobric] Failed to rebase the default attributes behind the Fabric entrypoints", t);
            }
        }

        if (!BridgeOptions.system().enabled(BridgeOptions.Option.NO_CLIENT_ENTRYPOINTS)) {
            // Sodium 0.9.3's config API resolves the registering mod through FML's ModList; a Fabric
            // mod (iris) registering its own options would NPE there. The lookup is wrapped before the
            // first Fabric mod can reach the builder - see SodiumConfigCompat.
            try {
                net.neoforged.fabricbridge.compbridlnk.SodiumConfigCompat.wrapConfigModInfoFunction();
            } catch (Throwable t) {
                LOGGER.debug("[NeoFobric] Could not wrap Sodium's config mod-info lookup", t);
            }
            try {
                FabricBridge.invokeClientEntrypoints();
            } catch (Throwable t) {
                LOGGER.error("[NeoFobric] Failed to run the Fabric client entrypoints", t);
            }
        }

        // After the client mods have initialised: Mod Menu fills its mod registry in its own client
        // initialiser, so the update link has to wait for it (unlike the config link, which reads the
        // entrypoint declarations directly and runs with the main set).
        net.neoforged.fabricbridge.compbridlnk.ModMenuUpdateLink.linkModMenuUpdateChecks();

        // The client entrypoints are the last Fabric-side chance to register content *from an
        // entrypoint*, but not the last chance overall: Fabric API's registry sync re-runs
        // bootStrap() from its Minecraft-constructor mixin (in front of which this hand-off sits),
        // and mods hang their own late registrations inside that second bootstrap - ViaFabricPlus
        // registers a particle type from an injection behind bootStrap's createContents() call.
        // Freezing here would hand those mods "Registry is already frozen", so the freeze only gets
        // *armed*; BuiltInRegistries.bootStrap() runs it once its own work is through (see
        // freezeRegistriesAfterBootstrap, injected at the tail of that method).
        if (fabricWindow != null) {
            pendingFabricWindow = fabricWindow;
        }
    }

    /**
     * Closes the registry window once the second bootstrap is through. Injected at the tail of
     * {@code BuiltInRegistries.bootStrap()} (see the class tweaker), which Fabric API's registry sync
     * re-runs from its Minecraft-constructor mixin - the last registry-writing step of client startup.
     * Everything that registers inside that bootstrap (ViaFabricPlus's particle type and friends) has
     * registered by then, and the freeze the entrypoints left armed finally closes the window.
     *
     * <p>The window carries two held-back steps and both run here, in the order the old close point
     * used: first the shell-mod RegisterEvent pass (Architectury's listeners register their content on
     * NeoForge buses - that pass needs the registries open, so it must precede the freeze), then the
     * freeze itself. Runs at most once: bootStrap() can run more than once in principle, and only the
     * first arrival behind an armed window has anything to close. On the datagen and dedicated-server
     * paths the window was never taken over (deferFabricWindow returned false and NeoForge ran both
     * steps inline), so there is nothing pending and this is a no-op.
     */
    /**
     * {@return whether a Fabric client window is going to close the built-in registries later}
     *
     * <p>Consulted by the guard injected in front of {@code BuiltInRegistries.bootStrap}'s own freeze.
     */
    static boolean shouldDeferBuiltInRegistriesFreeze() {
        if (!net.neoforged.fabricbridge.FabricBridge.hasFabricMods()) {
            return false;
        }
        // The vanilla freeze runs before the platform's registration pass, and wover/BetterX's freeze-time
        // definition loaders build attribute suppliers there - against NeoForge holders that are still
        // unbound ("Trying to access unbound value: neoforge:swim_speed"). It also binds the bootstrapped
        // (empty) tags, which every later freeze requires; the tags are bound here so skipping the freeze
        // does not leave the registries with pending tags.
        bindBootstrappedTagsToEmpty();
        return true;
    }

    /**
     * Binds the empty bootstrapped tags of every built-in registry - the first step of the bootstrap's
     * own freeze, which is {@code BuiltinRegistryBuilder.freeze} since 26.4 and was
     * {@code BuiltInRegistries.freeze} before. The helper is resolved by name on either owner and, when
     * neither has it, replaced by the registry method both of them call.
     */
    static void bindBootstrappedTagsToEmpty() {
        try {
            var loader = Thread.currentThread().getContextClassLoader();
            var registries = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", loader);
            var rootRegistry = registries.getField("REGISTRY").get(null);
            if (!(rootRegistry instanceof Iterable<?> values)) {
                return;
            }
            java.lang.reflect.Method bind = null;
            for (var ownerName : BIND_BOOTSTRAPPED_TAGS_OWNERS) {
                Class<?> owner;
                try {
                    owner = Reflect.load(ownerName, loader);
                } catch (ClassNotFoundException notOnThisVersion) {
                    continue;
                }
                for (var method : owner.getDeclaredMethods()) {
                    if ("bindBootstrappedTagsToEmpty".equals(method.getName()) && method.getParameterCount() == 1
                            && java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                        bind = method;
                        break;
                    }
                }
                if (bind != null) {
                    break;
                }
            }
            if (bind != null) {
                bind.setAccessible(true);
                for (var registry : values) {
                    bind.invoke(null, registry);
                }
                return;
            }
            var mappedRegistry = Reflect.load("net.minecraft.core.MappedRegistry", loader);
            var bindAllTags = findMethod(mappedRegistry, "bindAllTagsToEmpty");
            if (bindAllTags == null) {
                return;
            }
            for (var registry : values) {
                if (mappedRegistry.isInstance(registry)) {
                    bindAllTags.invoke(registry);
                }
            }
        } catch (Throwable t) {
            LoggerFactory.getLogger("NeoFobric").debug("[NeoFobric] Could not bind the bootstrapped tags before deferring the freeze", t);
        }
    }

    static void freezeRegistriesAfterBootstrap() {
        // Before the window is dropped: the registry set is complete here, and Fabric's own checks read the
        // attribute when the server starts.
        markBuiltInRegistriesSynced();
        var fabricWindow = pendingFabricWindow;
        if (fabricWindow == null) {
            return;
        }
        // Keep the window until the freeze succeeded: clearing it first made a freeze failure permanent
        // (the tick safety net had nothing left to retry) and left the registries open.
        try {
            dropUnregisteredIntrusiveHolders();
            // NeoForge's attribute pass runs directly behind the Fabric entrypoints, before the registries
            // close: it copies the attribute map the entrypoints wrote into the vanilla holder set. BetterX's
            // freeze-time definition loaders build attribute suppliers (LivingEntity's default set includes
            // neoforge:swim_speed), and with the pass not yet run those holders are still unbound - every
            // such supplier then dies with "Trying to access unbound value" during the freeze. It is a plain
            // map copy and safe to run again.
            try {
                fabricWindow.rebaseAttributes().run();
            } catch (Throwable t) {
                LOGGER.error("[NeoFobric] Failed to rebase the attributes before the freeze", t);
            }
            fabricWindow.freeze().run();
            pendingFabricWindow = null;
            LOGGER.info("[NeoFobric] Registries frozen after the second bootstrap");
            markBuiltInRegistriesSynced();
        } catch (Throwable t) {
            LOGGER.error("[NeoFobric] Failed to freeze the registries after the second bootstrap", t);
        }
    }

    /**
     * NeoFobric: gives every built-in registry Fabric's {@code SYNCED} attribute.
     *
     * <p>Fabric's registry sync only remaps and ships registries carrying that attribute, and it applies it
     * to the registries created through its own builder. A registry NeoForge creates with its
     * {@code RegistryBuilder} - the codec-type registries such as {@code neoforge:fluid_ingredient_type} -
     * never gets it, so Fabric's consistency check (the one its registry-sync testmod runs when the server
     * starts) fails with "Registry ... is not marked as SYNCED", and a Fabric mod asking the sync layer about
     * such a registry is told it is not synced. Both loaders ship these registries to the client either way,
     * so the attribute states what is already true.
     */
    static void markBuiltInRegistriesSynced() {        try {
            var loader = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
            var registries = Reflect.load("net.minecraft.core.registries.BuiltInRegistries", loader)
                    .getField("REGISTRY")
                    .get(null);
            var registryClass = Reflect.load("net.minecraft.core.Registry", loader);
            var holder = Reflect.load("net.fabricmc.fabric.api.event.registry.RegistryAttributeHolder", loader);
            var attribute = Reflect.load("net.fabricmc.fabric.api.event.registry.RegistryAttribute", loader);
            var synced = attribute.getField("SYNCED").get(null);
            var getHolder = holder.getMethod("get", registryClass);
            var hasAttribute = holder.getMethod("hasAttribute", attribute);
            var addAttribute = holder.getMethod("addAttribute", attribute);
            var marked = 0;
            for (var registry : (Iterable<?>) registries) {
                if (!registryClass.isInstance(registry)) {
                    continue;
                }
                var attributes = getHolder.invoke(null, registry);
                if (!(Boolean) hasAttribute.invoke(attributes, synced)) {
                    addAttribute.invoke(attributes, synced);
                    marked++;
                }
            }
            if (marked > 0) {
                LOGGER.info("[NeoFobric] Marked {} built-in registr{} as synced for Fabric's registry sync",
                        marked, marked == 1 ? "y" : "ies");
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not mark the built-in registries as synced", t);
        }
    }

    /**
     * Hands the dedicated server instance to the fabric-loader runtime. Injected into the server
     * main class where the server object is constructed.
     */
    static void setServerGameInstance(Object gameInstance) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return;
        }

        try {
            FabricLoaderImpl.INSTANCE.setGameInstance(gameInstance);
        } catch (IllegalStateException | UnsupportedOperationException e) {
            // Already set (fabric-loader throws UnsupportedOperationException for that case); harmless.
            LOGGER.debug("[NeoFobric] Game instance was already set", e);
        } catch (Throwable t) {
            LOGGER.error("[NeoFobric] Failed to set the server game instance on Fabric Loader", t);
        }
    }

    /**
     * Appends {@code fabric} to the game's brand. Injected into
     * {@code MinecraftServer#getServerModName} and {@code ClientBrandRetriever#getClientModName},
     * mirroring fabric-loader's {@code BrandingPatch}.
     */
    static String insertBranding(String brand) {
        if (!FabricBridgeHooks.bridgeActive()) {
            return brand;
        }
        return Hooks.insertBranding(brand);
    }

    /**
     * The callbacks of a Fabric window handed over by NeoForge: the attribute pass that runs directly
     * behind the Fabric entrypoints, and the registry freeze the entrypoints need kept back.
     */
    static record DeferredFabricWindow(Runnable rebaseAttributes, Runnable freeze) {}

    static record FabricRegistryAttributes(java.lang.reflect.Method getHolder,
            java.lang.reflect.Method hasAttribute, Object synced) {}

    static volatile DeferredFabricWindow deferredFabricWindow;

    static volatile FabricRegistryAttributes fabricRegistryAttributes;

    static volatile boolean fabricRegistryAttributesResolved;

    static volatile DeferredFabricWindow pendingFabricWindow;

    static volatile boolean fabricCustomIngredientInitRan;

    static final String[] BIND_BOOTSTRAPPED_TAGS_OWNERS = {
        "net.minecraft.core.registries.BuiltinRegistryBuilder",
        "net.minecraft.core.registries.BuiltInRegistries"
    };

}