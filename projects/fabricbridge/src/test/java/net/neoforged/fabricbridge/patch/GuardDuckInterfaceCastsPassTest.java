package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

class GuardDuckInterfaceCastsPassTest {
    private static byte[] castClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Cast", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "cast", "(Ljava/lang/Object;)V", null, null);
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, "test/Duck"));
        method.instructions.add(new InsnNode(Opcodes.POP));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void wrapsDuckInterfaceCastsInAnExitHandler() {
        var out = GuardDuckInterfaceCastsPass.apply(castClass(), "test/Cast.class", Set.of("test/Duck"));
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var method = AsmTestSupport.read(out).methods.get(0);
        assertFalse(method.tryCatchBlocks.isEmpty());
    }

    @Test
    void ignoresEmptyInterfaceSetsAndClassesWithoutMatchingCasts() {
        assertNull(GuardDuckInterfaceCastsPass.apply(castClass(), "test/Cast.class", Set.of()));
        assertNull(GuardDuckInterfaceCastsPass.apply(castClass(), "test/Cast.class", Set.of("test/Other")));
    }
}
