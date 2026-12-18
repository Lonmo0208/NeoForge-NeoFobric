package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class RedirectFabricModResourceLookupPassTest {
    private static byte[] lookup(boolean withCall) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/Lookup", null, "java/lang/Object", null);
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/util/Enumeration;", null, null);
        if (withCall) {
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader",
                    "getResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", false));
            method.instructions.add(new InsnNode(Opcodes.ARETURN));
        } else {
            method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            method.instructions.add(new InsnNode(Opcodes.ARETURN));
        }
        node.methods.add(method);
        return AsmTestSupport.write(node);
    }

    @Test
    void redirectsClassLoaderResourceLookupsToTheHook() {
        var jar = Path.of("mods/example.jar");
        var out = RedirectFabricModResourceLookupPass.apply(lookup(true), jar);
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        MethodInsnNode call = null;
        var hasPath = false;
        for (var insn = AsmTestSupport.read(out).methods.get(0).instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LdcInsnNode ldc && jar.toString().equals(ldc.cst)) {
                hasPath = true;
            }
            if (insn instanceof MethodInsnNode methodInsn) {
                call = methodInsn;
            }
        }
        org.junit.jupiter.api.Assertions.assertTrue(hasPath);
        assertNotNull(call);
        assertEquals(Opcodes.INVOKESTATIC, call.getOpcode());
        assertEquals("net/neoforged/neoforge/common/FabricResourceHooks", call.owner);
        assertEquals("fabricModResources", call.name);
        assertEquals("(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/String;)Ljava/util/Enumeration;", call.desc);
        assertFalse(call.itf);
    }

    @Test
    void ignoresClassesWithoutTheLookupCall() {
        assertNull(RedirectFabricModResourceLookupPass.apply(lookup(false), Path.of("mods/example.jar")));
    }
}
