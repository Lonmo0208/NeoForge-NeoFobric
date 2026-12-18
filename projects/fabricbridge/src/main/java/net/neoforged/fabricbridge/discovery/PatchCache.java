package net.neoforged.fabricbridge.discovery;

import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fabricbridge.config.BridgeOptions;
import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.neoforged.fml.jarcontents.CompositeJarContents;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fabricbridge.transform.MixinHandlerDescriptorFixer;
import net.neoforged.fabricbridge.transform.NeoFobricClassTweakerProcessor;

/** Computes patch-cache stamps and reads/writes the realigned-jar cache entries. */
final class PatchCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(PatchCache.class);

    private PatchCache() {}

    /**
     * {@return a key describing everything that decides the patched copy of a jar}
     *
     * <p>Used by {@link #patchJar} to keep a patched copy across runs: the mod jar itself, the game content
     * (a platform update changes which classes have to be patched) and the bridge (a bridge update changes
     * how). {@code null} means "cannot tell", and nothing is cached then.
     */
    static String patchCacheStamp(Path jarPath, MixinJarPatcher.TargetResolver resolver) {
        try {
            // The environment is part of the stamp: the patched copy has the other side's members stripped
            // (stripForeignEnvironmentMembers), so a client-patched jar must never be served to a server,
            // and a shared mods directory would otherwise hand out whichever side patched first.
            return "v1/" + Files.size(jarPath) + ":" + Files.getLastModifiedTime(jarPath).toMillis()
                    + "/" + resolver.stamp() + "/" + bridgeStamp() + "/" + resolver.modSetStamp() + "/" + MixinJarPatcher.currentEnvironmentName()
                    + "/" + diagnosticSwitchStamp();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * {@return the values of the diagnostic switches that change the patched bytes}
     *
     * <p>They belong in the patch cache key for the same reason the environment does: a run with probes
     * injected, an extra constructor selector repaired, or the transfer bridge skipped writes different
     * bytes, and without this a later launch of the same bridge would be served that debug artifact - probe
     * spam in the log, a per-class experiment leaking into normal play. A key of an unset switch reads as
     * empty, so normal runs share one cache as before.
     */
    static String diagnosticSwitchStamp() {
        // Every switch that changes the patched bytes has to be in the key. A run with one of them set
        // writes a different jar; leaving it out let the next normal launch reuse that debug artifact
        // (and the reverse: a normal cache hid the switch's effect).
        var stamp = new StringBuilder();
        for (var name : new String[] {
                "neofobric.noTransferBridge",
                "neofobric.noHandlerFix",
                "neofobric.noHandlerExtension",
                "neofobric.noAccessorRenames",
                "neofobric.neutralizeAccessors",
                "neofobric.shadePlatformCopies",
                "neofobric.keepFabricDefaultFont",
                "neofobric.keepCreateWorldOpenFlowsMixin",
                "neofobric.keepOwoCompoundTagMixin",
                "neofobric.keepOwoFreezeHooks",
                "neofobric.keepRegistrySyncBlocksMixin",
                "neofobric.keepReglassCreativeMixin",
                "neofobric.noIrisModPipelineFallback"}) {
            stamp.append(name).append('=').append(System.getProperty(name, "")).append(';');
        }
        return stamp.toString();
    }

    static String bridgeStamp() {
        try {
            var source = MixinJarPatcher.class.getProtectionDomain().getCodeSource();
            var path = source == null || source.getLocation() == null ? null : Path.of(source.getLocation().toURI());
            if (path == null) {
                return "unknown";
            }
            if (Files.isRegularFile(path)) {
                return Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis();
            }
            // Development runs load the bridge from its class directory, and a directory's mtime does not
            // move when a class is recompiled in place: without folding the files in, a rebuilt bridge keeps
            // being served the previous run's patched jars (a new pass silently never runs).
            if (Files.isDirectory(path)) {
                long total = 0;
                long latest = 0;
                try (var files = Files.walk(path)) {
                    for (var file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        total += Files.size(file);
                        latest = Math.max(latest, Files.getLastModifiedTime(file).toMillis());
                    }
                }
                return "exploded:" + total + ":" + latest;
            }
            return "unknown";
        } catch (Throwable t) {
            return "unknown";
        }
    }

    static void invalidatePatchCache(Path jarPath) {
        MixinJarPatcher.deleteQuietly(patchCacheFile(jarPath));
    }

    static Path patchCacheFile(Path jarPath) {
        var patched = MixinJarPatcher.realignedPath(jarPath);
        return patched.resolveSibling(patched.getFileName() + ".neofobric-stamp");
    }

    static Path readPatchCache(Path jarPath, String stamp) {
        if (stamp == null || BridgeOptions.system().enabled(BridgeOptions.Option.NO_PATCH_CACHE)) {
            return null;
        }
        try {
            var file = patchCacheFile(jarPath);
            if (!Files.isRegularFile(file)) {
                return null;
            }
            var text = Files.readString(file).trim();
            if (!text.endsWith(stamp)) {
                return null;
            }
            if (text.startsWith("patched:")) {
                var copy = MixinJarPatcher.realignedPath(jarPath);
                return Files.isRegularFile(copy) ? copy : null;
            }
            return jarPath;
        } catch (Throwable t) {
            return null;
        }
    }

    static void writePatchCache(Path jarPath, String stamp, boolean patched) {
        if (stamp == null || BridgeOptions.system().enabled(BridgeOptions.Option.NO_PATCH_CACHE)) {
            return;
        }
        try {
            var file = patchCacheFile(jarPath);
            Files.createDirectories(file.getParent());
            Files.writeString(file, (patched ? "patched:" : "unchanged:") + stamp);
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not write the patch cache entry for {}", jarPath, t);
        }
    }

}