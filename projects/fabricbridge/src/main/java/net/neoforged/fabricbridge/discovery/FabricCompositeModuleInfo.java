package net.neoforged.fabricbridge.discovery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarmoduleinfo.JarModuleInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link JarModuleInfo} describing the composite module that contains all Fabric mods.
 * Scanned like an automatic module: every package with classes is part of the module and all
 * {@code META-INF/services} entries are collected as service providers.
 */
final class FabricCompositeModuleInfo implements JarModuleInfo {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricCompositeModuleInfo.class);

    /** Packages the platform owns; the composite module must not claim them (split package). */
    private final Set<String> platformPackages;
    /**
     * Classes that are not on the platform but sit in one of its packages. They are dropped:
     * JPMS cannot put a single class of the composite into the platform's package. This is
     * expected to stay empty - it only fills when a mod adds classes into platform packages.
     */
    final Set<String> strandedClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    FabricCompositeModuleInfo(Set<String> platformPackages) {
        this.platformPackages = platformPackages;
    }

    @Override
    public String name() {
        return BridgeFabricModLocator.FABRIC_MODULE_NAME;
    }

    @Override
    public String version() {
        return null;
    }

    @Override
    public java.lang.module.ModuleDescriptor createDescriptor(JarContents contents) {
        var builder = java.lang.module.ModuleDescriptor.newAutomaticModule(name());
        // The composite module must register every package of every Fabric jar. FML's
        // ModuleClassLoader resolves classes via a package-name -> module table, and a missing
        // package throws ClassNotFoundException - which is why loading every Fabric entrypoint
        // failed before (Minecraft's own packages belong to another module, so only the mod's
        // classes were affected).
        var packages = new HashSet<String>();
        var serviceFiles = new ArrayList<String>();
        contents.visitContent((path, resource) -> {
            collectPackage(packages, path);
            if (path.startsWith("META-INF/services/") && !path.endsWith("/")) {
                serviceFiles.add(path);
            }
        });
        builder.packages(packages);
        // Do not call scanAutomaticModule: one service file naming an absent optional provider
        // (Jackson core's ObjectCodec -> missing databind ObjectMapper) makes the whole scan fail,
        // which would also drop legitimate ServiceLoader entries like IrisPlatformHelpers and make
        // Iris's Mixin plugin NPE. Validate each provider class against the composite module and
        // drop only the stale entries.
        // ModuleDescriptor.Builder.provides rejects a second call for the same service, so collect
        // every valid provider first and register each service once with its complete provider list.
        var providersByService = new java.util.LinkedHashMap<String, java.util.LinkedHashSet<String>>();
        for (var serviceFile : serviceFiles) {
            var serviceName = serviceFile.substring("META-INF/services/".length());
            String text;
            try {
                text = new String(contents.readFile(serviceFile), java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) {
                LOGGER.debug("[NeoFobric] Could not read service file {}", serviceFile, e);
                continue;
            }
            var providers = providersByService.computeIfAbsent(serviceName,
                    key -> new java.util.LinkedHashSet<>());
            for (var raw : text.split("\\R")) {
                var line = raw;
                var comment = line.indexOf('#');
                if (comment >= 0) {
                    line = line.substring(0, comment);
                }
                line = line.strip();
                if (line.isEmpty()) {
                    continue;
                }
                if (!contents.containsFile(line.replace('.', '/') + ".class")) {
                    LOGGER.debug("[NeoFobric] Dropping stale service provider {} for {}", line, serviceName);
                    continue;
                }
                providers.add(line);
            }
        }
        for (var service : providersByService.entrySet()) {
            if (service.getValue().isEmpty()) {
                continue;
            }
            try {
                builder.provides(service.getKey(), java.util.List.copyOf(service.getValue()));
            } catch (RuntimeException e) {
                LOGGER.debug("[NeoFobric] Dropping invalid service entry {} -> {}", service.getKey(),
                        service.getValue(), e);
            }
        }
        if (!strandedClasses.isEmpty()) {
            LOGGER.warn("[NeoFobric] Dropped {} class(es) that live in a platform-owned package and"
                            + " therefore cannot be loaded from the Fabric composite module: {}",
                    strandedClasses.size(), strandedClasses.stream().limit(10).toList());
        }
        return builder.build();
    }

    /**
     * Maps one resource path to its package name, accepting class files only. Packages the platform
     * already owns are skipped: declaring one in the composite module makes module resolution fail
     * (ResolutionException: Modules neofobric.fabric.mods and neoforge export package ...). Duplicate
     * copies of classes were already blocked by the content filter before reaching here, so only
     * classes the platform lacks are recorded in {@link #strandedClasses} for the startup report.
     */
    private void collectPackage(Set<String> packages, String path) {
        var packageName = BridgeFabricModLocator.packageOfEntry(path);
        if (packageName == null) {
            return;
        }
        if (platformPackages.contains(packageName)) {
            strandedClasses.add(classNameOfEntry(path));
            return;
        }
        packages.add(packageName);
    }

    /** {@return the binary name of a class entry, with the multi-release prefix removed} */
    private static String classNameOfEntry(String path) {
        if (path.startsWith("META-INF/versions/")) {
            var versionEnd = path.indexOf('/', "META-INF/versions/".length());
            if (versionEnd >= 0) {
                path = path.substring(versionEnd + 1);
            }
        }
        return path.substring(0, path.length() - ".class".length()).replace('/', '.');
    }
}
