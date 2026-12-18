package net.neoforged.fabricbridge;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

class FabricRegistryHooksTest {
    @Test
    void missingRegistryAttributesReportNotSynced() {
        assertFalse(FabricRegistryHooks.isFabricRegistrySynced(null));
    }
}
