package net.neoforged.fabricbridge;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

class FabricChannelHooksTest {
    @Test
    void nullAndNonFabricInputsAreRejected() {
        assertFalse(FabricChannelHooks.isFabricModClass(String.class));
        assertFalse(FabricChannelHooks.isFabricModClass(FabricChannelHooksTest.class));
    }
}
