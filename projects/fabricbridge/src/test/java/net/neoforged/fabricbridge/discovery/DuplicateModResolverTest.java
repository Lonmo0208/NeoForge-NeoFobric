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
        assertTrue(DuplicateModResolver.compareBuildSuffix("2.0.9+3434d6d95d", "2.0.9+3434d6d902") > 0);
        assertEquals(0, DuplicateModResolver.compareBuildSuffix("2.0.9", "2.0.9"));
        assertTrue(DuplicateModResolver.compareBuildSuffix("2.0.9+b", "2.0.9") > 0);
        assertEquals("1.2.3", DuplicateModResolver.stripBuildSuffix("1.2.3+abc"));
        assertEquals("1.2.3", DuplicateModResolver.stripBuildSuffix("1.2.3"));
    }
}
