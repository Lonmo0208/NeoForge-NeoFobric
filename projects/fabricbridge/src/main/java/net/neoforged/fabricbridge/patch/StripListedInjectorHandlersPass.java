package net.neoforged.fabricbridge.patch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Removes allow-listed injector handlers whose targets NeoForge has rewritten. */
public final class StripListedInjectorHandlersPass implements BytecodePass {
    public static final StripListedInjectorHandlersPass INSTANCE = new StripListedInjectorHandlersPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(StripListedInjectorHandlersPass.class);
    private static final java.util.Map<String, java.util.Set<String>> STRIP_HANDLER_METHODS = java.util.Map.ofEntries(
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/model/loading/ModelManagerMixin",
                    java.util.Set.of("cancelVanillaDeserialize", "actuallyDeserializeModel", "resolveExtraModels")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/event/interaction/ItemStackMixin",
                    java.util.Set.of("handleUseOnEvent")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/content/registry/fluid/EntityMixin",
                    java.util.Set.of("checkIfInSwimmableFluid", "checkIfUnderSwimmableFluid", "checkIfStandingInSwimmableFluid",
                            "checkCustomFluids", "preventParticlesInFluids")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/content/registry/fluid/LivingEntityMixin",
                    java.util.Set.of("isInCustomFluid", "travelInCustomFluid", "tryOtherFluidsForFluidJumping",
                            "customFluidDrowning", "fixDoubleUpdateForCustomFluids", "jumpInCustomFluid",
                            "swapFluidForShallowCheck", "swapFluidTag")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/item/AbstractFurnaceBlockEntityMixin",
                    java.util.Set.of("getCraftingRemainder")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/transfer/HopperBlockEntityMixin",
                    java.util.Set.of("hookInsert", "hookExtract")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/particle/EntityMixin",
                    java.util.Set.of("modifyBlockStateParticleOption")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/particle/LivingEntityMixin",
                    java.util.Set.of("modifyBlockStateParticleOption")),
            // Both bed hooks go: NeoForge's bed support runs through BlockState#setBedOccupied and
            // BlockState#getBedDirection instead of the BedBlock/LivingEntity calls they anchor on, and the
            // platform fires both events from its own bed code (see FabricBridgeHooks). The rest of the class -
            // the damage and sleep events - applies, and is what Fabric mods actually use.
            java.util.Map.entry("net/fabricmc/fabric/mixin/entity/event/LivingEntityMixin",
                    java.util.Set.of("onGetSleepingDirection", "setOccupiedState")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/entity/event/elytra/LivingEntityMixin",
                    java.util.Set.of("injectElytraCheck")),
            // Both handlers go, and neither is a loss: NeoForge's defaultCraftingReminder already asks the
            // stack-aware ItemStack#getCraftingRemainder, which is the whole point of Fabric's pair. Keeping
            // half of it would be worse than keeping none - the remainder handler reads the stack the capture
            // handler shares with it.
            java.util.Map.entry("net/fabricmc/fabric/mixin/item/CraftingRecipeMixin",
                    java.util.Set.of("captureStack", "getStackRemainder")),
            // NeoFobric: FuelValuesMixin.build is NOT dropped on this branch. The 26.1.2 line drops it
            // because its fabric-content-registries build routes fuel values through a different path,
            // but the 26w14a line's Fabric API (0.145.x) still serves its whole fuel-value event API from
            // this one wrapper - without it a Fabric-registered fuel never lands in FuelValues, and the
            // fabric testmods' fuel tests fail with "fuel hopper should have been emptied". The target
            // (FuelValues$Builder#remove(TagKey)) exists unchanged on 26w14a, so the wrapper applies.
            java.util.Map.entry("net/fabricmc/fabric/mixin/content/registry/fluid/AbstractBoatMixin",
                    java.util.Set.of("customFluidSupport")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/event/interaction/ServerGamePacketListenerImplMixin",
                    java.util.Set.of("onPickItemFromBlock")),
            // NeoForge fixes MC-232360 itself - it asks BlockState#isEmpty instead of isAir, in both the section
            // and its block counter - so Fabric's redirect has nothing left to correct. ForgifiedFabricAPI has no
            // counterpart for either file.
            java.util.Map.entry("net/fabricmc/fabric/mixin/block/LevelChunkSectionMixin",
                    java.util.Set.of("modifyAirCheck")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/block/ChunkSectionBlockStateCounterMixin",
                    java.util.Set.of("modifyAirCheck")),
            // Same shape: NeoForge's watchdog report prints entire stacks through its own ThreadInfoUtil, which
            // is what Fabric's modifier substituted.
            java.util.Map.entry("net/fabricmc/fabric/mixin/crash/report/info/ServerWatchdogMixin",
                    java.util.Set.of("printEntireThreadDump")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/renderer/block/particle/ScreenEffectRendererMixin",
                    java.util.Set.of("onReturnGetInWallBlockState")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/renderer/block/render/LevelRendererMixin",
                    java.util.Set.of("cancelCollectParts")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/sound/SoundEngineMixin",
                    java.util.Set.of("getStream")),
            // The custom-fluid HUD bubbles, the renderer API's material flag proxy on the extractor path, and the
            // screen API's render hook: each fails on a NeoForge-rewritten body while its own class carries the
            // hooks Fabric mods actually use - ScreenEvents.remove/beforeTick/afterTick and the renderer API's
            // siblings - so dropping the one that cannot bind brings the rest back. What is lost is the fluid
            // bubble overlay, the material flags on that one path, and ScreenEvents' before/after render pair.
            java.util.Map.entry("net/fabricmc/fabric/mixin/content/registry/client/fluid/HudMixin",
                    java.util.Set.of("popTheBubbleForCustomFluids")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/renderer/block/render/LevelExtractorMixin",
                    java.util.Set.of("hasMaterialFlagProxy")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/screen/GuiMixin",
                    java.util.Set.of("onExtractGui")),
            // The HUD layer API's wraps of the direct overlay calls: NeoForge's Hud no longer makes them, it
            // registers the same overlays with its GuiLayerManager instead - which is the machinery the bridge's
            // FabricHudLayers already hooks - so Fabric's layer API keeps working and these wraps are obsolete.
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/rendering/HudMixin",
                    java.util.Set.of("wrapAirBar", "wrapArmorBar", "wrapBossHealthOverlay", "wrapChat", "wrapCrosshair",
                            "wrapDemoTimer", "wrapExperienceLevel", "wrapExtractInfoBar", "wrapExtractSpectatorGui",
                            "wrapFoodBar", "wrapHealthBar", "wrapHeldItemTooltip", "wrapHotbar", "wrapMiscOverlays",
                            "wrapMobEffectOverlay", "wrapMountHealth", "wrapOverlayMessage", "wrapPlayerList",
                            "wrapScoreboardSidebar", "wrapSleepOverlay", "wrapSpectatorMenu", "wrapTitleAndSubtitle")),
            // Datagen's tag provider: the argument modifier watches a body NeoForge rewrote. Datagen only.
            java.util.Map.entry("net/fabricmc/fabric/mixin/datagen/TagsProviderMixin",
                    java.util.Set.of("addReplaced")),
            // The menu hooks NeoForge's wider openMenu overload displaced. ForgifiedFabricAPI solves this
            // shape differently - and much better than parameter realignment ever did: it makes Fabric's
            // ExtendedMenuType speak NeoForge's own menu-extension interface (IContainerFactory), so the
            // opening data rides NeoForge's extraDataWriter - the server-side hook writes it, and NeoForge's
            // own client path reads it and calls the three-argument create. None of the three injections this
            // class carries is needed on that route. The bridge half of it is a platform-side hook that fills
            // extraDataWriter for a Fabric ExtendedMenuProvider, plus making the loaded ExtendedMenuType
            // implement IContainerFactory; until that is written the handlers stay dropped, and an extended
            // menu - Fabric API's name for a menu that carries opening data, which TechReborn, Create and
            // bclib all use for their block screens - reaches the client as a vanilla open-screen packet,
            // which disconnects it.
            java.util.Map.entry("net/fabricmc/fabric/mixin/menu/ServerPlayerMixin",
                    java.util.Set.of("fabric_storeOpenedMenu", "fabric_closeContainerScreenIfAllowed", "fabric_replaceVanillaScreenPacket")),
            // The next round of the same: the item API's client-side block breaking hook and the renderer API's
            // model wrapper remembering the bakery.
            java.util.Map.entry("net/fabricmc/fabric/mixin/item/client/MultiPlayerGameModeMixin",
                    java.util.Set.of("fabricItemContinueBlockBreakingInject")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/renderer/block/model/SimpleModelWrapperMixin",
                    java.util.Set.of("storeModelBakery")),
            // The fluid renderer kept FA's head hook (custom fluid *appearance* still gets its chance) but this
            // expression modifier watches a vanilla check NeoForge's rewritten tesselate no longer performs.
            // What is lost is FA's say in the "is this face an overlay" decision, not the fluid API itself.
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/rendering/fluid/FluidRendererMixin",
                    java.util.Set.of("modifyNonOverlayCheck")),
            // Both sign screens build their texture with Identifier.parse(...).withPrefix(...) now, so the
            // withDefaultNamespace call these wrap is gone. Known difference: a custom SignType registered through
            // Fabric's API falls back to the minecraft: namespace for the GUI texture instead of its own.
            java.util.Map.entry("net/fabricmc/fabric/mixin/object/builder/client/SignEditScreenMixin",
                    java.util.Set.of("init")),
            java.util.Map.entry("net/fabricmc/fabric/mixin/object/builder/client/HangingSignEditScreenMixin",
                    java.util.Set.of("init")),
            // The moving-block submission of FA's material flags (the same wrap LevelExtractorMixin carried, at
            // the other end of the pipeline). Everything else in this class - the Mesh-taking submit methods that
            // make FRAPI work at all - stays.
            java.util.Map.entry("net/fabricmc/fabric/mixin/client/renderer/submit/SubmitNodeCollectionMixin",
                    java.util.Set.of("hasMaterialFlagProxy")));

    private StripListedInjectorHandlersPass() {}

    @Override
    public String id() {
        return "strip-listed-injector-handlers";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        return apply(classBytes, entryName, null);
    }

    /**
     * Applies the pass with the platform-shape check this branch needs.
     *
     * <p>26.1.2 / 26w14a entity physics reads fluid behaviour from vanilla's tag-keyed interaction rather than
     * from NeoForge fluid types, so Fabric's fluid handlers are the only thing that applies a modded fluid's
     * behaviour there. On 26.2 the platform builds FluidTypes out of the same registry and these handlers
     * conflicted with it; only then are they redundant. A missing resolver keeps the handlers.
     */
    public byte[] apply(byte[] classBytes, String entryName,
            java.util.function.Function<String, byte[]> resolver) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        var handlerNames = STRIP_HANDLER_METHODS.get(internalName);
        if (handlerNames == null) {
            return null;
        }
        if ((internalName.endsWith("/fluid/EntityMixin") || internalName.endsWith("/fluid/LivingEntityMixin"))
                && (resolver == null || !platformFluidInteractionUsesFluidTypes(resolver))) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var removed = node.methods.stream()
                .filter(m -> handlerNames.contains(m.name))
                .map(m -> m.name + m.desc)
                .toList();
        if (removed.isEmpty()) {
            return null;
        }
        node.methods.removeIf(m -> handlerNames.contains(m.name));
        LOGGER.info("[NeoFobric] Removed {} injector handler(s) from {}: {}",
                removed.size(), internalName, removed);
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    /**
     * {@return whether the platform's entity fluid interaction tracks fluids by NeoForge {@code FluidType}}
     *
     * <p>26.2 refactored {@code EntityFluidInteraction} to key its trackers by FluidType (and the entity code
     * then asks the type for its behaviour), which is what made Fabric's tag-based fluid handlers redundant
     * and conflicting. 26.1.2 still keys by fluid tag and never consults a FluidType in entity physics, so the
     * handlers must stay - without them a modded fluid's float/drown/push behaviour is simply absent.
     */
    private static boolean platformFluidInteractionUsesFluidTypes(java.util.function.Function<String, byte[]> resolver) {
        var uses = false;
        try {
            var bytes = resolver.apply("net/minecraft/world/entity/EntityFluidInteraction");
            if (bytes != null) {
                var node = new ClassNode();
                new ClassReader(bytes).accept(node, 0);
                for (var field : node.fields) {
                    if (field.desc.contains("FluidType")) {
                        uses = true;
                        break;
                    }
                }
                if (!uses) {
                    for (var method : node.methods) {
                        if (method.desc.contains("FluidType") || method.signature != null && method.signature.contains("FluidType")) {
                            uses = true;
                            break;
                        }
                        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                            if (insn instanceof MethodInsnNode call && call.owner.contains("fluids/FluidType")) {
                                uses = true;
                                break;
                            }
                        }
                        if (uses) {
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not read EntityFluidInteraction to tell the fluid shape", t);
        }
        return uses;
    }
}
