package net.neoforged.fabricbridge.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

class TargetResolverSessionCacheTest {
    @Test
    void modSetStampIsScopedToTheResolversJars() throws IOException {
        var dir = Files.createTempDirectory("neofobric-resolver-test");
        var one = Files.write(dir.resolve("one.jar"), new byte[] {1});
        var two = Files.write(dir.resolve("two.jar"), new byte[] {1, 2});
        try (var a = new MixinJarPatcher.TargetResolver(List.of(), List.of(one));
                var b = new MixinJarPatcher.TargetResolver(List.of(), List.of(two))) {
            var first = a.modSetStamp();
            assertEquals(first, a.modSetStamp());
            assertTrue(first.contains("one.jar"));
            assertFalse(first.contains("two.jar"));
            assertTrue(b.modSetStamp().contains("two.jar"));
        } finally {
            Files.deleteIfExists(one);
            Files.deleteIfExists(two);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void memoCachesValuesForTheResolversLifetime() throws IOException {
        try (var resolver = new MixinJarPatcher.TargetResolver(List.of(), List.of())) {
            var loads = new int[1];
            var first = resolver.memo("test", () -> {
                loads[0]++;
                return "first";
            });
            var second = resolver.memo("test", () -> {
                loads[0]++;
                return "second";
            });
            assertEquals("first", first);
            assertEquals("first", second);
            assertEquals(1, loads[0]);
        }
    }
}
