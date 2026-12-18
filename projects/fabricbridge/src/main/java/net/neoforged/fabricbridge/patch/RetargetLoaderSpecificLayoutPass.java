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
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RetargetLoaderSpecificLayoutPass implements TargetAwarePass {
    public static final RetargetLoaderSpecificLayoutPass INSTANCE = new RetargetLoaderSpecificLayoutPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(RetargetLoaderSpecificLayoutPass.class);

    private RetargetLoaderSpecificLayoutPass() {}

    @Override
    public String id() {
        return "retarget-loader-specific-layout";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, java.util.function.Function<String, byte[]> resolver) {
        var moves = net.neoforged.fabricbridge.compbridlnk.SodiumLoaderLayoutLink.movedClassNames();
        if (moves.isEmpty()) {
            return null;
        }
        var applicable = new java.util.HashMap<String, String>(moves.size());
        for (var move : moves.entrySet()) {
            if (resolver.apply(move.getKey()) != null) {
                // The Fabric build is loading: point NeoForge-layout references at the Fabric layout.
                applicable.put(move.getValue(), move.getKey());
            } else {
                // No Fabric build of it in this pass: the Fabric-layout references are the dead ones.
                applicable.put(move.getKey(), move.getValue());
            }
        }
        if (applicable.isEmpty()) {
            return null;
        }
        var rewritten = net.neoforged.fabricbridge.transform.LayoutRetargeter.retarget(entryName, classBytes, applicable);
        if (rewritten == classBytes) {
            return null; // Nothing in this class references the moved names.
        }
        LOGGER.info("[NeoFobric] Pointed a loader-specific reference at the build that loads in {}", entryName);
        return rewritten;
    }


}
