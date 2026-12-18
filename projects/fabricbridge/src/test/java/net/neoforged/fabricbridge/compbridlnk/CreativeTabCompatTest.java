package net.neoforged.fabricbridge.compbridlnk;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.neoforged.fabricbridge.patch.AsmTestSupport;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

class CreativeTabCompatTest {
    private static final String API =
            "net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen";

    private static byte[] apiInterface() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                API, null, "java/lang/Object", null);
        var page = new MethodNode(Opcodes.ACC_PUBLIC, "getCurrentPage", "()I", null, null);
        page.instructions.add(new InsnNode(Opcodes.ICONST_0));
        page.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(page);
        var tabs = new MethodNode(Opcodes.ACC_PUBLIC, "getTabsOnPage", "(I)Ljava/util/List;", null, null);
        tabs.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        tabs.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(tabs);
        return AsmTestSupport.write(node);
    }

    @Test
    void rewritesInterfaceBodiesToDelegateToTheNeoForgeScreen() {
        var out = CreativeTabCompat.bridgeApi(apiInterface(), API + ".class");
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var node = AsmTestSupport.read(out);
        var page = node.methods.stream().filter(m -> m.name.equals("getCurrentPage")).findFirst().orElseThrow();
        var insns = page.instructions.toArray();
        assertTrue(insns[0] instanceof org.objectweb.asm.tree.VarInsnNode v && v.getOpcode() == Opcodes.ALOAD);
        assertTrue(insns[1] instanceof TypeInsnNode cast
                && cast.getOpcode() == Opcodes.CHECKCAST
                && cast.desc.equals("net/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen"));
        assertTrue(insns[2] instanceof MethodInsnNode call
                && call.name.equals("getCreativeTabPageIndex")
                && call.owner.equals("net/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen"));
    }

    @Test
    void ignoresOtherClasses() {
        assertNull(CreativeTabCompat.bridgeApi(apiInterface(), "net/example/Other.class"));
    }
}
