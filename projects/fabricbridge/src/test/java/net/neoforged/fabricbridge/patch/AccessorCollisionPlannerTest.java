package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class AccessorCollisionPlannerTest {
    private static final String MIXIN_INTERNAL = "net/fabricmc/fabric/mixin/test/AccessorMixin";
    private static final String TARGET = "test/Target";

    private static byte[] targetClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "getThing", "()I", null, null);
        method.instructions.add(new InsnNode(Opcodes.ICONST_1));
        method.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static byte[] mixinInterface() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                MIXIN_INTERNAL, null, "java/lang/Object", null);
        var mixin = node.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", true);
        mixin.visit("value", List.of(Type.getObjectType(TARGET)));
        mixin.visitEnd();
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "getThing", "()I", null, null);
        var accessor = method.visitAnnotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", true);
        accessor.visit("value", "thing");
        accessor.visitEnd();
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    private static Path jarWith(byte[] bytes) throws IOException {
        var dir = Files.createTempDirectory("neofobric-planner-test");
        var jar = dir.resolve("mixin.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry(MIXIN_INTERNAL + ".class"));
            out.write(bytes);
            out.closeEntry();
        }
        return jar;
    }

    @Test
    void plansARenameForAnAccessorCollidingWithTheTarget() throws IOException {
        var jar = jarWith(mixinInterface());
        try {
            var target = targetClass();
            var result = AccessorCollisionPlanner.scan(List.of(jar),
                    name -> TARGET.equals(name) ? target : null);
            assertEquals(Map.of("getThing()I", "neofobric$getThing"), result.get(MIXIN_INTERNAL));
        } finally {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(jar.getParent());
        }
    }

    @Test
    void returnsNoPlanWhenTheTargetDoesNotDeclareTheMember() throws IOException {
        var jar = jarWith(mixinInterface());
        try {
            assertTrue(AccessorCollisionPlanner.scan(List.of(jar), name -> null).isEmpty());
        } finally {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(jar.getParent());
        }
    }
}
