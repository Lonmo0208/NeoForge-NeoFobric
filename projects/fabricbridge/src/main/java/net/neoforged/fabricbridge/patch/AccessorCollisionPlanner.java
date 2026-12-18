package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipFile;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Plans renames for accessor/invoker mixin members colliding with target methods. */
public final class AccessorCollisionPlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger(AccessorCollisionPlanner.class);
    static final String ACCESSOR_RENAME_PREFIX = "neofobric$";

    private AccessorCollisionPlanner() {}

    public static Map<String, Map<String, String>> scan(java.util.Collection<Path> fabricJars,
            Function<String, byte[]> resolver) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_ACCESSOR_RENAMES)) {
            return java.util.Map.of();
        }
        var renames = new HashMap<String, java.util.Map<String, String>>();
        for (var jarPath : fabricJars) {
            try (var zip = new ZipFile(jarPath.toFile())) {
                var it = zip.entries();
                while (it.hasMoreElements()) {
                    var entry = it.nextElement();
                    if (entry.isDirectory() || !entry.getName().endsWith(".class")
                            || !looksLikeMixinClass(entry.getName())) {
                        continue;
                    }
                    ClassNode node;
                    try {
                        node = new ClassNode();
                        new ClassReader(readEntry(zip, entry)).accept(node, 0);
                    } catch (Throwable t) {
                        continue;
                    }
                    if ((node.access & org.objectweb.asm.Opcodes.ACC_INTERFACE) == 0) {
                        continue;
                    }
                    var plan = planAccessorRenames(node, resolver);
                    if (!plan.isEmpty()) {
                        renames.put(node.name, plan);
                    }
                }
            } catch (IOException e) {
                LOGGER.warn("[NeoFobric] Failed to scan {} for colliding accessors", jarPath, e);
            }
        }
        if (!renames.isEmpty()) {
            LOGGER.info("[NeoFobric] Will rename {} colliding accessor member(s) across {} mixin class(es)",
                    renames.values().stream().mapToInt(java.util.Map::size).sum(), renames.size());
        }
        return renames;
    }

    private static java.util.Map<String, String> planAccessorRenames(ClassNode mixin, java.util.function.Function<String, byte[]> resolver) {
        var plan = new HashMap<String, String>();
        var targets = readMixinTargets(mixin);
        if (targets.isEmpty()) {
            return plan;
        }
        for (var method : mixin.methods) {
            if (!isAccessorMember(method)) {
                continue;
            }
            for (var target : targets) {
                var targetBytes = resolver.apply(target);
                if (targetBytes == null) {
                    continue;
                }
                ClassNode targetNode;
                try {
                    targetNode = new ClassNode();
                    new ClassReader(targetBytes).accept(targetNode, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
                } catch (Throwable t) {
                    continue;
                }
                if (targetDeclaresMethod(targetNode, method)) {
                    plan.put(method.name + method.desc, ACCESSOR_RENAME_PREFIX + method.name);
                    break;
                }
            }
        }
        return plan;
    }
}
