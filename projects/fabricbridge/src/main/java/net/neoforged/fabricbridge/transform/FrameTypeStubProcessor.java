/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.transform;

import java.util.Set;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Synthesizes a minimal {@code Object} subclass for a class that is requested while its bytes are
 * empty (a type the stack map frames of some Fabric class mention that exists nowhere).
 *
 * <p>The platform's {@code TransformerClassWriter} looks frame types up through the class
 * processor pipeline and aborts the whole class load with {@code Cannot find class} when the
 * lookup finds nothing; Fabric's Mixin class writer falls back to {@code Object} instead. The
 * referenced types belong to optional integrations whose every use sits behind a guard, so the
 * program never needs the classes - frame computation only wants their superclass shape.
 *
 * <p>Running before {@link ClassProcessorIds#COMPUTING_FRAMES} makes the synthesized class part of
 * the lookup path: {@code getMaybeTransformedClassBytes} calls the pipeline with the
 * COMPUTING_FRAMES marker and empty input, and this processor turns that into a valid minimal
 * class without ever writing a fake class entry into a jar (see {@link FrameTypeStubs}).
 */
public final class FrameTypeStubProcessor implements ClassProcessor {
    @Override
    public ProcessorName name() {
        return new ProcessorName("neofobric", "frame_type_stubs");
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.COMPUTING_FRAMES);
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of();
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        return context.empty() && FrameTypeStubs.contains(context.type().getInternalName());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        if (!context.empty() || !FrameTypeStubs.contains(context.type().getInternalName())) {
            return ComputeFlags.NO_REWRITE;
        }
        ClassNode node = context.node();
        node.version = Opcodes.V17;
        node.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER;
        node.superName = "java/lang/Object";
        node.interfaces.clear();
        node.fields.clear();
        node.methods.clear();
        MethodNode ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        ctor.instructions.add(new InsnNode(Opcodes.RETURN));
        ctor.maxLocals = 1;
        ctor.maxStack = 1;
        node.methods.add(ctor);
        context.audit("neofobric.frame_stub", "synthesized absent frame type");
        return ComputeFlags.SIMPLE_REWRITE;
    }
}
