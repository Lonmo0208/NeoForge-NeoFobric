package net.neoforged.fabricbridge;

import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fabricbridge.config.BridgeOptions;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reports the Create schematic-table upload progress values seen by the bridge self-check. */
final class BridgeSchematicProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeSchematicProbe.class);

    private BridgeSchematicProbe() {}

    /**
     * Answers where Create's schematic-table upload progress gets lost: the screen holds a rendered bar whose
     * width follows {@code chasingProgress}, which follows the block entity's {@code uploadingProgress} - and
     * the block entity value arrives over the platform's block-entity sync. Reading both on every tick says
     * whether the value never arrives (sync) or arrives and is not drawn (the bar itself).
     *
     * <p>On by default, but silent unless a schematic table screen is open: it then prints a line whenever one
     * of the numbers changes, and a heartbeat every five seconds, so "the screen is open and nothing moves" is
     * visible too. Turn it off with {@code -Dneofobric.schematicProbe=false}.
     */
    static void schematicProgressProbe(Object minecraft) {
        if (BridgeOptions.system().enabled(BridgeOptions.Option.NO_SCHEMATIC_PROBE)) {
            return;
        }
        try {
            var screen = member(minecraft, "screen");
            if (screen == null || !screen.getClass().getName().contains("SchematicTable")) {
                schematicProbeLast = null;
                schematicProbeHeartbeat = 0;
                return;
            }
            var line = new StringBuilder("[NeoFobric] schematic probe:")
                    .append(" progress=").append(member(screen, "progress"))
                    .append(" chasing=").append(member(screen, "chasingProgress"))
                    .append(" lastChasing=").append(member(screen, "lastChasingProgress"));
            var menu = member(screen, "menu");
            var holder = menu == null ? null : member(menu, "contentHolder");
            line.append(" holder=").append(holder == null ? "null" : holder.getClass().getSimpleName());
            if (holder != null) {
                line.append(" isUploading=").append(member(holder, "isUploading"))
                        .append(" uploadingProgress=").append(member(holder, "uploadingProgress"))
                        .append(" uploadingSchematic=").append(member(holder, "uploadingSchematic"))
                        .append(" sendUpdate=").append(member(holder, "sendUpdate"));
                // If the screen's block entity is not the one the client level holds, no sync can ever reach
                // the copy it reads from - which would look exactly like "the bar never fills".
                var level = member(minecraft, "level");
                var pos = member(holder, "worldPosition");
                if (level != null && pos != null) {
                    try {
                        var fromLevel = invoke(level, "getBlockEntity", pos);
                        line.append(" sameInstanceAsLevel=").append(fromLevel == holder);
                    } catch (Throwable t) {
                        line.append(" sameInstanceAsLevel=?");
                    }
                }
            }
            var text = line.toString();
            if (!text.equals(schematicProbeLast) || ++schematicProbeHeartbeat >= 100) {
                schematicProbeLast = text;
                schematicProbeHeartbeat = 0;
                LOGGER.info(text);
            }
        } catch (Throwable t) {
            // A diagnostic must never be able to break a run.
            LOGGER.debug("[NeoFobric] schematic probe failed", t);
        }
    }

    /**
     * Calls a method by name and arguments: the first method whose parameter count matches and whose
     * parameter types accept the arguments wins. Kept deliberately dumb - an earlier version tried to take
     * explicit parameter types as leading arguments and got the two mixed up.
     */
    static Object invoke(Object owner, String name, Object... args) throws ReflectiveOperationException {
        if (owner == null) {
            throw new NoSuchMethodException(name + " on null");
        }
        // A Class stands for its static methods - FanProcessingType.getAt and FanProcessing.applyProcessing
        // are called that way.
        var statics = owner instanceof Class<?>;
        var start = statics ? (Class<?>) owner : owner.getClass();
        for (var type = start; type != null; type = type.getSuperclass()) {
            for (var method : type.getMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != args.length) {
                    continue;
                }
                if (!accepts(method.getParameterTypes(), args)) {
                    continue;
                }
                method.setAccessible(true);
                return method.invoke(statics ? null : owner, args);
            }
        }
        throw new NoSuchMethodException(name + "/" + args.length);
    }

    static boolean accepts(Class<?>[] types, Object[] args) {
        for (var i = 0; i < types.length; i++) {
            if (args[i] == null) {
                if (types[i].isPrimitive()) {
                    return false;
                }
                continue;
            }
            if (types[i].isPrimitive()) {
                if (!(args[i] instanceof Number || args[i] instanceof Boolean)) {
                    return false;
                }
                continue;
            }
            if (!types[i].isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    static Object member(Object owner, String name) {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                var field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException | IllegalAccessException | RuntimeException e) {
                // keep walking
            }
        }
        return null;
    }

    static volatile String schematicProbeLast;

    static int schematicProbeHeartbeat;

}