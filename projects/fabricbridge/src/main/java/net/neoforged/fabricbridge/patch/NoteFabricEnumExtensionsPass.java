package net.neoforged.fabricbridge.patch;

import java.util.Set;
import net.neoforged.fabricbridge.transform.NeoFobricClassTweakerProcessor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

/**
 * Notes the game enums a Fabric jar extends through Mixin's enum extension, so the class tweaker
 * processor can take the platform's {@code IExtensibleEnum} marker off them before Mixin prepares
 * their config. FML refuses an enum extension on a class carrying that marker while preparing the
 * configs, which takes the game down before the main menu.
 *
 * <p>Nothing is rewritten here. A mixin that is itself an enum is the feature's shape, and the
 * target has to be part of the game for the platform marker to be there in the first place.
 */
public final class NoteFabricEnumExtensionsPass implements ClassPass {
    public static final NoteFabricEnumExtensionsPass INSTANCE = new NoteFabricEnumExtensionsPass();

    private NoteFabricEnumExtensionsPass() {}

    @Override
    public String id() {
        return "note-fabric-enum-extensions";
    }

    @Override
    public byte[] apply(byte[] classBytes, PassContext context) {
        var entryName = context.entryName();
        if (entryName == null || !entryName.endsWith(".class")) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        if (!"java/lang/Enum".equals(node.superName)) {
            return null;
        }
        var resolver = context.targets();
        for (var target : Set.copyOf(MixinAsmSupport.mixinTargets(node))) {
            var targetClass = resolver.apply(target);
            if (targetClass != null && targetClass.length > 0) {
                NeoFobricClassTweakerProcessor.registerEnumExtensionTarget(target);
            }
        }
        return null;
    }
}