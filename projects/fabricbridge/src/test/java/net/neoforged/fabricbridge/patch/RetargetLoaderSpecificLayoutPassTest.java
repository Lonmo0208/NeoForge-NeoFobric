package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

class RetargetLoaderSpecificLayoutPassTest {
    private static final String FABRIC = "net/caffeinemc/mods/sodium/fabric/block/FabricBlockAccess";
    private static final String NEOFORGE = "net/caffeinemc/mods/sodium/neoforge/block/NeoForgeBlockAccess";

    private static byte[] holder(String fieldDesc) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Holder", null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "field", fieldDesc, null, null));
        return AsmTestSupport.write(node);
    }

    @Test
    void pointsFabricLayoutReferencesAtTheLoadedNeoForgeLayout() {
        var out = RetargetLoaderSpecificLayoutPass.INSTANCE.apply(
                holder("L" + FABRIC + ";"), "test/Holder.class", name -> null);
        assertNotNull(out);
        assertEquals("L" + NEOFORGE + ";", AsmTestSupport.read(out).fields.get(0).desc);
    }

    @Test
    void pointsNeoForgeLayoutReferencesAtTheLoadedFabricLayout() {
        var fabricBuild = holder("L" + FABRIC + ";");
        var out = RetargetLoaderSpecificLayoutPass.INSTANCE.apply(
                holder("L" + NEOFORGE + ";"), "test/Holder.class",
                name -> FABRIC.equals(name) ? fabricBuild : null);
        assertNotNull(out);
        assertEquals("L" + FABRIC + ";", AsmTestSupport.read(out).fields.get(0).desc);
    }

    @Test
    void returnsNullWhenNothingMoves() {
        assertNull(RetargetLoaderSpecificLayoutPass.INSTANCE.apply(holder("Ljava/lang/Object;"), "test/Holder.class", name -> null));
    }
}
