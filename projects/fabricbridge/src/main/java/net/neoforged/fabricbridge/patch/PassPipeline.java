package net.neoforged.fabricbridge.patch;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Runs an ordered list of {@link BytecodePass} instances over one class entry. */
public final class PassPipeline {
    private final List<BytecodePass> passes;

    private PassPipeline(List<BytecodePass> passes) {
        this.passes = List.copyOf(passes);
    }

    public static PassPipeline of(BytecodePass... passes) {
        return new PassPipeline(List.of(passes));
    }

    public PassPipeline with(BytecodePass pass) {
        var all = new ArrayList<>(passes);
        all.add(Objects.requireNonNull(pass, "pass"));
        return new PassPipeline(all);
    }

    public List<BytecodePass> passes() {
        return passes;
    }

    public Result apply(byte[] classBytes, String entryName) {
        var current = classBytes;
        var applied = new ArrayList<String>();
        for (var pass : passes) {
            var next = pass.apply(current, entryName);
            if (next == null || next == current) {
                continue;
            }
            current = next;
            applied.add(pass.id());
        }
        return new Result(current, applied);
    }

    public record Result(byte[] bytes, List<String> applied) {
        public boolean changed() {
            return !applied.isEmpty();
        }
    }
}
