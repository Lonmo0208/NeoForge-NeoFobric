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
 * Widens the private game methods the Fabric access scan found, after Mixin has applied its configs.
 *
 * <p>Widening before Mixin makes Mixin's {@code ClassInfo} metadata - built from the unmodified class
 * file - disagree with the class it transforms. A mixin that selects such a method through
 * {@code @ModifyVariable}/{@code @Local} then fails to find its metadata and the launch dies with
 * {@code LVTGeneratorError}. The calling Fabric class only needs the method to be public in the class
 * that is finally loaded, so widening here is enough.
 */
public final class FabricMethodWidenerProcessor implements ClassProcessor {
    private static final ProcessorName NAME = new ProcessorName("neofobric", "scanned_method_widener");

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!FabricBridge.hasFabricMods()) {
            return false;
        }
        var name = context.type().getInternalName();
        return NeoFobricClassTweakerProcessor.hasScannedMethods(name)
                || NeoFobricClassTweakerProcessor.hasDeferredMethodAccess(name);
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        var changed = NeoFobricClassTweakerProcessor.applyDeferredMethodAccess(context.node());
        changed |= NeoFobricClassTweakerProcessor.widenScannedMethods(context.node());
        return changed ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
    }
}
