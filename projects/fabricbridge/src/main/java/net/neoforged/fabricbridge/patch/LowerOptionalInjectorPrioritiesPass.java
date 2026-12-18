package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LowerOptionalInjectorPrioritiesPass implements BytecodePass {
    public static final LowerOptionalInjectorPrioritiesPass INSTANCE = new LowerOptionalInjectorPrioritiesPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(LowerOptionalInjectorPrioritiesPass.class);

    private static final java.util.Set<String> CONFLICTING_INJECTOR_ANNOTATIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;");

    /** The priority an optional mixin is demoted to; the default is 1000, so a default-priority competitor wins. */
    private static final int OPTIONAL_MIXIN_PRIORITY = 999;

    private LowerOptionalInjectorPrioritiesPass() {}

    @Override
    public String id() {
        return "lower-optional-injector-priorities";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        // Cheap gate: the annotation descriptors are plain ASCII in the constant pool, so a class without
        // any injector annotation - almost every class - costs one byte scan instead of a full parse. The
        // gate cannot rely on the path: polytone keeps its mixins under "mixins/" (plural), which the
        // mixin-class check does not match, and this pass has to see those classes too.
        if (!containsAscii(classBytes, "spongepowered/asm/mixin/injection/")) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Exception e) {
            return null;
        }
        var optional = 0;
        for (var method : node.methods) {
            // List.of rejects nulls, and most methods carry only one of the two lists.
            var annotationsHere = new java.util.ArrayList<AnnotationNode>(2);
            if (method.visibleAnnotations != null) {
                annotationsHere.addAll(method.visibleAnnotations);
            }
            if (method.invisibleAnnotations != null) {
                annotationsHere.addAll(method.invisibleAnnotations);
            }
            for (var annotation : annotationsHere) {
                if (annotation.desc == null || annotation.values == null
                        || !CONFLICTING_INJECTOR_ANNOTATIONS.contains(annotation.desc)) {
                    continue;
                }
                for (var i = 0; i < annotation.values.size(); i += 2) {
                    if ("require".equals(annotation.values.get(i)) && Integer.valueOf(0).equals(annotation.values.get(i + 1))) {
                        optional++;
                    }
                }
            }
        }
        if (optional == 0) {
            return null;
        }
        // The consumer that owns the point is compared through the mixin's priority, so that is the value
        // to change. A mixin already declared below the default already yields.
        AnnotationNode mixin = null;
        var lists = new java.util.ArrayList<java.util.List<AnnotationNode>>(2);
        if (node.visibleAnnotations != null) {
            lists.add(node.visibleAnnotations);
        }
        if (node.invisibleAnnotations != null) {
            lists.add(node.invisibleAnnotations);
        }
        for (var list : lists) {
            for (var annotation : list) {
                if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc)) {
                    mixin = annotation;
                    break;
                }
            }
        }
        if (mixin == null) {
            return null;
        }
        if (mixin.values == null) {
            mixin.values = new java.util.ArrayList<>();
        }
        var priorityIndex = -1;
        var priority = 1000;
        for (var i = 0; i < mixin.values.size(); i += 2) {
            if ("priority".equals(mixin.values.get(i)) && mixin.values.get(i + 1) instanceof Integer declared) {
                priorityIndex = i + 1;
                priority = declared;
            }
        }
        if (priority < OPTIONAL_MIXIN_PRIORITY) {
            return null;
        }
        if (priorityIndex < 0) {
            mixin.values.add("priority");
            mixin.values.add(OPTIONAL_MIXIN_PRIORITY);
        } else {
            mixin.values.set(priorityIndex, OPTIONAL_MIXIN_PRIORITY);
        }
        var writer = new ClassWriter(0);
        node.accept(writer);
        LOGGER.info("[NeoFobric] Demoted the mixin priority of {} to {} ({} optional injector(s)) so a required"
                + " injector at the same point wins", entryName, OPTIONAL_MIXIN_PRIORITY, optional);
        return writer.toByteArray();
    }


}
