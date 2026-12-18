package net.neoforged.fabricbridge.patch;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Runs an ordered list of {@link ClassPass} instances over one class entry.
 *
 * <p>Every pass sees the same {@link PassContext}. Passing {@link BytecodePass} or
 * {@link TargetAwarePass} to {@link #with(BytecodePass)} / {@link #with(TargetAwarePass)} adapts
 * the older interfaces into the context-aware chain.
 */
public final class PassPipeline {
    private final List<ClassPass> passes;

    private PassPipeline(List<ClassPass> passes) {
        this.passes = List.copyOf(passes);
    }

    public static PassPipeline of(ClassPass... passes) {
        return new PassPipeline(List.of(passes));
    }

    public PassPipeline with(ClassPass pass) {
        var all = new ArrayList<>(passes);
        all.add(Objects.requireNonNull(pass, "pass"));
        return new PassPipeline(all);
    }

    public PassPipeline with(BytecodePass pass) {
        return with(ClassPass.bytecode(pass));
    }

    public PassPipeline with(TargetAwarePass pass) {
        return with(ClassPass.targetAware(pass));
    }

    public List<ClassPass> passes() {
        return passes;
    }

    public List<String> ids() {
        return passes.stream().map(ClassPass::id).toList();
    }

    /**
     * Runs every pass in order until one moves the entry. A pass reports no change by returning
     * {@code null} or the exact input array; such passes are skipped and not listed in {@link Result#applied()}.
     */
    public Result apply(byte[] classBytes, PassContext context) {
        Objects.requireNonNull(context, "context");
        var current = classBytes;
        var applied = new ArrayList<String>();
        for (var pass : passes) {
            if (context.entryMoved()) {
                break;
            }
            var next = pass.apply(current, context);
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
