package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.util.HashMap;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Widens a constructor {@code @Inject} handler to the constructor NeoForge's record canonical
 * constructor delegates to, so handlers written against the vanilla constructor still bind.
 */
public final class ConstructorInjectorHandlerPass implements TargetAwarePass {
    public static final ConstructorInjectorHandlerPass INSTANCE = new ConstructorInjectorHandlerPass();

    private static final Logger LOGGER = LoggerFactory.getLogger(ConstructorInjectorHandlerPass.class);

    private ConstructorInjectorHandlerPass() {}

    @Override
    public String id() {
        return "constructor-injector-handlers";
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
        for (var handler : node.methods) {
            if ((handler.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            var inject = findAnnotation(handler, "Lorg/spongepowered/asm/mixin/injection/Inject;");
            if (inject == null) {
                continue;
            }
            var args = Type.getArgumentTypes(handler.desc);
            if (args.length < 2 || !args[args.length - 1].getClassName().equals(CALLBACK_INFO.replace('/', '.'))) {
                continue;
            }
            var targetParams = new Type[args.length - 1];
            System.arraycopy(args, 0, targetParams, 0, targetParams.length);
            if (targetParams.length == 0) {
                continue;
            }
            var shortDesc = Type.getMethodDescriptor(Type.VOID_TYPE, targetParams);
            var methodValue = singleMethodTarget(inject);
            if (methodValue == null || !(methodValue.equals("<init>") || methodValue.equals("<init>" + shortDesc))) {
                continue;
            }

            var targetClass = firstTargetClass(node, targetBytecode);
            if (targetClass == null) {
                continue;
            }
            var constructors = new HashMap<String, MethodNode>();
            for (var method : targetClass.methods) {
                if ("<init>".equals(method.name)) {
                    constructors.put(method.desc, method);
                }
            }
            var delegatee = delegatedConstructor(targetClass.name, constructors.get(shortDesc));
            if (delegatee == null || delegatee.desc.equals(shortDesc)) {
                continue;
            }
            var delegateeArgs = Type.getArgumentTypes(delegatee.desc);
            if (delegateeArgs.length <= targetParams.length) {
                continue;
            }
            for (var i = 0; i < targetParams.length; i++) {
                if (!delegateeArgs[i].equals(targetParams[i])) {
                    // The delegating constructor passes its arguments on in a different order or
                    // shape - widening would silently bind the handler to the wrong values.
                    delegatee = null;
                    break;
                }
            }
            if (delegatee == null) {
                continue;
            }

            widenHandler(handler, inject, delegatee, targetParams);
            LOGGER.info("[NeoFobric] Widened constructor-injection handler {}#{} from {} to the widened constructor {}{}",
                    node.name.replace('/', '.'), handler.name, shortDesc, node.name, delegatee.desc);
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
