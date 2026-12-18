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
 * keys, defaults, value kinds, and scopes in one place makes it possible to list what is active at
 * startup and to test option handling without global state. The backward-compatible property names are kept.
 */
public final class BridgeOptions {
    public enum Scope {
        /** Stable behavior switches that are supported in released builds. */
        PRODUCTION,
        /** Compatibility switches for mods that expect a different loader or platform shape. */
        COMPAT,
        /** Functional bridge switches that change how a feature is implemented. */
        BEHAVIOUR,
        /** A/B and diagnostic switches; safe to leave in a build but not for normal users. */
        DIAGNOSTIC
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
        NO_SCHEMATIC_PROBE("neofobric.noSchematicProbe", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the Create schematic-table upload progress probe."),
        TRACE_TAGS("neofobric.traceTags", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Trace Fabric tag loading."),
        NO_CLIENT_ENTRYPOINTS("neofobric.noClientEntrypoints", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip Fabric client entrypoints."),
        NO_PREPARE_MOD_INIT("neofobric.noPrepareModInit", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Skip the mod-initializer preparation hook."),
        NO_COMPONENT_REPLAY("neofobric.noComponentReplay", Type.BOOLEAN, "false", Scope.COMPAT,
                "Skip replaying Fabric component registrations into the platform registry."),
        INDIGO_YIELDS_TO_SODIUM("neofobric.indigoYieldsToSodium", Type.BOOLEAN, "false", Scope.COMPAT,
                "Let Sodium take the renderer slot instead of Indigo."),
        NO_CONFLICT_FILTER("neofobric.noConflictFilter", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable Fabric mixin conflict filtering."),
        TRACE_MIXIN_CLASSES("neofobric.traceMixinClasses", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Log mixin class decisions."),
        SKIP_MIXIN_CLASSES("neofobric.skipMixinClasses", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin class name fragments to skip."),
        REGISTER_ALL_MIXIN_CONFIGS("neofobric.registerAllMixinConfigs", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Register every Fabric mixin config without default skips."),
        NO_DEFAULT_MIXIN_SKIPS("neofobric.noDefaultMixinSkips", Type.BOOLEAN, "false", Scope.DIAGNOSTIC,
                "Disable the built-in mixin config skip list."),
        SHELL_ALL_FABRIC_MODS("neofobric.shellAllFabricMods", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Generate platform shell jars for every bridged Fabric mod."),
        SHELL_LANGUAGE_LOADER("neofobric.shellLanguageLoader", Type.STRING, null, Scope.BEHAVIOUR,
                "Override the language loader written into generated shell jars."),
        NO_HANDLER_EXTENSION("neofobric.noHandlerExtension", Type.BOOLEAN, "false", Scope.COMPAT,
                "Skip extending injector handler parameters."),
        NO_HANDLER_FIX("neofobric.noHandlerFix", Type.BOOLEAN, "false", Scope.COMPAT,
                "Skip MixinHandlerDescriptorFixer."),
        NO_PATCH_CACHE("neofobric.noPatchCache", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Disable the realigned jar patch cache."),
        NO_ACCESSOR_RENAMES("neofobric.noAccessorRenames", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable colliding accessor/invoker renaming."),
        NO_JAR_PATCHER("neofobric.noJarPatcher", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Disable the Fabric jar patcher pass entirely."),
        SHADE_PLATFORM_COPIES("neofobric.shadePlatformCopies", Type.BOOLEAN, "false", Scope.COMPAT,
                "Shade platform-namespace copies carried by Fabric jars."),
        KEEP_FABRIC_DEFAULT_FONT("neofobric.keepFabricDefaultFont", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep Fabric resource packs' default font file."),
        KEEP_REGLASS_CREATIVE_MIXIN("neofobric.keepReglassCreativeMixin", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep the Reglass creative mixin config."),
        KEEP_OWO_COMPOUND_TAG_MIXIN("neofobric.keepOwoCompoundTagMixin", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep the Owo compound tag mixin."),
        KEEP_REGISTRY_SYNC_BLOCKS_MIXIN("neofobric.keepRegistrySyncBlocksMixin", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep the registry sync blocks mixin."),
        KEEP_OWO_FREEZE_HOOKS("neofobric.keepOwoFreezeHooks", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep Owo registry freeze hooks."),
        KEEP_CREATE_WORLD_OPEN_FLOWS_MIXIN("neofobric.keepCreateWorldOpenFlowsMixin", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep the Create world-open flows mixin."),
        NO_TRANSFER_BRIDGE("neofobric.noTransferBridge", Type.BOOLEAN, "false", Scope.COMPAT,
                "Leave Fabric transfer transactions on Fabric's own stack."),
        NO_DUCK_CAST_GUARD("neofobric.noDuckCastGuard", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable the duck-interface cast guard."),
        NEUTRALIZE_ACCESSORS("neofobric.neutralizeAccessors", Type.BOOLEAN, "false", Scope.COMPAT,
                "Neutralize provided accessor members."),
        NO_IRIS_MOD_PIPELINE_FALLBACK("neofobric.noIrisModPipelineFallback", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable the Iris mod-pipeline fallback."),
        INITIALISER_INJECTION_SAFE("neofobric.initialiserInjectionSafe", Type.BOOLEAN_DEFAULT_TRUE, "true", Scope.PRODUCTION,
                "Use SAFE mixin initializer injection mode."),
        NO_CLASS_PATCH("neofobric.noClassPatch", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Disable class patching in the bootstrap processor."),
        CODEC_REDIRECT("neofobric.codecRedirect", Type.BOOLEAN, "false", Scope.COMPAT,
                "Enable the Fabric codec redirect."),
        NO_FREEZE_HOOK("neofobric.noFreezeHook", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable the registry freeze hook."),
        NO_FABRIC_MIXINS("neofobric.noFabricMixins", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Do not register Fabric mixin configs."),
        SKIP_MIXIN_CONFIGS("neofobric.skipMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to skip."),
        ONLY_MIXIN_CONFIGS("neofobric.onlyMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to keep exclusively."),
        FORCED_MIXIN_CONFIGS("neofobric.forcedMixinConfigs", Type.STRING, null, Scope.DIAGNOSTIC,
                "Comma-separated mixin config names to force-register."),
        NO_FORCED_MIXIN_PREPARATION("neofobric.noForcedMixinPreparation", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Skip forced mixin preparation."),
        NO_CLASS_TWEAKER("neofobric.noClassTweaker", Type.BOOLEAN, "false", Scope.BEHAVIOUR,
                "Disable the Fabric access-widener/class-tweaker processor."),
        INJECT_INTERFACES("neofobric.injectInterfaces", Type.BOOLEAN, "false", Scope.COMPAT,
                "Inject missing transitive interfaces for class tweakers."),
        UNSHADOW_INTERFACES("neofobric.unshadowInterfaces", Type.BOOLEAN, "false", Scope.COMPAT,
                "Unshadow interfaces for class tweakers."),
        SUPPRESS_FABRIC_CHANNEL_PACKETS("neofobric.suppressFabricChannelPackets", Type.BOOLEAN, "false", Scope.COMPAT,
                "Suppress Fabric channel packets."),
        NO_BYTECODE_FALLBACK("neofobric.noBytecodeFallback", Type.BOOLEAN, "false", Scope.COMPAT,
                "Disable the mixin bytecode fallback."),
        KEEP_RENDERING_MIXINS("neofobric.keepRenderingMixins", Type.BOOLEAN, "false", Scope.COMPAT,
                "Keep rendering-related mixin configs that are skipped by default.");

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
            switch (option.scope()) {
                case COMPAT -> builder.append(" [COMPAT]");
                case BEHAVIOUR -> builder.append(" [BEHAVIOUR]");
                case DIAGNOSTIC -> builder.append(" [DIAG]");
                case PRODUCTION -> {
                }
            }
        }
        return builder.toString();
    }
}
