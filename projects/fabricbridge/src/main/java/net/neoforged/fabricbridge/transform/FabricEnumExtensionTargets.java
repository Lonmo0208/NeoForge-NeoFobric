package net.neoforged.fabricbridge.transform;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Game enums that Fabric mixins extend, so the class tweaker can drop the platform's marker interface. */
public final class FabricEnumExtensionTargets {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricEnumExtensionTargets.class);
    private static final Set<String> TARGETS = ConcurrentHashMap.newKeySet();

    private FabricEnumExtensionTargets() {}

    public static void register(String targetInternalName) {
        if (TARGETS.add(targetInternalName)) {
            LOGGER.info("[NeoFobric] {} is enum-extended by a Fabric mixin; the platform's IExtensibleEnum marker"
                            + " will be dropped from it", targetInternalName.replace('/', '.'));
        }
    }

    public static boolean contains(String internalName) {
        return TARGETS.contains(internalName);
    }
}