package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MergeRegistryListSwapPass implements BytecodePass {
    public static final MergeRegistryListSwapPass INSTANCE = new MergeRegistryListSwapPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(MergeRegistryListSwapPass.class);

    private MergeRegistryListSwapPass() {}

    @Override
    public String id() {
        return "merge-registry-list-swap";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (!"net/fabricmc/fabric/mixin/registry/sync/WorldLoaderMixin".equals(internalName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        for (var method : node.methods) {
            if (!"modifyLoadedEntries".equals(method.name) || !"(Ljava/util/List;)Ljava/util/List;".equals(method.desc)) {
                continue;
            }
            // The Fabric-side API the list is read from moved between the two lines this branch serves:
            // 0.155.x (26.1.2) names it getBootstrappingRegistries, 0.145.x (26w14a) names it
            // getDynamicRegistries. Reuse whatever static DynamicRegistries call the shipped body makes -
            // the name is exactly what this fabric-api build answers to.
            String listSource = null;
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESTATIC
                        && "net/fabricmc/fabric/api/event/registry/DynamicRegistries".equals(call.owner)
                        && "()Ljava/util/List;".equals(call.desc)) {
                    listSource = call.name;
                    break;
                }
            }
            if (listSource == null) {
                return null;
            }
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "net/fabricmc/fabric/api/event/registry/DynamicRegistries", listSource,
                    "()Ljava/util/List;", false));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "net/neoforged/fabricbridge/RegistryListBridge", "merge",
                    "(Ljava/util/List;Ljava/util/List;)Ljava/util/List;", false));
            method.instructions.add(new InsnNode(Opcodes.ARETURN));
            method.maxStack = 2;
            method.maxLocals = 1;
            LOGGER.info("[NeoFobric] Turned the datapack registry list swap in {} into a merge via {}(), so NeoForge's own datapack registries survive",
                    internalName.replace('/', '.'), listSource);
            return writeClass(node);
        }
        return null;
    }


}
