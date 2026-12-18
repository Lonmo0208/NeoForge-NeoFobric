package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.function.Function;
import net.neoforged.fabricbridge.config.BridgeOptions;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Optionally turns provided accessor methods into plain interface methods. */
public final class NeutralizeProvidedAccessorsPass implements TargetAwarePass {
    public static final NeutralizeProvidedAccessorsPass INSTANCE = new NeutralizeProvidedAccessorsPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(NeutralizeProvidedAccessorsPass.class);

    private NeutralizeProvidedAccessorsPass() {}

    @Override
    public String id() {
        return "neutralize-provided-accessors";
    }

    @Override
    public byte[] apply(byte[] classBytes, String classPath, Function<String, byte[]> resolver) {
        // Disabled on purpose, and the reason is subtle: Mixin only lets a mixin class be loaded
        // directly while its SubType is ACCESSOR (MixinInfo.isLoadable() is true only there). Fabric's
        // API code casts to these accessor interfaces, so the class has to stay loadable. Stripping the
        // annotation turns the mixin into a plain interface mixin; Mixin then refuses the load with
        // "IllegalClassLoadError: ... is in a defined mixin package ... and cannot be referenced
        // directly", and the client can no longer connect to a server - a worse failure than the
        // "cannot overwrite method" warning this would fix. Leaving the accessor alone keeps everything
        // else working, and only the Fabric feature that uses that accessor degrades.
        //
        // A real fix has to keep the ACCESSOR subtype: remove the colliding method from the target
        // class instead and let the accessor regenerate it (NeoForge's method is a plain field getter
        // there, so the regenerated one is equivalent) - with the caveat that two accessors targeting
        // the same member (fabric-networking-api-v1 and fabric-recipe-api-v1 both expose
        // ServerCommonPacketListenerImpl#getConnection) would then race to generate it.
        if (!BridgeOptions.system().enabled(BridgeOptions.Option.NEUTRALIZE_ACCESSORS)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        // Interface mixins only: their abstract methods are satisfied by the target class, whereas a
        // class mixin's method would be merged into the target and collide either way.
        if ((node.access & org.objectweb.asm.Opcodes.ACC_INTERFACE) == 0) {
            return null;
        }

        var accessors = new java.util.ArrayList<MethodNode>();
        for (var method : node.methods) {
            if (isAccessorMember(method)) {
                accessors.add(method);
            }
        }
        if (accessors.isEmpty()) {
            return null;
        }
        var targets = readMixinTargets(node);
        if (targets.isEmpty()) {
            return null;
        }

        var neutralized = new java.util.ArrayList<String>();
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
            for (var accessor : new java.util.ArrayList<>(accessors)) {
                if (!targetDeclaresMethod(targetNode, accessor)) {
                    continue;
                }
                if (stripAnnotation(accessor, "Lorg/spongepowered/asm/mixin/gen/Accessor;",
                        "Lorg/spongepowered/asm/mixin/gen/Invoker;")) {
                    accessors.remove(accessor);
                    neutralized.add(accessor.name);
                }
            }
        }

        if (neutralized.isEmpty()) {
            return null;
        }
        LOGGER.info("[NeoFobric] Turned accessor(s) {} in {} into plain interface methods - the target already declares them",
                neutralized, classPath);
        return writeClass(node);
    }

    private static boolean stripAnnotation(MethodNode method, String... descriptors) {
        var changed = false;
        for (var list : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
            if (list == null) {
                continue;
            }
            for (var it = list.iterator(); it.hasNext();) {
                var annotation = it.next();
                for (var descriptor : descriptors) {
                    if (descriptor.equals(annotation.desc)) {
                        it.remove();
                        changed = true;
                        break;
                    }
                }
            }
        }
        return changed;
    }

}
