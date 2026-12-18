package net.neoforged.fabricbridge.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.neoforged.fabricbridge.patch.AsmTestSupport;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Covers the small descriptor and synthesis helpers extracted from the class tweaker processor. */
class FabricDuckInterfaceSupportTest {
    @Test
    void stripsGenericSuffixesAndInfersGetterDescriptors() {
        assertEquals("net/fabricmc/fabric/api/datagen/v1/provider/FabricTagAppender",
                FabricDuckInterfaceSupport.stripGenerics(
                        "net/fabricmc/fabric/api/datagen/v1/provider/FabricTagAppender<TT;>"));
        assertEquals("net/example/Plain", FabricDuckInterfaceSupport.stripGenerics("net/example/Plain"));
        assertEquals("()I", FabricDuckInterfaceSupport.inferGetterDesc("getCount", "I"));
        assertEquals("()Z", FabricDuckInterfaceSupport.inferGetterDesc("isOpen", "Z"));
        assertNull(FabricDuckInterfaceSupport.inferGetterDesc("count", "I"));
    }

    @Test
    void countsParameterSlotsIncludingLongAndDoubleWidths() {
        assertEquals(0, FabricDuckInterfaceSupport.parameterSlotCount(Opcodes.ACC_STATIC, "()V"));
        assertEquals(4, FabricDuckInterfaceSupport.parameterSlotCount(Opcodes.ACC_STATIC, "(JD)V"));
        assertEquals(5, FabricDuckInterfaceSupport.parameterSlotCount(Opcodes.ACC_PUBLIC, "(JD)V"));
        assertEquals(2, FabricDuckInterfaceSupport.parameterSlotCount(Opcodes.ACC_STATIC, "(ILjava/lang/Object;)V"));
    }

    @Test
    void synthesisedAccessorGetterReadsTheFieldAndReturnsItsType() {
        var method = FabricDuckInterfaceSupport.accessorGetter(
                "example/Owner", "getCount", "()J", "count", "J");
        assertEquals("getCount", method.name);
        assertEquals("()J", method.desc);
        var getfield = (FieldInsnNode) method.instructions.get(1);
        assertEquals("example/Owner", getfield.owner);
        assertEquals("count", getfield.name);
        assertEquals("J", getfield.desc);
        assertEquals(Opcodes.LRETURN, method.instructions.getLast().getOpcode());

        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "example/Owner", null, "java/lang/Object", null);
        node.methods.add(method);
        AsmTestSupport.assertVerifies(AsmTestSupport.write(node));
    }

    @Test
    void syntheticImplementationsReturnTheDefaultValueForEveryReturnKind() {
        var voidMethod = FabricDuckInterfaceSupport.syntheticImplementation(
                new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null));
        assertEquals(Opcodes.RETURN, voidMethod.instructions.getLast().getOpcode());
        var longMethod = FabricDuckInterfaceSupport.syntheticImplementation(
                new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "size", "()J", null, null));
        assertEquals(Opcodes.LRETURN, longMethod.instructions.getLast().getOpcode());
        var objectMethod = FabricDuckInterfaceSupport.syntheticImplementation(
                new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "thing", "()Lexample/Thing;", null, null));
        assertEquals(Opcodes.ARETURN, objectMethod.instructions.getLast().getOpcode());
    }

    @Test
    void applyDuckFallbackSynthesisesRegisteredAccessorGetters() {
        var node = new ClassNode();
        node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "example/AccessorOwner", null, "java/lang/Object", null);
        FabricDuckInterfaceSupport.ACCESSOR_FIELDS
                .computeIfAbsent("example/AccessorOwner", key -> new java.util.concurrent.ConcurrentHashMap<>())
                .put("getValue", new String[] {"value", "I", "example/AccessorOwner"});
        assertTrue(FabricDuckInterfaceSupport.applyDuckFallback(node, List.of()));
        assertTrue(node.methods.stream().anyMatch(method -> method.name.equals("getValue")
                && method.desc.equals("()I")));
    }
}
