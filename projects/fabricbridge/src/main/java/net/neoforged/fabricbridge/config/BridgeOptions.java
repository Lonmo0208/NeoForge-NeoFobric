package net.neoforged.fabricbridge.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Central registry for every runtime {@code -Dneofobric.*} switch.
 *
 * <p>Bridge code must read switches through this class instead of calling
 * {@code Boolean.getBoolean("neofobric....")} or {@code System.getProperty(...)} directly. Keeping the
 * keys, defaults, value kinds, and diagnostic lifetimes in one place makes it possible to list what
 * is active at startup, to test option handling without global state, and to enforce removal of
 * temporary bisection switches before a release. The backward-compatible property names are kept.
 */
public final class BridgeOptions {
    public enum Scope {
        /** Stable behavior switches that are supported in released builds. */
        PRODUCTION,
        /** Development and diagnostic switches; safe to leave in a build but not for normal users. */
        DIAGNOSTIC,
        /** Temporary bisection/test switches that must be removed after the issue is closed. */
        TEMPORARY_DIAGNOSTIC
    }

    public enum Type {
        BOOLEAN,
        BOOLEAN_DEFAULT_TRUE,
        BOOLEAN_UNLESS_FALSE,
        INTEGER,
        STRING
    }

    public enum Option {
        DISABLED("neofobric.disabled", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Run the platform without activating the Fabric bridge (A/B diagnosis)."),
        SELF_CHECK("neofobric.selfCheck", Type.BOOLEAN_UNLESS_FALSE, "true", Scope.DIAGNOSTIC,
                "Run the bridge self-check (only the literal value false disables it)."),
        SELF_CHECK_SERVER_TICKS("neofobric.selfCheckServerTicks", Type.INTEGER, "400", Scope.DIAGNOSTIC,
                "Server ticks observed by the bridge self-check."),
        REGISTRY_PROBE("neofobric.registryProbe", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Print registry lookup probes for diagnosing late registration failures."),
        COMPONENT_PROBE("neofobric.componentProbe", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Print component codec probes for diagnosing custom component types."),
        NO_SCHEMATIC_PROBE("neofobric.noSchematicProbe", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the Create schematic-table upload progress probe."),
        CREATE_PROBE("neofobric.createProbe", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Print Create registry state after registry freeze."),
        SCHEMATIC_TEST("neofobric.schematicTest", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Run the headless schematic upload driver."),
        TRANSFER_PROBE("neofobric.transferProbe", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Run the transfer bridge self-test probe."),
        TRACE_TAGS("neofobric.traceTags", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Trace Fabric tag loading."),
        NO_CLIENT_ENTRYPOINTS("neofobric.noClientEntrypoints", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip Fabric client entrypoints."),
        NO_PREPARE_MOD_INIT("neofobric.noPrepareModInit", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip the mod-initializer preparation hook."),
        DEBUG_TAGS("neofobric.debugTags", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Log detailed Fabric tag diagnostics."),
        NO_COMPONENT_REPLAY("neofobric.noComponentReplay", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip replaying Fabric component registrations into the platform registry."),
        INDIGO_YIELDS_TO_SODIUM("neofobric.indigoYieldsToSodium", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Let Sodium take the renderer slot instead of Indigo."),
        NO_CONFLICT_FILTER("neofobric.noConflictFilter", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable Fabric mixin conflict filtering."),
        TRACE_MIXIN_CLASSES("neofobric.traceMixinClasses", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Log mixin class decisions."),
        SKIP_MIXIN_CLASSES("neofobric.skipMixinClasses", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin class name fragments to skip."),
        REGISTER_ALL_MIXIN_CONFIGS("neofobric.registerAllMixinConfigs", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Register every Fabric mixin config without default skips."),
        NO_DEFAULT_MIXIN_SKIPS("neofobric.noDefaultMixinSkips", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the built-in mixin config skip list."),
        SHELL_ALL_FABRIC_MODS("neofobric.shellAllFabricMods", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Generate platform shell jars for every bridged Fabric mod."),
        SHELL_LANGUAGE_LOADER("neofobric.shellLanguageLoader", Type.STRING, null, Scope.DIAGNOSTIC,
                "Override the language loader written into generated shell jars."),
        DEBUG_CONTINUITY("neofobric.debugContinuity", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Log Continuity CTM patching decisions."),
        CTOR_RETARGET("neofobric.ctorRetarget", Type.STRING, null, Scope.TEMPORARY_DIAGNOSTIC,
                "Comma-separated class fragments for experimental constructor-selector retargeting."),
        NO_HANDLER_EXTENSION("neofobric.noHandlerExtension", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip extending injector handler parameters."),
        NO_HANDLER_FIX("neofobric.noHandlerFix", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip MixinHandlerDescriptorFixer."),
        NO_PATCH_CACHE("neofobric.noPatchCache", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the realigned jar patch cache."),
        NO_ACCESSOR_RENAMES("neofobric.noAccessorRenames", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable colliding accessor/invoker renaming."),
        NO_JAR_PATCHER("neofobric.noJarPatcher", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the Fabric jar patcher pass entirely."),
        SHADE_PLATFORM_COPIES("neofobric.shadePlatformCopies", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Shade platform-namespace copies carried by Fabric jars."),
        KEEP_FABRIC_DEFAULT_FONT("neofobric.keepFabricDefaultFont", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep Fabric resource packs' default font file."),
        KEEP_REGLASS_CREATIVE_MIXIN("neofobric.keepReglassCreativeMixin", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep the Reglass creative mixin config."),
        KEEP_OWO_COMPOUND_TAG_MIXIN("neofobric.keepOwoCompoundTagMixin", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep the Owo compound tag mixin."),
        KEEP_REGISTRY_SYNC_BLOCKS_MIXIN("neofobric.keepRegistrySyncBlocksMixin", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep the registry sync blocks mixin."),
        DEBUG_DROP_NOXESIUM_MIXINS("neofobric.debugDropNoxesiumMixins", Type.STRING, null, Scope.TEMPORARY_DIAGNOSTIC,
                "Comma-separated Noxesium mixin class fragments to drop."),
        KEEP_OWO_FREEZE_HOOKS("neofobric.keepOwoFreezeHooks", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep Owo registry freeze hooks."),
        KEEP_CREATE_WORLD_OPEN_FLOWS_MIXIN("neofobric.keepCreateWorldOpenFlowsMixin", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep the Create world-open flows mixin."),
        NO_TRANSFER_BRIDGE("neofobric.noTransferBridge", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Leave Fabric transfer transactions on Fabric's own stack."),
        NO_DUCK_CAST_GUARD("neofobric.noDuckCastGuard", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the duck-interface cast guard."),
        NEUTRALIZE_ACCESSORS("neofobric.neutralizeAccessors", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Neutralize provided accessor members."),
        NO_IRIS_MOD_PIPELINE_FALLBACK("neofobric.noIrisModPipelineFallback", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the Iris mod-pipeline fallback."),
        INITIALISER_INJECTION_SAFE("neofobric.initialiserInjectionSafe", Type.BOOLEAN_DEFAULT_TRUE, "true", Scope.PRODUCTION,
                "Use SAFE mixin initializer injection mode."),
        NO_CLASS_PATCH("neofobric.noClassPatch", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable class patching in the bootstrap processor."),
        LAYER_PROBE("neofobric.layerProbe", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Log class-layer probes."),
        CODEC_REDIRECT("neofobric.codecRedirect", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Enable the Fabric codec redirect."),
        NO_FREEZE_HOOK("neofobric.noFreezeHook", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the registry freeze hook."),
        NO_FABRIC_MIXINS("neofobric.noFabricMixins", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Do not register Fabric mixin configs."),
        SKIP_MIXIN_CONFIGS("neofobric.skipMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to skip."),
        ONLY_MIXIN_CONFIGS("neofobric.onlyMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to keep exclusively."),
        FORCED_MIXIN_CONFIGS("neofobric.forcedMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to force-register."),
        NO_FORCED_MIXIN_PREPARATION("neofobric.noForcedMixinPreparation", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip forced mixin preparation."),
        NO_CLASS_TWEAKER("neofobric.noClassTweaker", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the Fabric access-widener/class-tweaker processor."),
        INJECT_INTERFACES("neofobric.injectInterfaces", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Inject missing transitive interfaces for class tweakers."),
        UNSHADOW_INTERFACES("neofobric.unshadowInterfaces", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Unshadow interfaces for class tweakers."),
        SUPPRESS_FABRIC_CHANNEL_PACKETS("neofobric.suppressFabricChannelPackets", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Suppress Fabric channel packets."),
        NO_BYTECODE_FALLBACK("neofobric.noBytecodeFallback", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the mixin bytecode fallback."),
        DEBUG_FLUID_TYPES("neofobric.debugFluidTypes", Type.BOOLEAN, "false", Scope.TEMPORARY_DIAGNOSTIC,
                "Log Fabric fluid type diagnostics."),
        KEEP_RENDERING_MIXINS("neofobric.keepRenderingMixins", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Keep rendering-related mixin configs that are skipped by default."),
        DEBUG_SKIP_ENTRYPOINTS("neofobric.debugSkipEntrypoints", Type.STRING, null, Scope.TEMPORARY_DIAGNOSTIC,
                "Comma-separated Fabric mod ids whose entrypoints are skipped.");

        private final String key;
        private final Type type;
        private final String defaultValue;
        private final Scope scope;
        private final String description;

        Option(String key, Type type, String defaultValue, Scope scope, String description) {
            this.key = key;
            this.type = type;
            this.defaultValue = defaultValue;
            this.scope = scope;
            this.description = description;
        }

        public String key() {
            return key;
        }

        public Type type() {
            return type;
        }

        public String defaultValue() {
            return defaultValue;
        }

        public Scope scope() {
            return scope;
        }

        public String description() {
            return description;
        }
    }

    private static final BridgeOptions SYSTEM = new BridgeOptions(System::getProperty);

    private final Function<String, String> lookup;

    public BridgeOptions(Function<String, String> lookup) {
        this.lookup = Objects.requireNonNull(lookup, "lookup");
    }

    public static BridgeOptions system() {
        return SYSTEM;
    }

    public boolean enabled(Option option) {
        Objects.requireNonNull(option, "option");
        var raw = lookup.apply(option.key());
        return switch (option.type()) {
            case BOOLEAN -> raw != null && Boolean.parseBoolean(raw);
            case BOOLEAN_DEFAULT_TRUE -> raw == null || Boolean.parseBoolean(raw);
            case BOOLEAN_UNLESS_FALSE -> !"false".equals(raw);
            default -> throw new IllegalArgumentException(option.key() + " is not a boolean option");
        };
    }

    public int integer(Option option) {
        Objects.requireNonNull(option, "option");
        if (option.type() != Type.INTEGER) {
            throw new IllegalArgumentException(option.key() + " is not an integer option");
        }
        var raw = lookup.apply(option.key());
        if (raw == null) {
            return Integer.parseInt(option.defaultValue());
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return Integer.parseInt(option.defaultValue());
        }
    }

    public String string(Option option) {
        Objects.requireNonNull(option, "option");
        if (option.type() != Type.STRING) {
            throw new IllegalArgumentException(option.key() + " is not a string option");
        }
        var raw = lookup.apply(option.key());
        return raw != null ? raw : option.defaultValue();
    }

    public String string(Option option, String fallback) {
        Objects.requireNonNull(option, "option");
        if (option.type() != Type.STRING) {
            throw new IllegalArgumentException(option.key() + " is not a string option");
        }
        var raw = lookup.apply(option.key());
        return raw != null ? raw : fallback;
    }

    public boolean isSet(Option option) {
        return lookup.apply(Objects.requireNonNull(option, "option").key()) != null;
    }

    /** {@return the options explicitly set in the environment, in declaration order} */
    public List<Option> active() {
        var result = new ArrayList<Option>();
        for (var option : Option.values()) {
            if (isSet(option)) {
                result.add(option);
            }
        }
        return Collections.unmodifiableList(result);
    }

    /** {@return a one-line report of the explicitly set options, including their scope and value} */
    public String summary() {
        var active = active();
        if (active.isEmpty()) {
            return "no neofobric.* options set";
        }
        var builder = new StringBuilder();
        for (var option : active) {
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append(option.key()).append('=').append(lookup.apply(option.key()));
            if (option.scope() == Scope.TEMPORARY_DIAGNOSTIC) {
                builder.append(" [TEMPORARY]");
            } else if (option.scope() == Scope.DIAGNOSTIC) {
                builder.append(" [DIAG]");
            }
        }
        return builder.toString();
    }
}
