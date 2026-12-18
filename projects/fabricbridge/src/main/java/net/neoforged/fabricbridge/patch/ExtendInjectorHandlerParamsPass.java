package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.function.Function;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Appends the target's trailing parameters to an {@code @Inject} handler that declared only a prefix. */
public final class ExtendInjectorHandlerParamsPass implements TargetAwarePass {
    public static final ExtendInjectorHandlerParamsPass INSTANCE = new ExtendInjectorHandlerParamsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(ExtendInjectorHandlerParamsPass.class);

    private ExtendInjectorHandlerParamsPass() {}

    @Override
    public String id() {
        return "extend-injector-handler-params";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> targetBytecode) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_HANDLER_EXTENSION)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var targetClass = firstTargetClass(node, targetBytecode);
        if (targetClass == null) {
            return null;
        }

        var changed = false;
        for (var handler : node.methods) {
            var inject = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Inject;");
            if (inject == null) {
                continue;
            }
            var args = Type.getArgumentTypes(handler.desc);
            var callbackClass = CALLBACK_INFO.replace('/', '.');
            var cirIndex = -1;
            for (var i = 0; i < args.length; i++) {
                var argClass = args[i].getClassName();
                if (argClass.equals(callbackClass) || argClass.equals(callbackClass + "Returnable")) {
                    cirIndex = i;
                    break;
                }
            }
            if (cirIndex <= 0) {
                continue;
            }
            var isStatic = (handler.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
            var prefix = new Type[cirIndex];
            System.arraycopy(args, 0, prefix, 0, cirIndex);
            if (prefix.length == 0) {
                continue;
            }
            // Handlers whose *generic* MixinExtras sugar sits after the callback are left alone: widening them
            // would need the handler's generic signature rebuilt (the sugar engine reads the sugar type from
            // it, and a cleared signature makes it fall back to the raw injector, which then rejects the sugar
            // parameter), and a half-processed class breaks other handlers in it. Fabric mods with generic
            // sugar get the value fed by the bridge's own sugar-free mixin instead (BridgeModelDiscoveryMixin,
            // generated into fabric-model-loading-api-v1's realigned jar). Sugar whose type is a plain class or
            // an array needs none of that - its erasure is the whole type - so those widen like any other
            // handler, with the sugar annotation index shifted along.
            if (hasGenericTrailingSugar(handler, cirIndex)) {
                continue;
            }

            // The target(s): named methods whose parameters start with exactly this prefix. A prefix
            // that equals a whole target (the vanilla shim) has nothing to append to and is ignored;
            // only one longer match may exist. A selector that names the target by descriptor (the shape
            // @Inject uses when several overloads share a name, and the shape the realigns above rewrite)
            // resolves exactly instead of by prefix search.
            var selector = singleMethodTarget(inject);
            if (selector == null) {
                continue;
            }
            MethodNode longerTarget = null;
            var annotationNeedsDesc = !selector.contains("(");
            if (annotationNeedsDesc) {
                var ambiguous = false;
                for (var target : targetClass.methods) {
                    if (!target.name.equals(selector)) {
                        continue;
                    }
                    var targetArgs = Type.getArgumentTypes(target.desc);
                    if (targetArgs.length < prefix.length) {
                        continue;
                    }
                    var matches = true;
                    for (var i = 0; i < prefix.length; i++) {
                        if (!targetArgs[i].equals(prefix[i])) {
                            matches = false;
                            break;
                        }
                    }
                    if (!matches) {
                        continue;
                    }
                    if (targetArgs.length == prefix.length) {
                        continue;
                    }
                    if (longerTarget != null) {
                        ambiguous = true;
                        break;
                    }
                    longerTarget = target;
                }
                if (ambiguous) {
                    continue;
                }
            } else {
                var open = selector.indexOf('(');
                var targetName = selector.substring(0, open);
                var targetDesc = selector.substring(open);
                for (var target : targetClass.methods) {
                    if (target.name.equals(targetName) && target.desc.equals(targetDesc)) {
                        longerTarget = target;
                        break;
                    }
                }
            }
            if (longerTarget == null) {
                continue;
            }

            var targetArgs = Type.getArgumentTypes(longerTarget.desc);
            if (targetArgs.length < prefix.length) {
                // The bare-name branch guards this; the descriptor branch could name a method with
                // fewer arguments and the subtraction below would throw NegativeArraySizeException.
                continue;
            }
            var missing = new Type[targetArgs.length - prefix.length];
            System.arraycopy(targetArgs, prefix.length, missing, 0, missing.length);
            var sugar = new Type[args.length - cirIndex - 1];
            System.arraycopy(args, cirIndex + 1, sugar, 0, sugar.length);
            var newArgs = new Type[prefix.length + missing.length + 1 + sugar.length];
            System.arraycopy(prefix, 0, newArgs, 0, prefix.length);
            System.arraycopy(missing, 0, newArgs, prefix.length, missing.length);
            newArgs[prefix.length + missing.length] = args[cirIndex];
            System.arraycopy(sugar, 0, newArgs, prefix.length + missing.length + 1, sugar.length);

            var baseSlot = isStatic ? 0 : 1;
            var oldCIRSlot = baseSlot;
            for (var i = 0; i < prefix.length; i++) {
                oldCIRSlot += prefix[i].getSize();
            }
            var addedSlots = 0;
            for (var missingType : missing) {
                addedSlots += missingType.getSize();
            }

            for (var insn : handler.instructions) {
                if (insn instanceof VarInsnNode varInsn && varInsn.var >= oldCIRSlot) {
                    varInsn.var += addedSlots;
                } else if (insn instanceof IincInsnNode iinc && iinc.var >= oldCIRSlot) {
                    iinc.var += addedSlots;
                }
            }
            if (handler.localVariables != null) {
                for (var local : handler.localVariables) {
                    if (local.index >= oldCIRSlot) {
                        local.index += addedSlots;
                    }
                }
            }
            // Parameter annotations (MixinExtras' @Local sugar) are indexed by parameter: entries at or
            // after the callback move right with it, or the sugar would end up "on" the callback - and
            // MixinExtras rejects non-trailing sugared parameters outright.
            handler.visibleParameterAnnotations =
                    shiftParameterAnnotations(handler.visibleParameterAnnotations, cirIndex, missing.length);
            handler.invisibleParameterAnnotations =
                    shiftParameterAnnotations(handler.invisibleParameterAnnotations, cirIndex, missing.length);
            // The class file also records how many parameters its annotation tables cover (num_parameters).
            // A table grown under the old count is written back truncated, which drops the trailing sugar
            // annotation and makes MixinExtras reject the handler as "non-trailing sugared parameters".
            if (handler.visibleAnnotableParameterCount > 0 && handler.visibleParameterAnnotations != null) {
                handler.visibleAnnotableParameterCount = handler.visibleParameterAnnotations.length;
            }
            if (handler.invisibleAnnotableParameterCount > 0 && handler.invisibleParameterAnnotations != null) {
                handler.invisibleAnnotableParameterCount = handler.invisibleParameterAnnotations.length;
            }
            if (handler.parameters != null) {
                for (var i = 0; i < missing.length; i++) {
                    handler.parameters.add(cirIndex, new org.objectweb.asm.tree.ParameterNode(null, 0));
                }
            }
            // The generic signature still describes the original parameter list; a stale one makes
            // MixinExtras' sugar handling fail (it reads the sugar generics from it) and fall back to
            // the raw injector, which then dies on the sugar parameter it does not know about.
            handler.signature = null;
            handler.maxLocals += addedSlots;
            handler.desc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), newArgs);

            if (annotationNeedsDesc) {
                for (var i = 0; i + 1 < inject.values.size(); i += 2) {
                    if ("method".equals(inject.values.get(i))) {
                        inject.values.set(i + 1, longerTarget.name + longerTarget.desc);
                    }
                }
            }
            // Only worth a line when something was actually appended: the pass visits every @Inject handler
            // in the whole mod set, and an "Appended 0" line for each of them buries the log and costs real
            // time (these runs emit tens of thousands of log lines).
            if (missing.length > 0) {
                LOGGER.info("[NeoFobric] Appended {} missing trailing parameter(s) to @Inject handler {}#{} (target {}.{})",
                        missing.length, node.name.replace('/', '.'), handler.name,
                        targetClass.name.replace('/', '.'), longerTarget.name);
            } else {
                LOGGER.debug("[NeoFobric] @Inject handler {}#{} matches {}.{} as-is",
                        node.name.replace('/', '.'), handler.name,
                        targetClass.name.replace('/', '.'), longerTarget.name);
            }
            changed = true;
        }

        if (!changed) {
            return null;
        }
        // COMPUTE_FRAMES is required: appending the missing parameters shifts the handler's locals
        // (every VarInsn/Iinc/LVT entry at or after the callback moved by addedSlots) while the
        // StackMapTable frames the handler carries still describe the OLD slot layout. Mixin inlines
        // these handler bodies into the game class, and a stale frame riding along surfaces as
        // "VerifyError: Expecting a stackmap frame" / "Bad local variable type" on the GAME class the
        // first time it links (VFP's ClientPacketListener handlers, fabric-data-attachment's respawn
        // bridge - all died that way). The common-superclass lookup needs a hierarchy the jar alone
        // cannot answer, so it falls back to java/lang/Object: a verifier-acceptable answer wherever
        // two unrelated reference types merge, which is all these synthetic handlers ever need.
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                try {
                    return super.getCommonSuperClass(type1, type2);
                } catch (Throwable t) {
                    return "java/lang/Object";
                }
            }
        };
        node.accept(writer);
        return writer.toByteArray();
    }
}
