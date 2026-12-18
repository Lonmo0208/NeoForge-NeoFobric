package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class StripForeignEnvironmentMembersPassTest {
    private static final String ENV = "Lnet/fabricmc/api/Environment;";

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/EnvClass", null, "java/lang/Object", null);

        var field = new FieldNode(Opcodes.ACC_PRIVATE, "clientField", "I", null, null);
        var fieldAnn = field.visitAnnotation(ENV, true);
        fieldAnn.visitEnum("value", "Lnet/fabricmc/api/EnvType;", "CLIENT");
        fieldAnn.visitEnd();
        node.fields.add(field);

        var clientOnly = new MethodNode(Opcodes.ACC_PRIVATE, "clientOnly", "()V", null, null);
        var methodAnn = clientOnly.visitAnnotation(ENV, true);
        methodAnn.visitEnum("value", "Lnet/fabricmc/api/EnvType;", "CLIENT");
        methodAnn.visitEnd();
        clientOnly.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(clientOnly);

        var common = new MethodNode(Opcodes.ACC_PRIVATE, "common", "()V", null, null);
        common.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(common);
        return AsmTestSupport.write(node);
    }

    @Test
    void stripsMembersDeclaredForTheOtherEnvironment() {
        var out = StripForeignEnvironmentMembersPass.apply(mixinClass(), "test/EnvClass.class", "SERVER");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var stripped = AsmTestSupport.read(out);
        assertTrue(stripped.fields.isEmpty());
        var methodNames = stripped.methods.stream().map(m -> m.name).toList();
        assertFalse(methodNames.contains("clientOnly"));
        assertTrue(methodNames.contains("common"));
    }

    @Test
    void ignoresUnknownEnvironmentAndUnannotatedClasses() {
        assertNull(StripForeignEnvironmentMembersPass.apply(mixinClass(), "test/EnvClass.class", null));
        assertNull(StripForeignEnvironmentMembersPass.apply(mixinClass(), "test/EnvClass.class", "CLIENT"));
    }
}
