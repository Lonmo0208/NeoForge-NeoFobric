package net.neoforged.fabricbridge.patch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Pins the annotation, target and handler helpers that were split out of {@link MixinAsmSupport}. */
class MixinAsmSupportTest {
    private static AnnotationNode annotation(String desc, Object... values) {
        var node = new AnnotationNode(desc);
        node.values = new java.util.ArrayList<>(List.of(values));
        return node;
    }

    @Test
    void annotationValuesRoundTripThroughStringAndNestedAccessors() {
        var descriptor = "Lorg/spongepowered/asm/mixin/injection/Inject;";
        var nested = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
        var inject = annotation(descriptor, "method", "run()V", "at", nested);
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handler", "()V", null, null);
        method.visibleAnnotations = new java.util.ArrayList<>();
        method.visibleAnnotations.add(inject);

        var found = MixinAnnotationSupport.findAnnotation(method, descriptor);
        assertEquals(inject, found);
        assertTrue(MixinAnnotationSupport.hasAnnotation(method, descriptor));
        assertEquals("run()V", MixinAnnotationSupport.readStringValue(inject, "method"));
        assertEquals(nested, MixinAnnotationSupport.readAnnotationValue(inject, "at"));
        assertEquals(1, MixinAnnotationSupport.allAnnotationsOf(method).size());

        MixinAnnotationSupport.writeStringValue(inject, "method", "other()V");
        assertEquals("other()V", MixinAnnotationSupport.readStringValue(inject, "method"));
        var replacement = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
        MixinAnnotationSupport.writeAnnotationValue(inject, "at", replacement);
        assertEquals(replacement, MixinAnnotationSupport.readAnnotationValue(inject, "at"));
    }

    @Test
    void mixinTargetsAndCallTargetDescriptorsAreParsed() {
        var mixin = new ClassNode();
        mixin.name = "test/Mixin";
        mixin.visibleAnnotations = new java.util.ArrayList<>();
        mixin.visibleAnnotations.add(annotation(
                "Lorg/spongepowered/asm/mixin/Mixin;",
                "value", List.of(Type.getObjectType("example/Target")),
                "targets", List.of("other.Target")));

        assertEquals(List.of("example/Target", "other/Target"), MixinTargetSupport.mixinTargets(mixin));
        assertEquals(List.of("example/Target", "other/Target"), MixinTargetSupport.readMixinTargets(mixin));

        var parsed = MixinTargetSupport.parseCallTarget("Lexample/Owner;run(I)V");
        assertNotNull(parsed);
        assertEquals("example/Owner", parsed.owner());
        assertEquals("run", parsed.name());
        assertEquals("(I)V", parsed.desc());
        assertNull(MixinTargetSupport.parseCallTarget("not-a-target"));

        assertTrue(MixinTargetSupport.looksLikeMixinClass("net/example/mixin/Foo.class"));
        assertTrue(MixinTargetSupport.looksLikeMixinClass("net/example/mixin/FooMixin.class"));
        assertFalse(MixinTargetSupport.looksLikeMixinClass("net/example/Foo.class"));
    }

    @Test
    void accessorAnnotationAndTargetMethodChecksWork() {
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "field", "()I", null, null);
        method.visibleAnnotations = new java.util.ArrayList<>();
        method.visibleAnnotations.add(annotation("Lorg/spongepowered/asm/mixin/gen/Accessor;", "value", "field"));
        assertTrue(MixinTargetSupport.isAccessorMember(method));

        var target = new ClassNode();
        target.name = "test/Target";
        target.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "field", "()I", null, null));
        assertTrue(MixinTargetSupport.targetDeclaresMethod(target, method));
    }

    @Test
    void handlerAnnotationTablesAreResizedAndRemapped() {
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handler", "(II)V", null, null);
        method.visibleParameterAnnotations = new List[2];
        method.visibleParameterAnnotations[0] = List.of(annotation("La;"));
        method.visibleParameterAnnotations[1] = List.of(annotation("Lb;"));
        method.visibleAnnotableParameterCount = 2;

        MixinHandlerSupport.remapParameterAnnotations(method, new int[] {1, 0}, 2);
        assertEquals("Lb;", method.visibleParameterAnnotations[0].get(0).desc);
        assertEquals("La;", method.visibleParameterAnnotations[1].get(0).desc);

        MixinHandlerSupport.padParameterAnnotations(method);
        assertEquals(2, method.visibleParameterAnnotations.length);
        assertEquals(2, method.visibleAnnotableParameterCount);

        var shifted = MixinHandlerSupport.shiftParameterAnnotations(method.visibleParameterAnnotations, 0, 1);
        assertEquals(3, shifted.length);
        assertNull(shifted[0]);
        assertEquals("Lb;", shifted[1].get(0).desc);
    }

    @Test
    void sugarDetectionUsesTheHostFrameSugarMarkers() {
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handler", "(II)V", null, null);
        method.invisibleParameterAnnotations = new List[2];
        method.invisibleParameterAnnotations[0] = List.of(annotation("Lcom/llamalad7/mixinextras/sugar/Local;"));
        method.invisibleParameterAnnotations[1] = List.of(annotation("Lcom/llamalad7/mixinextras/sugar/Share;"));
        assertTrue(MixinHandlerSupport.hasSugar(method, 0));
        assertTrue(MixinHandlerSupport.hasTrailingSugar(method, 0));
        assertTrue(MixinHandlerSupport.declaresSugar(method.invisibleParameterAnnotations));
        assertFalse(MixinHandlerSupport.hasSugar(method, 5));
    }

    @Test
    void signaturesAndRetypedParametersStayConsistent() {
        assertNull(MixinHandlerSupport.rebuildMethodSignature("bad", new Type[0], new int[0], new Type[0]));
        var rebuilt = MixinHandlerSupport.rebuildMethodSignature(
                "(Ljava/lang/String;I)V",
                new Type[] {Type.getType("I"), Type.getType("Ljava/lang/String;"), Type.getType("J")},
                new int[] {1, 0, -1},
                new Type[] {Type.getType("Ljava/lang/String;"), Type.getType("I")});
        assertEquals("(ILjava/lang/String;J)V", rebuilt);
        assertEquals("[Ljava/lang/String;".length(), MixinHandlerSupport.signatureTokenEnd("[Ljava/lang/String;", 0));
        assertEquals(2, MixinHandlerSupport.signatureTokenEnd("[I", 0));
        assertEquals(-1, MixinHandlerSupport.signatureTokenEnd("", 0));

        var method = new MethodNode(Opcodes.ACC_PUBLIC, "run", "(Lold/Type;)V", null, null);
        assertTrue(MixinHandlerSupport.retypeParameter(method, "old/Type", "new/Type"));
        assertEquals("(Lnew/Type;)V", method.desc);
        assertFalse(MixinHandlerSupport.retypeParameter(method, "missing/Type", "new/Type"));
    }
    @Test
    void annotationLookupSeesBothVisibleAndInvisibleAnnotations() {
        var method = new MethodNode(Opcodes.ACC_PUBLIC, "handler", "()V", null, null);
        var visible = annotation("La;", "value", "visible");
        var invisible = annotation("Lb;", "value", "invisible");
        method.visibleAnnotations = new java.util.ArrayList<>(List.of(visible));
        method.invisibleAnnotations = new java.util.ArrayList<>(List.of(invisible));
        assertEquals(visible, MixinAnnotationSupport.findAnnotation(method, "La;"));
        assertEquals(invisible, MixinAnnotationSupport.findAnnotation(method, "Lb;"));
        assertEquals(2, MixinAnnotationSupport.allAnnotationsOf(method).size());
    }

    @Test
    void firstTargetClassSkipsMalformedTargetsAndKeepsLooking() {
        var mixin = new ClassNode();
        mixin.name = "test/Mixin";
        mixin.visibleAnnotations = new java.util.ArrayList<>();
        mixin.visibleAnnotations.add(annotation(
                "Lorg/spongepowered/asm/mixin/Mixin;",
                "targets", List.of("bad.Target", "good.Target")));
        var goodBytes = new org.objectweb.asm.ClassWriter(0).toByteArray();
        var writer = new org.objectweb.asm.ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "good/Target", null, "java/lang/Object", null);
        writer.visitEnd();
        var good = writer.toByteArray();
        var target = MixinTargetSupport.firstTargetClass(mixin, name -> switch (name) {
            case "bad/Target" -> new byte[] {1, 2, 3};
            case "good/Target" -> good;
            default -> null;
        });
        assertNotNull(target);
        assertEquals("good/Target", target.name);
        assertNotNull(goodBytes);
    }

    @Test
    void rebuildsSignatureWithTypeParameters() {
        var signature = "<T:Ljava/lang/Object;>(Ljava/util/List<TT;>;)V";
        var args = new Type[] {Type.getType("Ljava/util/List;")};
        assertEquals(signature, MixinHandlerSupport.rebuildMethodSignature(
                signature, args, new int[] {0}, new Type[] {Type.getType("Ljava/util/List;")}));
    }
}
