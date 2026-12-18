package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Widens a {@code @Redirect} handler whose redirected call target gained trailing parameters. */
public final class WidenRedirectPass implements TargetAwarePass {
    public static final WidenRedirectPass INSTANCE = new WidenRedirectPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(WidenRedirectPass.class);

    private WidenRedirectPass() {}

    @Override
    public String id() {
        return "widen-redirect-handlers";
    }

    @Override
    public byte[] apply(byte[] classBytes, String entryName, Function<String, byte[]> targetBytecode) {
        ClassNode node;
        try {
            node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }
        var changed = false;
        var resolvedOwners = new java.util.HashMap<String, ClassNode>();
        for (var handler : node.methods) {
            var redirect = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Redirect;");
            if (redirect == null) {
                continue;
            }
            var at = singleInvokeAt(redirect);
            if (at == null) {
                continue;
            }
            var target = readStringValue(at, "target");
            if (target == null) {
                continue;
            }
            var callee = parseCallTarget(target);
            if (callee == null || callee.name().equals("<init>")) {
                continue;
            }
            ClassNode ownerNode;
            if (resolvedOwners.containsKey(callee.owner())) {
                ownerNode = resolvedOwners.get(callee.owner());
            } else {
                ClassNode resolved = null;
                var ownerBytes = targetBytecode.apply(callee.owner());
                if (ownerBytes != null) {
                    try {
                        resolved = new ClassNode();
                        new ClassReader(ownerBytes).accept(resolved, 0);
                    } catch (Throwable t) {
                        // Treated as unresolvable below.
                    }
                }
                resolvedOwners.put(callee.owner(), resolved);
                ownerNode = resolved;
            }
            if (ownerNode == null) {
                continue;
            }
            MethodNode wrapped = null;
            for (var candidate : ownerNode.methods) {
                if (candidate.name.equals(callee.name()) && candidate.desc.equals(callee.desc())) {
                    wrapped = candidate;
                    break;
                }
            }
            if (wrapped == null || (wrapped.access & Opcodes.ACC_STATIC) == 0) {
                continue;
            }
            var callArgs = Type.getArgumentTypes(callee.desc());
            var handlerArgs = Type.getArgumentTypes(handler.desc);
            if (handlerArgs.length >= callArgs.length) {
                continue;
            }
            var prefixMatches = true;
            for (var i = 0; i < handlerArgs.length; i++) {
                if (!handlerArgs[i].equals(callArgs[i])) {
                    prefixMatches = false;
                    break;
                }
            }
            if (!prefixMatches) {
                continue;
            }
            var isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
            var paramSlots = isStatic ? 0 : 1;
            for (var arg : handlerArgs) {
                paramSlots += arg.getSize();
            }
            if (handler.maxLocals != paramSlots) {
                // The body keeps locals past its parameters; appended parameters would renumber them.
                continue;
            }
            var missing = new Type[callArgs.length - handlerArgs.length];
            System.arraycopy(callArgs, handlerArgs.length, missing, 0, missing.length);
            var addedSlots = 0;
            for (var missingType : missing) {
                addedSlots += missingType.getSize();
            }
            var newArgs = new Type[callArgs.length];
            System.arraycopy(handlerArgs, 0, newArgs, 0, handlerArgs.length);
            System.arraycopy(missing, 0, newArgs, handlerArgs.length, missing.length);
            handler.desc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), newArgs);
            handler.signature = null;
            handler.maxLocals += addedSlots;
            padParameterAnnotations(handler);
            LOGGER.info("[NeoFobric] Widened @Redirect handler {}#{} for {}.{}{}", node.name.replace('/', '.'),
                    handler.name, ownerNode.name.replace('/', '.'), wrapped.name, wrapped.desc);
            changed = true;
        }
        if (!changed) {
            return null;
        }
        var writer = frameWriter();
        node.accept(writer);
        return writer.toByteArray();
    }
}
