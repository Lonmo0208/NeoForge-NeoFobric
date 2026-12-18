package net.neoforged.fabricbridge.patch;

import java.util.Objects;

/**
 * A single class transformation stage that receives the unified {@link PassContext}.
 *
 * <p>{@link BytecodePass} and {@link TargetAwarePass} remain the shape of the existing pass
 * implementations; {@link #bytecode(BytecodePass)} and {@link #targetAware(TargetAwarePass)} adapt
 * them so the pipeline can run every pass through one ordered chain.
 */
public interface ClassPass {
    String id();

    /**
     * Applies this pass to one class entry.
     *
     * @return the transformed bytes, or {@code null} or the exact input array when nothing changed.
     *         Returning the input array unchanged is the explicit no-op contract; any change must
     *         return a new array.
     */
    byte[] apply(byte[] classBytes, PassContext context);

    static ClassPass of(String id, Transform transform) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(transform, "transform");
        return new ClassPass() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public byte[] apply(byte[] classBytes, PassContext context) {
                return transform.apply(classBytes, context);
            }
        };
    }

    static ClassPass bytecode(BytecodePass pass) {
        Objects.requireNonNull(pass, "pass");
        return of(pass.id(), (classBytes, context) -> pass.apply(classBytes, context.entryName()));
    }

    static ClassPass targetAware(TargetAwarePass pass) {
        Objects.requireNonNull(pass, "pass");
        return of(pass.id(), (classBytes, context) -> pass.apply(classBytes, context.entryName(), context.targets()));
    }

    @FunctionalInterface
    interface Transform {
        byte[] apply(byte[] classBytes, PassContext context);
    }
}
