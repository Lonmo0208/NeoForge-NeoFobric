package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Points named injections at the methods NeoForge moved their bodies into. */
public final class RetargetInjectionMethodsPass implements TargetAwarePass {
    public static final RetargetInjectionMethodsPass INSTANCE = new RetargetInjectionMethodsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetInjectionMethodsPass.class);
    /**
     * Injection targets whose method NeoForge moved the body of, named per allowlisted mixin class.
     *
     * <p>Each of these wrappers still exists under the old name and still resolves, so the injection applies
     * and simply finds nothing - a silent loss of whatever Fabric fired from the body. Where the new body is
     * reachable it is worth following, and ForgifiedFabricAPI's own copies name the same new methods:
     * <ul>
     * <li>{@code AnvilMenuMixin}: NeoForge wraps {@code createResult} to fire AnvilUpdateEvent with the vanilla
     * result, and the body became {@code createResultInternal} - without this Fabric's AllowEnchanting event
     * never fires for the anvil.</li>
     * <li>{@code LanguageMixin}: the translation parse gained a component consumer, and the resource read moved
     * into the three-argument {@code parseTranslations} - without this mod-provided server language files are
     * not read.</li>
     * <li>{@code ServerConfigurationPacketListenerImplMixin}: {@code startConfiguration} now only kicks off the
     * configuration phase, whose body is {@code runConfiguration} - without this the server's known-packs list
     * is no longer narrowed to the packs it started with.</li>
     * <li>{@code ServerPlayerMixin} (entity events): the body of {@code startSleepInBed} became the one-argument
     * lambda it hands to {@code Optional#map}, so all three of Fabric's sleep hooks (sleeping direction, respawn
     * point, nearby monsters) sit in the lambda now.</li>
     * </ul>
     */
    private static final java.util.Map<String, java.util.Map<String, String>> RETARGETED_INJECTION_METHODS = java.util.Map.of(
            "net/fabricmc/fabric/mixin/item/AnvilMenuMixin",
            java.util.Map.of("createResult", "createResultInternal"),
            "net/fabricmc/fabric/mixin/resource/server/LanguageMixin",
            java.util.Map.of("parseTranslations(Ljava/util/function/BiConsumer;Ljava/lang/String;)V",
                    "parseTranslations(Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;Ljava/lang/String;)V"),
            "net/fabricmc/fabric/mixin/resource/ServerConfigurationPacketListenerImplMixin",
            java.util.Map.of("startConfiguration", "runConfiguration"),
            "net/fabricmc/fabric/mixin/entity/event/ServerPlayerMixin",
            java.util.Map.of("startSleepInBed", "lambda$startSleepInBed$0"),
            // NeoForge moved the parse loop of SimpleJsonResourceReloadListener#prepare into the static
            // scanDirectory helper; Fabric's resource-conditions WrapOperation stayed anchored on the
            // prepare-time Codec.parse, found no callsite and left a MixinExtras bridge behind that read
            // the sugar slot the target frame no longer had - VerifyError on the game class the moment it
            // loaded (fabric-api alone reproduces it). scanDirectory carries the same call and the same
            // "entry" local the handler captures.
            "net/fabricmc/fabric/mixin/resource/conditions/SimpleJsonResourceReloadListenerMixin",
            java.util.Map.of("prepare", "scanDirectory"));


    private RetargetInjectionMethodsPass() {}

    @Override
    public String id() {
        return "retarget-injection-methods";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> resolver) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        var moved = RETARGETED_INJECTION_METHODS.get(internalName);
        if (moved == null) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        var changed = false;
        var retargetedHandlers = new ArrayList<MethodNode>();
        for (var method : node.methods) {
            for (var annotation : allAnnotationsOf(method)) {
                var target = readStringValue(annotation, "method");
                var replacement = target == null ? null : moved.get(target);
                if (replacement != null) {
                    writeStringValue(annotation, "method", replacement);
                    retargetedHandlers.add(method);
                    changed = true;
                }
            }
        }

        if (!changed) {
            return null;
        }
        // A selector that now names the method the anchor moved into can leave the handler's captured
        // arguments describing the OLD host - realign exactly these handlers, nothing else.
        var realigned = 0;
        for (var handler : retargetedHandlers) {
            if (realignCapturedRegion(node, handler, resolver)) {
                realigned++;
            }
        }
        LOGGER.info("[NeoFobric] Pointed the injections in {} at the method(s) NeoForge moved the body into: {}{}",
                internalName, moved, realigned == 0 ? "" : "; realigned " + realigned + " handler(s) to the new host's parameters");
        if (realigned == 0) {
            var writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        }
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

    private static boolean realignCapturedRegion(ClassNode node, MethodNode handler,
            java.util.function.Function<String, byte[]> resolver) {
        var redirect = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Redirect;");
        if (redirect == null) {
            return false;
        }
        if (usesHostFrame(handler)) {
            return false; // sugar reads the host's frame by name/ordinal; a parameter rewrite breaks the binding
        }
        var targets = mixinTargets(node);
        if (targets.isEmpty()) {
            return false;
        }
        var at = singleInvokeAt(redirect);
        if (at == null) {
            return false;
        }
        var anchorTarget = readStringValue(at, "target");
        if (anchorTarget == null) {
            return false;
        }
        var anchor = parseCallTarget(anchorTarget);
        if (anchor == null || anchor.name().equals("<init>")) {
            return false;
        }
        var selector = singleMethodTarget(redirect);
        if (selector == null || selector.contains("(")) {
            return false;
        }

        // Exactly one method named by the selector, across every target class, may contain the anchor:
        // with more the binding would be a guess.
        org.objectweb.asm.tree.MethodInsnNode anchorInsn = null;
        MethodNode host = null;
        var ambiguous = false;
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
            for (var candidate : targetNode.methods) {
                if (!candidate.name.equals(selector)) {
                    continue;
                }
                for (var insn : candidate.instructions) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && call.owner.equals(anchor.owner()) && call.name.equals(anchor.name())
                            && call.desc.equals(anchor.desc())) {
                        if (host != null) {
                            ambiguous = true;
                        }
                        host = candidate;
                        anchorInsn = call;
                        break;
                    }
                }
                if (ambiguous) {
                    break;
                }
            }
            if (ambiguous) {
                break;
            }
        }
        if (ambiguous || host == null || anchorInsn == null) {
            return false;
        }

        var callArgs = Type.getArgumentTypes(anchor.desc());
        var callStatic = anchorInsn.getOpcode() == Opcodes.INVOKESTATIC;
        var receiverOffset = callStatic ? 0 : 1;
        var callSideLength = callArgs.length + receiverOffset;
        var handlerArgs = Type.getArgumentTypes(handler.desc);
        if (handlerArgs.length < callSideLength) {
            return false;
        }
        var prefixMatches = true;
        for (var i = 0; i < callArgs.length; i++) {
            if (!callArgs[i].equals(handlerArgs[receiverOffset + i])) {
                prefixMatches = false;
                break;
            }
        }
        if (!prefixMatches) {
            return false;
        }
        var capturedOld = new Type[handlerArgs.length - callSideLength];
        System.arraycopy(handlerArgs, callSideLength, capturedOld, 0, capturedOld.length);
        var hostParams = Type.getArgumentTypes(host.desc);
        if (java.util.Arrays.equals(capturedOld, hostParams)) {
            return false; // already aligned
        }

        // The call side stays; only the captured region is rewritten. Map every old captured slot to a new
        // captured slot of the same type (order-preserving first fit); old types the new host does not declare
        // drop out - the body must not read them. Wide slots refuse the whole rewrite.
        var wide = false;
        for (var type : hostParams) {
            if (type.getSize() == 2) {
                wide = true;
            }
        }
        for (var type : capturedOld) {
            if (type.getSize() == 2) {
                wide = true;
            }
        }
        if (wide) {
            return false;
        }
        var handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
        var oldSlotCount = handlerStatic ? 0 : 1;
        for (var type : handlerArgs) {
            oldSlotCount += type.getSize();
        }
        // Refuse a rewrite that changes the total argument width: the handler's own locals sit right
        // after the parameters and would have to move by the delta, which this pass does not do. The
        // descriptor fixer refuses the same shape for the same reason.
        var newSlotCount = handlerStatic ? 0 : 1;
        for (var i = 0; i < callSideLength; i++) {
            newSlotCount += handlerArgs[i].getSize();
        }
        for (var type : hostParams) {
            newSlotCount += type.getSize();
        }
        if (newSlotCount != oldSlotCount) {
            return false;
        }
        var moves = new int[oldSlotCount]; // slot -> new slot; -1 = dropped
        java.util.Arrays.fill(moves, -1);
        if (!handlerStatic) {
            // The receiver's LVT entry must survive the remap; leaving moves[0] = -1 deleted it.
            moves[0] = 0;
        }
        // Which old argument each new argument keeps its (generic) signature entry from; -1 is brand-new.
        var readable = true;
        var slot = handlerStatic ? 0 : 1;
        for (var i = 0; i < callSideLength; i++) {
            moves[slot] = slot;
            slot += handlerArgs[i].getSize();
        }
        // The new layout's captured region starts after the receiver and the call arguments.
        var newCapturedStart = (handlerStatic ? 0 : 1) + receiverOffset;
        for (var type : callArgs) {
            newCapturedStart += type.getSize();
        }
        var claimed = new boolean[hostParams.length];
        var sigSource = new int[callSideLength + hostParams.length];
        for (var i = 0; i < callSideLength; i++) {
            sigSource[i] = i;
        }
        java.util.Arrays.fill(sigSource, callSideLength, sigSource.length, -1);
        for (var c = 0; c < capturedOld.length; c++) {
            var type = capturedOld[c];
            var mapped = -1;
            var matched = -1;
            var walk = newCapturedStart;
            for (var p = 0; p < hostParams.length; p++) {
                if (!claimed[p] && hostParams[p].equals(type)) {
                    claimed[p] = true;
                    mapped = walk;
                    matched = p;
                    break;
                }
                walk += hostParams[p].getSize();
            }
            if (mapped >= 0) {
                moves[slot] = mapped;
                sigSource[callSideLength + matched] = callSideLength + c;
            } else {
                // The type disappeared from the host: the body must never read this slot.
                for (var insn : handler.instructions) {
                    if (insn instanceof VarInsnNode varInsn && varInsn.var == slot
                            || insn instanceof IincInsnNode iinc && iinc.var == slot) {
                        readable = false;
                        break;
                    }
                }
                if (!readable) {
                    return false;
                }
            }
            slot += type.getSize();
        }

        // Build the new descriptor: call side + the host's parameters, then rebuild the generic signature the
        // same way (the parameters the host kept keep their entries, brand-new ones degrade to the plain
        // descriptor, dropped ones disappear).
        var newArgs = new Type[callSideLength + hostParams.length];
        for (var i = 0; i < callSideLength; i++) {
            newArgs[i] = handlerArgs[i];
        }
        System.arraycopy(hostParams, 0, newArgs, callSideLength, hostParams.length);
        var oldDesc = handler.desc;
        var newDesc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), newArgs);
        if (handler.signature != null) {
            var rebuilt = rebuildMethodSignature(handler.signature, newArgs, sigSource, handlerArgs);
            if (rebuilt == null) {
                return false;
            }
            handler.signature = rebuilt;
        }
        handler.desc = newDesc;
        // Move each annotation to the parameter that now carries its old value, not merely pad the
        // arrays: the captured region is rewritten by type, so a fixed index would attach @Local/@Share
        // sugar to whatever host parameter happens to sit there. Independent of the LocalVariableTable.
        remapParameterAnnotations(handler, sigSource, newArgs.length);
        if (handler.localVariables != null) {
            var it = handler.localVariables.iterator();
            while (it.hasNext()) {
                var local = it.next();
                if (local.index >= 0 && local.index < moves.length) {
                    if (moves[local.index] < 0) {
                        it.remove();
                        continue;
                    }
                    local.index = moves[local.index];
                }
            }
        }
        for (var insn : handler.instructions) {
            if (insn instanceof VarInsnNode varInsn && varInsn.var >= 0 && varInsn.var < moves.length
                    && moves[varInsn.var] >= 0) {
                varInsn.var = moves[varInsn.var];
            } else if (insn instanceof IincInsnNode iinc && iinc.var >= 0 && iinc.var < moves.length
                    && moves[iinc.var] >= 0) {
                iinc.var = moves[iinc.var];
            }
        }
        LOGGER.info("[NeoFobric] Realigned the captured arguments of {}#{} from {} to the parameters of the method the anchor moved into: {}{}",
                node.name.replace('/', '.'), handler.name, oldDesc, host.name, host.desc);
        return true;
    }
    private static boolean usesHostFrame(org.objectweb.asm.tree.MethodNode handler) {
        // MixinExtras' sugar carries CLASS retention, so it lands in the invisible list; both are read.
        return declaresSugar(handler.visibleParameterAnnotations)
                || declaresSugar(handler.invisibleParameterAnnotations);
    }

}
