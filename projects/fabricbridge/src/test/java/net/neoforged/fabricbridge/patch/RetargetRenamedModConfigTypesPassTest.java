package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetRenamedModConfigTypesPassTest {
    private static final String OWNER = "net/neoforged/fml/config/ModConfig$Type";
    private static final String DESC = "L" + OWNER + ";";

    private static byte[] references(String... fields) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/ConfigUser", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "read", "()V", null, null);
        for (var field : fields) {
            method.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, OWNER, field, DESC));
            method.instructions.add(new InsnNode(Opcodes.POP));
        }
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void renamesTheOldModConfigTypeConstants() {
        var out = RetargetRenamedModConfigTypesPass.INSTANCE.apply(
                references("COMMON", "SERVER", "OTHER"), "test/Any.class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var names = new java.util.ArrayList<String>();
        for (var insn : AsmTestSupport.read(out).methods.get(0).instructions) {
            if (insn instanceof FieldInsnNode field) {
                names.add(field.name);
            }
        }
        assertEquals(java.util.List.of("LOCAL", "SYNCED", "OTHER"), names);
    }

    @Test
    void ignoresClassesWithoutTheOldConstants() {
        assertNull(RetargetRenamedModConfigTypesPass.INSTANCE.apply(references("OTHER"), "test/Any.class"));
    }
}
