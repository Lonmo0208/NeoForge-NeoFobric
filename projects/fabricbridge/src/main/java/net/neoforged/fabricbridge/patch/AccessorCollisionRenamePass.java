package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Renames colliding accessor members in mixin classes according to a precomputed plan. */
public final class AccessorCollisionRenamePass {
    private static final Logger LOGGER = LoggerFactory.getLogger(AccessorCollisionRenamePass.class);

    private AccessorCollisionRenamePass() {}

    public static byte[] apply(byte[] classBytes, String entryName,
            Map<String, Map<String, String>> renames) {
        if (renames.isEmpty()) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var plan = renames.get(node.name);
        if (plan == null || !applyAccessorRenames(node, plan)) {
            return null;
        }
        return writeClass(node);
    }

    private static boolean applyAccessorRenames(ClassNode mixin, java.util.Map<String, String> plan) {
        var changed = false;
        for (var method : mixin.methods) {
            var newName = plan.get(method.name + method.desc);
            if (newName == null) {
                continue;
            }
            var accessor = findAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Accessor;");
            var invoker = findAnnotation(method, "Lorg/spongepowered/asm/mixin/gen/Invoker;");
            var annotation = accessor != null ? accessor : invoker;
            if (annotation != null && !hasExplicitValue(annotation)) {
                var derived = derivedMemberName(method.name, accessor != null);
                if (derived != null) {
                    annotation.values = new ArrayList<>(List.of("value", derived));
                }
            }
            method.name = newName;
            changed = true;
        }
        if (changed) {
            LOGGER.info("[NeoFobric] Renamed colliding accessor member(s) {} in {}",
                    plan.keySet(), mixin.name.replace('/', '.'));
        }
        return changed;
    }
    private static boolean hasExplicitValue(AnnotationNode annotation) {
        if (annotation.values == null) {
            return false;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if ("value".equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof String text
                    && !text.isEmpty()) {
                return true;
            }
        }
        return false;
    }
    private static String derivedMemberName(String methodName, boolean accessor) {
        if (!accessor) {
            return methodName.startsWith("call") && methodName.length() > 4 ? methodName.substring(4) : methodName;
        }
        for (var prefix : new String[] { "get", "set", "is" }) {
            if (methodName.length() > prefix.length() && methodName.startsWith(prefix)) {
                return Character.toLowerCase(methodName.charAt(prefix.length())) + methodName.substring(prefix.length() + 1);
            }
        }
        return methodName;
    }

}
