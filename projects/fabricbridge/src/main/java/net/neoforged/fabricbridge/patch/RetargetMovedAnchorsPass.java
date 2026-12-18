package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Moves injection selectors onto the method a moved anchor now lives in. */
public final class RetargetMovedAnchorsPass implements TargetAwarePass {
    public static final RetargetMovedAnchorsPass INSTANCE = new RetargetMovedAnchorsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetMovedAnchorsPass.class);

    /** The injection annotations whose {@code at} names a member: the ones a retarget can move. */
    private static final java.util.Set<String> ANCHORED_INJECTIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapwithcondition/WrapWithCondition;",
            "Lcom/llamalad7/mixinextras/injector/modifyexpressionvalue/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/modifyreceiver/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/modifyargs/ModifyArgs;");

    /**
     * The value-modifying injections: their handler's last parameter is the value being modified, not a host
     * parameter, so a moved host only has to start with the parameters in front of it.
     *
     * <p>c2me's No-Tick-View-Distance mixin is the case this exists for: its {@code @ModifyArg} handler takes
     * nothing but the modified {@code FullChunkStatus}, and the platform lifted the call it anchors on out of
     * {@code Level#setBlock} into {@code markAndNotifyBlock}. Read as a host parameter, that status demanded
     * a host starting with it, the move was refused, and the mixin failed the whole client at startup.
     */
    private static final java.util.Set<String> VALUE_MODIFYING_INJECTIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lcom/llamalad7/mixinextras/injector/modifyexpressionvalue/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/modifyreceiver/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/modifyargs/ModifyArgs;");

    /** Injection kinds whose handler binds the <em>wrapped call's</em> receiver and arguments, not the host's. */
    private static final java.util.Set<String> CALL_SIDE_INJECTIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapwithcondition/WrapWithCondition;",
            "Lcom/llamalad7/mixinextras/injector/modifyexpressionvalue/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/modifyreceiver/ModifyReceiver;",
            "Lcom/llamalad7/mixinextras/injector/modifyargs/ModifyArgs;");

    /**
     * Mixin classes whose injections have to stay inert even when their anchor is found in a new home.
     *
     * <p>Fabric's registry sync installs itself from the tail of {@code Bootstrap.bootStrap}, and this platform's
     * own registry sync does that job - reviving Fabric's half on top of it fails registry loading outright
     * ("Failed to load registries due to errors"), which is how it was found. The anchor hunt cannot tell an
     * injection that is dead by accident from one that is dead because the platform already covers it, so the
     * classes in this position are named here and skipped.
     */
    private static final java.util.Set<String> KEEP_INERT_MIXINS = java.util.Set.of(
            "net/fabricmc/fabric/mixin/registry/sync/BootstrapMixin");


    private RetargetMovedAnchorsPass() {}

    @Override
    public String id() {
        return "retarget-moved-anchors";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (KEEP_INERT_MIXINS.contains(internalName)) {
            LOGGER.info("[NeoFobric] Leaving the injections in {} inert on purpose - the platform covers what they"
                    + " would install, and reviving them breaks it", internalName);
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
        var moves = new java.util.ArrayList<String>();
        for (var method : node.methods) {
            // Plain @Local/@Share sugar reads the host's locals, whose names and liveness cannot be checked
            // from here - those handlers are left alone. argsOnly sugar only needs the host's parameters, and
            // the move is taken when the method it moves to still takes those types.
            var sugarTypes = argsOnlySugarTypes(method);
            if (sugarTypes == null) {
                continue;
            }
            for (var annotation : allAnnotationsOf(method)) {
                if (!ANCHORED_INJECTIONS.contains(annotation.desc)) {
                    continue;
                }
                var selector = readStringValue(annotation, "method");
                var at = atAnnotationsOf(annotation);
                if (selector == null || at.size() != 1) {
                    continue;
                }
                var kind = readStringValue(at.get(0), "value");
                var anchor = readStringValue(at.get(0), "target");
                if (anchor == null || kind == null
                        || !java.util.Set.of("INVOKE", "INVOKE_ASSIGN", "FIELD", "NEW").contains(kind)) {
                    continue;
                }
            var host = movedHost(resolver, targets, selector, anchor);
            if (host == null || !hostTakesSugarTypes(resolver, targets, host, sugarTypes)) {
                continue;
            }
            // Whatever the injector, a handler that binds the host's own parameters needs a host that starts
            // with them - in front for @Inject, behind the wrapped call and its Operation for the wrapping ones.
            if (!hostStartsWithHandlerParams(resolver, targets, host,
                    declaredHostParams(method, anchor, CALL_SIDE_INJECTIONS.contains(annotation.desc), annotation.desc))) {
                continue;
            }
            if (!hostIsCalledBySelection(resolver, targets, selector, host)
                    && !hostIsBodyLookalike(resolver, targets, selector, host, anchor)) {
                continue;
            }
                writeStringValue(annotation, "method", host);
                moves.add(selector + " -> " + host);
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        LOGGER.info("[NeoFobric] Moved {} injection selector(s) in {} onto the method the anchor moved into: {}",
                moves.size(), entryName.replace('/', '.'), moves);
        return writeClass(node);
    }

    /** A parsed {@code @At} target: the member it names, with the parts the annotation spelled out. */
    public record AnchorMember(String owner, String name, String desc) {
    }

    private static boolean containsType(Type[] types, Type type) {
        for (var candidate : types) {
            if (candidate.equals(type)) {
                return true;
            }
        }
        return false;
    }
    private static java.util.List<String> argsOnlySugarTypes(org.objectweb.asm.tree.MethodNode handler) {
        var parameterTypes = parametersFor(handler);
        var needed = new java.util.ArrayList<String>();
        var lists = new java.util.ArrayList<java.util.List<AnnotationNode>[]>();
        if (handler.visibleParameterAnnotations != null) {
            lists.add(handler.visibleParameterAnnotations);
        }
        if (handler.invisibleParameterAnnotations != null) {
            lists.add(handler.invisibleParameterAnnotations);
        }
        for (var parameters : lists) {
            for (var index = 0; index < parameters.length && index < parameterTypes.size(); index++) {
                var annotations = parameters[index];
                if (annotations == null) {
                    continue;
                }
                for (var annotation : annotations) {
                    if (!HOST_FRAME_SUGAR.contains(annotation.desc)) {
                        continue;
                    }
                    if (!annotation.desc.endsWith("/Local;")
                            || !Boolean.TRUE.equals(readBooleanValue(annotation, "argsOnly"))) {
                        return null;
                    }
                    needed.add(parameterTypes.get(index));
                }
            }
        }
        return needed;
    }
    public static java.util.List<String> parametersFor(org.objectweb.asm.tree.MethodNode handler) {
        var out = new java.util.ArrayList<String>();
        var descriptor = handler.desc;
        var index = descriptor.indexOf('(') + 1;
        while (index < descriptor.length() && descriptor.charAt(index) != ')') {
            var start = index;
            while (descriptor.charAt(index) == '[') {
                index++;
            }
            if (descriptor.charAt(index) == 'L') {
                var end = descriptor.indexOf(';', index);
                out.add(descriptor.substring(start, end + 1));
                index = end + 1;
            } else {
                out.add(descriptor.substring(start, index + 1));
                index++;
            }
        }
        return out;
    }
    private static Boolean readBooleanValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof Boolean value) {
                return value;
            }
        }
        return null;
    }
    private static boolean hostStartsWithHandlerParams(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String host, java.util.List<String> declared) {
        if (declared.isEmpty()) {
            return true;
        }
        for (var target : targets) {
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
            for (var candidate : selectedMethods(targetNode, host)) {
                var available = parametersFor(candidate);
                if (available.size() >= declared.size()
                        && available.subList(0, declared.size()).equals(declared)) {
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean hostIsCalledBySelection(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String selector, String host) {
        var hostName = host.substring(0, host.indexOf('('));
        var hostDesc = host.substring(host.indexOf('('));
        for (var target : targets) {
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
            for (var selected : selectedMethods(targetNode, selector)) {
                if (callsMethod(selected, hostName, hostDesc)) {
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean hostIsBodyLookalike(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String selector, String host, String anchor) {
        var wanted = parseAnchorMember(anchor);
        return wanted != null && wanted.owner() != null && targets.contains(wanted.owner());
    }
    private static java.util.List<org.objectweb.asm.tree.AbstractInsnNode> realInstructions(
            org.objectweb.asm.tree.MethodNode method) {
        var out = new java.util.ArrayList<org.objectweb.asm.tree.AbstractInsnNode>();
        if (method.instructions == null) {
            return out;
        }
        for (var instruction : method.instructions) {
            if (instruction.getOpcode() >= 0) {
                out.add(instruction);
            }
        }
        return out;
    }
    private static boolean containsRun(java.util.List<org.objectweb.asm.tree.AbstractInsnNode> haystack,
            java.util.List<org.objectweb.asm.tree.AbstractInsnNode> needle) {
        for (var start = 0; start + needle.size() <= haystack.size(); start++) {
            var match = true;
            for (var i = 0; i < needle.size() && match; i++) {
                match = sameInstruction(haystack.get(start + i), needle.get(i));
            }
            if (match) {
                return true;
            }
        }
        return false;
    }
    private static boolean sameInstruction(org.objectweb.asm.tree.AbstractInsnNode left,
            org.objectweb.asm.tree.AbstractInsnNode right) {
        if (left.getOpcode() != right.getOpcode() || left.getType() != right.getType()) {
            return false;
        }
        if (left instanceof org.objectweb.asm.tree.MethodInsnNode a
                && right instanceof org.objectweb.asm.tree.MethodInsnNode b) {
            return a.owner.equals(b.owner) && a.name.equals(b.name) && a.desc.equals(b.desc);
        }
        if (left instanceof org.objectweb.asm.tree.FieldInsnNode a
                && right instanceof org.objectweb.asm.tree.FieldInsnNode b) {
            return a.owner.equals(b.owner) && a.name.equals(b.name) && a.desc.equals(b.desc);
        }
        if (left instanceof org.objectweb.asm.tree.VarInsnNode a
                && right instanceof org.objectweb.asm.tree.VarInsnNode b) {
            return a.var == b.var;
        }
        if (left instanceof org.objectweb.asm.tree.LdcInsnNode a
                && right instanceof org.objectweb.asm.tree.LdcInsnNode b) {
            return a.cst.equals(b.cst);
        }
        if (left instanceof org.objectweb.asm.tree.IntInsnNode a
                && right instanceof org.objectweb.asm.tree.IntInsnNode b) {
            return a.operand == b.operand;
        }
        if (left instanceof org.objectweb.asm.tree.TypeInsnNode a
                && right instanceof org.objectweb.asm.tree.TypeInsnNode b) {
            return a.desc.equals(b.desc);
        }
        // Branch targets are left out of the comparison: a lifted fragment keeps its shape without the labels.
        return true;
    }
    private static java.util.List<String> declaredHostParams(org.objectweb.asm.tree.MethodNode handler,
            String anchor, boolean callSide, String injection) {
        var types = parametersFor(handler);
        // Value-modifying injectors hand the modified value in as the FIRST parameter (the fixer's
        // long-standing note); only the call-side wrappers put the call's receiver and arguments first.
        // The old code assumed the value was last and used the wrapper width for ModifyExpressionValue/
        // ModifyReceiver/ModifyArgs, so it dropped a real host parameter or skipped host parameters.
        var valueFirst = VALUE_MODIFYING_INJECTIONS.contains(injection);
        var skip = 0;
        if (valueFirst) {
            skip = 1;
        } else if (callSide) {
            var wanted = parseAnchorMember(anchor);
            skip = 1 + (wanted == null || wanted.desc() == null ? 0 : countParameters(wanted.desc()));
        }
        var end = types.size();
        var out = new java.util.ArrayList<String>();
        for (var index = skip; index < end; index++) {
            var type = types.get(index);
            if (hasSugar(handler, index) || type.equals("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;")
                    || type.equals("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;")
                    || type.equals("Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;")) {
                continue;
            }
            out.add(type);
        }
        return out;
    }
    public static int countParameters(String descriptor) {
        var open = descriptor.indexOf('(');
        var close = descriptor.indexOf(')');
        if (open < 0 || close < 0) {
            return 0;
        }
        var count = 0;
        for (var index = open + 1; index < close; index++) {
            while (descriptor.charAt(index) == '[') {
                index++;
            }
            if (descriptor.charAt(index) == 'L') {
                index = descriptor.indexOf(';', index);
            }
            count++;
        }
        return count;
    }
    private static boolean hostTakesHandlerParams(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String host, java.util.List<String> declared) {
        if (declared.isEmpty()) {
            return true;
        }
        for (var target : targets) {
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
            for (var candidate : selectedMethods(targetNode, host)) {
                if (parametersFor(candidate).equals(declared)) {
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean hostTakesSugarTypes(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String host, java.util.List<String> sugarTypes) {
        if (sugarTypes.isEmpty()) {
            return true;
        }
        for (var target : targets) {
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
            for (var candidate : selectedMethods(targetNode, host)) {
                var available = parametersFor(candidate);
                if (available.containsAll(sugarTypes)) {
                    return true;
                }
            }
        }
        return false;
    }
    private static String movedHost(java.util.function.Function<String, byte[]> resolver, java.util.List<String> targets,
            String selector, String anchor) {
        var wanted = parseAnchorMember(anchor);
        if (wanted == null) {
            return null;
        }
        for (var target : targets) {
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
            var selected = selectedMethods(targetNode, selector);
            if (selected.isEmpty()) {
                continue;
            }
            var carriers = new java.util.ArrayList<org.objectweb.asm.tree.MethodNode>();
            for (var candidate : targetNode.methods) {
                if (carriesAnchor(candidate, wanted)) {
                    carriers.add(candidate);
                }
            }
            // Several methods calling the same member stay untouched: picking one of them by "the selected
            // method can reach it" was tried and moved an injection onto a call it was not written for, which
            // failed the whole class at apply time. The caller decides on the single-carrier case only; the
            // multi-carrier ones are read against the vanilla baseline by hand.
            if (carriers.size() != 1) {
                continue;
            }
            // Whether this host is where the work went is the caller's business: either the selected method
            // hands off to it (a wrapper and its worker, a short overload and the long one) or its body is a
            // piece of what the selected method used to run (NeoForge lifted it out into a method of its own).
            var host = carriers.get(0);
            return host.name + host.desc;
        }
        return null;
    }
    private static boolean reaches(ClassNode owner, org.objectweb.asm.tree.MethodNode from, String target) {
        if (from.instructions == null) {
            return false;
        }
        var direct = new java.util.ArrayList<String>();
        for (var instruction : from.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                if ((call.name + call.desc).equals(target)) {
                    return true;
                }
                direct.add(call.name + call.desc);
            }
        }
        for (var hop : direct) {
            for (var method : owner.methods) {
                if (!(method.name + method.desc).equals(hop) || method.instructions == null) {
                    continue;
                }
                for (var instruction : method.instructions) {
                    if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && (call.name + call.desc).equals(target)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
    private static java.util.List<org.objectweb.asm.tree.MethodNode> selectedMethods(ClassNode targetNode,
            String selector) {
        var spec = selector;
        if (spec.startsWith("L") && spec.indexOf(';') > 0) {
            spec = spec.substring(spec.indexOf(';') + 1);
        }
        var open = spec.indexOf('(');
        var name = open < 0 ? spec : spec.substring(0, open);
        var desc = open < 0 ? null : spec.substring(open);
        var out = new java.util.ArrayList<org.objectweb.asm.tree.MethodNode>();
        for (var method : targetNode.methods) {
            if (!method.name.equals(name)) {
                continue;
            }
            if (desc != null && !method.desc.startsWith(desc.substring(0, desc.indexOf(')') + 1))) {
                continue;
            }
            out.add(method);
        }
        return out;
    }
    private static boolean carriesAnchor(org.objectweb.asm.tree.MethodNode method, AnchorMember wanted) {
        if (method.instructions == null) {
            return false;
        }
        for (var instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                if (call.name.equals(wanted.name()) && (wanted.owner() == null || call.owner.equals(wanted.owner()))
                        && (wanted.desc() == null || call.desc.equals(wanted.desc()))) {
                    return true;
                }
            } else if (instruction instanceof org.objectweb.asm.tree.FieldInsnNode field) {
                if (field.name.equals(wanted.name()) && (wanted.owner() == null || field.owner.equals(wanted.owner()))) {
                    return true;
                }
            } else if (instruction instanceof org.objectweb.asm.tree.TypeInsnNode type
                    && type.getOpcode() == org.objectweb.asm.Opcodes.NEW) {
                if (wanted.owner() != null && type.desc.equals("L" + wanted.owner() + ";")) {
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean callsMethod(org.objectweb.asm.tree.MethodNode method, String name, String desc) {
        if (method.instructions == null) {
            return false;
        }
        for (var instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && call.name.equals(name) && call.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }
    public static AnchorMember parseAnchorMember(String target) {
        String owner = null;
        String name;
        String desc = null;
        if (target.startsWith("L") && target.indexOf(';') > 0) {
            var semi = target.indexOf(';');
            owner = target.substring(1, semi);
            var rest = target.substring(semi + 1);
            var open = rest.indexOf('(');
            var colon = rest.indexOf(':');
            if (open >= 0) {
                name = rest.substring(0, open);
                desc = rest.substring(open);
            } else if (colon >= 0) {
                name = rest.substring(0, colon);
                desc = rest.substring(colon + 1);
            } else {
                name = rest;
            }
        } else if (target.contains("(")) {
            // Mixin's other spelling, "path/to/Class.member(desc)": the dot before the member is the split.
            // Reading the whole prefix as the member name left the owner null, so an anchor written this way
            // was invisible to every retarget decision.
            var open = target.indexOf('(');
            var head = target.substring(0, open);
            var dot = head.lastIndexOf('.');
            if (dot > 0) {
                owner = head.substring(0, dot).replace('.', '/');
                name = head.substring(dot + 1);
            } else {
                name = head;
            }
            desc = target.substring(open);
        } else {
            name = target;
        }
        return name.isEmpty() ? null : new AnchorMember(owner, name, desc);
    }

}
