package net.neoforged.fabricbridge.reflect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Small, shared entry points for the reflective lookups the bridge needs because the game and
 * Fabric API are not on its compile class path.
 *
 * <p>Callers still name the platform types explicitly; only the repetitive hierarchy walking and
 * lookup fallbacks live here, so every caller gets the same error and accessibility behaviour.
 */
public final class Reflect {
    private Reflect() {}

    /** Loads {@code name} without initialising it, the way the bridge's lazy compatibility hooks do. */
    public static Class<?> load(String name, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    /** Loads and initialises {@code name}. */
    public static Class<?> loadInitialized(String name, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name, true, loader);
    }

    /** Loads and initialises {@code name} through the caller's class loader. */
    public static Class<?> loadInitialized(String name) throws ClassNotFoundException {
        return Class.forName(name);
    }

    /** Loads a class, returning {@code null} when it (or one of its dependencies) is absent. */
    public static Class<?> loadOrNull(String name, ClassLoader loader) {
        try {
            return load(name, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    /**
     * {@return the named method on {@code type} or any superclass, made invokable, or null}
     *
     * <p>The method is looked up privately so interface defaults and protected helpers are reachable,
     * and made accessible only when the runtime permits it.
     */
    public static Method findMethod(Class<?> type, String name, Class<?>... parameters) {
        for (var current = type; current != null; current = current.getSuperclass()) {
            try {
                var method = current.getDeclaredMethod(name, parameters);
                if (method.trySetAccessible()) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // keep walking up the hierarchy
            }
        }
        return null;
    }

    /** {@return the named field on {@code type} or any superclass, or null} */
    public static Field findField(Class<?> type, String name) {
        for (var current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking up the hierarchy
            }
        }
        return null;
    }

    /** {@return the public method of this name and arity, whatever the parameter classes are} */
    public static Method findMethodByArity(Class<?> owner, String name, int arity) throws NoSuchMethodException {
        for (var method : owner.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == arity) {
                return method;
            }
        }
        throw new NoSuchMethodException(owner + "." + name + " with " + arity + " parameter(s)");
    }

    /** {@return the declared constructor with the given parameter count} */
    public static Constructor<?> findConstructorByArity(Class<?> owner, int arity) throws NoSuchMethodException {
        for (var ctor : owner.getDeclaredConstructors()) {
            if (ctor.getParameterCount() == arity) {
                return ctor;
            }
        }
        throw new NoSuchMethodException(owner + ".<init> with " + arity + " parameter(s)");
    }
}
