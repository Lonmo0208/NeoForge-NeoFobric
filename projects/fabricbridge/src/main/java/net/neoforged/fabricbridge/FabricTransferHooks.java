package net.neoforged.fabricbridge;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the two transfer APIs see each other: Fabric's {@code net.fabricmc.fabric.api.transfer.v1}
 * storages/transactions and NeoForge's {@code net.neoforged.neoforge.transfer} handlers/transactions.
 *
 * <p>Both describe the same thing - a resource holder that can insert and extract inside a transaction - but
 * neither can see the other, so a Fabric mod that walks up to a NeoForge machine with an
 * {@code ItemStorage.SIDED} lookup finds nothing, while a NeoForge hopper finds nothing on a Fabric storage.
 * This class closes that gap:
 *
 * <ul>
 *   <li>Item and fluid lookups fall back to the NeoForge capability. That is the direction a Fabric
 *       transport needs (Create finds its neighbours through {@code ItemStorage.SIDED.find}), so a NeoForge
 *       machine - which only registers {@code Capabilities.Item.BLOCK} - becomes reachable as soon as the
 *       lookup has a fallback.</li>
 *   <li>Fabric storages are handed to NeoForge in the same shape, so a NeoForge machine or hopper can pull
 *       from a Fabric-only inventory.</li>
 * </ul>
 *
 * <p>Transactions are not translated, they are <em>shared</em>. {@code MixinJarPatcher} rewrites the four
 * static entry points of Fabric's {@code Transaction} (openOuter, openNested, getCurrentUnsafe,
 * getLifecycle) to call this class, and what those hand back are the very NeoForge transactions a NeoForge
 * machine would have opened. Bridging two stacks instead would be unsound: Fabric storages roll back through
 * {@code SnapshotParticipant} close callbacks while NeoForge handlers roll back through journals, so an
 * aborted transfer would apply on one side only - duplicating or destroying items. One shared stack means one
 * abort rolls back both halves.
 *
 * <p>The bridge compiles without either API on its classpath (see the module's build file), so everything
 * here goes through reflection and {@link Proxy}: Fabric types are implemented as proxies so Fabric mods
 * still see their own interfaces, and the NeoForge side is called through its public API.
 */
public final class FabricTransferHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoFobric/transfer");

    static ClassLoader gameLoader() {
        return net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getTargetClassLoader();
    }

    static Class<?> load(String name) throws ClassNotFoundException {
        return net.neoforged.fabricbridge.reflect.Reflect.load(name, gameLoader());
    }

    // ------------------------------------------------------------------ Fabric transaction transplant

    // ------------------------------------------------------------------ the two resource kinds

    /** Everything the bridge needs to speak about one kind of resource (items, fluids). */
    private static final class Kind {
        final boolean fluid;
        final String name;

        Class<?> faVariant;
        Class<?> faStorage;
        Class<?> faSlottedStorage;
        Class<?> faSingleSlotStorage;
        Method faOf;
        Method faBlank;
        Method faType;
        Method faPatch;

        Class<?> neoHandler;
        Object neoCapability;
        Object neoEmptyResource;
        Method neoOf;
        Method neoType;
        Method neoPatch;
        Method neoIsEmpty;

        Method neoSize;
        Method neoResourceAt;
        Method neoAmount;
        Method neoCapacity;
        Method neoInsertAt;
        Method neoExtractAt;
        Method neoInsertAny;
        Method neoExtractAny;

        /** Fabric counts fluids in droplets (81000 to the bucket), NeoForge in mB. Items are 1:1. */
        long neoUnitsPerFabricUnit = 1;

        Kind(boolean fluid, String name) {
            this.fluid = fluid;
            this.name = name;
        }
    }

    private static final Kind ITEMS = new Kind(false, "item");
    private static final Kind FLUIDS = new Kind(true, "fluid");
    private static final AtomicBoolean KINDS_LOADED = new AtomicBoolean();

    private static void loadKinds() throws Exception {
        if (!KINDS_LOADED.compareAndSet(false, true)) {
            return;
        }
        var patch = load("net.minecraft.core.component.DataComponentPatch");
        var resource = load("net.neoforged.neoforge.transfer.resource.Resource");
        var neoContext = load(FabricTransferTransactions.NEO_CONTEXT);

        ITEMS.faVariant = load("net.fabricmc.fabric.api.transfer.v1.item.ItemVariant");
        FLUIDS.faVariant = load("net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant");
        ITEMS.neoEmptyResource = load("net.neoforged.neoforge.transfer.item.ItemResource").getField("EMPTY").get(null);
        FLUIDS.neoEmptyResource = load("net.neoforged.neoforge.transfer.fluid.FluidResource").getField("EMPTY").get(null);
        for (var kind : new Kind[] { ITEMS, FLUIDS }) {
            kind.faStorage = load("net.fabricmc.fabric.api.transfer.v1.storage.Storage");
            kind.faSlottedStorage = load("net.fabricmc.fabric.api.transfer.v1.storage.SlottedStorage");
            kind.faSingleSlotStorage = load("net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage");
            kind.faBlank = kind.faVariant.getMethod("blank");
            kind.faPatch = load("net.fabricmc.fabric.api.transfer.v1.storage.TransferVariant")
                    .getMethod("getComponentsPatch");
            kind.neoHandler = load("net.neoforged.neoforge.transfer.ResourceHandler");

            var resourceClass = kind.neoEmptyResource.getClass();
            kind.neoIsEmpty = resourceClass.getMethod("isEmpty");
            kind.neoType = resourceClass.getMethod(kind.fluid ? "getFluid" : "getItem");
            kind.neoPatch = resourceClass.getMethod("getComponentsPatch");
            kind.neoOf = resourceClass.getMethod("of", kind.fluid
                    ? load("net.minecraft.world.level.material.Fluid")
                    : load("net.minecraft.world.level.ItemLike"), patch);
            kind.faOf = kind.faVariant.getMethod("of", kind.fluid
                    ? load("net.minecraft.world.level.material.Fluid")
                    : load("net.minecraft.world.level.ItemLike"), patch);
            kind.faType = kind.faVariant.getMethod(kind.fluid ? "getFluid" : "getItem");

            kind.neoSize = kind.neoHandler.getMethod("size");
            kind.neoResourceAt = kind.neoHandler.getMethod("getResource", int.class);
            kind.neoAmount = kind.neoHandler.getMethod("getAmountAsLong", int.class);
            kind.neoCapacity = kind.neoHandler.getMethod("getCapacityAsLong", int.class, resource);
            kind.neoInsertAt = kind.neoHandler.getMethod("insert", int.class, resource, int.class, neoContext);
            kind.neoExtractAt = kind.neoHandler.getMethod("extract", int.class, resource, int.class, neoContext);
            kind.neoInsertAny = kind.neoHandler.getMethod("insert", resource, int.class, neoContext);
            kind.neoExtractAny = kind.neoHandler.getMethod("extract", resource, int.class, neoContext);
        }

        ITEMS.neoCapability = load("net.neoforged.neoforge.capabilities.Capabilities$Item").getField("BLOCK").get(null);
        FLUIDS.neoCapability = load("net.neoforged.neoforge.capabilities.Capabilities$Fluid").getField("BLOCK").get(null);

        var bucketVolume = neoBucketVolume();
        var fabricBucket = (long) load("net.fabricmc.fabric.api.transfer.v1.fluid.FluidConstants")
                .getField("BUCKET").get(null);
        FLUIDS.neoUnitsPerFabricUnit = fabricBucket / bucketVolume;
    }

    /**
     * {@return how many NeoForge fluid units go into one bucket}
     *
     * <p>The constant moved with the fluid system: 26.4 dissolved the {@code FluidType} class and keeps
     * the volume on {@code FluidInstance}. Both are read by name so the lookup keeps working on either
     * tree, and a tree with neither still gets the value the platform has always used - it is a
     * definition (a bucket is 1000 mB), not a tunable.
     */
    private static int neoBucketVolume() {
        for (var owner : new String[] { "net.neoforged.neoforge.fluids.FluidInstance", "net.neoforged.neoforge.fluids.FluidType" }) {
            try {
                return load(owner).getField("BUCKET_VOLUME").getInt(null);
            } catch (ReflectiveOperationException notOnThisVersion) {
                // try the next owner
            }
        }
        return 1000;
    }

    private static Object neoResourceOf(Kind kind, Object variant) throws Exception {
        return kind.neoOf.invoke(null, kind.faType.invoke(variant), kind.faPatch.invoke(variant));
    }

    private static Object fabricVariantOf(Kind kind, Object resource) {
        try {
            if (resource == null || (boolean) kind.neoIsEmpty.invoke(resource)) {
                return kind.faBlank.invoke(null);
            }
            return kind.faOf.invoke(null, kind.neoType.invoke(resource), kind.neoPatch.invoke(resource));
        } catch (Throwable t) {
            throw new IllegalStateException("NeoFobric could not convert a NeoForge " + kind.name + " resource to a Fabric variant", t);
        }
    }

    /**
     * {@return the NeoForge transaction behind a Fabric context, or null for a simulation}
     * <p>A null Fabric context is Fabric's own way of saying "do not commit this": {@code StorageUtil}'s
     * simulate helpers pass null, and a Fabric storage then rolls its own changes back. The caller of this
     * method opens a scratch transaction for that case and aborts it.
     */
    private static Object neoContextOf(Object fabricContext) {
        if (fabricContext == null) {
            return null;
        }
        var handler = FabricTransferTransactions.transactionHandlerOf(fabricContext);
        if (handler != null) {
            return handler.neo;
        }
        throw new IllegalStateException("NeoFobric cannot apply a transfer in "
                + fabricContext.getClass().getName() + ": Fabric's transfer transactions are NeoForge transactions here, "
                + "so this context came from somewhere else");
    }

    // ------------------------------------------------------------------ adapting a NeoForge handler

    /** {@return a Fabric storage over a NeoForge resource handler, with one Fabric slot per NeoForge index} */
    private static Object fabricStorageOf(Kind kind, Object handler) {
        var storageHandler = new StorageHandler(kind, handler);
        var storage = Proxy.newProxyInstance(gameLoader(), new Class<?>[] { kind.faSlottedStorage }, storageHandler);
        storageHandler.storage = storage;
        return storage;
    }

    private static final class StorageHandler implements InvocationHandler {
        final Kind kind;
        final Object neoHandler;
        final List<Object> slots = new ArrayList<>();
        Object storage;

        StorageHandler(Kind kind, Object neoHandler) {
            this.kind = kind;
            this.neoHandler = neoHandler;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            switch (method.getName() + method.getParameterCount()) {
                case "getSlotCount0":
                    return slotCount();
                case "getSlot1":
                    return slot((Integer) args[0]);
                case "insert3":
                    return insert(args[0], (Long) args[1], args[2]);
                case "extract3":
                    return extract(args[0], (Long) args[1], args[2]);
                case "iterator0": {
                    var views = new ArrayList<>(slotCount());
                    for (var index = 0; index < slotCount(); index++) {
                        views.add(slot(index));
                    }
                    return views.iterator();
                }
                case "supportsInsertion0":
                case "supportsExtraction0":
                    return true;
                case "getVersion0":
                    // 0 is Fabric's documented "no versioning" answer: the NeoForge handler behind this
                    // view can change without telling us, so claiming a counter would make a consumer
                    // cache a view it can no longer trust.
                    return 0L;
                default:
                    return FabricTransferTransactions.defaultOrObject(self, method, args);
            }
        }

        private int slotCount() throws Exception {
            return (int) kind.neoSize.invoke(neoHandler);
        }

        private Object slot(int index) throws Exception {
            while (slots.size() <= index) {
                slots.add(null);
            }
            var cached = slots.get(index);
            if (cached == null) {
                cached = Proxy.newProxyInstance(gameLoader(), new Class<?>[] { kind.faSingleSlotStorage },
                        new SlotHandler(kind, neoHandler, index));
                slots.set(index, cached);
            }
            return cached;
        }

        private long insert(Object variant, long maxAmount, Object fabricContext) throws Exception {
            return transfer(kind.neoInsertAny, neoResourceOf(kind, variant), maxAmount, fabricContext);
        }

        private long extract(Object variant, long maxAmount, Object fabricContext) throws Exception {
            return transfer(kind.neoExtractAny, neoResourceOf(kind, variant), maxAmount, fabricContext);
        }

        private long transfer(Method neoMethod, Object resource, long maxAmount, Object fabricContext) throws Exception {
            var amount = longToNeo(kind, maxAmount);
            var neo = neoContextOf(fabricContext);
            if (neo != null) {
                return neoToLong(kind, (int) neoMethod.invoke(neoHandler, resource, amount, neo));
            }
            // A simulated operation still has to run inside a transaction, because NeoForge handlers journal
            // their changes; it must never be committed, so the scratch transaction is always closed.
            var scratch = FabricTransferTransactions.openNeoTransaction(null);
            try {
                return neoToLong(kind, (int) neoMethod.invoke(neoHandler, resource, amount, scratch));
            } finally {
                FabricTransferTransactions.neoTransactionClass().getMethod("close").invoke(scratch);
            }
        }
    }

    /** One NeoForge index, seen as a Fabric single slot storage. */
    private static final class SlotHandler implements InvocationHandler {
        final Kind kind;
        final Object neoHandler;
        final int index;

        SlotHandler(Kind kind, Object neoHandler, int index) {
            this.kind = kind;
            this.neoHandler = neoHandler;
            this.index = index;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            switch (method.getName() + method.getParameterCount()) {
                case "getSlotCount0":
                    return 1;
                case "getSlot1":
                    return self;
                case "getResource0":
                    return fabricVariantOf(kind, resourceAt());
                case "getAmount0":
                    return neoToLong(kind, (long) kind.neoAmount.invoke(neoHandler, index));
                case "isResourceBlank0":
                    return (boolean) kind.neoIsEmpty.invoke(resourceAt());
                case "getCapacity0":
                    return neoToLong(kind, (long) kind.neoCapacity.invoke(neoHandler, index, resourceAt()));
                case "insert3":
                    return transfer(kind.neoInsertAt, args[0], (Long) args[1], args[2]);
                case "extract3":
                    return transfer(kind.neoExtractAt, args[0], (Long) args[1], args[2]);
                case "iterator0":
                    return List.of(self).iterator();
                case "supportsInsertion0":
                case "supportsExtraction0":
                    return true;
                case "getVersion0":
                    // 0 is Fabric's documented "no versioning" answer: the NeoForge handler behind this
                    // view can change without telling us, so claiming a counter would make a consumer
                    // cache a view it can no longer trust.
                    return 0L;
                case "getUnderlyingView0":
                    return self;
                default:
                    return FabricTransferTransactions.defaultOrObject(self, method, args);
            }
        }

        private Object resourceAt() throws Exception {
            return kind.neoResourceAt.invoke(neoHandler, index);
        }

        private long transfer(Method neoMethod, Object variant, long maxAmount, Object fabricContext) throws Exception {
            var amount = longToNeo(kind, maxAmount);
            var neo = neoContextOf(fabricContext);
            if (neo != null) {
                return neoToLong(kind, (int) neoMethod.invoke(neoHandler, index, neoResourceOf(kind, variant), amount, neo));
            }
            var scratch = FabricTransferTransactions.openNeoTransaction(null);
            try {
                return neoToLong(kind, (int) neoMethod.invoke(neoHandler, index, neoResourceOf(kind, variant), amount, scratch));
            } finally {
                FabricTransferTransactions.neoTransactionClass().getMethod("close").invoke(scratch);
            }
        }
    }

    private static int longToNeo(Kind kind, long amount) {
        var units = amount / kind.neoUnitsPerFabricUnit;
        return units > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) units;
    }

    private static long neoToLong(Kind kind, long amount) {
        return amount * kind.neoUnitsPerFabricUnit;
    }

    // ------------------------------------------------------------------ wiring

    private static volatile boolean installed;

    /**
     * Registers the NeoForge fallback on both sided lookups. Runs once, after the Fabric API's transfer
     * module has registered its own providers - those still win, a fallback only answers when nothing else
     * knows the block.
     */
    public static void install() {
        if (installed || !FabricBridgeHooks.bridgeActive()) {
            return;
        }
        installed = true;
        try {
            loadKinds();
        } catch (Throwable t) {
            LOGGER.info("[NeoFobric] Fabric's transfer API is not present, skipping the NeoForge transfer bridge");
            return;
        }
        try {
            registerFallback(ITEMS, "net.fabricmc.fabric.api.transfer.v1.item.ItemStorage", "SIDED");
            registerFallback(FLUIDS, "net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage", "SIDED");
            LOGGER.info("[NeoFobric] Fabric's item and fluid lookups now fall back to the NeoForge capabilities");
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Could not register the NeoForge transfer fallbacks", t);
        }
    }

    private static void registerFallback(Kind kind, String lookupOwner, String lookupField) throws Exception {
        var sided = load(lookupOwner).getField(lookupField).get(null);
        var provider = load("net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup$BlockApiProvider");
        var proxy = Proxy.newProxyInstance(gameLoader(), new Class<?>[] { provider }, (self, method, args) -> {
            if (args == null || args.length < 5) {
                return FabricTransferTransactions.defaultOrObject(self, method, args);
            }
            return findNeoStorage(kind, args[0], args[1], args[2], args[3], args[4]);
        });
        load("net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup")
                .getMethod("registerFallback", provider)
                .invoke(sided, proxy);
    }

    /**
     * {@return a Fabric storage for the NeoForge capability at this position, or null when there is none}
     * <p>This is what a Fabric lookup lands on when nothing else knows the block.
     */
    private static Object findNeoStorage(Kind kind, Object level, Object pos, Object state, Object blockEntity,
            Object side) {
        try {
            if (level == null || pos == null) {
                return null;
            }
            var capabilityClass = load("net.neoforged.neoforge.capabilities.BlockCapability");
            var handler = capabilityClass.getMethod("getCapability", load("net.minecraft.world.level.Level"),
                            load("net.minecraft.core.BlockPos"), load("net.minecraft.world.level.block.state.BlockState"),
                            load("net.minecraft.world.level.block.entity.BlockEntity"), Object.class)
                    .invoke(kind.neoCapability, level, pos, state, blockEntity, side);
            return handler == null ? null : fabricStorageOf(kind, handler);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] NeoForge {} capability lookup failed", kind.name, t);
            return null;
        }
    }

    public static Object openOuter() {
        return FabricTransferTransactions.openOuter();
    }

    public static Object openNested(Object parent) {
        return FabricTransferTransactions.openNested(parent);
    }

    public static Object currentUnsafe() {
        return FabricTransferTransactions.currentUnsafe();
    }

    public static Object lifecycle() {
        return FabricTransferTransactions.lifecycle();
    }

}