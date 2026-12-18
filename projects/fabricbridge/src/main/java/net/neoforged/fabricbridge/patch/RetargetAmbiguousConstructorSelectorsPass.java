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

public final class RetargetAmbiguousConstructorSelectorsPass implements TargetAwarePass {
    public static final RetargetAmbiguousConstructorSelectorsPass INSTANCE = new RetargetAmbiguousConstructorSelectorsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetAmbiguousConstructorSelectorsPass.class);

    /** The mixin annotations whose {@code method} members name target methods. */
    private static final java.util.Set<String> INJECTOR_ANNOTATIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapwithcondition/WrapWithCondition;");

    private RetargetAmbiguousConstructorSelectorsPass() {}

    /** { whether the constructor-selector repair runs on this class} */
    public static boolean appliesTo(String entryName) {
        return entryName != null && entryName.contains("client/model/loading");
    }

    @Override
    public String id() {
        return "retarget-ambiguous-constructor-selectors";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        try {
            return retargetAmbiguousConstructorSelectorsUnchecked(classBytes, entryName, resolver);
        } catch (Throwable t) {
            // A repair pass must never sink a jar: on any surprise the class stays as it came in.
            LOGGER.warn("[NeoFobric] Could not check the constructor selectors of {}", entryName, t);
            return null;
        }
    }

    private static byte[] retargetAmbiguousConstructorSelectorsUnchecked(byte[] classBytes, String entryName,
            Function<String, byte[]> resolver) {
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        // Cheap gate first: only mixin classes are worth the target lookup (and the annotation walks here
        // trip over a null list on classes that carry no annotations at all).
        var isMixin = false;
        if (node.visibleAnnotations != null) {
            isMixin = node.visibleAnnotations.stream().anyMatch(a -> "Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc));
        }
        if (!isMixin && node.invisibleAnnotations != null) {
            isMixin = node.invisibleAnnotations.stream().anyMatch(a -> "Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc));
        }
        if (!isMixin) {
            return null;
        }
        var targets = mixinTargets(node);
        if (targets.isEmpty()) {
            return null;
        }
        String fullDescriptor = null;
        for (var target : targets) {
            var targetBytes = resolver.apply(target);
            if (targetBytes == null) {
                continue;
            }
            try {
                var targetNode = new ClassNode();
                new ClassReader(targetBytes).accept(targetNode, 0);
                var constructors = new ArrayList<MethodNode>();
                for (var method : targetNode.methods) {
                    if (method.name.equals("<init>")) {
                        constructors.add(method);
                    }
                }
                if (constructors.size() < 2) {
                    continue;
                }
                // Only repair the case that is provably broken: the constructor a name-only selector lands
                // on (the first one in the class file) is a shell whose whole body delegates to another
                // constructor. Then, and only then, the injection can never fire, and the delegation names
                // the constructor with the real body.
                fullDescriptor = delegatingConstructorTarget(constructors.getFirst(), target);
                if (fullDescriptor != null) {
                    break;
                }
            } catch (Throwable t) {
                // A target we cannot read is a target we cannot repair.
            }
        }
        if (fullDescriptor == null) {
            return null;
        }
        // A handler's own arguments pin the constructor it belongs to: when a handler's parameters spell out
        // a constructor's argument list, Mixin attaches it to exactly that constructor. Those injections are
        // not dormant - they fire from the delegating constructor, which is where the vanilla-shaped call
        // sites (the game's own pipelines included) still arrive, and the delegate has produced a fully
        // initialised instance by the time the handler runs. Rewriting such a selector points it at a
        // constructor the handler's arguments no longer match, and Mixin drops the injection without a
        // sound: BlockEntityType's mutable-block support and Sodium's baked-quad caches died exactly that way
        // (363 and 2,003,552 runs fell to zero). Only handlers that carry no target arguments of their own -
        // just the CallbackInfo - leave the choice to Mixin, land on the delegating shell and need the repair.
        var rewritten = new ArrayList<String>();
        var pinned = new ArrayList<String>();
        for (var method : node.methods) {
            var pinsByArguments = handlerPinsConstructorByArguments(method);
            var rewroteThis = false;
            // List.of rejects nulls, and most methods carry only one of the two annotation lists.
            var annotationsHere = new ArrayList<AnnotationNode>(2);
            if (method.visibleAnnotations != null) {
                annotationsHere.addAll(method.visibleAnnotations);
            }
            if (method.invisibleAnnotations != null) {
                annotationsHere.addAll(method.invisibleAnnotations);
            }
            for (var annotation : annotationsHere) {
                    if (annotation.desc == null || annotation.values == null
                            || !INJECTOR_ANNOTATIONS.contains(annotation.desc)) {
                        continue;
                    }
                    for (var i = 1; i < annotation.values.size(); i += 2) {
                        if (!"method".equals(annotation.values.get(i - 1))) {
                            continue;
                        }
                        var value = annotation.values.get(i);
                        if (value instanceof String text && text.equals("<init>")) {
                            if (pinsByArguments) {
                                pinned.add(method.name);
                            } else {
                                annotation.values.set(i, fullDescriptor);
                                rewroteThis = true;
                            }
                        } else if (value instanceof List<?> list) {
                            // A raw list whose elements were already read as strings compares fine here.
                            for (var j = 0; j < list.size(); j++) {
                                if (list.get(j) instanceof String text && text.equals("<init>")) {
                                    if (pinsByArguments) {
                                        pinned.add(method.name);
                                    } else {
                                        @SuppressWarnings("unchecked")
                                        var raw = (List<Object>) list;
                                        raw.set(j, fullDescriptor);
                                        rewroteThis = true;
                                    }
                                }
                            }
                        }
                    }
            }
            if (rewroteThis) {
                rewritten.add(method.name);
            }
        }
        if (!rewritten.isEmpty()) {
            LOGGER.info("[NeoFobric] Pointed the <init> selector(s) of {} in {} at the constructor that "
                    + "carries the body: {}{}", rewritten, entryName, fullDescriptor,
                    pinned.isEmpty() ? "" : "; left alone, their arguments pin the constructor: " + pinned);
            return writeClass(node);
        }
        if (!pinned.isEmpty()) {
            LOGGER.info("[NeoFobric] Left the <init> selector(s) of {} in {} alone - their arguments pin the "
                    + "constructor they target", pinned, entryName);
        }
        return null;
    }
    private static String delegatingConstructorTarget(MethodNode constructor, String owner) {
        var started = false;
        for (var cursor = constructor.instructions.getFirst(); cursor != null; cursor = cursor.getNext()) {
            if (cursor instanceof org.objectweb.asm.tree.LabelNode || cursor instanceof org.objectweb.asm.tree.LineNumberNode
                    || cursor instanceof org.objectweb.asm.tree.FrameNode) {
                continue;
            }
            if (cursor instanceof VarInsnNode load) {
                if (!started) {
                    // The shell starts with aload_0; any further loads are the arguments it may pass on.
                    if (load.getOpcode() != Opcodes.ALOAD || load.var != 0) {
                        return null;
                    }
                    started = true;
                }
                continue;
            }
            if (cursor instanceof org.objectweb.asm.tree.LdcInsnNode
                    || cursor instanceof org.objectweb.asm.tree.InsnNode
                    || (cursor instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC)) {
                // Constants the shell passes on, like the empty-standalone defaults the platform added.
                continue;
            }
            if (cursor instanceof MethodInsnNode call) {
                // The selector has to keep the method name: a bare "(...)V" is a legal Mixin selector (it
                // matches any name with that descriptor), but the missing-target pass compares "name+desc"
                // against the target's methods and would read it as a handler whose target vanished.
                // Fabric's ModelBakeryMixin.onReturnInit was dropped exactly that way, and with it the
                // model-loading dispatcher attachment - every CTM definition loaded while no model was ever
                // wrapped, so connected textures silently stopped working.
                return started && call.getOpcode() == Opcodes.INVOKESPECIAL && call.owner.equals(owner)
                        && call.name.equals("<init>") ? "<init>" + call.desc : null;
            }
            // Any other instruction (a jump, a field write, a call on something else) means the
            // constructor does real work and is not the dead shell this pass looks for.
            return null;
        }
        return null;
    }
    private static boolean handlerPinsConstructorByArguments(MethodNode method) {
        var descriptor = method.desc;
        var open = descriptor.indexOf('(');
        var close = descriptor.indexOf(')', open + 1);
        if (open < 0 || close < 0) {
            return true;
        }
        var args = descriptor.substring(open + 1, close);
        var parameters = 0;
        var lastParameter = "";
        var index = 0;
        while (index < args.length()) {
            var start = index;
            while (index < args.length() && args.charAt(index) == '[') {
                index++;
            }
            if (index < args.length() && args.charAt(index) == 'L') {
                var end = args.indexOf(';', index);
                if (end < 0) {
                    return true;
                }
                lastParameter = args.substring(start, end + 1);
                index = end + 1;
            } else {
                if (index >= args.length()) {
                    return true;
                }
                lastParameter = args.substring(start, index + 1);
                index++;
            }
            parameters++;
        }
        if (parameters == 0) {
            return false;
        }
        if (lastParameter.contains("injection/callback/CallbackInfo")) {
            return parameters > 1;
        }
        return true;
    }

}
