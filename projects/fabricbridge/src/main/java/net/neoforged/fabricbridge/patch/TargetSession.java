package net.neoforged.fabricbridge.patch;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Target bytecode resolution plus per-pass memoization for passes that need to derive data from
 * the target classes more than once.
 */
public interface TargetSession extends Function<String, byte[]> {
    /** Computes or returns the value cached for {@code key} for this pass. */
    <T> T memo(String key, Supplier<T> loader);
}
