package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Widen {@code @WrapOperation} handlers for parameters NeoForge appended to the wrapped method. */
public final class WidenWrapOperationPass implements TargetAwarePass {
    public static final WidenWrapOperationPass INSTANCE = new WidenWrapOperationPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(WidenWrapOperationPass.class);
    private static final String WRAP_OPERATION_DESC = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
    private static final String OPERATION = "com.llamalad7.mixinextras.injector.wrapoperation.Operation";
    private static final String OPERATION_OWNER = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
    private static final String OPERATION_CALL_DESC = "([Ljava/lang/Object;)Ljava/lang/Object;";

    private WidenWrapOperationPass() {}

    @Override
    public String id() {
        return "widen-wrap-operation-handlers";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> targetBytecode) {
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var changed = false;
        var resolvedOwners = new java.util.HashMap<String, ClassNode>();
        for (var handler : node.methods) {
            var wrap = findAnnotation(handler, WRAP_OPERATION_DESC);
            if (wrap == null) {
                continue;
            }
            var args = Type.getArgumentTypes(handler.desc);
            var operationIndex = -1;
            for (var i = 0; i < args.length; i++) {
                if (args[i].getClassName().equals(OPERATION)) {
                    operationIndex = i;
                    break;
                }
            }
            // The wrapper is the last parameter by convention, and anything after it would be
            // MixinExtras sugar this rewrite does not carry along.
            if (operationIndex <= 0 || operationIndex != args.length - 1) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: the Operation is not the last parameter",
                        node.name.replace('/', '.'), handler.name);
                continue;
            }
            var prefix = new Type[operationIndex];
            System.arraycopy(args, 0, prefix, 0, operationIndex);

            var target = annotationDescriptor(wrap);
            if (target == null) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: no target descriptor in the annotation",
                        node.name.replace('/', '.'), handler.name);
                continue;
            }
            var open = target.indexOf('(');
            var close = target.indexOf(')');
            if (open < 0 || close <= open) {
                continue;
            }
            // The descriptor names its owner, and the wrapped method lives there - not necessarily in the
            // mixin's own target class (the mixin targets the class whose code makes the call; the call
            // itself usually goes to another class entirely).
            var ownerEnd = target.lastIndexOf(';', open);
            if (!target.startsWith("L") || ownerEnd < 0) {
                continue;
            }
            var owner = target.substring(1, ownerEnd);
            var name = target.substring(ownerEnd + 1, open);
            var desc = target.substring(open);
            ClassNode wrappedOwner = null;
            if (!resolvedOwners.containsKey(owner)) {
                var ownerBytes = targetBytecode.apply(owner);
                if (ownerBytes != null) {
                    try {
                        var ownerNode = new ClassNode();
                        new ClassReader(ownerBytes).accept(ownerNode, 0);
                        wrappedOwner = ownerNode;
                    } catch (Throwable t) {
                        // Fall through: the owner is reported as unresolvable below.
                    }
                }
                resolvedOwners.put(owner, wrappedOwner);
            } else {
                wrappedOwner = resolvedOwners.get(owner);
            }
            if (wrappedOwner == null) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: cannot resolve the owner of {}{}",
                        node.name.replace('/', '.'), handler.name, name, desc);
                continue;
            }
            MethodNode wrapped = null;
            for (var candidate : wrappedOwner.methods) {
                if (candidate.name.equals(name) && candidate.desc.equals(desc)) {
                    wrapped = candidate;
                    break;
                }
            }
            if (wrapped == null) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: {} does not declare {}{}",
                        node.name.replace('/', '.'), handler.name, wrappedOwner.name.replace('/', '.'), name, desc);
                continue;
            }
            if ((wrapped.access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: {} is an instance method",
                        node.name.replace('/', '.'), handler.name, name);
                continue;
            }
            var wrappedArgs = Type.getArgumentTypes(wrapped.desc);
            if (wrappedArgs.length <= prefix.length) {
                continue;
            }
            var missing = new Type[wrappedArgs.length - prefix.length];
            System.arraycopy(wrappedArgs, prefix.length, missing, 0, missing.length);

            // The pass widens the descriptor for the whole handler but can grow only one argument
            // array; a handler with several Operation.call sites would keep the others at the old
            // arity and throw inside MixinExtras. Leave such a handler alone.
            var operationCalls = 0;
            for (var insn : handler.instructions) {
                if (insn instanceof MethodInsnNode call && OPERATION_OWNER.equals(call.owner)
                        && "call".equals(call.name) && OPERATION_CALL_DESC.equals(call.desc)) {
                    operationCalls++;
                }
            }
            if (operationCalls != 1) {
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: {} Operation.call site(s)",
                        node.name.replace('/', '.'), handler.name, operationCalls);
                continue;
            }

            var newArgs = new Type[wrappedArgs.length + 1];
            System.arraycopy(prefix, 0, newArgs, 0, prefix.length);
            System.arraycopy(missing, 0, newArgs, prefix.length, missing.length);
            newArgs[wrappedArgs.length] = args[operationIndex];

            var isStatic = (handler.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
            var oldOperationSlot = isStatic ? 0 : 1;
            for (var param : prefix) {
                oldOperationSlot += param.getSize();
            }
            var addedSlots = 0;
            for (var missingType : missing) {
                addedSlots += missingType.getSize();
            }

            for (var insn : handler.instructions) {
                if (insn instanceof VarInsnNode varInsn && varInsn.var >= oldOperationSlot) {
                    varInsn.var += addedSlots;
                } else if (insn instanceof IincInsnNode iinc && iinc.var >= oldOperationSlot) {
                    iinc.var += addedSlots;
                }
            }
            if (handler.localVariables != null) {
                for (var local : handler.localVariables) {
                    if (local.index >= oldOperationSlot) {
                        local.index += addedSlots;
                    }
                }
            }
            handler.signature = null;
            handler.maxLocals += addedSlots;
            handler.desc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), newArgs);
            // The array the handler passes to Operation.call is built with the old arity; grow it and hand
            padParameterAnnotations(handler);
            // the appended parameters over at the end, where the wrapped method expects them.
            if (!extendOperationCallArray(handler, prefix.length, missing, isStatic, addedSlots)) {
                // Put the method back the way it was: a handler whose call would still have the old arity
                // must not be left half-widened.
                handler.desc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), args);
                handler.maxLocals -= addedSlots;
                for (var insn : handler.instructions) {
                    if (insn instanceof VarInsnNode varInsn && varInsn.var >= oldOperationSlot + addedSlots) {
                        varInsn.var -= addedSlots;
                    } else if (insn instanceof IincInsnNode iinc && iinc.var >= oldOperationSlot + addedSlots) {
                        iinc.var -= addedSlots;
                    }
                }
                LOGGER.debug("[NeoFobric] Not widening @WrapOperation handler {}#{}: its Operation.call could not be found",
                        node.name.replace('/', '.'), handler.name);
                continue;
            }

            LOGGER.info("[NeoFobric] Widened @WrapOperation handler {}#{} for {}.{}{}", node.name.replace('/', '.'),
                    handler.name, wrappedOwner.name.replace('/', '.'), name, wrapped.desc);
            changed = true;
        }

        if (!changed) {
            return null;
        }
        var writer = frameWriter();
        node.accept(writer);
        return writer.toByteArray();
    }

    private static String annotationDescriptor(AnnotationNode annotation) {
        // Only @At.target describes the wrapped call. Scanning every string value returned the
        // handler's own `method` selector first whenever it carried a descriptor, so the pass read the
        // mixin host as the call target (or skipped widening entirely).
        if (annotation.values == null) {
            return null;
        }
        for (var i = 0; i + 1 < annotation.values.size(); i += 2) {
            var value = annotation.values.get(i + 1);
            if (value instanceof AnnotationNode nested) {
                if ("Lorg/spongepowered/asm/mixin/injection/At;".equals(nested.desc)) {
                    var target = readStringValue(nested, "target");
                    if (target != null && target.indexOf('(') >= 0) {
                        return target;
                    }
                }
                var found = annotationDescriptor(nested);
                if (found != null) {
                    return found;
                }
            } else if (value instanceof List<?> list) {
                for (var element : list) {
                    if (element instanceof AnnotationNode nested) {
                        if ("Lorg/spongepowered/asm/mixin/injection/At;".equals(nested.desc)) {
                            var target = readStringValue(nested, "target");
                            if (target != null && target.indexOf('(') >= 0) {
                                return target;
                            }
                        }
                        var found = annotationDescriptor(nested);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static boolean extendOperationCallArray(MethodNode handler, int prefixLength, Type[] missing,
            boolean handlerIsStatic, int addedSlots) {
        org.objectweb.asm.tree.MethodInsnNode call = null;
        for (var insn : handler.instructions) {
            if (insn instanceof org.objectweb.asm.tree.MethodInsnNode methodInsn
                    && OPERATION_OWNER.equals(methodInsn.owner) && "call".equals(methodInsn.name)
                    && OPERATION_CALL_DESC.equals(methodInsn.desc)) {
                call = methodInsn;
                break;
            }
        }
        if (call == null) {
            return false;
        }

        // Walk back to the array construction: ANEWARRAY java/lang/Object, preceded by its size constant.
        org.objectweb.asm.tree.AbstractInsnNode arrayCreation = call.getPrevious();
        while (arrayCreation != null && !(arrayCreation instanceof org.objectweb.asm.tree.TypeInsnNode typeInsn
                && typeInsn.getOpcode() == org.objectweb.asm.Opcodes.ANEWARRAY)) {
            arrayCreation = arrayCreation.getPrevious();
        }
        if (arrayCreation == null) {
            return false;
        }
        var sizeInsn = prevRealInstruction(arrayCreation);
        var size = sizeInsn == null ? null : intConstantValue(sizeInsn);
        if (size == null) {
            return false;
        }
        handler.instructions.set(sizeInsn, intConstant(size + missing.length));

        // The slots the appended parameters live in, taken from the handler's new descriptor: the prefix
        // keeps its positions, the appended parameters follow it.
        var newArgs = Type.getArgumentTypes(handler.desc);
        var appendedSlots = new int[missing.length];
        var slot = handlerIsStatic ? 0 : 1;
        for (var i = 0; i < newArgs.length; i++) {
            if (i >= prefixLength && i < prefixLength + missing.length) {
                appendedSlots[i - prefixLength] = slot;
            }
            slot += newArgs[i].getSize();
        }

        var inserts = new org.objectweb.asm.tree.InsnList();
        var maxExtra = 2; // DUP plus the index, at least
        for (var i = 0; i < missing.length; i++) {
            var missingType = missing[i];
            inserts.add(new InsnNode(Opcodes.DUP));
            inserts.add(intConstant(prefixLength + i));
            inserts.add(new VarInsnNode(missingType.getOpcode(Opcodes.ILOAD), appendedSlots[i]));
            // Operation.call takes Object[]; a primitive appended parameter has to be boxed, and ALOAD
            // on a primitive slot is invalid bytecode in the first place.
            var sort = missingType.getSort();
            if (sort >= org.objectweb.asm.Type.BOOLEAN && sort <= org.objectweb.asm.Type.DOUBLE) {
                var wrapper = switch (sort) {
                    case org.objectweb.asm.Type.BOOLEAN -> "java/lang/Boolean";
                    case org.objectweb.asm.Type.CHAR -> "java/lang/Character";
                    case org.objectweb.asm.Type.BYTE -> "java/lang/Byte";
                    case org.objectweb.asm.Type.SHORT -> "java/lang/Short";
                    case org.objectweb.asm.Type.INT -> "java/lang/Integer";
                    case org.objectweb.asm.Type.FLOAT -> "java/lang/Float";
                    case org.objectweb.asm.Type.LONG -> "java/lang/Long";
                    default -> "java/lang/Double";
                };
                inserts.add(new MethodInsnNode(Opcodes.INVOKESTATIC, wrapper, "valueOf",
                        "(" + missingType.getDescriptor() + ")L" + wrapper + ";", false));
            }
            inserts.add(new InsnNode(Opcodes.AASTORE));
            maxExtra = Math.max(maxExtra, 2 + missingType.getSize());
        }
        handler.instructions.insertBefore(call, inserts);
        handler.maxStack += maxExtra;
        return true;
    }

    private static org.objectweb.asm.tree.AbstractInsnNode prevRealInstruction(org.objectweb.asm.tree.AbstractInsnNode insn) {
        var previous = insn.getPrevious();
        while (previous != null && previous.getOpcode() < 0) {
            previous = previous.getPrevious();
        }
        return previous;
    }

    private static Integer intConstantValue(org.objectweb.asm.tree.AbstractInsnNode insn) {
        if (insn instanceof InsnNode plain) {
            var opcode = plain.getOpcode();
            if (opcode == org.objectweb.asm.Opcodes.ICONST_M1) {
                return -1;
            }
            if (opcode >= org.objectweb.asm.Opcodes.ICONST_0 && opcode <= org.objectweb.asm.Opcodes.ICONST_5) {
                return opcode - org.objectweb.asm.Opcodes.ICONST_0;
            }
        }
        if (insn instanceof org.objectweb.asm.tree.IntInsnNode intInsn
                && (intInsn.getOpcode() == org.objectweb.asm.Opcodes.BIPUSH
                        || intInsn.getOpcode() == org.objectweb.asm.Opcodes.SIPUSH)) {
            return intInsn.operand;
        }
        if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof Integer value) {
            return value;
        }
        return null;
    }

    private static org.objectweb.asm.tree.AbstractInsnNode intConstant(int value) {
        if (value >= -1 && value <= 5) {
            return new InsnNode(org.objectweb.asm.Opcodes.ICONST_0 + value);
        }
        if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            return new org.objectweb.asm.tree.IntInsnNode(org.objectweb.asm.Opcodes.BIPUSH, value);
        }
        if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            return new org.objectweb.asm.tree.IntInsnNode(org.objectweb.asm.Opcodes.SIPUSH, value);
        }
        return new org.objectweb.asm.tree.LdcInsnNode(value);
    }
}
