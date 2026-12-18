package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;

class FrameTypeStubPlannerTest {
    private static byte[] classWithFrames() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/FrameUser", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        method.instructions.add(new LabelNode());
        method.instructions.add(new FrameNode(Opcodes.F_FULL, 3,
                new Object[] {"test/Existing", "[I", "test/Missing"}, 0, null));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void collectsInternalFrameTypeNamesAndSkipsArrays() {
        var found = new HashSet<String>();
        FrameTypeStubPlanner.collectFrameTypes(classWithFrames(), found);
        assertTrue(found.contains("test/Existing"));
        assertTrue(found.contains("test/Missing"));
        assertFalse(found.contains("[I"));
    }
}
