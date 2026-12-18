package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class PassPipelineTest {
    private static BytecodePass appending(String id, byte value, boolean apply) {
        return new BytecodePass() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public byte[] apply(byte[] classBytes, String entryName) {
                if (!apply) {
                    return null;
                }
                var next = Arrays.copyOf(classBytes, classBytes.length + 1);
                next[classBytes.length] = value;
                return next;
            }
        };
    }

    private static PassContext context() {
        TargetSession targets = new TargetSession() {
            @Override
            public byte[] apply(String name) {
                return null;
            }

            @Override
            public <T> T memo(String key, Supplier<T> loader) {
                return loader.get();
            }
        };
        return new PassContext(Path.of("test.jar"), targets, Set.of(), Map.of(), Map.of(), "CLIENT",
                bytes -> {},
                bytes -> {},
                (path, bytes) -> {}).forEntry("a.class");
    }

    @Test
    void runsPassesInOrderAndRecordsAppliedIds() {
        var pipeline = PassPipeline.of()
                .with(appending("first", (byte) 1, true))
                .with(appending("skip", (byte) 9, false))
                .with(appending("last", (byte) 2, true));
        var result = pipeline.apply(new byte[] {0}, context());
        assertTrue(result.changed());
        assertArrayEquals(new byte[] {0, 1, 2}, result.bytes());
        assertEquals(List.of("first", "last"), result.applied());
    }

    @Test
    void unchangedWhenNoPassApplies() {
        var result = PassPipeline.of().with(appending("skip", (byte) 1, false)).apply(new byte[] {0}, context());
        assertFalse(result.changed());
        assertArrayEquals(new byte[] {0}, result.bytes());
    }

    @Test
    void adaptsBytecodeAndTargetAwarePassesIntoTheSameChain() {
        BytecodePass plain = appending("plain", (byte) 1, true);
        TargetAwarePass aware = new TargetAwarePass() {
            @Override
            public String id() {
                return "aware";
            }

            @Override
            public byte[] apply(byte[] classBytes, String entryName, java.util.function.Function<String, byte[]> targetBytecode) {
                assertEquals("a.class", entryName);
                assertEquals("a.class", context().entryName());
                var next = Arrays.copyOf(classBytes, classBytes.length + 1);
                next[classBytes.length] = (byte) 2;
                return next;
            }
        };
        var pipeline = PassPipeline.of().with(plain).with(aware);
        assertEquals(List.of("plain", "aware"), pipeline.ids());
        var result = pipeline.apply(new byte[] {0}, context());
        assertArrayEquals(new byte[] {0, 1, 2}, result.bytes());
        assertEquals(List.of("plain", "aware"), result.applied());
    }

    @Test
    void returningTheSameArrayIsTheExplicitNoOpContract() {
        var pass = ClassPass.of("same-array", (bytes, ctx) -> bytes);
        var result = PassPipeline.of(pass).apply(new byte[] {1, 2}, context());
        assertFalse(result.changed());
        assertEquals(List.of(), result.applied());
    }

    @Test
    void stopsWhenAnEntryIsMovedOutOfThePipeline() {
        var pipeline = PassPipeline.of(ClassPass.of("move", (bytes, context) -> {
            context.moveEntry("moved.class");
            return bytes;
        })).with(appending("never", (byte) 7, true));
        var ctx = context();
        var result = pipeline.apply(new byte[] {0}, ctx);
        assertTrue(ctx.entryMoved());
        assertFalse(result.changed());
        assertArrayEquals(new byte[] {0}, result.bytes());
    }
}
