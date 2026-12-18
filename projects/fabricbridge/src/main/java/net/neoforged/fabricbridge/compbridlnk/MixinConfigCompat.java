package net.neoforged.fabricbridge.compbridlnk;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.function.Supplier;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The jar-resource compatibility rules for Fabric mixin configs.
 *
 * <p>This is deliberately outside the generic jar iteration loop in {@code MixinJarPatcher}: the
 * generic loop should not know about specific mods. Rules are keyed by the mixin config entry name
 * (which identifies the owning Fabric module by contract) or by a narrow identified diagnostic; a
 * future rule engine can replace the if-chain without touching the patcher. Multiple rules may touch
 * the same config (owo removes two entries); they are applied sequentially to the current text.
 */
public final class MixinConfigCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(MixinConfigCompat.class);

    public record Generated(String path, byte[] bytes) {}

    public record Result(byte[] replacement, List<Generated> generated) {
        public static final Result NONE = new Result(null, List.of());

        public boolean changed() {
            return replacement != null;
        }
    }

    private MixinConfigCompat() {}

    public static Result patch(String jarFileName, String entryName, Supplier<byte[]> entryReader) {
        return patch(BridgeOptions.system(), jarFileName, entryName, entryReader);
    }

    public static Result patch(BridgeOptions options, String jarFileName, String entryName, Supplier<byte[]> entryReader) {
        if (!entryName.endsWith(".mixins.json")) {
            return Result.NONE;
        }

        byte[] current = null;
        var loaded = false;
        var generated = new ArrayList<Generated>();
        var changed = false;

        if ("fabric-model-loading-api-v1.mixins.json".equals(entryName)) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var text = configText.text;
            if (!text.contains("BridgeModelDiscoveryMixin") && text.contains("\"client\"")) {
                var withEntry = text.replaceFirst("(\"client\"\\s*:\\s*\\[)", "$1\n    \"BridgeModelDiscoveryMixin\",");
                current = withEntry.getBytes(StandardCharsets.UTF_8);
                generated.add(new Generated(ModelDiscoveryCompat.MIXIN_CLASS_PATH, ModelDiscoveryCompat.generateMixin()));
                LOGGER.info("[NeoFobric] Injected BridgeModelDiscoveryMixin into {}", jarFileName);
                changed = true;
            }
        }

        if ("reglass.mixins.json".equals(entryName)
                && !options.enabled(BridgeOptions.Option.KEEP_REGLASS_CREATIVE_MIXIN)) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var filtered = configText.text.replaceAll(
                    "(?m)^\\s*\"client\\.CreativeModeInventoryScreenMixin\"\\s*,?\\s*\\r?\\n", "");
            if (!filtered.equals(configText.text)) {
                current = filtered.getBytes(StandardCharsets.UTF_8);
                LOGGER.info("[NeoFobric] Skipped Reglass's creative-screen mixin so NeoForge's paged creative tabs keep working");
                changed = true;
            }
        }

        if ("owo.mixins.json".equals(entryName)) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var text = configText.text;
            if (!options.enabled(BridgeOptions.Option.KEEP_OWO_COMPOUND_TAG_MIXIN)) {
                var filtered = text.replaceAll(
                        "(?m)^\\s*\"serialization\\.CompoundTagMixin\"\\s*,?\\s*\\r?\\n", "");
                if (!filtered.equals(text)) {
                    text = filtered;
                    current = text.getBytes(StandardCharsets.UTF_8);
                    LOGGER.info("[NeoFobric] Handed owo's CompoundTagMixin to the class tweaker; Mixin cannot reach CompoundTag this early");
                    changed = true;
                }
            }
            if (!options.enabled(BridgeOptions.Option.KEEP_OWO_FREEZE_HOOKS)) {
                var filtered = text.replaceAll("(?m)^\\s*\"MinecraftMixin\"\\s*,?\\s*\\r?\\n", "");
                if (!filtered.equals(text)) {
                    text = filtered;
                    current = text.getBytes(StandardCharsets.UTF_8);
                    LOGGER.info("[NeoFobric] Dropped owo's MinecraftMixin - its clientFreezeHooks group anchors"
                            + " on loader Hooks.startClient calls that never run here, and its unmet min=1"
                            + " group makes any later Minecraft mixin fatal");
                    changed = true;
                }
            }
        }

        if ("fabric-registry-sync-v0.mixins.json".equals(entryName)
                && !options.enabled(BridgeOptions.Option.KEEP_REGISTRY_SYNC_BLOCKS_MIXIN)) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var filtered = configText.text.replaceAll("(?m)^\\s*\"BlocksMixin\"\\s*,?\\s*\\r?\\n", "");
            if (!filtered.equals(configText.text)) {
                current = filtered.getBytes(StandardCharsets.UTF_8);
                LOGGER.info("[NeoFobric] Skipped fabric-registry-sync's BlocksMixin - its per-entry block"
                        + " state cache rebuild fires mid-NeoForge-registration; NeoForge's own onBake"
                        + " callback builds those caches once registration is complete");
                changed = true;
            }
        }

        // TEMPORARY DIAGNOSTIC (not for release): -Dneofobric.debugDropNoxesiumMixins=entry,entry
        // strips listed mixin entries from the noxesium and adventure mixin configs so the chunk-load
        // stall can be bisected to a single mixin. Runs before the client/server sections are folded,
        // so both sections are scanned. Entries match the config's short class name with or without
        // its sub-package path.
        var debugDropNoxesium = options.string(BridgeOptions.Option.DEBUG_DROP_NOXESIUM_MIXINS);
        var isNoxesiumJar = jarFileName.startsWith("noxesium-");
        var isAdventureJar = jarFileName.startsWith("adventure-platform-");
        if ((isNoxesiumJar || isAdventureJar) && debugDropNoxesium != null && !debugDropNoxesium.isBlank()) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var drop = new HashSet<>(Arrays.asList(debugDropNoxesium.split(",")));
            var sb = new StringBuilder();
            var droppedCount = 0;
            for (var configLine : configText.text.split("\n", -1)) {
                var stripped = configLine.strip();
                var shortName = stripped.replaceAll("\"", "").replaceFirst(",$", "");
                var leaf = shortName.contains(".") ? shortName.substring(shortName.lastIndexOf('.') + 1) : shortName;
                var leafInner = leaf.contains("$") ? leaf.substring(0, leaf.indexOf('$')) : leaf;
                var matched = drop.contains(shortName) || drop.contains(leaf) || drop.contains(leafInner);
                if (matched) {
                    droppedCount++;
                } else {
                    sb.append(configLine).append('\n');
                }
            }
            LOGGER.info("[NeoFobric][DIAG] {} {}: dropped {} mixin entr(y/ies)",
                    jarFileName, entryName, droppedCount);
            current = sb.toString().getBytes(StandardCharsets.UTF_8);
            changed = true;
        }

        if (CreateCompat.handlesMixinConfig(entryName)) {
            var configText = text(current, loaded, entryReader);
            current = configText.bytes;
            loaded = true;
            var rewritten = configText.text;
            var partialModel = false;
            var withEntry = CreateCompat.addPartialModelMixin(rewritten);
            if (withEntry != null) {
                rewritten = withEntry;
                partialModel = true;
            }
            if (!options.enabled(BridgeOptions.Option.KEEP_CREATE_WORLD_OPEN_FLOWS_MIXIN)) {
                var withoutWorldgen = CreateCompat.withoutWorldOpenFlowsMixin(rewritten);
                if (withoutWorldgen != null) {
                    rewritten = withoutWorldgen;
                    LOGGER.info("[NeoFobric] Skipped Create's WorldOpenFlows worldgen mixin - NeoForge's"
                            + " registry does not carry LevelStem when it runs, so it would NPE before the"
                            + " world loads (Create's ore features are left out)");
                }
            }
            if (!rewritten.equals(configText.text)) {
                current = rewritten.getBytes(StandardCharsets.UTF_8);
                changed = true;
            }
            if (partialModel) {
                generated.add(new Generated(CreateCompat.PARTIAL_MODEL_MIXIN_CLASS,
                        CreateCompat.generatePartialModelDiscoveryMixin()));
                LOGGER.info("[NeoFobric] Injected BridgeCreatePartialModelMixin into {}", jarFileName);
            }
        }

        return changed ? new Result(current, List.copyOf(generated)) : Result.NONE;
    }

    private record LoadedText(byte[] bytes, String text) {}

    private static LoadedText text(byte[] current, boolean loaded, Supplier<byte[]> reader) {
        var bytes = loaded && current != null ? current : reader.get();
        return new LoadedText(bytes, new String(bytes, StandardCharsets.UTF_8));
    }
}
