package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class RetargetMovedEntityTypeConstantsPassTest {
    private static final String OLD_OWNER = "net/minecraft/world/entity/EntityType";
    private static final String NEW_OWNER = "net/minecraft/world/entity/EntityTypes";
    private static final String FIELD_DESC = "Lnet/minecraft/world/entity/EntityType;";

    private static byte[] entityTypes() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, NEW_OWNER, null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "FALLING_BLOCK", FIELD_DESC, null, null));
        return AsmTestSupport.write(node);
    }

    private static byte[] holder(String field) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Holder", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "read", "()V", null, null);
        method.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, OLD_OWNER, field, FIELD_DESC));
        method.instructions.add(new InsnNode(Opcodes.POP));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void movesReferencesToConstantsTheNewOwnerDeclares() {
        var types = entityTypes();
        var out = RetargetMovedEntityTypeConstantsPass.INSTANCE.apply(
                holder("FALLING_BLOCK"), "test/Holder.class", name -> NEW_OWNER.equals(name) ? types : null);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var field = (FieldInsnNode) AsmTestSupport.read(out).methods.get(0).instructions.getFirst();
        assertEquals(NEW_OWNER, field.owner);
        assertEquals("FALLING_BLOCK", field.name);
    }

    @Test
    void leavesUnknownConstantsAlone() {
        var types = entityTypes();
        assertNull(RetargetMovedEntityTypeConstantsPass.INSTANCE.apply(
                holder("OTHER"), "test/Holder.class", name -> NEW_OWNER.equals(name) ? types : null));
        assertNull(RetargetMovedEntityTypeConstantsPass.INSTANCE.apply(
                holder("FALLING_BLOCK"), "test/Holder.class", name -> null));
    }
}
