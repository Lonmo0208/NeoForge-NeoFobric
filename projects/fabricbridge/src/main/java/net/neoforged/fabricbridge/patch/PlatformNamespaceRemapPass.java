package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Map;

public final class PlatformNamespaceRemapPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlatformNamespaceRemapPass.class);

    private PlatformNamespaceRemapPass() {}

    public static byte[] apply(byte[] classBytes, Map<String, String> shading) {

        if (shading.isEmpty()) {
            return null;
        }
        try {
            var reader = new ClassReader(classBytes);
            var writer = new ClassWriter(0);
            reader.accept(new org.objectweb.asm.commons.ClassRemapper(writer, new org.objectweb.asm.commons.Remapper() {
                @Override
                public String map(String internalName) {
                    var shaded = shading.get(internalName);
                    return shaded != null ? shaded : internalName;
                }
            }), 0);
            return writer.toByteArray();
        } catch (Throwable t) {
            LOGGER.warn("[NeoFobric] Failed to shade the platform-namespace classes of a Fabric jar", t);
            return null;
        }
    }
}
