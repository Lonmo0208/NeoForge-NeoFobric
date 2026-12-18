package net.neoforged.fabricbridge.patch;

import static net.neoforged.fabricbridge.patch.MixinAsmSupport.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.ZipFile;
import net.neoforged.fabricbridge.discovery.BridgeFabricModLocator;
import net.neoforged.fabricbridge.reflect.Reflect;
import net.neoforged.fml.loading.FMLPaths;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Collects frame types that exist nowhere so the platform's frame computation can synthesize them. */
public final class FrameTypeStubPlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger(FrameTypeStubPlanner.class);

    private FrameTypeStubPlanner() {}

    public static void collectFrameTypes(byte[] classBytes, java.util.Set<String> out) {
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            for (var method : node.methods) {
                for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof org.objectweb.asm.tree.FrameNode frame) {
                        collectFrameEntries(frame.local, out);
                        collectFrameEntries(frame.stack, out);
                    }
                }
            }
        } catch (Throwable t) {
            // A class this pass cannot read contributes no candidates.
        }
    }

    private static void collectFrameEntries(java.util.List<Object> frameEntries, java.util.Set<String> out) {
        if (frameEntries == null) {
            return;
        }
        for (var entry : frameEntries) {
            if (entry instanceof String name && !name.startsWith("[") && name.indexOf('/') > 0) {
                out.add(name);
            }
        }
    }

    public static void writeFrameTypeStubs(Path jarPath, java.util.function.Function<String, byte[]> resolver,
            java.util.Set<String> candidates, java.util.List<String> entries, java.util.Map<String, byte[]> patched) {
        if (candidates.isEmpty()) {
            return;
        }
        for (var name : candidates) {
            if (name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("jdk/")
                    || name.startsWith("sun/") || name.startsWith("com/sun/")
                    || resolver.apply(name) != null || allModJarClassNames(resolver).contains(name)
                    || fmlLayerClassNames(resolver).contains(name)) {
                continue;
            }
            // NeoFobric: a type the platform always provides (MixinExtras, the NeoForge/FML namespaces)
            // must not be stubbed into this jar even when the probes above miss it - the stub would carry
            // its package into the composite module, which then exports it alongside the platform's own
            // module and the whole layer is refused ("Modules mixinextras.neoforge and neofobric.fabric.mods
            // export package com.llamalad7.mixinextras.injector.wrapoperation"). At runtime the frame type
            // resolves from the platform's module instead, which is the copy every other consumer sees.
            var dottedPackage = name.contains("/")
                    ? name.substring(0, name.lastIndexOf('/')).replace('/', '.')
                    : name;
            if (BridgeFabricModLocator.isPlatformNamespace(dottedPackage)
                    || BridgeFabricModLocator.isAlwaysPlatformLibrary(dottedPackage)) {
                LOGGER.info("[NeoFobric] Not stubbing the absent frame type {} - the platform's own module"
                        + " provides it, and a stub here would make this jar's module export the package"
                        + " alongside it", name);
                continue;
            }
            try {
                // Anything the running JVM already answers for (the JDK and the loader's own classes)
                // needs no stub either.
                Reflect.load(name.replace('/', '.'), Thread.currentThread().getContextClassLoader());
                continue;
            } catch (Throwable absent) {
                // Falls through: nothing provides this name.
            }
            if (entries.contains(name + ".class") || patched.containsKey(name + ".class")) {
                continue;
            }
            // Not written into the jar: a stub class entry would show up in classpath resource
            // lookups (PolyCompose rejects the set when it sees an org/jetbrains/skia/Canvas.class
            // resource). FrameTypeStubProcessor synthesizes the class when frame computation asks
            // for it instead.
            if (net.neoforged.fabricbridge.transform.FrameTypeStubs.register(name)) {
                LOGGER.info("[NeoFobric] Will synthesize the absent frame type {} on demand (first seen in {}) so the platform's frame computation can resolve it",
                        name, jarPath.getFileName());
            }
        }
    }

    private static java.util.Set<String> allModJarClassNames(java.util.function.Function<String, byte[]> resolver) {
        java.util.function.Supplier<java.util.Set<String>> loader = () -> {
        var names = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        try (var jars = Files.list(net.neoforged.fml.loading.FMLPaths.MODSDIR.get())) {
            for (var jar : (Iterable<Path>) jars
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))::iterator) {
                collectJarClassNames(jar, names, 1);
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not scan the mod jars for the frame type check", t);
        }
            return names;
        };
        return resolver instanceof TargetSession session ? session.memo("modJarClassNames", loader) : loader.get();
    }

    private static void collectJarClassNames(Path jarPath, java.util.Set<String> names, int nestedDepth) {
        try (var zip = new ZipFile(jarPath.toFile())) {
            var nested = new ArrayList<Path>();
            var zipEntries = zip.entries();
            while (zipEntries.hasMoreElements()) {
                var entry = zipEntries.nextElement();
                var name = entry.getName();
                if (name.endsWith(".class")) {
                    names.add(name.substring(0, name.length() - ".class".length()));
                } else if (nestedDepth > 0 && (name.startsWith("META-INF/jarjar/") || name.startsWith("META-INF/jars/"))
                        && name.endsWith(".jar")) {
                    // Nested jars carry their classes too; copied out just far enough to read names.
                    // Both folders occur in the wild: JarJar's metadata lives under META-INF/jarjar/,
                    // while a mod may store the jars it declares there under META-INF/jars/ (LibJF keeps
                    // its libjf-base module there). Scanning only jarjar/ counted those classes as absent
                    // and stubbed them into the composite module, which then exported the same package as
                    // the FML module: "Modules neofobric.fabric.mods and libjf_base export package
                    // dev.jfronny.commons.throwable".
                    var temp = Files.createTempFile("neofobric-jij-", ".jar");
                    try (var stream = zip.getInputStream(entry)) {
                        Files.copy(stream, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    nested.add(temp);
                }
            }
            for (var temp : nested) {
                try {
                    collectJarClassNames(temp, names, nestedDepth - 1);
                } finally {
                    deleteQuietly(temp);
                }
            }
        } catch (Throwable t) {
            // A jar that cannot be read contributes nothing to the name set.
        }
    }

    private static java.util.Set<String> fmlLayerClassNames(java.util.function.Function<String, byte[]> resolver) {
        java.util.function.Supplier<java.util.Set<String>> loader = () -> {
        var names = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        try {
            // NeoFobric: the libraries root moves with the install layout. A standard install puts it
            // under the game directory, while an isolated per-version install (game directory =
            // .minecraft/versions/<version>) keeps it two levels above - scanning only the first shape
            // missed the whole FML layer there, and the frame-type stubs then carried platform classes
            // (MixinExtras) into the composite module, which the layer refuses to resolve.
            var gameDir = FMLPaths.GAMEDIR.get();
            var roots = new java.util.ArrayList<Path>();
            roots.add(gameDir.resolve("libraries").resolve("net").resolve("neoforged"));
            var parent = gameDir.getParent();
            if (parent != null) {
                roots.add(parent.resolve("libraries").resolve("net").resolve("neoforged"));
                var grandParent = parent.getParent();
                if (grandParent != null) {
                    roots.add(grandParent.resolve("libraries").resolve("net").resolve("neoforged"));
                }
            }
            for (var root : roots) {
                if (!Files.isDirectory(root)) {
                    continue;
                }
                try (var libs = Files.list(root)) {
                    for (var lib : (Iterable<Path>) libs::iterator) {
                        if (!Files.isDirectory(lib)) {
                            continue;
                        }
                        try (var versions = Files.list(lib)) {
                            for (var versionDir : (Iterable<Path>) versions::iterator) {
                                if (!Files.isDirectory(versionDir)) {
                                    continue;
                                }
                                try (var jars = Files.list(versionDir)) {
                                    for (var jar : (Iterable<Path>) jars::iterator) {
                                        var fileName = jar.getFileName().toString();
                                        if (Files.isRegularFile(jar) && fileName.endsWith(".jar")
                                                && isFmlLayerJar(fileName)) {
                                            collectJarClassNames(jar, names, 1);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // A launcher layout that keeps the platform jars next to the game directory instead of a
            // libraries tree: the name filter keeps everything that is not an FML-layer jar out.
            try (var jars = Files.list(gameDir)) {
                for (var jar : (Iterable<Path>) jars::iterator) {
                    var fileName = jar.getFileName().toString();
                    if (Files.isRegularFile(jar) && fileName.endsWith(".jar") && isFmlLayerJar(fileName)) {
                        collectJarClassNames(jar, names, 1);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not scan the FML layer jars for the frame type check", t);
        }
        try {
            for (var property : List.of("java.class.path", "jdk.module.path")) {
                var value = System.getProperty(property, "");
                for (var entry : value.split(java.io.File.pathSeparator)) {
                    if (entry.isEmpty()) {
                        continue;
                    }
                    var path = Path.of(entry);
                    var fileName = path.getFileName() == null ? "" : path.getFileName().toString();
                    if (Files.isRegularFile(path) && fileName.endsWith(".jar") && isFmlLayerJar(fileName)) {
                        collectJarClassNames(path, names, 1);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[NeoFobric] Could not scan the class/module path for the FML layer check", t);
        }
            return names;
        };
        return resolver instanceof TargetSession session ? session.memo("fmlLayerClassNames", loader) : loader.get();
    }

    private static boolean isFmlLayerJar(String fileName) {
        return fileName.startsWith("neoforge-") || fileName.startsWith("fml-")
                || fileName.startsWith("loader-") || fileName.startsWith("core-")
                // The jarjar modules ship under their own names (mixinextras-neoforge-0.5.5.jar and
                // friends); they are the whole reason this scan exists, so they are matched by content
                // rather than by a prefix list that would go stale.
                || fileName.contains("mixinextras");
    }


    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Failed to delete {}", path, e);
        }
    }
}
