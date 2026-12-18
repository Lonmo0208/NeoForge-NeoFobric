package net.neoforged.fabricbridge.transform;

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
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/** Restores re-shaped vanilla helper overloads for Fabric callers. */
final class VanillaShapeShims {
    private static final Logger LOGGER = LoggerFactory.getLogger(VanillaShapeShims.class);

    private VanillaShapeShims() {}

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
            shimMethod.instructions.add(new InsnNode(
                    FabricDuckInterfaceSupport.returnOpcode(org.objectweb.asm.Type.getReturnType(shim.oldDesc).getDescriptor())));
            shimMethod.maxStack = 3;
            shimMethod.maxLocals = 3;
            node.methods.add(shimMethod);
            LOGGER.info("[NeoFobric] Restored {}.{}{} (delegates to the re-shaped {}) for Fabric callers",
                    node.name.replace('/', '.'), shim.name, shim.oldDesc, reshaped.desc);
            added = true;
        }
        return added;
    }

    static record VanillaShapeShim(String name, String oldDesc, String newFirstArg, String blockStateGetter) {}

    static final Map<String, List<VanillaShapeShim>> VANILLA_SHAPE_SHIMS = Map.of(
            "net/minecraft/world/level/block/CropBlock", List.of(
                    // 26.1.2: getGrowthSpeed(Block, BlockGetter, BlockPos) -> (BlockState, ...).
                    new VanillaShapeShim("getGrowthSpeed",
                            "(Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/block/BlockGetter;"
                                    + "Lnet/minecraft/core/BlockPos;)F",
                            "Lnet/minecraft/world/level/block/state/BlockState;", "defaultBlockState")));

}