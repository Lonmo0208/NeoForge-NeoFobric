package net.neoforged.fabricbridge.patch;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Per-entry context handed to every {@link ClassPass}.
 *
 * <p>The context carries the jar-level state a pass may need (the jar path, target bytecode
 * resolver, jar interfaces, accessor renames, platform shading plan, environment) and the
 * per-entry name. Side-effect helpers let discovery-level orchestration collect access-scan
 * inputs, frame type references and generated entries without the passes knowing where those
 * collections live.
 */
public final class PassContext {
    private final Path jarPath;
    private final TargetSession targets;
    private final Set<String> jarInterfaces;
    private final Map<String, Map<String, String>> accessorRenames;
    private final Map<String, String> platformShading;
    private final String environmentName;
    private final Consumer<byte[]> accessClassSink;
    private final Consumer<byte[]> frameTypeSink;
    private final BiConsumer<String, byte[]> generatedEntrySink;
    private String entryName;
    private boolean entryMoved;
    private boolean entryAborted;

    public PassContext(Path jarPath, TargetSession targets, Set<String> jarInterfaces,
            Map<String, Map<String, String>> accessorRenames, Map<String, String> platformShading,
            String environmentName, Consumer<byte[]> accessClassSink, Consumer<byte[]> frameTypeSink,
            BiConsumer<String, byte[]> generatedEntrySink) {
        this.jarPath = jarPath;
        this.targets = targets;
        this.jarInterfaces = jarInterfaces;
        this.accessorRenames = accessorRenames;
        this.platformShading = platformShading;
        this.environmentName = environmentName;
        this.accessClassSink = accessClassSink;
        this.frameTypeSink = frameTypeSink;
        this.generatedEntrySink = generatedEntrySink;
    }

    private PassContext(PassContext base, String entryName) {
        this.jarPath = base.jarPath;
        this.targets = base.targets;
        this.jarInterfaces = base.jarInterfaces;
        this.accessorRenames = base.accessorRenames;
        this.platformShading = base.platformShading;
        this.environmentName = base.environmentName;
        this.accessClassSink = base.accessClassSink;
        this.frameTypeSink = base.frameTypeSink;
        this.generatedEntrySink = base.generatedEntrySink;
        this.entryName = entryName;
    }

    /** Returns a per-entry view sharing all jar-level state. */
    public PassContext forEntry(String entryName) {
        return new PassContext(this, entryName);
    }

    public Path jarPath() {
        return jarPath;
    }

    public String jarName() {
        return jarPath.getFileName().toString();
    }

    public String entryName() {
        return entryName;
    }

    public TargetSession targets() {
        return targets;
    }

    public Set<String> jarInterfaces() {
        return jarInterfaces;
    }

    public Map<String, Map<String, String>> accessorRenames() {
        return accessorRenames;
    }

    public Map<String, String> platformShading() {
        return platformShading;
    }

    public String environmentName() {
        return environmentName;
    }

    /** Moves the entry to a new jar path and aborts the remaining passes for it. */
    public void moveEntry(String newEntryName) {
        this.entryName = newEntryName;
        this.entryMoved = true;
        this.entryAborted = true;
    }

    public boolean entryMoved() {
        return entryMoved;
    }

    public void abortEntry() {
        this.entryAborted = true;
    }

    public boolean entryAborted() {
        return entryAborted;
    }

    public void recordAccessClass(byte[] classBytes) {
        accessClassSink.accept(classBytes);
    }

    public void collectFrameTypes(byte[] classBytes) {
        frameTypeSink.accept(classBytes);
    }

    public void addGeneratedEntry(String path, byte[] bytes) {
        generatedEntrySink.accept(path, bytes);
    }
}
