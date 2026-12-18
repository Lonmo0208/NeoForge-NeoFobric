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

public final class RetargetStaleReturnOrdinalsPass implements TargetAwarePass {
    public static final RetargetStaleReturnOrdinalsPass INSTANCE = new RetargetStaleReturnOrdinalsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetStaleReturnOrdinalsPass.class);

    private RetargetStaleReturnOrdinalsPass() {}

    @Override
    public String id() {
        return "retarget-stale-return-ordinals";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, java.util.function.Function<String, byte[]> resolver) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        var targets = mixinTargets(node);
        if (targets.isEmpty()) {
            return null;
        }

        var changed = false;
        for (var method : node.methods) {
            for (var annotation : allAnnotationsOf(method)) {
                var selectors = readStringValues(annotation, "method");
                if (selectors.isEmpty()) {
                    continue;
                }
                for (var at : atAnnotationsOf(annotation)) {
                    if (!"RETURN".equals(readStringValue(at, "value"))) {
                        continue;
                    }
                    var ordinal = readIntValue(at, "ordinal");
                    if (ordinal == null || !ordinalIsPastEveryReturn(resolver, targets, selectors, ordinal)) {
                        continue;
                    }
                    writeStringValue(at, "value", "TAIL");
                    removeValue(at, "ordinal");
                    LOGGER.info("[NeoFobric] Lifted @At(RETURN, ordinal) onto @At(TAIL) on {}#{} - the ordinal points past every return the target has",
                            entryName.replace('/', '.'), method.name);
                    changed = true;
                }
            }
        }
        return changed ? writeClass(node) : null;
    }

    private static java.util.List<String> readStringValues(AnnotationNode annotation, String name) {
        var single = readStringValue(annotation, name);
        if (single != null) {
            return java.util.List.of(single);
        }
        if (annotation.values == null) {
            return java.util.List.of();
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof java.util.List<?> list) {
                var values = new java.util.ArrayList<String>();
                for (var entry : list) {
                    if (entry instanceof String text) {
                        values.add(text);
                    }
                }
                return values;
            }
        }
        return java.util.List.of();
    }
    private static Integer readIntValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof Integer value) {
                return value;
            }
        }
        return null;
    }
    private static void removeValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) {
                annotation.values.remove(i);
                annotation.values.remove(i);
                return;
            }
        }
    }
    private static boolean ordinalIsPastEveryReturn(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            java.util.List<String> selectors, int ordinal) {
        var decided = false;
        for (var targetInternalName : targets) {
            var bytes = resolver.apply(targetInternalName);
            if (bytes == null || bytes.length == 0) {
                // The documented rule fails closed: a target the resolver cannot see may well have a
                // return at this ordinal at runtime. Deciding from the other targets lifted a RETURN
                // ordinal to TAIL on partial evidence.
                return false;
            }
            ClassNode target;
            try {
                target = new ClassNode();
                new ClassReader(bytes).accept(target, 0);
            } catch (Throwable t) {
                return false;
            }
            for (var selector : selectors) {
                var bracket = selector.indexOf('(');
                var name = bracket < 0 ? selector : selector.substring(0, bracket);
                var descriptor = bracket < 0 ? null : selector.substring(bracket);
                var matched = 0;
                for (var method : target.methods) {
                    if (!method.name.equals(name) || (descriptor != null && !method.desc.equals(descriptor))) {
                        continue;
                    }
                    matched++;
                    if (ordinal < returnCount(method)) {
                        return false;
                    }
                }
                if (matched > 0) {
                    decided = true;
                }
            }
        }
        return decided;
    }
    private static int returnCount(MethodNode method) {
        var count = 0;
        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            var opcode = insn.getOpcode();
            if (opcode >= org.objectweb.asm.Opcodes.IRETURN && opcode <= org.objectweb.asm.Opcodes.RETURN) {
                count++;
            }
        }
        return count;
    }

}
