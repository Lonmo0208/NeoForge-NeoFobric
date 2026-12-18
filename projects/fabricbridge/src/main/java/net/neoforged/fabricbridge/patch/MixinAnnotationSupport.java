package net.neoforged.fabricbridge.patch;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Reads and rewrites Mixin annotation values on ASM nodes. */
final class MixinAnnotationSupport {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(MixinAnnotationSupport.class);

    private MixinAnnotationSupport() {}

    static AnnotationNode findAnnotation(MethodNode method, String descriptor) {
        for (var list : Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
            if (list == null) {
                continue;
            }
            for (var annotation : list) {
                if (descriptor.equals(annotation.desc)) {
                    return annotation;
                }
            }
        }
        return null;
    }

    static String singleMethodTarget(AnnotationNode inject) {
        if (inject.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < inject.values.size(); i += 2) {
            if ("method".equals(inject.values.get(i))) {
                var value = inject.values.get(i + 1);
                if (value instanceof String name) {
                    return name;
                }
                if (value instanceof List<?> list && list.size() == 1 && list.get(0) instanceof String name) {
                    return name;
                }
                return null;
            }
        }
        return null;
    }

    static String readStringValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!name.equals(annotation.values.get(i))) {
                continue;
            }
            if (annotation.values.get(i + 1) instanceof String value) {
                return value;
            }
            if (annotation.values.get(i + 1) instanceof List<?> list && list.size() == 1 && list.get(0) instanceof String value) {
                return value;
            }
        }
        return null;
    }

    static List<AnnotationNode> allAnnotationsOf(MethodNode method) {        var all = new ArrayList<AnnotationNode>();
        if (method.visibleAnnotations != null) {
            all.addAll(method.visibleAnnotations);
        }
        if (method.invisibleAnnotations != null) {
            all.addAll(method.invisibleAnnotations);
        }
        return all;
    }

    static AnnotationNode readAnnotationValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!name.equals(annotation.values.get(i))) {
                continue;
            }
            if (annotation.values.get(i + 1) instanceof AnnotationNode nested) {
                return nested;
            }
            if (annotation.values.get(i + 1) instanceof List<?> list && list.size() == 1
                    && list.get(0) instanceof AnnotationNode nested) {
                return nested;
            }
        }
        return null;
    }

    static void writeAnnotationValue(AnnotationNode annotation, String name, AnnotationNode value) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) {
                annotation.values.set(i + 1, value);
                return;
            }
        }
        annotation.values.add(name);
        annotation.values.add(value);
    }

    static void writeStringValue(AnnotationNode annotation, String name, String replacement) {
        if (annotation.values == null) {
            return;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!name.equals(annotation.values.get(i))) {
                continue;
            }
            if (annotation.values.get(i + 1) instanceof String) {
                annotation.values.set(i + 1, replacement);
            } else if (annotation.values.get(i + 1) instanceof List<?> list && list.size() == 1 && list.get(0) instanceof String) {
                annotation.values.set(i + 1, List.of(replacement));
            }
        }
    }

    static List<AnnotationNode> atAnnotationsOf(AnnotationNode annotation) {
        if (annotation.values == null) {
            return List.of();
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!"at".equals(annotation.values.get(i))) {
                continue;
            }
            var value = annotation.values.get(i + 1);
            if (value instanceof List<?> list) {
                var nodes = new ArrayList<AnnotationNode>();
                for (var entry : list) {
                    if (entry instanceof AnnotationNode at) {
                        nodes.add(at);
                    }
                }
                return nodes;
            }
            if (value instanceof AnnotationNode single) {
                return List.of(single);
            }
        }
        return List.of();
    }

    static AnnotationNode singleInvokeAt(AnnotationNode injector) {
        var ats = atAnnotationsOf(injector);
        if (ats.size() != 1) {
            return null;
        }
        var at = ats.get(0);
        var kind = readStringValue(at, "value");
        if (!"INVOKE".equals(kind) && !"INVOKE_ASSIGN".equals(kind)) {
            return null;
        }
        return at;
    }

    static boolean hasAnnotation(MethodNode method, String descriptor) {
        return findAnnotation(method, descriptor) != null;
    }

}