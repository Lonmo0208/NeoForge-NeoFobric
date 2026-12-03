/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.transform;

import java.util.Set;

import net.neoforged.fabricbridge.FabricBridge;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/**
 * Hands Mixin the class file's original method visibility for every class a Fabric mixin targets.
 *
 * <p>NeoForge access transformers and Fabric access wideners widen methods before Mixin runs. Mixin's
 * {@code ClassInfo}, however, is built from the class file on disk; a mixin using
 * {@code @ModifyVariable}/{@code @Local} asks it for the widened method's metadata, gets nothing, and
 * aborts the launch with {@code LVTGeneratorError} (measured with bagus_lib's
 * {@code Entity#collide} transformer). {@code FabricMethodWidenerProcessor} restores the widened
 * visibility after Mixin, so the final class still has what the widening mod asked for.
 */
public final class FabricVisibilityDeferrerProcessor implements ClassProcessor {
    private static final ProcessorName NAME = new ProcessorName("neofobric", "fabric_visibility_deferrer");

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.ACCESS_TRANSFORMERS);
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!FabricBridge.hasFabricMods()) {
            return false;
        }
        var name = context.type().getInternalName();
        // Every class whose original access was recorded can have been widened by an access widener or
        // transformer - not only the ones a Fabric mixin targets, because a NeoForge mod's mixin can use
        // @ModifyVariable/@Local on the same class and needs the same consistent metadata.
        return NeoFobricClassTweakerProcessor.isMixinTarget(name)
                || NeoFobricClassTweakerProcessor.hasOriginalMethodAccess(name);
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        return NeoFobricClassTweakerProcessor.deferMethodVisibility(context.node())
                ? ComputeFlags.SIMPLE_REWRITE
                : ComputeFlags.NO_REWRITE;
    }
}
