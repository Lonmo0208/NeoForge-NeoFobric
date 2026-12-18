package net.neoforged.fabricbridge.discovery;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import net.neoforged.fml.jarcontents.JarContents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Picks the newest copy of duplicated Fabric mods and hides older copies per package. */
final class DuplicateModResolver {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(DuplicateModResolver.class);

    private DuplicateModResolver() {}

    static boolean isHiddenDuplicateJar(Path path) {
        return hiddenDuplicateJars.contains(path);
    }

    /**
     * {@return the packages to hide per jar, because the same Fabric mod is present in a newer version elsewhere}
     * The composite resolves a class from the last jar that carries it, so two copies of one module overwrite each
     * other piecemeal - a mixin from the newer copy calling into the older one's API, which is where
     * {@code NoSuchMethodError}s like fabric-api's {@code ScreenEvents.afterForeground} come from. Mods that
     * bundle Fabric API modules are the usual source of the second copy.
     *
     * <p>The rule is per mod, never per package: a module's packages have to come from one place, or its own
     * classes end up split across two jars and fail to initialise (that is how the first attempt broke
     * fabric-resource-loader). The copy with the highest version keeps all of its packages, the others lose
     * all of theirs.
     */
    static Map<Path, java.util.Set<String>> duplicateFabricPackages(Map<Path, FabricModInfo> fabricJars) {
        var copies = new java.util.HashMap<String, java.util.List<Map.Entry<Path, FabricModInfo>>>();
        for (var entry : fabricJars.entrySet()) {
            copies.computeIfAbsent(entry.getValue().modId(), key -> new ArrayList<>()).add(entry);
        }

        var hidden = new java.util.HashMap<Path, java.util.Set<String>>();
        for (var modCopies : copies.entrySet()) {
            if (modCopies.getValue().size() < 2) {
                continue;
            }
            var winner = modCopies.getValue().getFirst();
            for (var candidate : modCopies.getValue()) {
                if (compareModuleVersions(candidate.getValue().version(), winner.getValue().version()) > 0) {
                    winner = candidate;
                }
            }
            for (var candidate : modCopies.getValue()) {
                if (candidate.getKey().equals(winner.getKey())) {
                    continue;
                }
                var packages = packageNamesOf(candidate.getKey());
                if (packages.isEmpty()) {
                    continue;
                }
                hidden.computeIfAbsent(candidate.getKey(), key -> new java.util.LinkedHashSet<>()).addAll(packages);
                LOGGER.info("[NeoFobric] Hid the older copy of Fabric mod {} ({}) from {} - {} {} keeps its {} package(s)",
                        modCopies.getKey(), candidate.getValue().version(), candidate.getKey().getFileName(),
                        winner.getValue().modId(), winner.getValue().version(), packages.size());
            }
        }
        return hidden;
    }

    static java.util.Set<String> packageNamesOf(Path jar) {
        var packages = new java.util.LinkedHashSet<String>();
        try (var contents = JarContents.ofPath(jar)) {
            contents.visitContent((relativePath, resource) -> {
                var packageName = BridgeFabricModLocator.packageOfEntry(relativePath);
                if (packageName != null) {
                    packages.add(packageName);
                }
            });
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Failed to index the packages of {}", jar, e);
        }
        return packages;
    }

    static java.util.Set<String> union(java.util.Set<String> first, java.util.Set<String> second) {
        var union = new java.util.LinkedHashSet<String>(first);
        union.addAll(second);
        return union;
    }

    /**
     * {@return how two Fabric module versions compare} Versions carry a build suffix after {@code +} that never
     * takes part in the ordering, and are otherwise dotted numbers; anything that does not parse compares as
     * text, so an unusual version can only order wrongly, never throw.
     */
    static int compareModuleVersions(String first, String second) {
        // A placeholder version ("unspecified", as shipped by some dummy nested jars) must never
        // outrank a real one: the string fallback below sorts "unspecified" above "1.8.3", which hid
        // amecs' real API implementation in favour of an empty dummy jar.
        var firstPlaceholder = isPlaceholderVersion(first);
        var secondPlaceholder = isPlaceholderVersion(second);
        if (firstPlaceholder != secondPlaceholder) {
            return firstPlaceholder ? -1 : 1;
        }
        var left = stripBuildSuffix(first);
        var right = stripBuildSuffix(second);
        var leftParts = left.split("\\.");
        var rightParts = right.split("\\.");
        for (var i = 0; i < Math.max(leftParts.length, rightParts.length); i++) {
            var leftPart = i < leftParts.length ? leftParts[i] : "0";
            var rightPart = i < rightParts.length ? rightParts[i] : "0";
            int comparison;
            try {
                comparison = Integer.compare(Integer.parseInt(leftPart.trim()), Integer.parseInt(rightPart.trim()));
            } catch (NumberFormatException notNumeric) {
                comparison = leftPart.compareTo(rightPart);
            }
            if (comparison != 0) {
                return comparison;
            }
        }
        return left.compareTo(right);
    }

    static String stripBuildSuffix(String version) {
        var plus = version.indexOf('+');
        return plus < 0 ? version : version.substring(0, plus);
    }

    static boolean isPlaceholderVersion(String version) {
        var stripped = stripBuildSuffix(version).trim();
        return stripped.isEmpty() || stripped.equalsIgnoreCase("unspecified");
    }

    static volatile java.util.Set<Path> hiddenDuplicateJars = java.util.Set.of();

}