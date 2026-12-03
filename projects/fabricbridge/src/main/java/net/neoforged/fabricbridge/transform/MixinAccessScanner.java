/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fabricbridge.transform;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Detects members that Fabric mixins reach on Minecraft classes but that are private in this tree.
 *
 * <p>Fabric ships its own access wideners for these; NeoForge's access transformer covers a different
 * set, so every gap becomes an {@code IllegalAccessError} while the class is loaded - which surfaces as
 * an opaque startup crash whose stack trace points at a mixin rather than at the missing widening.
 *
 * <p>Two kinds of reference have to be found, because mixins use both:
 * <ul>
 * <li>ordinary bytecode - {@code GETFIELD}/{@code INVOKEVIRTUAL} and friends, seen through
 * {@code visitFieldInsn}/{@code visitMethodInsn};</li>
 * <li>annotation values - {@code @Redirect}/{@code @Inject} name their target inside a string, e.g.
 * {@code Lnet/minecraft/client/renderer/SectionBufferBuilderPool;allocate(I)...}. These never appear as
 * an instruction in the mixin, so a bytecode-only scan misses them entirely; sodium's
 * {@code RenderBuffersMixin} reaches {@code SectionBufferBuilderPool} exactly this way.</li>
 * </ul>
 *
 * <p>Only members <em>instructions</em> reference are reported. Widening more was the earlier behaviour
 * and it is not harmless: Mixin builds its {@code ClassInfo} metadata from the class file before this
 * widening, so a mixin that selects a widened method through {@code @ModifyVariable}/{@code @Local}
 * (owo's and language-reload's text mixins are the measured cases) can no longer find that method's
 * metadata and aborts the launch with {@code LVTGeneratorError}. Annotation strings still count as a
 * <em>class</em> reference - the class has to be public for the merged bytecode to resolve it - but they
 * do not name a member to widen. A member a mixin reaches through its own target class needs no widening
 * either: Mixin merges the mixin into that class, so private access there is legal.
 */
public final class MixinAccessScanner {
    private static final Logger LOGGER = LoggerFactory.getLogger(MixinAccessScanner.class);

    private MixinAccessScanner() {}

    /**
     * Package prefixes of the classes a Fabric mod may reach into.
     *
     * <p>Not only {@code net/minecraft/}: the game ships a large part of its engine under
     * {@code com/mojang/} too (blaze3d vertex and pipeline code, serialization, math), and Fabric mods
     * touch those the same way. Scanning only {@code net/minecraft/} is what let sodium's
     * {@code EntityRenderer} reach {@code PoseStack$Pose.trustedNormals} unnoticed, which crashed the
     * client the moment a hand was rendered - long after startup looked healthy.
     */
    private static final List<String> GAME_PREFIXES = List.of(
            "net/minecraft/",
            "com/mojang/");

    /**
     * @param mixinClasses class bytes of the Fabric mixin classes
     * @param gameClasses resolver from internal name to the target class's bytes
     * @return class internal name to the private member names to widen, in discovery order
     */
    public static Map<String, Set<String>> findPrivateMembers(List<byte[]> mixinClasses,
            java.util.function.Function<String, byte[]> gameClasses) {
        return findPrivateMembers(mixinClasses, gameClasses, collectOverwrittenMethods(mixinClasses));
    }

    /**
     * As {@link #findPrivateMembers(List, java.util.function.Function)}, with the overwrites of the
     * <em>platform</em> side supplied as well.
     *
     * <p>The bridge only sees the Fabric jars, but a NeoForge mod can overwrite the same game members - and
     * widening one of those breaks it exactly the same way (measured: FerriteCore's NeoForge build, whose
     * {@code @Overwrite setValueInternal} was refused after the Fabric side widened it for its own handlers).
     * The caller reads the FML side's mixin classes and hands their overwrites in here.
     */
    public static Map<String, Set<String>> findPrivateMembers(List<byte[]> mixinClasses,
            java.util.function.Function<String, byte[]> gameClasses,
            Map<String, Set<String>> platformOverwrites) {
        var referenced = new TreeSet<String>();
        var referencedMembers = new TreeMap<String, Set<String>>();
        for (var bytes : mixinClasses) {
            // A mixin's own target class is merged with the mixin, so private members of that class are
            // reachable without widening. Skipping them keeps Mixin's ClassInfo in agreement with the
            // class it transforms - see the class comment. The target classes are also reported so the
            // class tweaker can defer their method visibility past Mixin (access transformers widen them
            // before Mixin, which breaks @ModifyVariable/@Local metadata lookup).
            var ownTargets = mixinTargetsOf(bytes);
            if (!ownTargets.isEmpty()) {
                NeoFobricClassTweakerProcessor.registerMixinTargets(ownTargets);
            }
            collectReferences(bytes, referenced, referencedMembers, ownTargets);
        }
        // A member a mixin overwrites privately must stay private: widening it turns that overwrite into
        // "cannot reduce visibility" and Mixin refuses the whole mixin (measured with FerriteCore's
        // @Overwrite setValueInternal on StateHolder). Widening exists so handlers can *read* a member, so
        // the overwrite wins and the member is left alone - reported, because another mod may have wanted it.
        var overwritten = collectOverwrittenMethods(mixinClasses);
        platformOverwrites.forEach((owner, names) ->
                overwritten.computeIfAbsent(owner, key -> new TreeSet<>()).addAll(names));

        var result = new LinkedHashMap<String, Set<String>>();
        for (var owner : referenced) {
            if (!isGameClass(owner)) {
                continue;
            }
            var targetBytes = gameClasses.apply(owner);
            if (targetBytes == null) {
                continue;
            }
            var keepPrivate = overwritten.getOrDefault(owner, Set.of());
            // Only the members an instruction actually reaches, and only when they are private in this
            // tree. Widening every private member of a mentioned class also widened @ModifyVariable
            // targets, which makes Mixin's ClassInfo disagree with the class it is transforming.
            var members = new TreeSet<String>();
            var used = referencedMembers.get(owner);
            if (used != null) {
                members.addAll(used);
                members.retainAll(privateMembersOf(targetBytes));
            }
            if (!keepPrivate.isEmpty()) {
                var kept = new TreeSet<>(members);
                kept.retainAll(keepPrivate);
                if (!kept.isEmpty()) {
                    LOGGER.info("[NeoFobric] Leaving {} member(s) of {} private - a mixin overwrites them: {}",
                            kept.size(), owner.replace('/', '.'), kept);
                    members = new TreeSet<>(members);
                    members.removeAll(keepPrivate);
                }
            }
            // Registered even when the class declares no private members: a direct reference from a
            // Fabric class to a non-public game class (for example sodium reaching the package-private
            // GlDevice) needs the CLASS widened to public, and the widen pass keys off this map.
            result.put(owner, members);
        }
        return result;
    }

    /** {@return target class internal name to the method names these mixin classes overwrite on it} */
    public static Map<String, Set<String>> overwritesOf(List<byte[]> mixinClasses) {
        return collectOverwrittenMethods(mixinClasses);
    }

    /**
     * {@return target class internal name to the method names a mixin set overwrites on it}
     *
     * <p>Both spellings count: {@code @Mixin(SomeClass.class)} and {@code @Mixin(targets = "...")}, and a
     * method counts when it carries {@code @Overwrite} (which may name its own target instead).
     */
    private static Map<String, Set<String>> collectOverwrittenMethods(List<byte[]> mixinClasses) {
        var overwritten = new LinkedHashMap<String, Set<String>>();
        for (var bytes : mixinClasses) {
            try {
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                    private final Set<String> targets = new TreeSet<>();

                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(desc)) {
                            return null;
                        }
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public AnnotationVisitor visitArray(String name) {
                                if (!"value".equals(name)) {
                                    return null;
                                }
                                return new AnnotationVisitor(Opcodes.ASM9) {
                                    @Override
                                    public void visit(String ignored, Object value) {
                                        if (value instanceof org.objectweb.asm.Type type) {
                                            targets.add(type.getInternalName());
                                        }
                                    }
                                };
                            }

                            @Override
                            public void visit(String name, Object value) {
                                if ("targets".equals(name) && value instanceof String text) {
                                    targets.add(text.replace('.', '/'));
                                }
                            }
                        };
                    }

                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public AnnotationVisitor visitAnnotation(String annDesc, boolean visible) {
                                if (!"Lorg/spongepowered/asm/mixin/Overwrite;".equals(annDesc)) {
                                    return null;
                                }
                                for (var target : targets) {
                                    overwritten.computeIfAbsent(target, key -> new TreeSet<>()).add(name);
                                }
                                return null;
                            }
                        };
                    }
                }, 0);
            } catch (Throwable t) {
                // A class this scanner cannot read contributes nothing, exactly as in collectReferences.
            }
        }
        return overwritten;
    }

    /**
     * Collects every game class the class mentions, and every game member its instructions reach.
     *
     * <p>{@code ownTargets} are the classes this mixin is applied to. A reference to one of them is
     * merged into the target class and needs no widening, so it is not recorded as a member reference -
     * recording it is what widened owo's and language-reload's {@code @ModifyVariable} targets and broke
     * Mixin's local-variable lookup.
     */
    private static void collectReferences(byte[] bytes, Set<String> classes,
            Map<String, Set<String>> members, Set<String> ownTargets) {
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                    addType(classes, desc);
                    return new FieldVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String annDesc, boolean visible) {
                            return scanning(classes);
                        }
                    };
                }

                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return scanning(classes);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    addType(classes, desc);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String annDesc, boolean visible) {
                            return scanning(classes);
                        }

                        @Override
                        public AnnotationVisitor visitParameterAnnotation(int parameter, String annDesc, boolean visible) {
                            return scanning(classes);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name, String desc) {
                            addInternal(classes, owner);
                            addType(classes, desc);
                            member(members, ownTargets, owner, name);
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                            addInternal(classes, owner);
                            addType(classes, desc);
                            member(members, ownTargets, owner, name);
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String desc, Handle bsm, Object... args) {
                            addType(classes, desc);
                            member(members, ownTargets, bsm.getOwner(), bsm.getName());
                            for (var arg : args) {
                                if (arg instanceof Handle handle) {
                                    member(members, ownTargets, handle.getOwner(), handle.getName());
                                    addType(classes, handle.getDesc());
                                } else if (arg instanceof Type type) {
                                    addType(classes, type);
                                }
                            }
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            addInternal(classes, type);
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof String text) {
                                collectFromText(text, classes);
                            } else if (value instanceof Type type) {
                                addType(classes, type.getDescriptor());
                            } else if (value instanceof Handle handle) {
                                member(members, ownTargets, handle.getOwner(), handle.getName());
                                addType(classes, handle.getDesc());
                            }
                        }
                    };
                }
            }, 0);
        } catch (Throwable t) {
            // A class we cannot read simply contributes nothing - but the gap is invisible later (the
            // game dies with IllegalAccessError instead), so it must not be silent.
            LOGGER.warn("[NeoFobric] Access scan could not read a class, its references are unscanned: {}", t.toString());
        }
    }

    /**
     * {@return a visitor that pulls member references out of an annotation}
     *
     * <p>Annotation values nest (arrays, nested annotations, class literals), so this returns visitors
     * that recurse through all of them.
     */
    private static AnnotationVisitor scanning(Set<String> out) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String name, Object value) {
                if (value instanceof String text) {
                    collectFromText(text, out);
                } else if (value instanceof Type type) {
                    addType(out, type.getDescriptor());
                }
            }

            @Override
            public void visitEnum(String name, String desc, String value) {
                addType(out, desc);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String name, String desc) {
                addType(out, desc);
                return scanning(out);
            }

            @Override
            public AnnotationVisitor visitArray(String name) {
                return scanning(out);
            }
        };
    }

    /**
     * Pulls class names out of a string literal that names an injection target.
     *
     * <p>The shape is a JVM descriptor such as
     * {@code Lnet/minecraft/client/renderer/SectionBufferBuilderPool;allocate(I)Lnet/...;} - the class is
     * the run between {@code L} and {@code ;}, and the descriptor may contain several of them.
     */
    private static void collectFromText(String text, Set<String> out) {
        if (text == null || text.isEmpty()) {
            return;
        }
        var index = 0;
        while (true) {
            var start = nextGameMarker(text, index);
            if (start < 0) {
                return;
            }
            var semi = text.indexOf(';', start);
            var end = semi < 0 ? text.length() : semi;
            addInternal(out, text.substring(start + 1, end));
            index = end;
        }
    }

    /**
     * {@return the index of the next {@code L<class>;} marker for a game class at or after {@code from},
     * or {@code -1} when there is none}
     */
    private static int nextGameMarker(String text, int from) {
        var best = -1;
        for (var prefix : GAME_PREFIXES) {
            var idx = text.indexOf("L" + prefix, from);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    private static void addInternal(Set<String> out, String internalName) {
        if (internalName != null && isGameClass(internalName)) {
            out.add(internalName);
        }
    }

    /** {@return whether the internal name belongs to a class shipped with the game} */
    private static boolean isGameClass(String internalName) {
        for (var prefix : GAME_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds every object/array component of a descriptor, including method arguments and return type.
     *
     * <p>The descriptor may be a method descriptor ({@code (...)...}) or a field descriptor. Only a
     * method descriptor may be handed to {@link Type#getArgumentTypes(String)} - it walks the string
     * hunting for the closing paren and runs past the end of a field descriptor, so the previous
     * version of this method threw on every class's first field, the exception was swallowed, and
     * the class contributed no references at all. That silent hole is what made the scan "miss"
     * members like GrassColor.pixels (sodium's BiomeColorMaps has fields) while classes without
     * fields scanned fine - i.e. the non-determinism this scanner used to show.
     */
    private static void addType(Set<String> out, String descriptor) {
        if (descriptor == null) {
            return;
        }
        if (descriptor.startsWith("(")) {
            for (var type : Type.getArgumentTypes(descriptor)) {
                addType(out, type);
            }
            addType(out, Type.getReturnType(descriptor));
        } else if (descriptor.startsWith("L")) {
            addInternal(out, descriptor.substring(1, descriptor.length() - 1));
        } else if (descriptor.startsWith("[")) {
            addType(out, descriptor.substring(1));
        }
        // A primitive field descriptor names no class - nothing to record.
    }

    private static void addType(Set<String> out, Type type) {
        var sort = type.getSort();
        if (sort == Type.OBJECT || sort == Type.ARRAY) {
            addType(out, type.getDescriptor());
        }
    }

    /** Records a game member an instruction reaches, unless the owner is the mixin's own target. */
    private static void member(Map<String, Set<String>> out, Set<String> ownTargets,
            String owner, String name) {
        if (name == null || name.startsWith("<") || !isGameClass(owner) || ownTargets.contains(owner)) {
            return;
        }
        out.computeIfAbsent(owner, key -> new TreeSet<>()).add(name);
    }

    /** {@return the classes the {@code @Mixin} annotation of this class applies to} */
    private static Set<String> mixinTargetsOf(byte[] bytes) {
        var targets = new TreeSet<String>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(desc)) {
                        return null;
                    }
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitArray(String name) {
                            if (!"value".equals(name) && !"targets".equals(name)) {
                                return null;
                            }
                            return new AnnotationVisitor(Opcodes.ASM9) {
                                @Override
                                public void visit(String ignored, Object value) {
                                    if (value instanceof Type type) {
                                        targets.add(type.getInternalName());
                                    } else if (value instanceof String text) {
                                        targets.add(text.replace('.', '/'));
                                    }
                                }
                            };
                        }

                        @Override
                        public void visit(String name, Object value) {
                            if (value instanceof Type type) {
                                targets.add(type.getInternalName());
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_CODE);
        } catch (Throwable ignored) {
            // An unreadable mixin contributes no target exclusions; the old, wider behaviour is safer
            // than skipping a widening a mixin really needs.
        }
        return targets;
    }

    /** {@return the names of the private fields and methods the class declares} */
    private static Set<String> privateMembersOf(byte[] bytes) {
        var privates = new TreeSet<String>();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                    if ((access & Opcodes.ACC_PRIVATE) != 0) {
                        privates.add(name);
                    }
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    if ((access & Opcodes.ACC_PRIVATE) != 0) {
                        privates.add(name);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        } catch (Throwable ignored) {
            // Unreadable target: treat as having no private members.
        }
        return privates;
    }

    /** Kept for callers that only have a member map to look at. */
    static Map<String, Set<String>> emptyResult() {
        return new TreeMap<>();
    }
}
