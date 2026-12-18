package net.neoforged.fabricbridge.patch;

/**
 * A stateless bytecode transform that can be applied to one class entry independently.
 *
 * <p>Passes are selected by the class name and bytecode shape, never by the containing jar file
 * name. Implementations must not keep mutable state between invocations. Returning {@code null}
 * means the pass did not apply (the input is unchanged); returning the input array unchanged is
 * also allowed for compatibility with older passes whose no-op path returns its argument.
 */
public interface BytecodePass {
    String id();

    byte[] apply(byte[] classBytes, String entryName);
}
