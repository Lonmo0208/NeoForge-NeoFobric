package net.neoforged.fabricbridge.discovery;

import net.neoforged.fabricbridge.compbridlnk.C2meChunkEventsCompat;
import net.neoforged.fabricbridge.compbridlnk.C2meCompat;
import net.neoforged.fabricbridge.compbridlnk.ContinuityCompat;
import net.neoforged.fabricbridge.compbridlnk.CreateCompat;
import net.neoforged.fabricbridge.compbridlnk.CreativeTabCompat;
import net.neoforged.fabricbridge.compbridlnk.ForgeConfigAPIPortCompat;
import net.neoforged.fabricbridge.compbridlnk.TheSiftCompat;
import net.neoforged.fabricbridge.compbridlnk.TransferTransactionCompat;
import net.neoforged.fabricbridge.compbridlnk.ViaFabricPlusCompat;
import net.neoforged.fabricbridge.compbridlnk.VoxyGcCompat;
import net.neoforged.fabricbridge.config.BridgeOptions;
import net.neoforged.fabricbridge.patch.AccessorCollisionRenamePass;
import net.neoforged.fabricbridge.patch.AddContextAwareWrapperCollectPartsPass;
import net.neoforged.fabricbridge.patch.AddIrisModPipelineFallbackPass;
import net.neoforged.fabricbridge.patch.ClassPass;
import net.neoforged.fabricbridge.patch.ConstructorInjectorHandlerPass;
import net.neoforged.fabricbridge.patch.DropUnresolvableInjectorHandlersPass;
import net.neoforged.fabricbridge.patch.ExtendInjectorHandlerParamsPass;
import net.neoforged.fabricbridge.patch.FabricChannelRenamePass;
import net.neoforged.fabricbridge.patch.GuardDuckInterfaceCastsPass;
import net.neoforged.fabricbridge.patch.GuardForeignPackOverlayConditionsPass;
import net.neoforged.fabricbridge.patch.GuardGametestBlitPass;
import net.neoforged.fabricbridge.patch.KeepClientsRejectedByRegistrySyncPass;
import net.neoforged.fabricbridge.patch.LowerOptionalInjectorPrioritiesPass;
import net.neoforged.fabricbridge.patch.MergeRegistryListSwapPass;
import net.neoforged.fabricbridge.patch.MixinAnnotationRealignPass;
import net.neoforged.fabricbridge.patch.NeutraliseFrozenLibPlacementDuckDefaultsPass;
import net.neoforged.fabricbridge.patch.NeutraliseUnknownAddonThrowPass;
import net.neoforged.fabricbridge.patch.NeutralizeProvidedAccessorsPass;
import net.neoforged.fabricbridge.patch.PassContext;
import net.neoforged.fabricbridge.patch.PassPipeline;
import net.neoforged.fabricbridge.patch.PlatformNamespaceRemapPass;
import net.neoforged.fabricbridge.patch.PubliciseLambdaOverwritesPass;
import net.neoforged.fabricbridge.patch.RedirectFabricBlockStateModelTypesPass;
import net.neoforged.fabricbridge.patch.RedirectFabricModResourceLookupPass;
import net.neoforged.fabricbridge.patch.RedirectFabricTagFileParsePass;
import net.neoforged.fabricbridge.patch.RetargetAmbiguousConstructorSelectorsPass;
import net.neoforged.fabricbridge.patch.RetargetInjectionMethodsPass;
import net.neoforged.fabricbridge.patch.RetargetItemStackDamageHookPass;
import net.neoforged.fabricbridge.patch.RetargetItemStackTooltipInjectionsPass;
import net.neoforged.fabricbridge.patch.RetargetLevelChunkBlockEntityRemovalPass;
import net.neoforged.fabricbridge.patch.RetargetLoaderSpecificLayoutPass;
import net.neoforged.fabricbridge.patch.RetargetMovedAnchorsPass;
import net.neoforged.fabricbridge.patch.RetargetMovedEntityTypeConstantsPass;
import net.neoforged.fabricbridge.patch.RetargetRegistryParseReceiverPass;
import net.neoforged.fabricbridge.patch.RetargetRenamedModConfigTypesPass;
import net.neoforged.fabricbridge.patch.RetargetStaleReturnOrdinalsPass;
import net.neoforged.fabricbridge.patch.RewriteAccessorCallSitesPass;
import net.neoforged.fabricbridge.patch.StripCollidingDuckMembersPass;
import net.neoforged.fabricbridge.patch.StripForeignEnvironmentMembersPass;
import net.neoforged.fabricbridge.patch.StripListedInjectorHandlersPass;
import net.neoforged.fabricbridge.patch.TooltipOrderScanPass;
import net.neoforged.fabricbridge.patch.WidenCallbackInfoPass;
import net.neoforged.fabricbridge.patch.WidenWrapOperationPass;
import net.neoforged.fabricbridge.transform.MixinHandlerDescriptorFixer;

/**
 * The ordered class-pass chains of {@link MixinJarPatcher}.
 *
 * <p>Keeping the chain in one declarative place is what makes its order visible and testable:
 * several passes feed one another (annotation realignment before the descriptor fixer, the fixer
 * before the handler wideners, the duck-interface guard last). {@link MixinJarPatcher} feeds each
 * class through {@link #COMMON}, then either {@link #PLAIN} (non-mixin classes) or {@link #MIXIN}.
 */
final class MixinPassPlan {
    private MixinPassPlan() {}

    static final PassPipeline COMMON = common();
    static final PassPipeline PLAIN = plain();
    static final PassPipeline MIXIN = mixin();

    private static PassPipeline common() {
        return PassPipeline.of(
                ClassPass.of("platform-namespace-remap", MixinPassPlan::remapPlatformNamespace),
                ClassPass.bytecode(FabricChannelRenamePass.INSTANCE),
                ClassPass.of("c2me-neutralise-worker-prologue",
                        (bytes, ctx) -> C2meCompat.neutraliseWorkerPrologue(bytes, ctx.entryName())),
                ClassPass.of("thesift-keep-light-restore-hook",
                        (bytes, ctx) -> TheSiftCompat.keepLightRestoreHook(bytes, ctx.entryName())),
                ClassPass.of("c2me-post-neoforge-chunk-events",
                        (bytes, ctx) -> C2meChunkEventsCompat.postNeoForgeChunkEvents(bytes, ctx.entryName())),
                ClassPass.of("voxy-replace-forced-gc",
                        (bytes, ctx) -> VoxyGcCompat.replaceForcedGc(bytes, ctx.entryName())),
                ClassPass.of("continuity-context-aware-collect-parts", MixinPassPlan::addContinuityCollectParts),
                ClassPass.bytecode(AddContextAwareWrapperCollectPartsPass.INSTANCE),
                ClassPass.targetAware(RetargetLoaderSpecificLayoutPass.INSTANCE),
                ClassPass.of("retarget-ambiguous-constructor-selectors", (bytes, ctx) ->
                        MixinJarPatcher.retargetCtorSelectorEnabled(ctx.entryName())
                                ? RetargetAmbiguousConstructorSelectorsPass.INSTANCE.apply(bytes, ctx.entryName(), ctx.targets())
                                : null),
                ClassPass.bytecode(TooltipOrderScanPass.INSTANCE),
                ClassPass.bytecode(RedirectFabricTagFileParsePass.INSTANCE),
                ClassPass.of("forgeconfigapiport-redirect-config-registration",
                        (bytes, ctx) -> ForgeConfigAPIPortCompat.redirectConfigRegistration(bytes, ctx.entryName())),
                ClassPass.of("redirect-fabric-mod-resource-lookup",
                        (bytes, ctx) -> RedirectFabricModResourceLookupPass.apply(bytes, ctx.jarPath())),
                ClassPass.bytecode(GuardForeignPackOverlayConditionsPass.INSTANCE),
                ClassPass.bytecode(RetargetRegistryParseReceiverPass.INSTANCE),
                ClassPass.bytecode(KeepClientsRejectedByRegistrySyncPass.INSTANCE),
                ClassPass.bytecode(RedirectFabricBlockStateModelTypesPass.INSTANCE),
                ClassPass.targetAware(RetargetItemStackTooltipInjectionsPass.INSTANCE),
                ClassPass.targetAware(RetargetInjectionMethodsPass.INSTANCE),
                ClassPass.bytecode(RetargetItemStackDamageHookPass.INSTANCE),
                ClassPass.bytecode(RetargetLevelChunkBlockEntityRemovalPass.INSTANCE),
                ClassPass.targetAware(RetargetMovedAnchorsPass.INSTANCE),
                ClassPass.targetAware(DropUnresolvableInjectorHandlersPass.INSTANCE),
                ClassPass.of("viafabricplus-realign-wrap-condition-overload",
                        (bytes, ctx) -> ViaFabricPlusCompat.realignWrapConditionOverload(bytes, ctx.entryName())),
                ClassPass.of("viafabricplus-retarget-flowerpot-use-anchor",
                        (bytes, ctx) -> ViaFabricPlusCompat.retargetFlowerPotUseAnchor(bytes, ctx.entryName())),
                ClassPass.bytecode(PubliciseLambdaOverwritesPass.INSTANCE),
                ClassPass.of("viafabricplus-stringify-version-args",
                        (bytes, ctx) -> ViaFabricPlusCompat.stringifyVersionArgs(bytes, ctx.entryName())),
                ClassPass.of("create-initialise-behaviours-on-lookup",
                        (bytes, ctx) -> CreateCompat.initialiseBehavioursOnLookup(bytes, ctx.entryName())),
                ClassPass.of("strip-foreign-environment-members",
                        (bytes, ctx) -> StripForeignEnvironmentMembersPass.apply(bytes, ctx.entryName(), ctx.environmentName())),
                ClassPass.targetAware(RetargetMovedEntityTypeConstantsPass.INSTANCE),
                ClassPass.bytecode(RetargetRenamedModConfigTypesPass.INSTANCE),
                ClassPass.of("record-access-class", (bytes, ctx) -> {
                    ctx.recordAccessClass(bytes);
                    return null;
                }),
                ClassPass.of("collect-frame-types", (bytes, ctx) -> {
                    ctx.collectFrameTypes(bytes);
                    return null;
                }),
                ClassPass.bytecode(GuardGametestBlitPass.INSTANCE),
                ClassPass.bytecode(NeutraliseUnknownAddonThrowPass.INSTANCE),
                ClassPass.bytecode(NeutraliseFrozenLibPlacementDuckDefaultsPass.INSTANCE),
                ClassPass.bytecode(AddIrisModPipelineFallbackPass.INSTANCE));
    }

    private static PassPipeline plain() {
        return PassPipeline.of(
                ClassPass.of("creative-tab-bridge-api",
                        (bytes, ctx) -> CreativeTabCompat.bridgeApi(bytes, ctx.entryName())),
                ClassPass.of("transfer-transaction-bridge", (bytes, ctx) ->
                        BridgeOptions.system().enabled(BridgeOptions.Option.NO_TRANSFER_BRIDGE)
                                ? null
                                : TransferTransactionCompat.bridgeTransactions(bytes, ctx.entryName())),
                ClassPass.of("rewrite-accessor-call-sites", MixinPassPlan::rewriteAccessorCallSites),
                ClassPass.bytecode(LowerOptionalInjectorPrioritiesPass.INSTANCE));
    }

    private static PassPipeline mixin() {
        return PassPipeline.of(
                ClassPass.bytecode(MixinAnnotationRealignPass.INSTANCE),
                ClassPass.bytecode(LowerOptionalInjectorPrioritiesPass.INSTANCE),
                ClassPass.targetAware(RetargetStaleReturnOrdinalsPass.INSTANCE),
                ClassPass.of("note-fabric-enum-extensions", (bytes, ctx) -> {
                    MixinJarPatcher.noteFabricEnumExtensions(bytes, ctx.entryName(), ctx.targets());
                    return null;
                }),
                ClassPass.bytecode(MergeRegistryListSwapPass.INSTANCE),
                ClassPass.targetAware(StripCollidingDuckMembersPass.INSTANCE),
                ClassPass.bytecode(StripListedInjectorHandlersPass.INSTANCE),
                ClassPass.of("rewrite-accessor-call-sites", MixinPassPlan::rewriteAccessorCallSites),
                ClassPass.of("accessor-collision-rename",
                        (bytes, ctx) -> AccessorCollisionRenamePass.apply(bytes, ctx.entryName(), ctx.accessorRenames())),
                ClassPass.of("mixin-handler-descriptor-fixer", (bytes, ctx) ->
                        BridgeOptions.system().enabled(BridgeOptions.Option.NO_HANDLER_FIX)
                                ? null
                                : MixinHandlerDescriptorFixer.fix(bytes, ctx.targets())),
                ClassPass.targetAware(WidenCallbackInfoPass.INSTANCE),
                ClassPass.targetAware(ConstructorInjectorHandlerPass.INSTANCE),
                ClassPass.targetAware(ExtendInjectorHandlerParamsPass.INSTANCE),
                ClassPass.targetAware(WidenWrapOperationPass.INSTANCE),
                ClassPass.targetAware(NeutralizeProvidedAccessorsPass.INSTANCE),
                ClassPass.of("guard-duck-interface-casts",
                        (bytes, ctx) -> GuardDuckInterfaceCastsPass.apply(bytes, ctx.entryName(), ctx.jarInterfaces())));
    }

    private static byte[] remapPlatformNamespace(byte[] bytes, PassContext context) {
        if (context.platformShading().isEmpty()) {
            return null;
        }
        var shaded = PlatformNamespaceRemapPass.apply(bytes, context.platformShading());
        if (shaded != null) {
            var entryName = context.entryName();
            if (entryName.endsWith(".class")) {
                var internalName = entryName.substring(0, entryName.length() - ".class".length());
                var moved = context.platformShading().get(internalName);
                if (moved != null) {
                    context.moveEntry(moved + ".class");
                }
            }
        }
        return shaded;
    }

    private static byte[] addContinuityCollectParts(byte[] bytes, PassContext context) {
        var result = ContinuityCompat.addContextAwareCollectParts(bytes, context.entryName());
        if (result != null) {
            var helper = ContinuityCompat.helperClass();
            if (helper != null) {
                context.addGeneratedEntry(ContinuityCompat.HELPER_ENTRY, helper);
            }
        }
        return result;
    }

    private static byte[] rewriteAccessorCallSites(byte[] bytes, PassContext context) {
        if (context.accessorRenames().isEmpty()) {
            return null;
        }
        return RewriteAccessorCallSitesPass.apply(bytes, context.accessorRenames(), context.entryName());
    }
}
