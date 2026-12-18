package net.neoforged.fabricbridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class FabricRegistryHooksTest {
    @Test
    void missingRegistryAttributesReportNotSynced() {
        assertFalse(FabricRegistryHooks.isFabricRegistrySynced(null));
        assertNull(FabricRegistryHooks.fabricRegistryAttributes());
    }

    @Test
    void missingGameRuntimeDegradesWithoutThrowing() {
        assertDoesNotThrow(FabricRegistryHooks::reopenRootRegistryForEntrypoints);
        assertDoesNotThrow(FabricRegistryHooks::dropUnregisteredIntrusiveHolders);
        assertDoesNotThrow(FabricRegistryHooks::ensureFabricBiomeModifierRegistry);
    }
}
