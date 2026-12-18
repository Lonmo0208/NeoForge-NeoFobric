package net.neoforged.fabricbridge.transform;

import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fabricbridge.config.BridgeOptions;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweaker;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fabricbridge.FabricBridge;
import net.neoforged.fabricbridge.compbridlnk.PolymerCompat;
import net.neoforged.fabricbridge.compbridlnk.SodiumCompat;
import net.neoforged.fabricbridge.discovery.FabricJarRegistry;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/** Repairs Mixin parameter-annotation tables, restores re-shaped vanilla helper overloads and drops stripped sugar handlers. */
final class VanillaShapeShims {
    private static final Logger LOGGER = LoggerFactory.getLogger(VanillaShapeShims.class);

    private VanillaShapeShims() {}

    /**
     * Keeps every method's parameter-annotation arrays the same length as its descriptor.
     *
     * <p>ASM indexes those arrays once per descriptor parameter when it serialises the class. A mixin
     * machinery that strips a handler parameter (MixinExtras' sugar bookkeeping) or a widening pass that
     * appends one can leave the array longer than the descriptor, and the write then dies with
     * {@code ArrayIndexOutOfBoundsException: Index 1 out of bounds for length 1} while the game class
     * loads - far away from the injection that caused it. Trimming here is safe: an annotation for a
     * parameter the method no longer has describes nothing.
     */
    static void sanitizeParameterAnnotations(ClassNode node) {
        for (var method : node.methods) {
            var argumentCount = org.objectweb.asm.Type.getArgumentTypes(method.desc).length;
            var visible = method.visibleParameterAnnotations;
            var invisible = method.invisibleParameterAnnotations;
            // ASM's MethodNode carries the attribute's num_parameters separately from the array it
            // indexes (visibleAnnotableParameterCount). MixinExtras shortens a sugar handler's
            // descriptor after copying its parameter annotations, and Mixin still merges the handler
            // into the target - leaving e.g. count=2 over an array of 1. MethodWriter then walks past
            // the array and the class write dies with an AIOOBE that names no method at all. Reset the
            // counts to 0 (ASM then derives num_parameters from the array) and fit the arrays to the
            // descriptor, which is the only shape a class file may carry.
            var mismatched = (visible != null && (visible.length != argumentCount || method.visibleAnnotableParameterCount > visible.length))
                    || (invisible != null && (invisible.length != argumentCount || method.invisibleAnnotableParameterCount > invisible.length));
            if (mismatched && REPORTED_PARAMETER_ANNOTATIONS.add(node.name + '#' + method.name + method.desc
                    + '#' + (visible == null ? -1 : visible.length) + '#' + method.visibleAnnotableParameterCount
                    + '#' + (invisible == null ? -1 : invisible.length) + '#' + method.invisibleAnnotableParameterCount)) {
                LOGGER.info("[NeoFobric] Repairing parameter annotations of {}.{}{}: visible={} count={},"
                                + " invisible={} count={}, descriptor arguments={}",
                        node.name.replace('/', '.'), method.name, method.desc,
                        visible == null ? "none" : visible.length, method.visibleAnnotableParameterCount,
                        invisible == null ? "none" : invisible.length, method.invisibleAnnotableParameterCount,
                        argumentCount);
            }
            method.visibleAnnotableParameterCount = 0;
            method.invisibleAnnotableParameterCount = 0;
            method.visibleParameterAnnotations = fit(visible, argumentCount);
            method.invisibleParameterAnnotations = fit(invisible, argumentCount);
        }
    }

    /**
     * Adds the vanilla-shaped overloads of {@link #VANILLA_SHAPE_SHIMS} to the class that lost them.
     *
     * @return whether a method was added
     */
    static boolean addVanillaShapeShims(ClassNode node) {
        var shims = VANILLA_SHAPE_SHIMS.get(node.name);
        if (shims == null) {
            return false;
        }
        var added = false;
        for (var shim : shims) {
            if (FabricDuckInterfaceSupport.findMethod(node, shim.name, shim.oldDesc) != null) {
                continue;
            }
            MethodNode reshaped = null;
            for (var candidate : node.methods) {
                if (!candidate.name.equals(shim.name) || (candidate.access & Opcodes.ACC_STATIC) == 0) {
                    continue;
                }
                var arguments = org.objectweb.asm.Type.getArgumentTypes(candidate.desc);
                if (arguments.length != 3 || !arguments[0].getDescriptor().equals(shim.newFirstArg)) {
                    continue;
                }
                reshaped = candidate;
                break;
            }
            if (reshaped == null) {
                continue;
            }
            var shimMethod = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, shim.name, shim.oldDesc, null, null);
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            shimMethod.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "net/minecraft/world/level/block/Block", shim.blockStateGetter,
                    "()" + shim.newFirstArg, false));
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            shimMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
            shimMethod.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    node.name, reshaped.name, reshaped.desc, false));
            shimMethod.instructions.add(new InsnNode(FabricDuckInterfaceSupport.returnOpcode(org.objectweb.asm.Type.getReturnType(shim.oldDesc))));
            shimMethod.maxStack = 3;
            shimMethod.maxLocals = 3;
            node.methods.add(shimMethod);
            LOGGER.info("[NeoFobric] Restored {}.{}{} (delegates to the re-shaped {}) for Fabric callers",
                    node.name.replace('/', '.'), shim.name, shim.oldDesc, reshaped.desc);
            added = true;
        }
        return added;
    }

    /**
     * Drops mixin handler methods that a failed injection left with a shortened descriptor.
     *
     * <p>MixinExtras rewrites a handler's descriptor before it injects - the trailing sugar parameters
     * ({@code @Local}, {@code @Share}, ...) are removed so the injector sees the plain handler - and it
     * restores them in {@code SugarInjector#reSugarHandler} <em>after</em> a successful inject. When the
     * injector throws instead (a generated mixin whose target call is absent: "expected 1 invocation(s)
     * but 0 succeeded"), the restore never runs, and Mixin still merges the handler into the target class:
     * bytes that read the sugar parameters, under a descriptor that no longer has them. The class then
     * fails its own verification when it loads:
     * {@code VerifyError: Bad local variable type ... locals[2] is not assignable to reference type}
     * (measured on the AsyncParticles generated mixins and {@code QuadParticleGroup}).
     *
     * <p>The signal is exact: a method that <em>reads</em> a local slot it never stores, at or beyond its
     * descriptor's parameter slots, can only be a handler whose parameters were taken away. Ordinary
     * bytecode always stores a local before reading it, so nothing else matches. With no call site in the
     * class the method is dead - the injection it belonged to inserted nothing - and dropping it restores
     * the class to what it looked like before that mixin, which is the only state that verifies.
     */
    static boolean dropStrippedSugarHandlers(ClassNode node) {
        var referenced = new java.util.HashSet<String>();
        for (var method : node.methods) {
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call) {
                    if (node.name.equals(call.owner)) {
                        referenced.add(call.name + call.desc);
                    }
                } else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                    // A lambda body is reached through a method handle, not through a call instruction.
                    for (var argument : indy.bsmArgs) {
                        if (argument instanceof org.objectweb.asm.Handle handle && node.name.equals(handle.getOwner())) {
                            referenced.add(handle.getName() + handle.getDesc());
                        }
                    }
                }
            }
        }
        var dropped = false;
        for (var iterator = node.methods.iterator(); iterator.hasNext();) {
            var method = iterator.next();
            if (method.instructions == null || method.instructions.size() == 0) {
                continue;
            }
            var parameterSlots = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (var argument : org.objectweb.asm.Type.getArgumentTypes(method.desc)) {
                parameterSlots += argument.getSize();
            }
            var stored = new java.util.HashSet<Integer>();
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode variable
                        && variable.getOpcode() >= Opcodes.ISTORE && variable.getOpcode() <= Opcodes.ASTORE) {
                    stored.add(variable.var);
                } else if (insn instanceof org.objectweb.asm.tree.IincInsnNode increment) {
                    stored.add(increment.var);
                }
            }
            var lostParameter = -1;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode variable
                        && variable.getOpcode() >= Opcodes.ILOAD && variable.getOpcode() <= Opcodes.ALOAD
                        && variable.var >= parameterSlots && !stored.contains(variable.var)) {
                    lostParameter = Math.max(lostParameter, variable.var);
                }
            }
            if (lostParameter < 0) {
                continue;
            }
            var key = method.name + method.desc;
            if (referenced.contains(key)) {
                // Something still calls it, so removing the method would only move the failure to the
                // call site; leave it and let the class loader name the method if it ever runs.
                LOGGER.warn("[NeoFobric] {}.{}{} reads local {} beyond its parameters and is still called;"
                                + " leaving it in place (a mixin injection failed halfway)",
                        node.name.replace('/', '.'), method.name, method.desc, lostParameter);
                continue;
            }
            LOGGER.info("[NeoFobric] Dropped {} from {} - a failed mixin injection left it reading local {},"
                            + " which its shortened descriptor {} no longer declares",
                    method.name + method.desc, node.name.replace('/', '.'), lostParameter, method.desc);
            iterator.remove();
            dropped = true;
        }
        return dropped;
    }

    static List<org.objectweb.asm.tree.AnnotationNode>[] fit(
            List<org.objectweb.asm.tree.AnnotationNode>[] annotations, int count) {
        if (annotations == null || annotations.length == count) {
            return annotations;
        }
        @SuppressWarnings("unchecked")
        var fitted = (List<org.objectweb.asm.tree.AnnotationNode>[]) new List<?>[count];
        System.arraycopy(annotations, 0, fitted, 0, Math.min(annotations.length, count));
        return fitted;
    }

    static record VanillaShapeShim(String name, String oldDesc, String newFirstArg, String blockStateGetter) {}

    static final Set<String> REPORTED_PARAMETER_ANNOTATIONS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final Map<String, List<VanillaShapeShim>> VANILLA_SHAPE_SHIMS = Map.of(
            "net/minecraft/world/level/block/CropBlock", List.of(
                    // 26.2/26.3: getGrowthSpeed(Block, BlockGetter, BlockPos) -> (BlockState, ...).
                    new VanillaShapeShim("getGrowthSpeed",
                            "(Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/BlockGetter;"
                                    + "Lnet/minecraft/core/BlockPos;)F",
                            "Lnet/minecraft/world/level/block/state/BlockState;", "defaultBlockState")));

}