package net.neoforged.fabricbridge.transform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.neoforged.fabricbridge.patch.NoteFabricEnumExtensionsPass;
import net.neoforged.fabricbridge.patch.PassContext;
import net.neoforged.fabricbridge.patch.TargetSession;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class NoteFabricEnumExtensionsPassTest {
    private static byte[] mixinClass(String internalName, String superName, String target) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null, superName, null);
        var annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        var targets = annotation.visitArray("targets");
        targets.visit(null, target);
        targets.visitEnd();
        annotation.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static PassContext context(String entryName, String target, byte[] targetBytes) {
        TargetSession targets = new TargetSession() {
            @Override
            public byte[] apply(String name) {
                return target.equals(name) ? targetBytes : null;
            }

            @Override
            public <T> T memo(String key, Supplier<T> loader) {
                return loader.get();
            }
        };
        return new PassContext(Path.of("test.jar"), targets, Set.of(), Map.of(), Map.of(), "CLIENT",
                bytes -> {}, bytes -> {}, (path, bytes) -> {}).forEntry(entryName);
    }

    @Test
    void notesAnEnumMixinTargetThatExistsInGameContent() {
        var target = "net/example/TargetEnumA";
        var bytes = mixinClass("net/example/EnumMixinA", "java/lang/Enum", target);
        var result = NoteFabricEnumExtensionsPass.INSTANCE.apply(bytes,
                context("net/example/EnumMixinA.class", target, new byte[] {1}));
        assertNull(result, "the pass only records a target; it must not rewrite the class");
        assertTrue(FabricEnumExtensionTargets.contains(target));
    }

    @Test
    void ignoresNonEnumMixinAndMissingTarget() {
        var nonEnumTarget = "net/example/TargetEnumB";
        var nonEnum = mixinClass("net/example/PlainMixinB", "java/lang/Object", nonEnumTarget);
        NoteFabricEnumExtensionsPass.INSTANCE.apply(nonEnum,
                context("net/example/PlainMixinB.class", nonEnumTarget, new byte[] {1}));
        assertFalse(FabricEnumExtensionTargets.contains(nonEnumTarget));

        var missingTarget = "net/example/TargetEnumC";
        var enumMixin = mixinClass("net/example/EnumMixinC", "java/lang/Enum", missingTarget);
        NoteFabricEnumExtensionsPass.INSTANCE.apply(enumMixin,
                context("net/example/EnumMixinC.class", missingTarget, null));
        assertFalse(FabricEnumExtensionTargets.contains(missingTarget));
    }

    @Test
    void malformedOrNonClassBytesAreIgnored() {
        var target = "net/example/TargetEnumD";
        assertNull(NoteFabricEnumExtensionsPass.INSTANCE.apply(new byte[] {1, 2, 3},
                context("net/example/Broken.class", target, new byte[] {1})));
        assertNull(NoteFabricEnumExtensionsPass.INSTANCE.apply(new byte[0],
                context("not-a-class.txt", target, new byte[] {1})));
        assertFalse(FabricEnumExtensionTargets.contains(target));
    }
}
