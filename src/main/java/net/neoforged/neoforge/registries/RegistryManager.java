/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.registries;

import com.google.common.collect.Table;
import com.mojang.logging.LogUtils;
import io.netty.handler.codec.CodecException;
import io.netty.util.AttributeKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedSet;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMapper;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.WritableRegistry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRuleCategory;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.loading.progress.StartupNotificationManager;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.CreativeModeTabRegistry;
import net.neoforged.neoforge.common.crafting.RecipePropertySetManager;
import net.neoforged.neoforge.common.tooltip.ItemTooltipHandler;
import net.neoforged.neoforge.event.BlockEntityTypeAddBlocksEvent;
import net.neoforged.neoforge.network.configuration.RegistryDataMapNegotiation;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.payload.FrozenRegistryPayload;
import net.neoforged.neoforge.network.payload.KnownRegistryDataMapsReplyPayload;
import net.neoforged.neoforge.registries.datamaps.DataMapType;
import net.neoforged.neoforge.registries.datamaps.RegisterDataMapTypesEvent;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;

@ApiStatus.Internal
public class RegistryManager {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Marker REGISTRIES = MarkerFactory.getMarker("REGISTRIES");
    public static final RegistryManager INSTANCE = new RegistryManager();
    @Nullable
    private static Set<Identifier> pendingModdedRegistries = new HashSet<>();
    private static Set<Identifier> vanillaRegistryKeys = Set.of();
    private static Map<Identifier, RegistrySnapshot> vanillaSnapshot = null;
    private static Map<Identifier, RegistrySnapshot> frozenSnapshot = null;
    private static Map<ResourceKey<Registry<?>>, Map<Identifier, DataMapType<?, ?>>> dataMaps = Map.of();

    protected RegistryManager() {}

    public static Map<Block, Item> getBlockItemMap() {
        return NeoForgeRegistryCallbacks.ItemCallbacks.BLOCK_TO_ITEM_MAP;
    }

    public static IdMapper<BlockState> getBlockStateIDMap() {
        return NeoForgeRegistryCallbacks.BlockCallbacks.BLOCKSTATE_TO_ID_MAP;
    }

    public static Map<BlockState, Holder<PoiType>> getBlockStatePointOfInterestTypeMap() {
        return NeoForgeRegistryCallbacks.PoiTypeCallbacks.BLOCKSTATE_TO_POI_TYPE_MAP;
    }

    public static Table<Block, Block, Block> getFlowerPotBlockTable() {
        return NeoForgeRegistryCallbacks.BlockCallbacks.EMPTY_POT_AND_FLOWER_TO_FULL_POT_TABLE;
    }

    public static IdMapper<FluidState> getFluidStateIdMap() {
        return NeoForgeRegistryCallbacks.FluidCallbacks.FLUIDSTATE_TO_ID_MAP;
    }

    /**
     * Called by {@link RegistryBuilder} to make sure that modders don't forget to register their registries.
     */
    static synchronized void trackModdedRegistry(Identifier registry) {
        Objects.requireNonNull(registry);

        if (pendingModdedRegistries == null) {
            // NeoFobric: Fabric-style mods are allowed to create their custom registries lazily at
            // first use - legal on Fabric, but by the time their code first runs here the
            // NewRegistryEvent window is long past. Refusing turned that first use into a hard
            // client crash (a lazily created synced registry hit this from an inventory click).
            // Let the creation through with a loud warning; the registry then works locally but
            // stays outside the sync snapshots, so its numerical ids are not synced to clients.
            LOGGER.warn(
                    REGISTRIES,
                    "Registry with name {} was instantiated after NewRegistryEvent was fired; it will work locally but is not part of registry sync. This usually comes from a Fabric-style lazily created registry.",
                    registry);
            return;
        }

        if (!pendingModdedRegistries.add(registry)) {
            throw new IllegalStateException("Registry with name " + registry + " was already instantiated once, cannot instantiate it again!");
        }
    }

    protected static void registerRegistries(Registry<? extends Registry<?>> rootRegistry, List<Registry<?>> registries) {
        ((BaseMappedRegistry<?>) rootRegistry).unfreeze(true);
        for (Registry<?> registry : registries) {
            registerToRootRegistry(rootRegistry, registry);
        }
        // Neo: the root registry stays open. Closing it again here only enforces "no new registries once
        // this event is over", and that discipline is what blocks the other loader: Fabric mods create
        // their registries on first use, from their entrypoints, which run after this event - Create
        // registers a whole set of datapack registries that way. The contained registries are still closed
        // by freezeRegistries, so built-in content cannot be added either way.
        // ((WritableRegistry<?>) rootRegistry).freeze();
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static void registerToRootRegistry(Registry<? extends Registry<?>> rootRegistry, Registry<?> registry) {
        Identifier registryName = registry.key().identifier();
        if (rootRegistry.containsKey(registryName)) {
            throw new IllegalStateException("Attempted duplicate registration of registry " + registryName);
        }

        ((WritableRegistry) rootRegistry).register(registry.key(), registry, RegistrationInfo.BUILT_IN);
    }

    protected static void unfreezeRegistries(Registry<? extends Registry<?>> rootRegistry) {
        rootRegistry.stream().filter(r -> r instanceof BaseMappedRegistry).forEach(r -> ((BaseMappedRegistry<?>) r).unfreeze(true));
    }

    protected static void freezeRegistries(Registry<? extends Registry<?>> rootRegistry) {
        freezeRegistries(rootRegistry, java.util.Set.of());
    }

    /**
     * NeoFobric: as {@link #freezeRegistries(Registry)}, but leaves the registries named in {@code skip}
     * open. A loader bridge runs Fabric mods, and Fabric's own registry API never freezes the registries
     * its mods write to - the client particle-provider registry is written while {@code ParticleResources}
     * builds its provider lookup inside the client constructor, after this platform's client registry
     * window has closed. Freezing it anyway turned that write into
     * "Registry is already frozen (trying to add key ...:particle_provider / ...)".
     */
    protected static void freezeRegistries(Registry<? extends Registry<?>> rootRegistry, java.util.Set<Identifier> skip) {
        rootRegistry.stream().filter(r -> r instanceof MappedRegistry).forEach(r -> {
            if (skip.contains(r.key().identifier())) {
                return;
            }
            // NeoFobric: this freeze can be reached more than once. The bridge holds a Fabric registry
            // window past NeoForge's own close point, and by the time that window closes the second
            // bootstrap's BuiltInRegistries freeze - or Fabric's registry sync - may already have closed
            // some registries. Re-binding their tags throws "Registry is already frozen" out of
            // validateWrite *before* the snapshot below, which left the client with no frozen snapshot at
            // all ("Cannot invoke Map.forEach(...) because snapshots is null" on the next disconnect).
            // A registry that is closed already has nothing left to do here.
            if (((MappedRegistry<?>) r).isFrozen()) {
                return;
            }

            // HolderSet.Named may be used for registry objects, vanilla binds these tags so freeze doesn't throw for unbound tags
            ((MappedRegistry<?>) r).bindAllTagsToEmpty();
            ((MappedRegistry<?>) r).freeze();
        });
    }

    protected static void postRegisterEvent(Registry<? extends Registry<?>> rootRegistry, Identifier registryName) {
        Registry<?> registry = Objects.requireNonNull(rootRegistry.getValue(registryName));
        RegisterEvent registerEvent = new RegisterEvent(registry);
        StartupNotificationManager.modLoaderMessage("REGISTERING " + registryName);
        ModLoader.postEventWrapContainerInModOrder(registerEvent);
    }

    @Nullable
    public static <R> DataMapType<R, ?> getDataMap(ResourceKey<? extends Registry<R>> registry, Identifier key) {
        final var map = dataMaps.get(registry);
        return map == null ? null : (DataMapType<R, ?>) map.get(key);
    }

    /**
     * {@return a view of all registered data maps}
     */
    public static Map<ResourceKey<Registry<?>>, Map<Identifier, DataMapType<?, ?>>> getDataMaps() {
        return dataMaps;
    }

    public void postNewRegistryEvent() {
        // NeoFobric: open the built-in registries before the NewRegistry events fire. A Fabric mod's
        // mixin can reach them from inside those events, and Fabric never freezes them, so meeting a
        // closed registry there is a hard crash ("Registry is already frozen (trying to add key ...)").
        unfreezeRegistries(BuiltInRegistries.REGISTRY);
        vanillaRegistryKeys = Set.copyOf(BuiltInRegistries.REGISTRY.keySet());

        NewRegistryEvent staticEvent = new NewRegistryEvent();
        ModLoader.postEventWrapContainerInModOrder(staticEvent);
        registerRegistries(BuiltInRegistries.REGISTRY, staticEvent.registries);

        NewDatapackRegistryEvent datapackEvent = new NewDatapackRegistryEvent();
        ModLoader.postEventWrapContainerInModOrder(datapackEvent);
        datapackEvent.process();

        ModLoader.postEvent(new ModifyRegistriesEvent());
    }

    public final void validateRegistries() {
        assert pendingModdedRegistries != null;

        pendingModdedRegistries.removeIf(this::isKnownRegistry);
        if (!pendingModdedRegistries.isEmpty()) {
            throw new IllegalStateException("The following registries were created but not registered to " + getNewRegistryEventNames() + ":"
                    + pendingModdedRegistries.stream().map(Identifier::toString).collect(Collectors.joining("\n\t - ", "\n\t - ", "")));
        }
        pendingModdedRegistries = null;
    }

    protected boolean isKnownRegistry(Identifier registry) {
        return BuiltInRegistries.REGISTRY.containsKey(registry);
    }

    protected String getNewRegistryEventNames() {
        return "NewRegistryEvent";
    }

    public void postRegisterEvents() {
        postRegisterEvents(true);
    }

    /**
     * NeoFobric: {@code freeze} false runs the register pass and leaves the registries open, for the
     * loader sequence that runs the Fabric entrypoints inside the open window - see
     * {@link net.neoforged.neoforge.internal.CommonModLoader#begin}. The freeze then comes from
     * {@link #freezeRegistriesAndSnapshot()}.
     */
    public void postRegisterEvents(boolean freeze) {
        unfreezeRegistries(BuiltInRegistries.REGISTRY);
        for (Identifier registryName : getRegistrationOrder()) {
            try {
                postRegisterEvent(BuiltInRegistries.REGISTRY, registryName);
            } catch (Throwable t) {
                LOGGER.error("Failed to register some entries to {}, rolling back to VANILLA state", registryName, t);
                revertToVanilla();
                throw t;
            }
        }
        CommonHooks.modifyAttributes();
        if (freeze) {
            freezeRegistriesAndSnapshot();
        }
    }

    /**
     * NeoFobric: closes the registries a {@link #postRegisterEvents(boolean)} pass left open and takes
     * the frozen snapshot - the tail of the plain {@link #postRegisterEvents()}.
     */
    public void freezeRegistriesAndSnapshot() {
        freezeRegistries(BuiltInRegistries.REGISTRY);
        takeFrozenSnapshot();
    }

    /**
     * NeoFobric: a second register pass for the shell FML mods the bridge creates for bridged Fabric mods
     * ({@code neofobric.shellMods}). A Fabric mod's registrations arrive late - the Fabric entrypoints run
     * inside the open registry window, after {@link #postRegisterEvents()} already posted the
     * {@code RegisterEvent} on every mod's bus - and Architectury queues its {@code DeferredRegister}
     * entries for exactly that event, so without this pass they are never registered at all (the entry
     * stays quiet and, say, an enchantment effect type the world's data packs reference simply does not
     * exist). Only the shell buses are posted to, and nothing but the bridge's listeners sits on those.
     */
    public static void postRegisterEventsForShellMods() {
        String shells = System.getProperty("neofobric.shellMods");
        if (shells == null || shells.isBlank()) {
            BridgeLateRegistration.closeWindow();
            return;
        }

        RuntimeException aggregate = new RuntimeException();
        for (String modId : shells.split(",")) {
            try {
                // BridgeLateRegistration unfreezes each registry for the call: by the time this pass
                // runs, the client has already frozen the registry state once, and a plain post dies
                // with "Registry is already frozen" for every entry (an attachment type, say) that is
                // not in a datapack registry.
                ModList.get().getModContainerById(modId).map(ModContainer::getEventBus)
                        .ifPresent(BridgeLateRegistration::postForBus);
            } catch (Throwable t) {
                aggregate.addSuppressed(t);
            }
        }
        if (aggregate.getSuppressed().length > 0) {
            LOGGER.error("Failed to register some bridged Fabric entries, see suppressed exceptions for details",
                    aggregate);
        } else {
            LOGGER.info("[NeoFobric] Register events re-posted for the bridged mods: {}", shells);
        }
        // Listeners that arrive later - a bridged mod reaching a platform library's registry manager
        // from gameplay - are replayed by BridgeLateRegistration, see the bus the bridge gives shells.
        BridgeLateRegistration.closeWindow();
    }

    public static void runPostRegistrationTasks() {
        SpawnPlacements.fireSpawnPlacementEvent();
        ModLoader.postEvent(new BlockEntityTypeAddBlocksEvent());
        CreativeModeTabRegistry.sortTabs();
        GameRuleCategory.registerModdedCategories();
        ItemTooltipHandler.init();
        RecipePropertySetManager.init();
    }

    public static void initDataMaps() {
        final Map<ResourceKey<Registry<?>>, Map<Identifier, DataMapType<?, ?>>> dataMapTypes = new HashMap<>();
        ModLoader.postEvent(new RegisterDataMapTypesEvent(dataMapTypes));
        dataMaps = new IdentityHashMap<>();
        dataMapTypes.forEach((key, values) -> dataMaps.put(key, Collections.unmodifiableMap(values)));
        dataMaps = Collections.unmodifiableMap(dataMapTypes);
    }

    public static void takeVanillaSnapshot() {
        vanillaSnapshot = takeSnapshot(SnapshotType.FULL);
    }

    private static void takeFrozenSnapshot() {
        frozenSnapshot = takeSnapshot(SnapshotType.SYNC_TO_CLIENT);
    }

    private static void revertToVanilla() {
        applySnapshot(vanillaSnapshot, true);
    }

    public static void revertToFrozen() {
        applySnapshot(frozenSnapshot, true);
    }

    /**
     * Applies the snapshot to the current state of the {@link BuiltInRegistries}.
     *
     * @param snapshots    the map of registry name to snapshot
     * @param isLocalWorld changes the logging depending on if the snapshot is coming from a local save or a remote connection
     * @return the set of unhandled missing registry entries after firing remapping events for mods
     */
    public static Set<ResourceKey<?>> applySnapshot(Map<Identifier, RegistrySnapshot> snapshots, boolean isLocalWorld) {
        Set<ResourceKey<?>> missingEntries = new HashSet<>();

        snapshots.forEach((registryName, snapshot) -> {
            if (!BuiltInRegistries.REGISTRY.containsKey(registryName)) {
                if (snapshot.getIds().isEmpty()) {
                    // Ignore registries that the client is not aware of as long as they are empty.
                    return;
                } else {
                    throw new IllegalStateException("Tried to applied snapshot with registry name " + registryName + " but was not found");
                }
            }

            MappedRegistry<?> registry = (MappedRegistry<?>) BuiltInRegistries.REGISTRY.getValue(registryName);
            applySnapshot(registry, snapshot, missingEntries);
        });

        if (missingEntries.isEmpty()) {
            return Set.of();
        }

        LOGGER.debug(REGISTRIES, "There are {} mappings missing", missingEntries.size());// Only log if the world save is something we control
        if (isLocalWorld && LOGGER.isWarnEnabled(REGISTRIES)) {
            StringBuilder builder = new StringBuilder("NeoForge detected missing registry entries.\n\n")
                    .append("There are ").append(missingEntries.size()).append(" missing entries in this save.\n")
                    .append("These missing entries will be deleted from the save file on next save.");

            missingEntries.forEach(key -> builder.append("Missing ").append(key).append('\n'));

            LOGGER.warn(REGISTRIES, builder.toString());
        }

        return Set.copyOf(missingEntries);
    }

    private static <T> void applySnapshot(MappedRegistry<T> registry, RegistrySnapshot snapshot, Set<ResourceKey<?>> missing) {
        // Needed for package-private operations
        // noinspection UnnecessaryLocalVariable
        BaseMappedRegistry<T> forgeRegistry = registry;
        ResourceKey<? extends Registry<T>> registryKey = registry.key();
        Registry<T> backup = snapshot.getFullBackup();

        forgeRegistry.unfreeze(false);

        if (backup == null) {
            forgeRegistry.clear(false);
            boolean foundMissing = false;
            for (var entry : snapshot.getIds().int2ObjectEntrySet()) {
                ResourceKey<T> key = ResourceKey.create(registryKey, entry.getValue());
                if (!registry.containsKey(key)) {
                    missing.add(key);
                    foundMissing = true;
                } else if (!foundMissing) {
                    // ID mappings must only be added if this registry didn't encounter missing entries before, otherwise certain operations such
                    // as iterating the registry will crash due to the ID->value list being filled up with nulls to add the next known entry.
                    // Encountering entries unknown to the client in the snapshot sent by the server guarantees that the player will be disconnected
                    // and the registry reverted to the frozen state, so the incomplete ID mapping registration cannot cause issues later.
                    forgeRegistry.registerIdMapping(key, entry.getIntKey());
                }
            }
        } else {
            forgeRegistry.clear(true);
            for (var entry : backup.entrySet()) {
                ResourceKey<T> key = entry.getKey();
                T value = entry.getValue();
                registry.register(backup.getId(key), key, value, backup.registrationInfo(key).orElse(RegistrationInfo.BUILT_IN));
            }
        }

        snapshot.getAliases().forEach(registry::addAlias);

        forgeRegistry.freeze();
    }

    /**
     * Takes a snapshot of the current registries registered to {@link BuiltInRegistries#REGISTRY}.
     *
     * @param snapshotType If {@link SnapshotType#SYNC_TO_CLIENT}, only takes a snapshot of registries set to {@linkplain IRegistryExtension#doesSync() sync to the client}.
     *                     If {@link SnapshotType#FULL}, takes a snapshot of all registries including entries.
     * @return the snapshot map of registry name to snapshot data
     */
    public static Map<Identifier, RegistrySnapshot> takeSnapshot(SnapshotType snapshotType) {
        Map<Identifier, RegistrySnapshot> map = new HashMap<>();
        boolean full = snapshotType == SnapshotType.FULL;

        for (Registry<?> registry : BuiltInRegistries.REGISTRY) {
            if (snapshotType == SnapshotType.SYNC_TO_CLIENT) {
                if (!registry.doesSync())
                    continue;
            }
            map.put(registry.key().identifier(), new RegistrySnapshot(registry, full));
        }

        return map;
    }

    public static List<FrozenRegistryPayload> generateRegistryPackets(boolean isLocal) {
        if (isLocal)
            return List.of();

        return takeSnapshot(SnapshotType.SYNC_TO_CLIENT).entrySet().stream()
                .map(e -> new FrozenRegistryPayload(e.getKey(), e.getValue()))
                .toList();
    }

    public static List<Identifier> getRegistryNamesForSyncToClient() {
        List<Identifier> list = new ArrayList<>();

        BuiltInRegistries.REGISTRY.entrySet().forEach(e -> {
            if (e.getValue().doesSync())
                list.add(e.getKey().identifier());
        });

        return list;
    }

    public static Set<Identifier> getVanillaRegistryKeys() {
        return vanillaRegistryKeys;
    }

    /// Creates a set containing the ordered list of registry names in the registration order.
    ///
    /// The order is as follows:
    /// - Attributes, Data Component Types, Particle Types
    /// - The remaining vanilla registries in vanilla order
    /// - Modded registries in alphabetical order
    ///
    /// Due to static init issues, this is not necessarily the order that vanilla objects are bootstrapped in.
    ///
    /// @return A set containing the registration order
    public static SequencedSet<Identifier> getRegistrationOrder() {
        SequencedSet<Identifier> ordered = new LinkedHashSet<>();
        ordered.add(Registries.ATTRIBUTE.identifier()); // Vanilla order is incorrect, both Item and MobEffect depend on Attribute at construction time.
        ordered.add(Registries.DATA_COMPONENT_TYPE.identifier()); // Vanilla order is incorrect, Item depends on data components at construction time.
        ordered.add(Registries.PARTICLE_TYPE.identifier()); // Vanilla order is incorrect, both Block and MobEffect depend on ParticleType at construction time.
        ordered.addAll(BuiltInRegistries.getVanillaRegistrationOrder());
        BuiltInRegistries.REGISTRY.keySet().stream().sorted(Identifier::compareNamespaced).forEach(ordered::add);
        return ordered;
    }

    public enum SnapshotType {
        /**
         * The snapshot can be synced to clients.
         */
        SYNC_TO_CLIENT,
        /**
         * A full snapshot is being taken of all registries including entries,
         * never sent to the client or saved to disk.
         */
        FULL
    }

    public static final AttributeKey<Map<ResourceKey<? extends Registry<?>>, Collection<Identifier>>> ATTRIBUTE_KNOWN_DATA_MAPS = AttributeKey.valueOf("neoforge:known_data_maps");

    @ApiStatus.Internal
    public static void handleKnownDataMapsReply(final KnownRegistryDataMapsReplyPayload payload, final IPayloadContext context) {
        context.channelHandlerContext().attr(ATTRIBUTE_KNOWN_DATA_MAPS).set(payload.dataMaps());
        context.finishCurrentTask(RegistryDataMapNegotiation.TYPE);
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static void assertIsSyncedBuiltInRegistry(ResourceKey<? extends Registry<?>> registryKey) {
        Registry<?> value = BuiltInRegistries.REGISTRY.getValue((ResourceKey) registryKey);
        // NeoFobric: a Fabric mod declares ID syncing through Fabric's RegistryAttribute.SYNCED, which
        // the platform never sees. Honour it here so Fabric's id-based payloads (attachment sync and
        // registry-entry codecs) stay encodable instead of failing with "Cannot use ID syncing for
        // non-synced built-in registry" and dropping the connection - both sides run the same Fabric
        // mods, so their ids match the way they do on Fabric.
        if (value != null && !value.doesSync() && !net.neoforged.fabricbridge.FabricBridgeHooks.isFabricRegistrySynced(value.key())) {
            throw new CodecException("Cannot use ID syncing for non-synced built-in registry: " + registryKey.identifier());
        }
    }
}
