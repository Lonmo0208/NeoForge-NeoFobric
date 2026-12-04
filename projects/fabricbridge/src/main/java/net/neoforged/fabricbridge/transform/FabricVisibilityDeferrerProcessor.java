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
 * Hands Mixin the class file's original method visibility for every class a widening can reach.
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
        // The classes a widening can reach, by name for the same reason the class tweaker decides by name:
        // FML asks every processor whether it handles a class before the pass over that class starts.
        // Reading the class tweaker's record here instead answered "no" for a class's first pass - the
        // record is written during that pass - and "yes" for every later one. The first pass is the
        // one that loads the class: the access transformer's widening reached Mixin unopposed there and a
        // @Local handler died with LVTGeneratorError (fusion's ModelDiscoveryMixin against modernfix's
        // and puzzleslib's transformers), while a retried pass went through.
        return NeoFobricClassTweakerProcessor.selectsForWidening(context.type().getInternalName());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        return NeoFobricClassTweakerProcessor.deferMethodVisibility(context.node())
                ? ComputeFlags.SIMPLE_REWRITE
                : ComputeFlags.NO_REWRITE;
    }
}
