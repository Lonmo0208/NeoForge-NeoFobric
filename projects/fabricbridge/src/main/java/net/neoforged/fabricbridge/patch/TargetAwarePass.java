package net.neoforged.fabricbridge.patch;

import java.util.function.Function;

/**
 * A bytecode pass that resolves target game classes while transforming a mixin class.
 */
public interface TargetAwarePass {
    String id();

    byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> targetBytecode);
}
