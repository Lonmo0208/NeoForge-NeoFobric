package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DuplicateModResolverTest {
    @Test
    void comparesDottedNumericVersionsNumerically() {
        assertTrue(DuplicateModResolver.compareModuleVersions("1.2.10", "1.2.9") > 0);
        assertTrue(DuplicateModResolver.compareModuleVersions("2.0", "1.99.99") > 0);
        assertEquals(0, DuplicateModResolver.compareModuleVersions("1.2.3", "1.2.3"));
        assertEquals(0, DuplicateModResolver.compareModuleVersions("1.2.3+build1", "1.2.3+build2"));
    }

    @Test
    void placeholderVersionsSortBelowRealVersions() {
        assertTrue(DuplicateModResolver.compareModuleVersions("unspecified", "1.0") < 0);
        assertTrue(DuplicateModResolver.compareModuleVersions("1.0", "unspecified") > 0);
        assertTrue(DuplicateModResolver.compareModuleVersions("", "0.0.1") < 0);
        assertEquals(0, DuplicateModResolver.compareModuleVersions("unspecified", "unspecified"));
    }

    @Test
    void buildSuffixBreaksTiesOnlyAfterBaseVersion() {
        assertEquals("1.2.3", DuplicateModResolver.stripBuildSuffix("1.2.3+abc"));
        assertEquals("1.2.3", DuplicateModResolver.stripBuildSuffix("1.2.3"));
    }
}
