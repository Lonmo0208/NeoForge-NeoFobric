package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Golden order of the class-pass chains in {@link MixinPassPlan}. */
class MixinPassPlanTest {
    @Test
    void commonPassOrderIsPinned() {
        assertEquals(List.of(
                "platform-namespace-remap",
                "fabric-version-channel-rename",
                "c2me-neutralise-worker-prologue",
                "thesift-keep-light-restore-hook",
                "c2me-post-neoforge-chunk-events",
                "voxy-replace-forced-gc",
                "continuity-context-aware-collect-parts",
                "add-context-aware-wrapper-collect-parts",
                "retarget-loader-specific-layout",
                "retarget-ambiguous-constructor-selectors",
                "fabric-tooltip-order-scan",
                "redirect-fabric-tag-file-parse",
                "forgeconfigapiport-redirect-config-registration",
                "redirect-fabric-mod-resource-lookup",
                "guard-foreign-pack-overlay-conditions",
                "retarget-registry-parse-receiver",
                "keep-clients-rejected-by-registry-sync",
                "redirect-fabric-blockstate-model-types",
                "retarget-item-stack-tooltip-injections",
                "retarget-injection-methods",
                "retarget-item-stack-damage-hook",
                "retarget-level-chunk-block-entity-removal",
                "retarget-moved-anchors",
                "drop-unresolvable-injector-handlers",
                "viafabricplus-realign-wrap-condition-overload",
                "viafabricplus-retarget-flowerpot-use-anchor",
                "publicise-lambda-overwrites",
                "viafabricplus-stringify-version-args",
                "create-initialise-behaviours-on-lookup",
                "strip-foreign-environment-members",
                "retarget-moved-entity-type-constants",
                "retarget-renamed-mod-config-types",
                "record-access-class",
                "collect-frame-types",
                "gametest-blit-early-display-guard",
                "fabric-networking-unknown-addon-throw",
                "neutralise-frozenlib-placement-duck-defaults",
                "add-iris-mod-pipeline-fallback"), MixinPassPlan.COMMON.ids());
    }

    @Test
    void plainPassOrderIsPinned() {
        assertEquals(List.of(
                "creative-tab-bridge-api",
                "transfer-transaction-bridge",
                "rewrite-accessor-call-sites",
                "lower-optional-injector-priorities"), MixinPassPlan.PLAIN.ids());
    }

    @Test
    void mixinPassOrderIsPinned() {
        assertEquals(List.of(
                "mixin-annotation-realign",
                "lower-optional-injector-priorities",
                "retarget-stale-return-ordinals",
                "note-fabric-enum-extensions",
                "merge-registry-list-swap",
                "strip-colliding-duck-members",
                "strip-listed-injector-handlers",
                "rewrite-accessor-call-sites",
                "accessor-collision-rename",
                "mixin-handler-descriptor-fixer",
                "widen-callback-info-returnable",
                "constructor-injector-handlers",
                "extend-injector-handler-params",
                "widen-wrap-operation-handlers",
                "neutralize-provided-accessors",
                "guard-duck-interface-casts"), MixinPassPlan.MIXIN.ids());
    }

    @Test
    void orderRelationshipsThatMatterAreVisible() {
        var mixin = MixinPassPlan.MIXIN.ids();
        assertTrue(index(mixin, "mixin-annotation-realign") < index(mixin, "mixin-handler-descriptor-fixer"));
        assertTrue(index(mixin, "mixin-handler-descriptor-fixer") < index(mixin, "widen-callback-info-returnable"));
        assertTrue(index(mixin, "widen-wrap-operation-handlers") < index(mixin, "guard-duck-interface-casts"));
        assertEquals("guard-duck-interface-casts", mixin.getLast());
        var common = MixinPassPlan.COMMON.ids();
        assertTrue(index(common, "record-access-class") < index(common, "collect-frame-types"));
        assertTrue(index(common, "collect-frame-types") < index(common, "gametest-blit-early-display-guard"));
    }

    private static int index(List<String> ids, String id) {
        var index = ids.indexOf(id);
        assertTrue(index >= 0, "missing pass " + id);
        return index;
    }
}
