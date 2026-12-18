package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

class StripListedInjectorHandlersFluidGuardTest {
    private static final String ENTRY =
            "net/fabricmc/fabric/mixin/content/registry/fluid/EntityMixin.class";
    private static final String INTERNAL =
            "net/fabricmc/fabric/mixin/content/registry/fluid/EntityMixin";

    private static byte[] mixinClass() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
        var handler = new MethodNode(Opcodes.ACC_PRIVATE, "checkCustomFluids", "()V", null, null);
        handler.instructions.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(handler);
        return AsmTestSupport.write(node);
    }

    private static Function<String, byte[]> resolver(String interactionFieldDesc) {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/minecraft/world/entity/EntityFluidInteraction",
                null, "java/lang/Object", null);
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "tracker",
                interactionFieldDesc, null, null));
        var bytes = AsmTestSupport.write(node);
        return name -> name.equals("net/minecraft/world/entity/EntityFluidInteraction") ? bytes : null;
    }

    @Test
    void keepsFluidHandlersWhenPlatformKeysFluidInteractionByTag() {
        assertNull(StripListedInjectorHandlersPass.INSTANCE.apply(
                mixinClass(), ENTRY, resolver("Ljava/lang/Object;")));
        assertNull(StripListedInjectorHandlersPass.INSTANCE.apply(mixinClass(), ENTRY));
    }

    @Test
    void stripsFluidHandlersWhenPlatformKeysFluidInteractionByFluidType() {
        var out = StripListedInjectorHandlersPass.INSTANCE.apply(
                mixinClass(), ENTRY, resolver("Lnet/neoforged/neoforge/fluids/FluidType;"));
        assertNotNull(out);
        AsmTestSupport.assertVerifies(out);
        var names = AsmTestSupport.read(out).methods.stream().map(m -> m.name).toList();
        assertFalse(names.contains("checkCustomFluids"));
        assertTrue(names.isEmpty());
    }
}
