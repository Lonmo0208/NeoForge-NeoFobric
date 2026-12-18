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

/** Adjusts Mixin handler descriptors, parameter annotations and sugar signatures. */
final class MixinHandlerSupport {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(MixinHandlerSupport.class);

    private MixinHandlerSupport() {}

    static void widenHandler(MethodNode handler, AnnotationNode inject, MethodNode delegatee, Type[] targetParams) {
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
                inject.values.set(i + 1, List.of(selector));
            }
        }
    }

    static void padParameterAnnotations(MethodNode method) {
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

    static List<AnnotationNode>[] pad(
            List<AnnotationNode>[] annotations, int count) {
        if (annotations == null) {
            return null;
        }
        if (annotations.length == count) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        var padded = (List<AnnotationNode>[]) new List<?>[count];
        System.arraycopy(annotations, 0, padded, 0, Math.min(annotations.length, count));
        return padded;
    }

    static List<AnnotationNode>[] shiftParameterAnnotations(
            List<AnnotationNode>[] annotations, int fromIndex, int inserted) {
        if (annotations == null || inserted == 0) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        List<AnnotationNode>[] shifted =
                new List[annotations.length + inserted];
        for (var i = 0; i < annotations.length; i++) {
            shifted[i < fromIndex ? i : i + inserted] = annotations[i];
        }
        return shifted;
    }

    static boolean hasGenericTrailingSugar(MethodNode handler, int cirIndex) {
        var args = Type.getArgumentTypes(handler.desc);
        for (var i = cirIndex + 1; i < args.length; i++) {
            if (hasSugar(handler, i) && hasTypeArguments(handler, i)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasTypeArguments(MethodNode handler, int index) {
        if (handler.signature == null) {
            // No signature at all: the erased types are the whole story, so sugar reads them fine.
            return false;
        }
        var found = new boolean[1];
        try {
            new org.objectweb.asm.signature.SignatureReader(handler.signature).accept(
                    new org.objectweb.asm.signature.SignatureVisitor(Opcodes.ASM9) {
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

    static boolean hasTrailingSugar(MethodNode handler, int cirIndex) {
        var sugarPrefix = "Lcom/llamalad7/mixinextras/sugar/";
        for (var lists : Arrays.asList(handler.visibleParameterAnnotations, handler.invisibleParameterAnnotations)) {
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

    static boolean hasSugar(MethodNode handler, int index) {
        // Collected rather than List.of(...): a handler may carry only one of the two annotation lists, and
        // List.of rejects a null element.
        var lists = new ArrayList<List<AnnotationNode>[]>();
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
                if (MixinAsmSupport.HOST_FRAME_SUGAR.contains(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean retypeParameter(MethodNode method, String fromInternal, String toInternal) {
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

    static String rebuildMethodSignature(String signature, Type[] newArgs, int[] sigSource, Type[] oldArgs) {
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

    static boolean declaresSugar(List<AnnotationNode>[] parameters) {
        if (parameters == null) {
            return false;
        }
        for (var annotations : parameters) {
            if (annotations == null) {
                continue;
            }
            for (var annotation : annotations) {
                if (MixinAsmSupport.HOST_FRAME_SUGAR.contains(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    static void remapParameterAnnotations(MethodNode method, int[] source, int count) {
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
            var remapped = new ArrayList<ParameterNode>(count);
            for (var i = 0; i < count; i++) {
                var old = i < source.length ? source[i] : -1;
                remapped.add(old >= 0 && old < method.parameters.size()
                        ? method.parameters.get(old)
                        : new ParameterNode(null, 0));
            }
            method.parameters = remapped;
        }
    }

    static List<AnnotationNode>[] remapParameterAnnotations(
            List<AnnotationNode>[] annotations, int[] source, int count) {
        if (annotations == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        var remapped = (List<AnnotationNode>[]) new List<?>[count];
        for (var i = 0; i < count; i++) {
            var old = i < source.length ? source[i] : -1;
            if (old >= 0 && old < annotations.length) {
                remapped[i] = annotations[old];
            }
        }
        return remapped;
    }

    static int signatureTokenEnd(String s, int start) {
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

}