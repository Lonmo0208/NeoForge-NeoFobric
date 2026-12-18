package net.neoforged.fabricbridge.patch;

import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rewrites stale method descriptors and renamed members inside Mixin injection annotations. */
public final class MixinAnnotationRealignPass implements BytecodePass {
    public static final MixinAnnotationRealignPass INSTANCE = new MixinAnnotationRealignPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(MixinAnnotationRealignPass.class);

    /**
     * Method descriptors that Fabric API declares but NeoForge's Minecraft does not have, mapped to
     * the descriptor NeoForge actually uses.
     *
     * <p>Unlike handler parameter drift this cannot be derived from the target class: the descriptor
     * appears inside a Mixin <em>annotation</em>, and the annotation only has to name the method -
     * nothing checks it against the real signature. Add an entry only after checking the descriptor
     * against the version of the mod that is actually installed.
     *
     * <p>Current entry, verified against the installed fabric-api 0.161: NeoForge widened
     * {@code ClientPacketListener.startWaitingForNewLevel} with two {@code ResourceKey} parameters
     * (the level-loading screen shows the dimension being entered), and the call site inside
     * {@code handleRespawn} uses the widened form. fabric-data-attachment-api-v1's client mixin
     * anchors an {@code @Slice} on the three-argument form, so with the stale descriptor the whole
     * {@code @WrapOperation} finds no instructions ("did not match any instructions") and the client
     * silently stops copying data attachments across a respawn. The three-argument overload still
     * exists as a deprecated shim, which is exactly why this only shows up as a silent skip.
     *
     * <p>Keys are the parenthesized parameter lists only (no return type) - {@link #replacementFor}
     * splits the descriptor at the parentheses and keeps the original return type.
     *
     * <p>History: the two entries this used to hold were written for an older fabric-registry-sync
     * whose annotations still declared pre-26.2 descriptors. Rewriting those was harmful - the wrap
     * started targeting the wrong call and every world load died with
     * {@code NoSuchElementException: ScopedValue not bound}. The matching {@code RegistryDataLoader}
     * overloads were restored to their vanilla signatures instead, so those annotations resolve as
     * written and the entries could be dropped.
     */
    private static final Map<String, String> ANNOTATION_TARGET_REALIGNMENTS = Map.of(
            "(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;"
                    + "Lnet/minecraft/client/gui/screens/LevelLoadingScreen$Reason;)",
            "(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;"
                    + "Lnet/minecraft/client/gui/screens/LevelLoadingScreen$Reason;"
                    + "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)");

    /**
     * Members the platform <em>renamed</em> rather than merely reshaped, keyed by the old member
     * (name and descriptor, without the owning class).
     *
     * <p>{@link #ANNOTATION_TARGET_REALIGNMENTS} only swaps a parameter list, which cannot express a
     * rename. NeoForge's structure patch renames vanilla's {@code StructureTemplate#placeEntities} -
     * the half of a structure paste that spawns the template's entities - to
     * {@code addEntitiesToWorld} and reshapes it (the mirror, rotation and bounding box moved into
     * the place settings, and {@code processEntityInfos} pre-transforms the positions). The loop a
     * Fabric mod hooks is still the same loop: it iterates the same {@code processEntityInfos} result,
     * and its first argument is still the level, so pointing the old annotation at the new member
     * means the same thing. With the stale name the whole mixin found no target at all and was
     * skipped silently: the case that motivated this entry filters which entities a pasted schematic
     * may spawn through {@code EntityControlStructureProcessor}s.
     *
     * <p>The key is matched as the <em>tail</em> of an annotation value, so both spellings resolve: a
     * bare {@code method} selector ({@code placeEntities(...)V}) and a class-qualified {@code @At}
     * target ({@code L…StructureTemplate;placeEntities(...)V}).
     *
     * <p>Add an entry only after checking both sides against the versions actually installed.
     */
    private static final Map<String, String> ANNOTATION_MEMBER_RENAMES = Map.of(
            "placeEntities(Lnet/minecraft/world/level/ServerLevelAccessor;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/Mirror;Lnet/minecraft/world/level/block/Rotation;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/levelgen/structure/BoundingBox;"
                    + "ZLnet/minecraft/util/ProblemReporter;)V",
            "addEntitiesToWorld(Lnet/minecraft/world/level/ServerLevelAccessor;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructurePlaceSettings;"
                    + "Lnet/minecraft/util/ProblemReporter;)V");

    /**
     * The same realignment, scoped to one mixin class.
     *
     * <p>Needed when one descriptor is an injection <em>target</em> for one mixin and the <em>method
     * selector</em> for another in the same module: a global rewrite would send the second one's body
     * selector to a method it does not intend. Case at hand (fabric-registry-sync-v0): its
     * {@code WorldLoaderMixin} replaces the registry list passed to the vanilla four-argument
     * {@code RegistryDataLoader.load} inside {@code WorldLoader.lambda$load$0} - that substitution is
     * literally what loads modded dynamic registries. NeoForge's WorldLoader calls its own
     * five-argument overload instead (the extra list carries the static-layer tags for condition
     * contexts), so the vanilla-shaped call is absent, the injection is skipped silently, and every
     * modded dynamic registry stays unloaded - fabric-registry-sync's testmod then dies with
     * {@code Missing registry: fabric:test_dynamic_synced_1}. The module's sibling
     * {@code RegistryDataLoaderMixin} names the same four-argument list as its {@code method} selector,
     * and that one must keep pointing at the four-argument overload.
     */
    private static final Map<String, Map<String, String>> SCOPED_ANNOTATION_TARGET_REALIGNMENTS = Map.of(
            // fabric-menu-api-v1 injects three times inside vanilla's openMenu(MenuProvider): a redirect of the
            // closeContainer() call, an inject at the send(Packet) call that either pins the opened menu or
            // sends Fabric's own extended-opening payload, and a redirect of the ClientboundOpenScreenPacket
            // construction that swaps the vanilla packet for that payload. NeoForge moved the whole body into
            // openMenu(MenuProvider, Consumer<RegistryFriendlyByteBuf>) and left the vanilla-shaped method a
            // delegate, so the anchors were missing, the injector-pruning pass removed all three handlers, and
            // an extended menu (bclib opens one while fixing a level) reached the client as a plain vanilla
            // open-screen packet - whose two-argument MenuType#create the Fabric menu API rejects on purpose,
            // disconnecting the client with "Use ExtendedMenuType.create(int, Inventory, FriendlyByteBuf)!".
            // Pointing the selectors at the wider overload is the first half of the fix (kept here for when the
            // widening pipeline below is repaired); the handler
            // widening pass then appends the parameter the wider host declares and shifts the @Local sugar.
            "net/fabricmc/fabric/mixin/menu/ServerPlayerMixin",
            Map.of(
                    "(Lnet/minecraft/world/MenuProvider;)",
                    "(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)"),
            "net/fabricmc/fabric/mixin/registry/sync/WorldLoaderMixin",
            Map.of(
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;)",
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)"),
            // Same module, second half of the same story: wrapIsServerCall binds registry-sync's
            // IS_SERVER ScopedValue around the LoaderFactory call inside the four-argument overload.
            // NeoForge's five-argument overload builds its loader factory itself and calls the
            // LoaderFactory overload directly, so that shim is off the live path and the value is never
            // bound: RegistryDataLoader's own beforeLoad wrap then sees IS_SERVER=false and never fires
            // DynamicRegistrySetupCallback, and fabric-registry-sync's testmod - which asserts the
            // callback ran before the server starts - kills the server with
            // "DRM setup was not called before startup!". Pointing the wrap at the five-argument
            // overload puts it back on the live path.
            "net/fabricmc/fabric/mixin/registry/sync/RegistryDataLoaderMixin",
            Map.of(
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;)",
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)"),
            // fabric-networking-api-v1 keeps its "what can the peer receive" bookkeeping in the buffers the
            // connection hands out: ServerConfigurationPacketListenerImplMixin wraps the vanilla one-argument
            // RegistryFriendlyByteBuf#decorator and stamps every buffer it produces with the channels the peer
            // declared - which is what a payload writer reads while it is being encoded (Fabric API's own
            // play-phase test writes that set into a payload and asserts it is not null). NeoForge's decorator
            // takes the connection type as a second argument, so the one-argument call the wrap targets no
            // longer exists, the wrap is skipped silently, and the set stays null. Pointing the wrap at
            // NeoForge's overload puts the stamping back on the live path; the handler is widened to match by
            // {@link #widenWrapOperationHandlers}.
            "net/fabricmc/fabric/mixin/networking/ServerConfigurationPacketListenerImplMixin",
            Map.of(
                    "(Lnet/minecraft/core/RegistryAccess;)",
                    "(Lnet/minecraft/core/RegistryAccess;Lnet/neoforged/neoforge/network/connection/ConnectionType;)"),
            // CreativeCore carries its own copy of the same redirect: it swaps the outbound buffer factory
            // for its CreativeByteBuf (a RegistryFriendlyByteBuf that remembers the connection) so its own
            // packets survive the configuration-to-play protocol switch. The one-argument decorator call it
            // anchors on went away with the same NeoForge overload, and the mixin is required: the injector
            // found 0/1 targets, aborted ServerConfigurationPacketListenerImpl, and every login died with
            // "Internal Exception: MixinTransformerError" - the client dropped the connection so early that
            // neither it nor the server logged a reason. The handler's missing parameter is appended by
            // {@link #widenRedirectHandlers}.
            "team/creative/creativecore/mixin/ServerConfigurationPacketListenerImplMixin",
            Map.of(
                    "(Lnet/minecraft/core/RegistryAccess;)",
                    "(Lnet/minecraft/core/RegistryAccess;Lnet/neoforged/neoforge/network/connection/ConnectionType;)"),
            // The client half of the same redirect pair - both the incoming and the outgoing protocol
            // binding inside ClientConfigurationPacketListenerImpl are anchored, and both became
            // two-argument decorator calls as well.
            "team/creative/creativecore/mixin/ClientConfigurationPacketListenerImplMixin",
            Map.of(
                    "(Lnet/minecraft/core/RegistryAccess;)",
                    "(Lnet/minecraft/core/RegistryAccess;Lnet/neoforged/neoforge/network/connection/ConnectionType;)"),
            // fabric-gametest-api-v1 starts its server-side game tests from a HEAD injection into
            // RegistryDataLoader's four-argument load(...): it records there whether the load carries the test
            // registries, and its freeze-time hook then registers the tests into them. NeoForge moved the
            // asynchronous structure into the five-argument overload (the extra list carries the static-layer
            // tags for condition contexts) and left the four-argument one as a forwarder, so that HEAD never
            // ran on the live path, the flag stayed false, and the test server ran vanilla's single smoke test
            // and nothing else - with no warning anywhere. Pointing the injection at the overload that actually
            // runs fixes it; the handler's missing parameter is appended by extendInjectorHandlerParams.
            "net/fabricmc/fabric/mixin/gametest/RegistryDataLoaderMixin",
            Map.of(
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;)",
                    "(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)"),
            // fabric-transfer-api-v1 keeps a write's side effects off the world until its transaction commits by
            // wrapping the setChanged() call inside setItem(slot, stack) and skipping it while a write is in
            // flight - its VanillaStorageTests asserts an uncommitted insert schedules no comparator update.
            // NeoForge reshaped that method: the two-argument overload is now a forwarder and the side effects
            // (including setChanged()) live in the three-argument setItem(slot, stack, insideTransaction), so
            // the wrap found no call site in the overload it names and the suppression silently degraded - every
            // uncommitted write scheduled a comparator update. Pointing the wrap at the overload that really
            // calls setChanged() restores it; it stays correct next to NeoForge's own flag because both gate the
            // same call from opposite directions (Fabric sets its flag around the write, NeoForge passes the
            // flag down from its transaction API).
            "net/fabricmc/fabric/mixin/transfer/BaseContainerBlockEntityMixin",
            Map.of(
                    "(ILnet/minecraft/world/item/ItemStack;)",
                    "(ILnet/minecraft/world/item/ItemStack;Z)"),
            // SimpleContainer's setChanged() moved into the transactional overload in the same shape.
            "net/fabricmc/fabric/mixin/transfer/SimpleContainerMixin",
            Map.of(
                    "(ILnet/minecraft/world/item/ItemStack;)",
                    "(ILnet/minecraft/world/item/ItemStack;Z)"));


    private MixinAnnotationRealignPass() {}

    @Override
    public String id() {
        return "mixin-annotation-realign";
    }

    @Override
    public byte[] apply(byte[] bytes, String entryName) {
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
        } catch (Exception e) {
            return null;
        }

        var internalName = entryName.endsWith(".class") ? entryName.substring(0, entryName.length() - ".class".length()) : entryName;
        var scoped = SCOPED_ANNOTATION_TARGET_REALIGNMENTS.getOrDefault(internalName, Map.of());

        var changed = false;
        for (var method : node.methods) {
            changed |= realignAnnotations(method.visibleAnnotations, scoped);
            changed |= realignAnnotations(method.invisibleAnnotations, scoped);
        }
        if (!changed) {
            return null;
        }

        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Realigned stale Mixin annotation targets in {}", entryName);
        return writer.toByteArray();
    }

    public static boolean realignAnnotations(List<AnnotationNode> annotations, Map<String, String> scoped) {
        if (annotations == null) {
            return false;
        }
        var changed = false;
        for (var annotation : annotations) {
            if (annotation.values == null) {
                continue;
            }
            for (var i = 1; i < annotation.values.size(); i += 2) {
                var value = annotation.values.get(i);
                if (value instanceof String text) {
                    var replaced = replacementFor(text, scoped);
                    if (replaced != null) {
                        annotation.values.set(i, replaced);
                        changed = true;
                    }
                } else if (value instanceof List<?> list) {
                    for (var j = 0; j < list.size(); j++) {
                        var element = list.get(j);
                        if (element instanceof String text) {
                            var replaced = replacementFor(text, scoped);
                            if (replaced != null) {
                                ((List<Object>) list).set(j, replaced);
                                changed = true;
                            }
                        } else if (element instanceof AnnotationNode nested) {
                            // Array-valued members hold nested annotations too: MixinExtras declares
                            // slice()/@Slice's from as arrays, so @WrapOperation(slice = @Slice(from =
                            // @At(target = ...))) reaches the target through a list, not a direct node.
                            changed |= realignAnnotations(List.of(nested), scoped);
                        }
                    }
                } else if (value instanceof AnnotationNode nested) {
                    // Targets also live in nested annotations - @Inject(at = @At(target = ...)), and
                    // @WrapOperation(..., slice = @Slice(from = @At(target = ...))) two levels down.
                    changed |= realignAnnotations(List.of(nested), scoped);
                }
            }
        }
        return changed;
    }

    public static String replacementFor(String descriptor, Map<String, String> scoped) {
        var renamed = renamedMember(descriptor);
        if (renamed != null) {
            return renamed;
        }
        var open = descriptor.indexOf('(');
        var close = descriptor.indexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        var params = descriptor.substring(open, close + 1);
        var replacement = scoped.getOrDefault(params, ANNOTATION_TARGET_REALIGNMENTS.get(params));
        if (replacement == null) {
            return null;
        }
        return descriptor.substring(0, open) + replacement + descriptor.substring(close + 1);
    }

    public static String renamedMember(String descriptor) {
        for (var entry : ANNOTATION_MEMBER_RENAMES.entrySet()) {
            var old = entry.getKey();
            if (descriptor.endsWith(old)) {
                return descriptor.substring(0, descriptor.length() - old.length()) + entry.getValue();
            }
        }
        return null;
    }
}
