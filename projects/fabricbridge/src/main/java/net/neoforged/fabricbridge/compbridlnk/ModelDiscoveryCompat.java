package net.neoforged.fabricbridge.compbridlnk;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Generates the sugar-free extra-model feed mixin injected into Fabric's model-loading module.
 *
 * <p>Fabric's extra-model collector (and Create's partial-model collector) target
 * {@code ModelManager.discoverModelDependencies} by bare name, which NeoForge's deprecated vanilla-shape
 * overload makes ambiguous - the injection silently matches neither overload, so every
 * Fabric-registered extra model goes undiscovered and dynamically rendered parts draw the missing-model
 * checkerboard. Rewriting their {@code @Local} handlers breaks MixinExtras' wrapper machinery, so the
 * job is done by one generated sugar-free mixin injected into this module instead: it feeds the same
 * sources into discovery through {@code ModelDiscovery.resolve}'s receiver, which needs no local capture
 * at all.
 */
public final class ModelDiscoveryCompat {
    public static final String MIXIN_CLASS_PATH =
            "net/fabricmc/fabric/mixin/client/model/loading/BridgeModelDiscoveryMixin.class";

    private ModelDiscoveryCompat() {}

    public static byte[] generateMixin() {
        var self = "net/fabricmc/fabric/mixin/client/model/loading/BridgeModelDiscoveryMixin";
        var discovery = "net/minecraft/client/resources/model/ModelDiscovery";
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, self, null, "java/lang/Object", null);
        // @Mixin is RetentionPolicy.CLASS: sponge-mixin reads it through Annotations.getInvisible,
        // i.e. from RuntimeInvisibleAnnotations. Writing it visible makes MixinInfo.readPriority throw
        // "missing an @Mixin annotation" and the whole config fails to prepare. @Inject below is
        // RUNTIME and must stay visible.
        var mixin = cls.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        mixin.visit("value", java.util.List.of(org.objectweb.asm.Type.getObjectType(discovery)));
        mixin.visitEnd();

        var ctor = cls.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();

        var handler = new MethodNode(Opcodes.ACC_PRIVATE,
                "neofobric$feedExtraModels",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", null, null);
        cls.methods.add(handler);
        var inject = handler.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
        inject.visit("method", java.util.List.of("resolve"));
        var at = new org.objectweb.asm.tree.AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
        at.values = java.util.List.of("value", "HEAD");
        inject.visit("at", at);
        inject.visitEnd();

        var loop = new LabelNode();
        var done = new LabelNode();
        var insns = handler.instructions;

        // ModelLoadingEventDispatcher dispatcher = ModelLoadingEventDispatcher.CURRENT.get();
        // if (dispatcher == null) return;
        // for (UnbakedExtraModel<?> model : dispatcher.getExtraModels().values())
        //     ((ModelDiscovery) (Object) this).addRoot(model);
        insns.add(new FieldInsnNode(Opcodes.GETSTATIC,
                "net/fabricmc/fabric/impl/client/model/loading/ModelLoadingEventDispatcher", "CURRENT",
                "Ljava/lang/ThreadLocal;"));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/ThreadLocal", "get", "()Ljava/lang/Object;", false));
        insns.add(new TypeInsnNode(Opcodes.CHECKCAST,
                "net/fabricmc/fabric/impl/client/model/loading/ModelLoadingEventDispatcher"));
        insns.add(new VarInsnNode(Opcodes.ASTORE, 1));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new JumpInsnNode(Opcodes.IFNULL, done));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                "net/fabricmc/fabric/impl/client/model/loading/ModelLoadingEventDispatcher", "getExtraModels",
                "()Ljava/util/Map;", false));
        insns.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Map", "values", "()Ljava/util/Collection;", true));
        insns.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Collection", "iterator", "()Ljava/util/Iterator;", true));
        insns.add(new VarInsnNode(Opcodes.ASTORE, 2));
        insns.add(loop);
        insns.add(new VarInsnNode(Opcodes.ALOAD, 2));
        insns.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true));
        insns.add(new JumpInsnNode(Opcodes.IFEQ, done));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new TypeInsnNode(Opcodes.CHECKCAST, discovery));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 2));
        insns.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true));
        insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/client/resources/model/ResolvableModel"));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, discovery, "addRoot",
                "(Lnet/minecraft/client/resources/model/ResolvableModel;)V", false));
        insns.add(new JumpInsnNode(Opcodes.GOTO, loop));
        insns.add(done);
        insns.add(new InsnNode(Opcodes.RETURN));
        handler.maxLocals = 3;
        handler.maxStack = 3;
        cls.visitEnd();

        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                if (type1.equals(type2)) {
                    return type1;
                }
                // Never load classes here: this runs on the bootstrap layer, outside the game layer.
                return "java/lang/Object";
            }
        };
        cls.accept(writer);
        return writer.toByteArray();
    }
}
