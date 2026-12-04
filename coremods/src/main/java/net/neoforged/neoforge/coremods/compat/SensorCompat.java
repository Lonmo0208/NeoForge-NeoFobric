/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.coremods.compat;

import java.util.Set;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import net.neoforged.neoforgespi.transformation.SimpleClassProcessor;
import net.neoforged.neoforgespi.transformation.SimpleTransformationContext;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Restores the 26.1.2 shapes of {@code Sensor#tick} and {@code Sensor#doTick}, which take a {@code LivingEntity}.
 * <p>
 * In 26.1.2 the sensor was {@code Sensor<E extends LivingEntity>}; 26w14a widened it to
 * {@code Sensor<E extends Entity & Targetable>}, which erases both methods to take an {@code Entity}. A mod built
 * against 26.1.2 calls {@code tick} with a {@code LivingEntity} and overrides {@code doTick} with one, so the call
 * dies with {@code NoSuchMethodError} and the override is never reached - every sensor such a mod registers stays
 * silent.
 * <p>
 * The two overloads cannot be declared in the source: a subclass with {@code E = LivingEntity} inherits them next
 * to the generic methods, which have the same erasure there, and javac rejects the name clash. They are added to
 * the class file instead:
 * <ul>
 * <li>{@code tick(ServerLevel, LivingEntity)} hands over to the 26w14a {@code tick}.</li>
 * <li>{@code doTick(ServerLevel, Entity)} gets a body that forwards to {@code doTick(ServerLevel, LivingEntity)}
 * for a living body. It only runs for a class that does not override the 26w14a shape, which is a 26.1.2 subclass;
 * a 26w14a subclass keeps going straight to its own override.</li>
 * <li>{@code doTick(ServerLevel, LivingEntity)} is what the forward reaches and a 26.1.2 subclass overrides. Its
 * body stays empty so that the class is complete without an override - a 26w14a subclass overrides the other
 * shape and never gets here.</li>
 * </ul>
 */
public class SensorCompat extends SimpleClassProcessor {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(SensorCompat.class);
    private static final String SENSOR = "net.minecraft.world.entity.ai.sensing.Sensor";
    private static final String SERVER_LEVEL = "Lnet/minecraft/server/level/ServerLevel;";
    private static final String LIVING_ENTITY = "Lnet/minecraft/world/entity/LivingEntity;";
    private static final String ENTITY = "Lnet/minecraft/world/entity/Entity;";
    private static final String DO_TICK_ENTITY_DESC = "(" + SERVER_LEVEL + ENTITY + ")V";
    private static final String DO_TICK_LIVING_ENTITY_DESC = "(" + SERVER_LEVEL + LIVING_ENTITY + ")V";
    private static final String TICK_ENTITY_DESC = "(" + SERVER_LEVEL + ENTITY + ")V";
    private static final String TICK_LIVING_ENTITY_DESC = "(" + SERVER_LEVEL + LIVING_ENTITY + ")V";

    @Override
    public ProcessorName name() {
        return new ProcessorName("neoforge.coremods", "sensor_compat");
    }

    @Override
    public Set<Target> targets() {
        return Set.of(new Target(SENSOR));
    }

    @Override
    public void transform(ClassNode input, SimpleTransformationContext context) {
        var tick = find(input, "tick", TICK_ENTITY_DESC);
        var doTick = find(input, "doTick", DO_TICK_ENTITY_DESC);
        if (tick == null || doTick == null) {
            LOGGER.warn("Sensor no longer has tick/doTick taking an Entity; the 26.1.2 shapes are not restored");
            return;
        }

        var changed = false;
        if ((doTick.access & Opcodes.ACC_ABSTRACT) != 0) {
            var skip = new LabelNode();
            var body = new InsnList();
            body.add(new VarInsnNode(Opcodes.ALOAD, 2));
            body.add(new TypeInsnNode(Opcodes.INSTANCEOF, "net/minecraft/world/entity/LivingEntity"));
            body.add(new JumpInsnNode(Opcodes.IFEQ, skip));
            body.add(new VarInsnNode(Opcodes.ALOAD, 0));
            body.add(new VarInsnNode(Opcodes.ALOAD, 1));
            body.add(new VarInsnNode(Opcodes.ALOAD, 2));
            // The frame still holds an Entity; the cast is what makes the call below verifiable.
            body.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/world/entity/LivingEntity"));
            body.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, input.name, "doTick", DO_TICK_LIVING_ENTITY_DESC, false));
            body.add(skip);
            body.add(new InsnNode(Opcodes.RETURN));
            doTick.access &= ~Opcodes.ACC_ABSTRACT;
            doTick.instructions.add(body);
            changed = true;
        }

        if (find(input, "doTick", DO_TICK_LIVING_ENTITY_DESC) == null) {
            input.methods.add(emptyMethod(Opcodes.ACC_PROTECTED, "doTick", DO_TICK_LIVING_ENTITY_DESC));
            changed = true;
        }
        if (find(input, "tick", TICK_LIVING_ENTITY_DESC) == null) {
            var overload = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "tick", TICK_LIVING_ENTITY_DESC, null, null);
            overload.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            overload.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            overload.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
            overload.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, input.name, "tick", TICK_ENTITY_DESC, false));
            overload.instructions.add(new InsnNode(Opcodes.RETURN));
            input.methods.add(overload);
            changed = true;
        }

        if (changed) {
            LOGGER.info("Restored the 26.1.2 shapes of Sensor#tick and Sensor#doTick, which take a LivingEntity");
        }
    }

    private static MethodNode emptyMethod(int access, String name, String descriptor) {
        var method = new MethodNode(access, name, descriptor, null, null);
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        return method;
    }

    private static MethodNode find(ClassNode input, String name, String descriptor) {
        for (var method : input.methods) {
            if (method.name.equals(name) && method.desc.equals(descriptor)) {
                return method;
            }
        }
        return null;
    }
}
