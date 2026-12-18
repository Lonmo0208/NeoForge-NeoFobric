package net.neoforged.fabricbridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FabricEventHooksTest {
    @AfterEach
    void clearThreadState() {
        FabricEventHooks.popDestroyAction();
    }

    @Test
    void destroyActionsMatchOnlyTheirPositionAndAreConsumedOnce() {
        var calls = new int[1];
        FabricEventHooks.pushDestroyAction(42L, () -> {
            calls[0]++;
            return true;
        });

        assertTrue(FabricEventHooks.hasDestroyAction(42L));
        assertFalse(FabricEventHooks.hasDestroyAction(41L));
        assertFalse(FabricEventHooks.runDestroyAction(41L));
        assertTrue(FabricEventHooks.hasDestroyAction(42L), "the wrong position must not consume the action");

        assertTrue(FabricEventHooks.runDestroyAction(42L));
        assertTrue(FabricEventHooks.runDestroyAction(42L) == false, "an action runs once");
        assertFalse(FabricEventHooks.hasDestroyAction(42L));
        assertTrue(calls[0] == 1);
    }

    @Test
    void popClearsAndSupplierResultIsReturned() {
        FabricEventHooks.pushDestroyAction(7L, () -> false);
        assertFalse(FabricEventHooks.runDestroyAction(7L));
        assertFalse(FabricEventHooks.hasDestroyAction(7L));

        FabricEventHooks.pushDestroyAction(8L, () -> true);
        FabricEventHooks.popDestroyAction();
        assertFalse(FabricEventHooks.hasDestroyAction(8L));
        assertFalse(FabricEventHooks.runDestroyAction(8L));
    }
}
