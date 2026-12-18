package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.ArrayList;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Strips merge-colliding members from allowlisted duck-type mixins. */
public final class StripCollidingDuckMembersPass implements TargetAwarePass {
    public static final StripCollidingDuckMembersPass INSTANCE = new StripCollidingDuckMembersPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(StripCollidingDuckMembersPass.class);

    /**
     * Removes the merge-colliding members from an allowlisted duck-type mixin so the remainder can
     * still apply.
     *
     * <p>{@link net.neoforged.fabricbridge.transform.MixinConflictFilter} drops a mixin whose merged
     * member already exists on the target - necessary, because Mixin refuses the whole class
     * ("cannot overwrite method ... @Overwrite is required"). For a duck mixin that implements a
     * Fabric interface that wholesale drop is worse than the collision: the interface stays absent
     * (or its throwing defaults stay in place), and Fabric code calling it dies. When the mixin has
     * members that do <em>not</em> collide, stripping only the colliding ones lets Mixin hang the
     * interface on the target and merge the rest; the interface method whose member was stripped
     * resolves to the target's own implementation.
     *
     * <p>Gated to an explicit allowlist: whether a colliding member's semantics match the target's
     * own implementation is a per-mixin judgement the bytecode cannot make. Verified entry:
     * fabric-item-api-v1's {@code DataComponentMapBuilderMixin} - NeoForge's
     * {@code DataComponentMap.Builder#get} has the same erased descriptor and the same map lookup
     * the mixin writes, so losing the mixin's copy costs nothing, while
     * {@code getOrCreate}/{@code getOrEmpty}/{@code contains} still merge and satisfy
     * {@code FabricComponentMapBuilder}. Without this, {@code DefaultItemComponentTest} (and any
     * mod using {@code DefaultItemComponentEvents}) dies with
     * {@code AssertionError: Implemented in Mixin} when components are initialized.
     */
    private static final java.util.Set<String> STRIP_COLLIDING_MEMBER_MIXINS = java.util.Set.of(
            "net/fabricmc/fabric/mixin/item/DataComponentMapBuilderMixin",
            // fabric-tag-api-v1's TagFileMixin re-declares the record's {@code remove} component - NeoForge
            // added one with the same erased descriptor and the same "entries to drop from the tag" meaning,
            // so the mixin's own copy costs nothing while its codec modifier is what teaches the tag file the
            // {@code fabric:remove} key. Dropping the whole mixin (which is what happens without this entry)
            // leaves the key unparsed: fabric-tag-api-v1's TagEntryRemovalTests then finds the tag exactly as
            // written, with the entries that were supposed to disappear still in it.
            "net/fabricmc/fabric/mixin/tag/TagFileMixin",
            // fabric-recipe-api-v1's IngredientMixin installs Fabric's custom-ingredient CODEC through
            // injections into Ingredient's static initialiser. Its FabricIngredient interface collides with
            // the members NeoForge's Ingredient already carries, so without this entry the whole mixin is
            // dropped - and then a recipe file written in Fabric's format ("fabric:type") never parses:
            // fabric-recipe-api-v1's shapeless-match test looks its recipe up and finds nothing.
            "net/fabricmc/fabric/mixin/recipe/ingredient/IngredientMixin");

    /**
     * {@return whether the mixin method would be merged into the target} Same rule set as
     * {@code MixinConflictFilter.isCandidate}: private, constructor, {@code @Shadow},
     * {@code @Unique}, {@code @Accessor}/{@code @Invoker}, {@code @Overwrite} and injector-handler
     * members are not merged.
     */
    private static final java.util.Set<String> NOT_MERGED_ANNOTATIONS = java.util.Set.of(
            "Lorg/spongepowered/asm/mixin/Overwrite;",
            "Lorg/spongepowered/asm/mixin/Shadow;",
            "Lorg/spongepowered/asm/mixin/Unique;",
            "Lorg/spongepowered/asm/mixin/gen/Accessor;",
            "Lorg/spongepowered/asm/mixin/gen/Invoker;",
            "Lorg/spongepowered/asm/mixin/injection/Inject;",
            "Lorg/spongepowered/asm/mixin/injection/Redirect;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
            "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
            "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;",
            "Lcom/llamalad7/mixinextras/injector/modifyexpressionvalue/ModifyExpressionValue;",
            "Lcom/llamalad7/mixinextras/injector/modifyreturnvalue/ModifyReturnValue;",
            "Lcom/llamalad7/mixinextras/injector/modifyreceiver/ModifyReceiver;");


    private StripCollidingDuckMembersPass() {}

    @Override
    public String id() {
        return "strip-colliding-duck-members";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> targetBytecode) {
        if (!entryName.endsWith(".class")) {
            return null;
        }
        var internalName = entryName.substring(0, entryName.length() - ".class".length());
        if (!STRIP_COLLIDING_MEMBER_MIXINS.contains(internalName)) {
            return null;
        }
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var targets = readMixinTargets(node);
        if (targets.isEmpty()) {
            return null;
        }
        var candidates = new ArrayList<MethodNode>();
        for (var method : node.methods) {
            if (isMergeCandidate(method)) {
                candidates.add(method);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        var colliding = new ArrayList<MethodNode>();
        for (var method : candidates) {
            var key = method.name + method.desc;
            for (var target : targets) {
                var targetBytes = targetBytecode.apply(target);
                if (targetBytes == null) {
                    continue;
                }
                if (targetHasMethod(targetBytes, key)) {
                    colliding.add(method);
                    break;
                }
            }
        }
        if (colliding.isEmpty()) {
            // Nothing to strip - the wholesale drop stays the filter's job.
            return null;
        }
        node.methods.removeAll(colliding);
        var stripped = colliding.stream().map(m -> m.name + m.desc).toList();
        LOGGER.info("[NeoFobric] Stripped {} colliding member(s) from {} so the remaining duck methods can merge: {}",
                colliding.size(), internalName, stripped);
        return writeClass(node);
    }

    private static boolean targetHasMethod(byte[] targetBytes, String nameAndDesc) {
        try {
            var node = new ClassNode();
            new ClassReader(targetBytes).accept(node, 0);
            for (var method : node.methods) {
                if ((method.name + method.desc).equals(nameAndDesc)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            // Unresolvable target - treat as absent, the conflict filter catches real collisions.
        }
        return false;
    }
    private static boolean isMergeCandidate(MethodNode method) {
        if (method.name.equals("<init>") || method.name.equals("<clinit>")) {
            return false;
        }
        if (java.lang.reflect.Modifier.isPrivate(method.access & 0x7)) {
            return false;
        }
        for (var list : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
            if (list == null) {
                continue;
            }
            for (var annotation : list) {
                if (NOT_MERGED_ANNOTATIONS.contains(annotation.desc)) {
                    return false;
                }
            }
        }
        return true;
    }

}
