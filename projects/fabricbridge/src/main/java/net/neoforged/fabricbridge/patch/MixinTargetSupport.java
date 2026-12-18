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

/** Reads Mixin class targets, constructors and call-target descriptors. */
final class MixinTargetSupport {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(MixinTargetSupport.class);

    private MixinTargetSupport() {}

    static List<String> mixinTargets(ClassNode node) {
        var targets = new ArrayList<String>();
        for (var annotations : Arrays.asList(node.visibleAnnotations, node.invisibleAnnotations)) {
            if (annotations == null) {
                continue;
            }
            for (var annotation : annotations) {
                if (annotation.values == null || !"Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc)) {
                    continue;
                }
                for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
                    var name = String.valueOf(annotation.values.get(i));
                    var value = annotation.values.get(i + 1);
                    if (!(value instanceof List<?> list)) {
                        continue;
                    }
                    if ("value".equals(name)) {
                        for (var entry : list) {
                            if (entry instanceof Type type) {
                                targets.add(type.getInternalName());
                            }
                        }
                    } else if ("targets".equals(name)) {
                        for (var entry : list) {
                            if (entry instanceof String text) {
                                targets.add(text.replace('.', '/'));
                            }
                        }
                    }
                }
            }
        }
        return targets;
    }

    static List<String> readMixinTargets(ClassNode node) {
        var targets = new ArrayList<String>();
        for (var list : Arrays.asList(node.visibleAnnotations, node.invisibleAnnotations)) {
            if (list == null) {
                continue;
            }
            for (var annotation : list) {
                if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc) || annotation.values == null) {
                    continue;
                }
                for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
                    var key = annotation.values.get(i);
                    if ("value".equals(key)) {
                        if (annotation.values.get(i + 1) instanceof List<?> types) {
                            for (var type : types) {
                                if (type instanceof Type t) {
                                    targets.add(t.getInternalName());
                                }
                            }
                        } else if (annotation.values.get(i + 1) instanceof Type t) {
                            targets.add(t.getInternalName());
                        }
                    } else if ("targets".equals(key)) {
                        // @Mixin(targets = ...) is String[]; ASM stores every annotation array as a
                        // List, so an instanceof String check missed the normal single-string form.
                        var value = annotation.values.get(i + 1);
                        if (value instanceof List<?> names) {
                            for (var name : names) {
                                if (name instanceof String text) {
                                    targets.add(text.replace('.', '/'));
                                }
                            }
                        } else if (value instanceof String text) {
                            targets.add(text.replace('.', '/'));
                        }
                    }
                }
            }
        }
        return targets;
    }

    static ClassNode firstTargetClass(ClassNode mixin, Function<String, byte[]> targetBytecode) {
        for (var target : readMixinTargets(mixin)) {
            var bytes = targetBytecode.apply(target);
            if (bytes == null) {
                continue;
            }
            try {
                var targetNode = new ClassNode();
                // No SKIP_CODE: the delegating constructor's body is what identifies the widened
                // canonical constructor, so method bodies have to be read.
                new ClassReader(bytes).accept(targetNode, 0);
                return targetNode;
            } catch (Throwable t) {
                // Try the next target: aborting here skipped every later, parseable target of a
                // multi-target @Mixin and silently disabled the constructor retarget.
                continue;
            }
        }
        return null;
    }

    static MethodNode delegatedConstructor(String owner, MethodNode constructor) {
        if (constructor == null || constructor.instructions == null) {
            return null;
        }
        String delegatedDesc = null;
        for (var insn : constructor.instructions) {
            if (insn instanceof MethodInsnNode call
                    && call.name.equals("<init>")
                    && call.owner.equals(owner)) {
                if (delegatedDesc != null && !delegatedDesc.equals(call.desc)) {
                    return null;
                }
                delegatedDesc = call.desc;
            }
        }
        return delegatedDesc == null ? null : new MethodNode(constructor.access, "<init>", delegatedDesc, null, null);
    }

    static CallTarget parseCallTarget(String target) {
        // "Lowner;name(desc)Ret" - the owner ends at the first ';' following the leading 'L'.
        if (!target.startsWith("L") || !target.contains("(")) {
            return null;
        }
        var ownerEnd = target.indexOf(';');
        if (ownerEnd < 0) {
            return null;
        }
        var owner = target.substring(1, ownerEnd);
        var rest = target.substring(ownerEnd + 1);
        var open = rest.indexOf('(');
        if (open < 0) {
            return null;
        }
        return new CallTarget(owner, rest.substring(0, open), rest.substring(open));
    }

    static boolean targetDeclaresMethod(ClassNode targetNode, MethodNode accessor) {
        for (var method : targetNode.methods) {
            if (method.name.equals(accessor.name) && method.desc.equals(accessor.desc)) {
                return true;
            }
        }
        return false;
    }

    static boolean isAccessorMember(MethodNode method) {
        return MixinAnnotationSupport.hasAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Accessor;")
                || MixinAnnotationSupport.hasAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Invoker;");
    }

    static byte[] readEntry(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry) {
        try (var in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static boolean looksLikeMixinClass(String path) {
        if (!path.endsWith(".class")) {
            return false;
        }
        // Deliberately not restricted to net/fabricmc: third-party Fabric mods ship their mixins under
        // their own packages (sodium uses net/caffeinemc/...), and those need the same handling - both
        // the handler realignment and the access scan, which is how members like
        // SectionBufferBuilderPool#<init> get discovered at all.
        return path.contains("/mixin/") || path.contains("/mixin.");
    }

    static boolean containsAscii(byte[] haystack, String needle) {
        var target = needle.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i <= haystack.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) {
                if (haystack[i + j] != target[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    static record CallTarget(String owner, String name, String desc) {}

}