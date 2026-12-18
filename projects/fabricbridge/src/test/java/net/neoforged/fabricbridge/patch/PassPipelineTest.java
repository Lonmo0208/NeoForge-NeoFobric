package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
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

    @Test
    void runsPassesInOrderAndRecordsAppliedIds() {
        var pipeline = PassPipeline.of(appending("first", (byte) 1, true))
                .with(appending("skip", (byte) 9, false))
                .with(appending("last", (byte) 2, true));
        var result = pipeline.apply(new byte[] {0}, "a.class");
        assertTrue(result.changed());
        assertArrayEquals(new byte[] {0, 1, 2}, result.bytes());
        assertEquals(java.util.List.of("first", "last"), result.applied());
    }

    @Test
    void unchangedWhenNoPassApplies() {
        var result = PassPipeline.of(appending("skip", (byte) 1, false)).apply(new byte[] {0}, "a.class");
        assertFalse(result.changed());
        assertArrayEquals(new byte[] {0}, result.bytes());
    }
}
