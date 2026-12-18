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
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.neoforged.fabricbridge.config.BridgeOptions;

public final class DropUnresolvableInjectorHandlersPass implements TargetAwarePass {
    public static final DropUnresolvableInjectorHandlersPass INSTANCE = new DropUnresolvableInjectorHandlersPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(DropUnresolvableInjectorHandlersPass.class);

    private DropUnresolvableInjectorHandlersPass() {}

    @Override
    public String id() {
        return "drop-unresolvable-injector-handlers";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_HANDLER_FIX)) {
            return null;
        }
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
        // Every method name reachable from the targets, with the descriptors in the same walk: a name-only
        // selector accepts any descriptor, a selector with a descriptor must find that one.
        var names = new java.util.HashSet<String>();
        var descriptors = new java.util.HashSet<String>();
        var seen = new java.util.HashSet<String>();
        var queue = new java.util.ArrayDeque<String>(targets);
        while (!queue.isEmpty()) {
            var target = queue.poll();
            if (!seen.add(target)) {
                continue;
            }
            var bytes = resolver.apply(target);
            if (bytes == null) {
                continue;
            }
            ClassNode targetNode;
            try {
                targetNode = new ClassNode();
                new ClassReader(bytes).accept(targetNode, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            } catch (Throwable t) {
                continue;
            }
            for (var method : targetNode.methods) {
                names.add(method.name);
                descriptors.add(method.name + method.desc);
            }
            if (targetNode.superName != null) {
                queue.add(targetNode.superName);
            }
            queue.addAll(targetNode.interfaces);
        }
        if (names.isEmpty()) {
            return null;
        }

        var dropped = new java.util.ArrayList<String>();
        var it = node.methods.iterator();
        while (it.hasNext()) {
            var handler = it.next();
            if (handler.name.equals("<init>") || handler.name.equals("<clinit>")) {
                continue;
            }
            var unresolvable = false;
            for (var annotation : allAnnotationsOf(handler)) {
                var selector = readStringValue(annotation, "method");
                if (selector == null) {
                    continue;
                }
                var name = selector;
                var desc = "";
                var open = selector.indexOf('(');
                if (open >= 0) {
                    name = selector.substring(0, open);
                    desc = selector.substring(open);
                }
                var hash = name.indexOf('#');
                if (hash >= 0) {
                    name = name.substring(hash + 1);
                }
                var semi = name.indexOf(';');
                if (semi >= 0) {
                    name = name.substring(semi + 1);
                }
                // Constructors and static initialisers use wildcard selectors ("<clinit>*") and are never
                // "missing": Mixin resolves them against the class itself. Fabric's default attribute map
                // hook is exactly such a handler.
                if (name.startsWith("<init>") || name.startsWith("<clinit>")) {
                    continue;
                }
                // A synthetic lambda can be renumbered by the platform patches; its absence by name says
                // nothing about whether the anchor moved or vanished, and the moved-anchor passes own that
                // case. Dropping here would silently remove working injections (Fabric's default attribute
                // map turn-into-mutable hook is one of them).
                if (name.startsWith("lambda$")) {
                    continue;
                }
                // A wildcard selector names no single method, so its absence from the target's method list
                // proves nothing. Fabric's Enchantment.Builder hook uses "*" to mark the builder dirty after
                // any setter; dropping it silently disabled every enchantment change made through
                // EnchantmentEvents (the gametest suite's weird_impaling cases caught it).
                if (name.indexOf('*') >= 0) {
                    continue;
                }
                if (!desc.isEmpty()) {
                    if (!descriptors.contains(name + desc)) {
                        unresolvable = true;
                        break;
                    }
                } else if (!names.contains(name)) {
                    unresolvable = true;
                    break;
                }
            }
            if (unresolvable) {
                dropped.add(handler.name + handler.desc);
                it.remove();
            }
        }
        if (dropped.isEmpty()) {
            return null;
        }
        LOGGER.info("[NeoFobric] Dropped {} injector handler(s) whose target method does not exist in this build"
                + " from {}: {}", dropped.size(), entryName.replace('/', '.'), dropped);
        return writeClass(node);
    }


}
