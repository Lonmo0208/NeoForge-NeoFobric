package net.neoforged.fabricbridge.patch;

import java.io.IOException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Shared ASM and Mixin-annotation helpers for standalone bytecode passes. */
public final class MixinAsmSupport {
    /** Internal name of Mixin's non-returnable callback. */
    public static final String CALLBACK_INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";

    public static final java.util.Set<String> HOST_FRAME_SUGAR = java.util.Set.of(
            "Lcom/llamalad7/mixinextras/sugar/Local;",
            "Lcom/llamalad7/mixinextras/sugar/Share;",
            "Lcom/llamalad7/mixinextras/sugar/Definition;",
            "Lcom/llamalad7/mixinextras/sugar/Expression;");

    private MixinAsmSupport() {}

    public static ClassWriter frameWriter() {
        return new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                return "java/lang/Object";
            }
        };
    }

    public static byte[] writeClass(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static AnnotationNode findAnnotation(MethodNode method, String descriptor) {
        return MixinAnnotationSupport.findAnnotation(method, descriptor);
    }

    public static String singleMethodTarget(AnnotationNode inject) {
        return MixinAnnotationSupport.singleMethodTarget(inject);
    }

    public static String readStringValue(AnnotationNode annotation, String name) {
        return MixinAnnotationSupport.readStringValue(annotation, name);
    }

    public static List<AnnotationNode> allAnnotationsOf(MethodNode method) {
        return MixinAnnotationSupport.allAnnotationsOf(method);
    }

    public static AnnotationNode readAnnotationValue(AnnotationNode annotation, String name) {
        return MixinAnnotationSupport.readAnnotationValue(annotation, name);
    }

    public static void writeAnnotationValue(AnnotationNode annotation, String name, AnnotationNode value) {
        MixinAnnotationSupport.writeAnnotationValue(annotation, name, value);
    }

    public static void writeStringValue(AnnotationNode annotation, String name, String replacement) {
        MixinAnnotationSupport.writeStringValue(annotation, name, replacement);
    }

    public static List<AnnotationNode> atAnnotationsOf(AnnotationNode annotation) {
        return MixinAnnotationSupport.atAnnotationsOf(annotation);
    }

    public static AnnotationNode singleInvokeAt(AnnotationNode injector) {
        return MixinAnnotationSupport.singleInvokeAt(injector);
    }

    public static boolean hasAnnotation(MethodNode method, String descriptor) {
        return MixinAnnotationSupport.hasAnnotation(method, descriptor);
    }

    public static List<String> mixinTargets(ClassNode node) {
        return MixinTargetSupport.mixinTargets(node);
    }

    public static List<String> readMixinTargets(ClassNode node) {
        return MixinTargetSupport.readMixinTargets(node);
    }

    public static ClassNode firstTargetClass(ClassNode mixin, Function<String, byte[]> targetBytecode) {
        return MixinTargetSupport.firstTargetClass(mixin, targetBytecode);
    }

    public static MethodNode delegatedConstructor(String owner, MethodNode constructor) {
        return MixinTargetSupport.delegatedConstructor(owner, constructor);
    }

    public static MixinTargetSupport.CallTarget parseCallTarget(String target) {
        return MixinTargetSupport.parseCallTarget(target);
    }

    public static boolean targetDeclaresMethod(ClassNode targetNode, MethodNode accessor) {
        return MixinTargetSupport.targetDeclaresMethod(targetNode, accessor);
    }

    public static boolean isAccessorMember(MethodNode method) {
        return MixinTargetSupport.isAccessorMember(method);
    }

    public static byte[] readEntry(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry) {
        return MixinTargetSupport.readEntry(zip, entry);
    }

    public static boolean looksLikeMixinClass(String path) {
        return MixinTargetSupport.looksLikeMixinClass(path);
    }

    public static boolean containsAscii(byte[] haystack, String needle) {
        return MixinTargetSupport.containsAscii(haystack, needle);
    }

    public static void widenHandler(MethodNode handler, AnnotationNode inject, MethodNode delegatee, Type[] targetParams) {
        MixinHandlerSupport.widenHandler(handler, inject, delegatee, targetParams);
    }

    public static void padParameterAnnotations(MethodNode method) {
        MixinHandlerSupport.padParameterAnnotations(method);
    }

    public static List<AnnotationNode>[] pad(
            List<AnnotationNode>[] annotations, int count) {
        return MixinHandlerSupport.pad(annotations, count);
    }

    public static List<AnnotationNode>[] shiftParameterAnnotations(
            List<AnnotationNode>[] annotations, int fromIndex, int inserted) {
        return MixinHandlerSupport.shiftParameterAnnotations(annotations, fromIndex, inserted);
    }

    public static boolean hasGenericTrailingSugar(MethodNode handler, int cirIndex) {
        return MixinHandlerSupport.hasGenericTrailingSugar(handler, cirIndex);
    }

    public static boolean hasTypeArguments(MethodNode handler, int index) {
        return MixinHandlerSupport.hasTypeArguments(handler, index);
    }

    public static boolean hasTrailingSugar(MethodNode handler, int cirIndex) {
        return MixinHandlerSupport.hasTrailingSugar(handler, cirIndex);
    }

    public static boolean hasSugar(MethodNode handler, int index) {
        return MixinHandlerSupport.hasSugar(handler, index);
    }

    public static boolean retypeParameter(MethodNode method, String fromInternal, String toInternal) {
        return MixinHandlerSupport.retypeParameter(method, fromInternal, toInternal);
    }

    public static String rebuildMethodSignature(String signature, Type[] newArgs, int[] sigSource, Type[] oldArgs) {
        return MixinHandlerSupport.rebuildMethodSignature(signature, newArgs, sigSource, oldArgs);
    }

    public static boolean declaresSugar(List<AnnotationNode>[] parameters) {
        return MixinHandlerSupport.declaresSugar(parameters);
    }

    public static void remapParameterAnnotations(MethodNode method, int[] source, int count) {
        MixinHandlerSupport.remapParameterAnnotations(method, source, count);
    }

    public static List<AnnotationNode>[] remapParameterAnnotations(
            List<AnnotationNode>[] annotations, int[] source, int count) {
        return MixinHandlerSupport.remapParameterAnnotations(annotations, source, count);
    }

    public static int signatureTokenEnd(String s, int start) {
        return MixinHandlerSupport.signatureTokenEnd(s, start);
    }

}