package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

class PlatformNamespaceRemapPassTest {
    private static byte[] holder() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Holder", null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "field", "Ltest/Foo;", null, null));
        return AsmTestSupport.write(node);
    }

    @Test
    void remapsReferencesThroughTheShadingTable() {
        var out = PlatformNamespaceRemapPass.apply(holder(), Map.of("test/Foo", "neofobric/shaded/test/Foo"));
        assertNotNull(out);
        assertEquals("Lneofobric/shaded/test/Foo;", AsmTestSupport.read(out).fields.get(0).desc);
    }

    @Test
    void returnsNullForAnEmptyTable() {
        assertNull(PlatformNamespaceRemapPass.apply(holder(), Map.of()));
    }
}
