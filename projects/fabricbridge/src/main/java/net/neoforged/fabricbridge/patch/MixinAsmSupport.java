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

/** Shared ASM and Mixin-annotation helpers for standalone bytecode passes. */
public final class MixinAsmSupport {
    /** Internal name of Mixin's non-returnable callback. */
    public static final String CALLBACK_INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";

    public static final java.util.Set<String> HOST_FRAME_SUGAR = java.util.Set.of(
            "Lcom/llamalad7/mixinextras/sugar/Local;",
            "Lcom/llamalad7/mixinextras/sugar/Share;",
            "Lcom/llamalad7/mixinextras/sugar/Definition;",
            "Lcom/llamalad7/mixinextras/sugar/Expression;");


    private MixinAsmSupport() {}


    public static AnnotationNode findAnnotation(MethodNode method, String descriptor) {
        for (var list : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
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

    public static String singleMethodTarget(AnnotationNode inject) {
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

    public static java.util.List<String> mixinTargets(ClassNode node) {
        var targets = new java.util.ArrayList<String>();
        for (var annotations : java.util.Arrays.asList(node.visibleAnnotations, node.invisibleAnnotations)) {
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
                    if (!(value instanceof java.util.List<?> list)) {
                        continue;
                    }
                    if ("value".equals(name)) {
                        for (var entry : list) {
                            if (entry instanceof org.objectweb.asm.Type type) {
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

    public static java.util.List<String> readMixinTargets(ClassNode node) {
        var targets = new java.util.ArrayList<String>();
        for (var list : java.util.Arrays.asList(node.visibleAnnotations, node.invisibleAnnotations)) {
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
                        if (annotation.values.get(i + 1) instanceof java.util.List<?> types) {
                            for (var type : types) {
                                if (type instanceof org.objectweb.asm.Type t) {
                                    targets.add(t.getInternalName());
                                }
                            }
                        } else if (annotation.values.get(i + 1) instanceof org.objectweb.asm.Type t) {
                            targets.add(t.getInternalName());
                        }
                    } else if ("targets".equals(key)) {
                        // @Mixin(targets = ...) is String[]; ASM stores every annotation array as a
                        // List, so an instanceof String check missed the normal single-string form.
                        var value = annotation.values.get(i + 1);
                        if (value instanceof java.util.List<?> names) {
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

    public static ClassNode firstTargetClass(ClassNode mixin, java.util.function.Function<String, byte[]> targetBytecode) {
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

    public static MethodNode delegatedConstructor(String owner, MethodNode constructor) {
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

    public static void widenHandler(MethodNode handler, AnnotationNode inject, MethodNode delegatee, Type[] targetParams) {
        var oldArgs = Type.getArgumentTypes(handler.desc);
        var delegateeArgs = Type.getArgumentTypes(delegatee.desc);
        var newArgs = new Type[delegateeArgs.length + 1];
        System.arraycopy(delegateeArgs, 0, newArgs, 0, delegateeArgs.length);
        newArgs[delegateeArgs.length] = oldArgs[oldArgs.length - 1];

        // Slot 0 is the receiver only for instance handlers; a static handler's first parameter is slot 0.
        var oldCISlot = (handler.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (var param : targetParams) {
            oldCISlot += param.getSize();
        }
        var addedSlots = 0;
        for (var i = targetParams.length; i < delegateeArgs.length; i++) {
            addedSlots += delegateeArgs[i].getSize();
        }

        // Everything the body addresses at or above the callback's old slot - the callback itself
        // and any local variables declared after it - moves up by the slots the new parameters take.
        for (var insn : handler.instructions) {
            if (insn instanceof VarInsnNode varInsn && varInsn.var >= oldCISlot) {
                varInsn.var += addedSlots;
            } else if (insn instanceof IincInsnNode iinc && iinc.var >= oldCISlot) {
                iinc.var += addedSlots;
            }
        }
        if (handler.localVariables != null) {
            for (var local : handler.localVariables) {
                if (local.index >= oldCISlot) {
                    local.index += addedSlots;
                }
            }
        }
        handler.maxLocals += addedSlots;
        // The old generic signature described the old parameter list; keeping it makes MixinExtras
        // read sugar generics for parameters the new descriptor does not have.
        handler.signature = null;
        handler.desc = Type.getMethodDescriptor(Type.VOID_TYPE, newArgs);
        padParameterAnnotations(handler);

        // Point the annotation at the method the handler was widened for, by descriptor. Constructors carry
        // "<init>" in front of theirs; a method carries its own name - writing "<init>" for a method produced
        // a selector that matches no target at all, which Mixin then reports as a missing method.
        var selector = ("<init>".equals(delegatee.name) ? "<init>" : delegatee.name) + delegatee.desc;
        for (var i = 0; i + 1 < inject.values.size(); i += 2) {
            if ("method".equals(inject.values.get(i))) {
                inject.values.set(i + 1, java.util.List.of(selector));
            }
        }
    }

    public static void padParameterAnnotations(MethodNode method) {
        var count = Type.getArgumentTypes(method.desc).length;
        method.visibleParameterAnnotations = pad(method.visibleParameterAnnotations, count);
        method.invisibleParameterAnnotations = pad(method.invisibleParameterAnnotations, count);
        // The class file also records how many parameters its annotation tables cover
        // (num_parameters). A table rewritten under the stale count is written back truncated,
        // which drops trailing MixinExtras sugar annotations and makes MixinExtras reject the
        // handler as "non-trailing sugared parameters".
        if (method.visibleAnnotableParameterCount > 0 && method.visibleParameterAnnotations != null) {
            method.visibleAnnotableParameterCount = method.visibleParameterAnnotations.length;
        }
        if (method.invisibleAnnotableParameterCount > 0 && method.invisibleParameterAnnotations != null) {
            method.invisibleAnnotableParameterCount = method.invisibleParameterAnnotations.length;
        }
    }

    public static java.util.List<org.objectweb.asm.tree.AnnotationNode>[] pad(
            java.util.List<org.objectweb.asm.tree.AnnotationNode>[] annotations, int count) {
        if (annotations == null) {
            return null;
        }
        if (annotations.length == count) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        var padded = (java.util.List<org.objectweb.asm.tree.AnnotationNode>[]) new java.util.List<?>[count];
        System.arraycopy(annotations, 0, padded, 0, Math.min(annotations.length, count));
        return padded;
    }

    public static ClassWriter frameWriter() {
        return new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                return "java/lang/Object";
            }
        };
    }

    public static String readStringValue(AnnotationNode annotation, String name) {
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
            if (annotation.values.get(i + 1) instanceof java.util.List<?> list && list.size() == 1 && list.get(0) instanceof String value) {
                return value;
            }
        }
        return null;
    }

    public static java.util.List<org.objectweb.asm.tree.AnnotationNode>[] shiftParameterAnnotations(
            java.util.List<org.objectweb.asm.tree.AnnotationNode>[] annotations, int fromIndex, int inserted) {
        if (annotations == null || inserted == 0) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        java.util.List<org.objectweb.asm.tree.AnnotationNode>[] shifted =
                new java.util.List[annotations.length + inserted];
        for (var i = 0; i < annotations.length; i++) {
            shifted[i < fromIndex ? i : i + inserted] = annotations[i];
        }
        return shifted;
    }

    public static boolean hasGenericTrailingSugar(MethodNode handler, int cirIndex) {
        var args = org.objectweb.asm.Type.getArgumentTypes(handler.desc);
        for (var i = cirIndex + 1; i < args.length; i++) {
            if (hasSugar(handler, i) && hasTypeArguments(handler, i)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasTypeArguments(MethodNode handler, int index) {
        if (handler.signature == null) {
            // No signature at all: the erased types are the whole story, so sugar reads them fine.
            return false;
        }
        var found = new boolean[1];
        try {
            new org.objectweb.asm.signature.SignatureReader(handler.signature).accept(
                    new org.objectweb.asm.signature.SignatureVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        private int seen = -1;

                        @Override
                        public org.objectweb.asm.signature.SignatureVisitor visitParameterType() {
                            seen++;
                            return this;
                        }

                        @Override
                        public org.objectweb.asm.signature.SignatureVisitor visitTypeArgument(char wildcard) {
                            if (this.seen == index) {
                                found[0] = true;
                            }
                            return this;
                        }
                    });
        } catch (Throwable t) {
            // Unreadable signature: be conservative and leave the handler alone.
            return true;
        }
        return found[0];
    }

    public static boolean hasTrailingSugar(MethodNode handler, int cirIndex) {
        var sugarPrefix = "Lcom/llamalad7/mixinextras/sugar/";
        for (var lists : java.util.Arrays.asList(handler.visibleParameterAnnotations, handler.invisibleParameterAnnotations)) {
            if (lists == null) {
                continue;
            }
            for (var i = cirIndex + 1; i < lists.length; i++) {
                var list = lists[i];
                if (list == null) {
                    continue;
                }
                for (var annotation : list) {
                    if (annotation.desc.startsWith(sugarPrefix)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static boolean hasSugar(org.objectweb.asm.tree.MethodNode handler, int index) {
        // Collected rather than List.of(...): a handler may carry only one of the two annotation lists, and
        // List.of rejects a null element.
        var lists = new java.util.ArrayList<java.util.List<AnnotationNode>[]>();
        if (handler.visibleParameterAnnotations != null) {
            lists.add(handler.visibleParameterAnnotations);
        }
        if (handler.invisibleParameterAnnotations != null) {
            lists.add(handler.invisibleParameterAnnotations);
        }
        for (var parameters : lists) {
            if (index >= parameters.length || parameters[index] == null) {
                continue;
            }
            for (var annotation : parameters[index]) {
                if (HOST_FRAME_SUGAR.contains(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Parsed call target. */
    public record CallTarget(String owner, String name, String desc) {}

    public static java.util.List<AnnotationNode> atAnnotationsOf(AnnotationNode annotation) {
        if (annotation.values == null) {
            return java.util.List.of();
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!"at".equals(annotation.values.get(i))) {
                continue;
            }
            var value = annotation.values.get(i + 1);
            if (value instanceof java.util.List<?> list) {
                var nodes = new java.util.ArrayList<AnnotationNode>();
                for (var entry : list) {
                    if (entry instanceof AnnotationNode at) {
                        nodes.add(at);
                    }
                }
                return nodes;
            }
            if (value instanceof AnnotationNode single) {
                return java.util.List.of(single);
            }
        }
        return java.util.List.of();
    }

    public static AnnotationNode singleInvokeAt(AnnotationNode injector) {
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

    public static CallTarget parseCallTarget(String target) {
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

    public static java.util.List<AnnotationNode> allAnnotationsOf(org.objectweb.asm.tree.MethodNode method) {        var all = new java.util.ArrayList<AnnotationNode>();
        if (method.visibleAnnotations != null) {
            all.addAll(method.visibleAnnotations);
        }
        if (method.invisibleAnnotations != null) {
            all.addAll(method.invisibleAnnotations);
        }
        return all;
    }

    public static AnnotationNode readAnnotationValue(AnnotationNode annotation, String name) {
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
            if (annotation.values.get(i + 1) instanceof java.util.List<?> list && list.size() == 1
                    && list.get(0) instanceof AnnotationNode nested) {
                return nested;
            }
        }
        return null;
    }

    public static void writeAnnotationValue(AnnotationNode annotation, String name, AnnotationNode value) {
        if (annotation.values == null) {
            annotation.values = new java.util.ArrayList<>();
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

    public static boolean retypeParameter(org.objectweb.asm.tree.MethodNode method, String fromInternal, String toInternal) {
        var from = "L" + fromInternal + ";";
        var to = "L" + toInternal + ";";
        if (!method.desc.contains(from)) {
            return false;
        }
        method.desc = method.desc.replace(from, to);
        if (method.localVariables != null) {
            for (var local : method.localVariables) {
                if (from.equals(local.desc)) {
                    local.desc = to;
                }
            }
        }
        for (var instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.TypeInsnNode type && from.equals(type.desc)) {
                type.desc = to;
            }
        }
        return true;
    }

    public static byte[] writeClass(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static void writeStringValue(AnnotationNode annotation, String name, String replacement) {
        if (annotation.values == null) {
            return;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!name.equals(annotation.values.get(i))) {
                continue;
            }
            if (annotation.values.get(i + 1) instanceof String) {
                annotation.values.set(i + 1, replacement);
            } else if (annotation.values.get(i + 1) instanceof java.util.List<?> list && list.size() == 1 && list.get(0) instanceof String) {
                annotation.values.set(i + 1, java.util.List.of(replacement));
            }
        }
    }

    public static boolean containsAscii(byte[] haystack, String needle) {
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

    public static String rebuildMethodSignature(String signature, Type[] newArgs, int[] sigSource, Type[] oldArgs) {
        var rest = signature;
        var typeParams = "";
        if (rest.startsWith("<")) {
            var depth = 0;
            var i = 0;
            while (i < rest.length()) {
                var c = rest.charAt(i);
                if (c == '<') {
                    depth++;
                } else if (c == '>') {
                    depth--;
                    if (depth == 0) {
                        i++;
                        break;
                    }
                }
                i++;
            }
            typeParams = rest.substring(0, i);
            rest = rest.substring(i);
        }
        if (rest.isEmpty() || rest.charAt(0) != '(') {
            return null;
        }
        var open = 0;
        var close = rest.indexOf(')');
        if (close < 0) {
            return null;
        }
        var oldTokens = new ArrayList<String>();
        var cursor = open + 1;
        while (cursor < close) {
            var end = signatureTokenEnd(rest, cursor);
            if (end < 0 || end > close) {
                return null;
            }
            oldTokens.add(rest.substring(cursor, end));
            cursor = end;
        }
        if (oldTokens.size() != oldArgs.length) {
            return null;
        }
        var rebuilt = new StringBuilder(typeParams).append('(');
        for (var i = 0; i < newArgs.length; i++) {
            var source = sigSource[i];
            rebuilt.append(source >= 0 ? oldTokens.get(source) : newArgs[i].getDescriptor());
        }
        rebuilt.append(rest.substring(close));
        return rebuilt.toString();
    }

    public static boolean declaresSugar(java.util.List<AnnotationNode>[] parameters) {
        if (parameters == null) {
            return false;
        }
        for (var annotations : parameters) {
            if (annotations == null) {
                continue;
            }
            for (var annotation : annotations) {
                if (HOST_FRAME_SUGAR.contains(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void remapParameterAnnotations(MethodNode method, int[] source, int count) {
        method.visibleParameterAnnotations =
                remapParameterAnnotations(method.visibleParameterAnnotations, source, count);
        method.invisibleParameterAnnotations =
                remapParameterAnnotations(method.invisibleParameterAnnotations, source, count);
        // The class file also records how many parameters its annotation tables cover
        // (num_parameters). A table rewritten under the stale count is written back truncated,
        // which drops trailing MixinExtras sugar annotations and makes MixinExtras reject the
        // handler as "non-trailing sugared parameters".
        if (method.visibleAnnotableParameterCount > 0 && method.visibleParameterAnnotations != null) {
            method.visibleAnnotableParameterCount = method.visibleParameterAnnotations.length;
        }
        if (method.invisibleAnnotableParameterCount > 0 && method.invisibleParameterAnnotations != null) {
            method.invisibleAnnotableParameterCount = method.invisibleParameterAnnotations.length;
        }
        if (method.parameters != null) {
            var remapped = new java.util.ArrayList<org.objectweb.asm.tree.ParameterNode>(count);
            for (var i = 0; i < count; i++) {
                var old = i < source.length ? source[i] : -1;
                remapped.add(old >= 0 && old < method.parameters.size()
                        ? method.parameters.get(old)
                        : new org.objectweb.asm.tree.ParameterNode(null, 0));
            }
            method.parameters = remapped;
        }
    }

    public static java.util.List<org.objectweb.asm.tree.AnnotationNode>[] remapParameterAnnotations(
            java.util.List<org.objectweb.asm.tree.AnnotationNode>[] annotations, int[] source, int count) {
        if (annotations == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        var remapped = (java.util.List<org.objectweb.asm.tree.AnnotationNode>[]) new java.util.List<?>[count];
        for (var i = 0; i < count; i++) {
            var old = i < source.length ? source[i] : -1;
            if (old >= 0 && old < annotations.length) {
                remapped[i] = annotations[old];
            }
        }
        return remapped;
    }

    public static int signatureTokenEnd(String s, int start) {
        var i = start;
        while (i < s.length() && s.charAt(i) == '[') {
            i++;
        }
        if (i >= s.length()) {
            return -1;
        }
        var c = s.charAt(i);
        if (c == 'T') {
            var end = s.indexOf(';', i);
            return end < 0 ? -1 : end + 1;
        }
        if (c == 'L') {
            var depth = 0;
            i++;
            while (i < s.length()) {
                var d = s.charAt(i);
                if (d == '<') {
                    depth++;
                } else if (d == '>') {
                    depth--;
                } else if (d == ';' && depth == 0) {
                    return i + 1;
                }
                i++;
            }
            return -1;
        }
        return i + 1; // primitive
    }

    public static boolean targetDeclaresMethod(ClassNode targetNode, MethodNode accessor) {
        for (var method : targetNode.methods) {
            if (method.name.equals(accessor.name) && method.desc.equals(accessor.desc)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isAccessorMember(MethodNode method) {
        return hasAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Accessor;")
                || hasAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Invoker;");
    }

    public static boolean hasAnnotation(MethodNode method, String descriptor) {
        return findAnnotation(method, descriptor) != null;
    }

    public static byte[] readEntry(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry) {
        try (var in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static boolean looksLikeMixinClass(String path) {
        if (!path.endsWith(".class")) {
            return false;
        }
        // Deliberately not restricted to net/fabricmc: third-party Fabric mods ship their mixins under
        // their own packages (sodium uses net/caffeinemc/...), and those need the same handling - both
        // the handler realignment and the access scan, which is how members like
        // SectionBufferBuilderPool#<init> get discovered at all.
        return path.contains("/mixin/") || path.contains("/mixin.");
    }
}
