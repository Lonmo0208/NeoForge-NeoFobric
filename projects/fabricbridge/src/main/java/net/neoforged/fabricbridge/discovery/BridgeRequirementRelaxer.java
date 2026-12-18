package net.neoforged.fabricbridge.discovery;

import net.neoforged.fabricbridge.config.BridgeOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.net.URI;
import java.util.Map;
import net.neoforged.fml.jarcontents.CompositeJarContents;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarmoduleinfo.JarModuleInfo;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.moddiscovery.readers.JarModsDotTomlModFileReader;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rewrites mandatory NeoForge mod requirements that only a Fabric mod answers into optional ones. */
final class BridgeRequirementRelaxer {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeRequirementRelaxer.class);

    private BridgeRequirementRelaxer() {}

    /**
     * Relaxes the mod-file requirements that only a Fabric mod can satisfy.
     *
     * <p>FML resolves a mod's dependencies against FML mods alone, so a NeoForge mod that requires a library
     * whose only build on disk is the Fabric one is refused outright - in a mixed pack Iris requires
     * Sodium, and Sodium is the Fabric build there. The requirement is turned into an optional one in a
     * freshly written copy of the mod file (same container, same classes, only that entry changed): the
     * bridge claims the original path so FML's folder locator skips it, and hands the copy to the discovery
     * pipeline instead. The classes keep working because the Fabric build answers for the same code at
     * runtime, and the loader layout link moves the mod's own references onto that build
     * (see compbridlnk.SodiumLoaderLayoutLink).
     *
     * <p>Only requirements whose id no FML mod provides and a loading Fabric mod does are touched; anything
     * else stays exactly as the mod declared it. The declared version range is not evaluated - the
     * substitution is logged so a mismatch is visible.
     */
    static void relaxFabricSatisfiableRequirements(ILaunchContext context, IDiscoveryPipeline pipeline,
            Path modsDir, Map<Path, FabricModInfo> fabricJars) {
        if (fabricJars.isEmpty()) {
            return;
        }
        var fabricIds = new java.util.HashMap<String, FabricModInfo>();
        for (var info : fabricJars.values()) {
            fabricIds.putIfAbsent(BridgeFabricModLocator.normalizeModId(info.modId()), info);
        }
        var loadedFabricIds = java.util.Set.copyOf(fabricIds.keySet());
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                var fileName = jarPath.getFileName().toString();
                if (!Files.isRegularFile(jarPath) || !fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    continue;
                }
                if (fabricJars.containsKey(jarPath)) {
                    // Already claimed by the bridge as a Fabric mod (including Fabric builds that carry a
                    // dead neoforge.mods.toml): FML never sees this file, so it must not get an FML copy.
                    continue;
                }
                if (BridgeFabricModLocator.sodiumRunsItsFrapiEmitter(jarPath, loadedFabricIds)) {
                    var gated = BridgeFabricModLocator.writeSodiumEmitterGateCopy(modsDir, jarPath);
                    if (gated != null) {
                        context.addLocated(jarPath);
                        pipeline.addPath(gated, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
                        LOGGER.info("[NeoFobric] Left {} to the emitter-gated copy {} - the Fabric renderer API "
                                + "is visible to FML here, and Sodium's FRAPI emitter drops Continuity's tint on "
                                + "this build; the default emitter re-tints every quad itself", fileName,
                                gated.getFileName());
                        continue;
                    }
                }
                var relaxed = planRequirementRelaxations(jarPath, fabricIds);
                if (relaxed == null) {
                    continue;
                }
                var copy = writeRelaxedCopy(modsDir, jarPath, relaxed, loadedFabricIds);
                if (copy == null) {
                    continue;
                }
                context.addLocated(jarPath);
                pipeline.addPath(copy, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
                // The relaxed copy drops the nested jars, so FML no longer provides their packages: the
                // composite has to be able to export them again (jei's nested mezz_config -> Fabric side).
                BridgeFabricModLocator.dropNestedPackageContributions(jarPath);
                for (var substitution : relaxed.substitutions()) {
                    LOGGER.info("[NeoFobric] {}: {} - the requirement is relaxed and the Fabric build answers "
                            + "for it at runtime", fileName, substitution);
                }
                LOGGER.info("[NeoFobric] Left {} to the rewritten copy {}", fileName, copy.getFileName());
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not list the mods folder for requirement relaxation", e);
        }
    }

    /**
     * {@return the relaxed {@code META-INF/neoforge.mods.toml} of this jar, or null when every requirement
     *         is already satisfiable within FML}
     */
    static RelaxedToml planRequirementRelaxations(Path jarPath, Map<String, FabricModInfo> fabricIds) {
        String text;
        String jarJarMetadata = null;
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null) {
                return null;
            }
            text = new String(BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8);
            var metaEntry = zip.getEntry("META-INF/jarjar/metadata.json");
            if (metaEntry != null) {
                jarJarMetadata = new String(BridgeFabricModLocator.readEntry(zip, metaEntry), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            LOGGER.debug("[NeoFobric] Could not read neoforge.mods.toml of {}", jarPath, e);
            return null;
        }
        // A Fabric mod that already runs on the Fabric side must not be turned into an FML copy at all:
        // its copy would drop the nested jars (see writeRelaxedCopy) that satisfy its own dependencies
        // (LambDynamicLights' lambdynlights_api is the case), and dropping them makes the copy unloadable.
        // Pure FML jars are exempt from this guard: for them the relaxation is the point - their nested
        // jars are dropped and the Fabric side answers for the relaxed requirement (FancyMenu's konkret).
        // The guard therefore applies only to jars that carry BOTH jarjar metadata and fabric.mod.json.
        if (jarJarMetadata != null && jarJarMetadata.contains("\"jars\"")) {
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                if (zip.getEntry("fabric.mod.json") != null) {
                    LOGGER.debug("[NeoFobric] Leaving {} unrelaxed - it carries JarInJar metadata and runs on the Fabric side", jarPath.getFileName());
                    return null;
                }
            } catch (Exception ignored) {
            }
        }

        var lines = new ArrayList<>(java.util.List.of(text.split("\n", -1)));
        var blocks = new ArrayList<DependencyBlock>();
        DependencyBlock current = null;
        for (var i = 0; i < lines.size(); i++) {
            var stripped = lines.get(i).strip();
            if (stripped.startsWith("[[dependencies") && stripped.endsWith("]]")) {
                current = new DependencyBlock();
                current.owner = stripped.substring("[[dependencies".length(), stripped.length() - 2).strip();
                blocks.add(current);
                continue;
            }
            if (stripped.startsWith("[")) {
                current = null;
                continue;
            }
            if (current == null || stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            var eq = stripped.indexOf('=');
            if (eq < 0) {
                continue;
            }
            var key = stripped.substring(0, eq).strip();
            var value = BridgeFabricModLocator.tomlValue(stripped.substring(eq + 1).strip());
            if ("modId".equals(key)) {
                current.modId = value;
                current.modIdLine = i;
            } else if ("type".equals(key)) {
                current.type = value;
                current.typeLine = i;
            }
        }

        // An absent type means required, and only a requirement that no FML mod provides but a loading
        // Fabric mod does gets relaxed. Replacements go in by index; insertions are remembered and applied
        // afterwards in descending order, so the indexes stay valid while the list grows.
        var substitutions = new ArrayList<String>();
        var insertions = new ArrayList<Integer>();
        for (var dep : blocks) {
            if (dep.modId == null || dep.modId.isEmpty()) {
                continue;
            }
            var normalized = BridgeFabricModLocator.normalizeModId(dep.modId);
            var provider = fabricIds.get(normalized);
            if (provider == null || BridgeFabricModLocator.fmlProvidedModIds.contains(normalized)) {
                continue;
            }
            if (dep.type != null && !"required".equals(dep.type)) {
                continue;
            }
            if (dep.typeLine >= 0) {
                lines.set(dep.typeLine, "type = \"optional\"");
            } else {
                insertions.add(dep.modIdLine);
            }
            substitutions.add(dep.owner + " depends on " + dep.modId + ", answered by "
                    + provider.modId() + " " + provider.version());
        }
        if (substitutions.isEmpty()) {
            return null;
        }
        // The relaxed copy also drops every nested jar (see writeRelaxedCopy), so the toml's
        // [[jars]] declarations must go with them - FML validates that a declared JiJ actually
        // exists in the file and refuses the whole mod otherwise. Only the [[jars]] blocks are
        // rewritten: [[accessTransformers]] uses the same "file =" key for the AT file, which the
        // copy keeps, and dropping that line left FancyMenu without its access transformers.
        // The insertions go in first, while the recorded indexes still describe this list: the jars
        // removal below deletes lines, and an insertion index recorded before it could land outside
        // its dependency block once a [[jars]] block above it is gone.
        insertions.sort(java.util.Collections.reverseOrder());
        for (var after : insertions) {
            lines.add(after + 1, "type = \"optional\"");
        }
        var hadJars = false;
        var inJarsSection = false;
        for (var i = 0; i < lines.size(); i++) {
            var stripped = lines.get(i).strip();
            if (stripped.startsWith("[")) {
                inJarsSection = stripped.startsWith("[[jars");
                if (inJarsSection) {
                    lines.remove(i);
                    i--;
                    hadJars = true;
                }
                continue;
            }
            if (inJarsSection && (stripped.startsWith("file =") || stripped.startsWith("file="))) {
                lines.remove(i);
                i--;
            }
        }
        if (hadJars) {
            substitutions.add("nested jar declarations removed together with the dropped META-INF/jars entries");
        }
        return new RelaxedToml(String.join("\n", lines).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.util.List.copyOf(substitutions));
    }

    /**
     * Writes the relaxed copy of an FML mod file into the bridge's cache directory.
     *
     * <p>Class entries go through the loader layout link while they are copied: with the Fabric build of
     * Sodium loading, the NeoForge layout the mod was compiled against does not exist, and its references
     * have to point at the Fabric one. Signature files are dropped - a rewritten entry invalidates them.
     */
    static Path writeRelaxedCopy(Path modsDir, Path jarPath, RelaxedToml relaxed,
            java.util.Set<String> loadedFabricIds) {
        var cacheDir = modsDir.resolve(MixinJarPatcher.CACHE_DIR_NAME);
        var copy = cacheDir.resolve(jarPath.getFileName().toString() + RELAXED_SUFFIX);
        try {
            Files.createDirectories(cacheDir);
            try (var zip = new java.util.zip.ZipFile(jarPath.toFile());
                    var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(copy,
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING))) {
                // The nested jars the relaxation drops are the META-INF/jars ones; the metadata
                // declarations of those must go with them, while the declarations of the META-INF/jarjar
                // jars (the FML mod's own dependencies, e.g. chunksfadein's toml4j) have to stay - removing
                // the whole metadata file orphaned every JarJar dependency of a relaxed mod.
                var droppedJars = new java.util.HashSet<String>();
                var names = zip.entries();
                while (names.hasMoreElements()) {
                    var name = names.nextElement().getName();
                    if (name.startsWith("META-INF/jars/") && name.endsWith(".jar")) {
                        droppedJars.add(name);
                    }
                }
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    var entryName = entry.getName();
                    if (BridgeFabricModLocator.isJarSignature(entryName)) {
                        continue;
                    }
                    // Drop nested jars from the FML-side copy: every META-INF/jars member becomes an FML
                    // JarInJar mod, and a Fabric mod bundled twice this way (skinshuffle's and
                    // lambdynamiclights' spruceui, for example) then reaches FML's MixinFacade twice -
                    // its unguarded decoration of an already-registered config kills the launch. The
                    // Fabric side answers for these libraries at runtime, which is the whole premise of
                    // the relaxation.
                    if (entryName.startsWith("META-INF/jars/") && entryName.endsWith(".jar")) {
                        continue;
                    }
                    if (entryName.equals("META-INF/jarjar/metadata.json")) {
                        var filtered = filterJarJarMetadata(zip, entry, droppedJars);
                        if (filtered == null) {
                            continue;
                        }
                        out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                        out.write(filtered);
                        out.closeEntry();
                        continue;
                    }
                    out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                    if (entry.getName().equals("META-INF/neoforge.mods.toml")) {
                        out.write(relaxed.bytes());
                    } else if (entry.getName().endsWith(".class")) {
                        byte[] bytes;
                        try (var in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }
                        out.write(net.neoforged.fabricbridge.compbridlnk.SodiumLoaderLayoutLink
                                .retargetForFabricBuild(entry.getName(), bytes, loadedFabricIds));
                    } else {
                        try (var in = zip.getInputStream(entry)) {
                            in.transferTo(out);
                        }
                    }
                    out.closeEntry();
                }
            }
            return copy;
        } catch (IOException e) {
            LOGGER.error("[NeoFobric] Could not write the relaxed copy of {}", jarPath, e);
            return null;
        }
    }

    static record RelaxedToml(byte[] bytes, java.util.List<String> substitutions) {}

    static final class DependencyBlock {
        String owner;
        String modId;
        String type;
        int modIdLine = -1;
        int typeLine = -1;
    }

    static final String RELAXED_SUFFIX = ".neofobric-fml.jar";

    /**
     * {@return the JarJar metadata with the declarations of the dropped nested jars removed, or
     * {@code null} when nothing remains to declare}
     *
     * <p>FML validates every declared jar against the file's contents, so the declarations pointing at
     * the dropped {@code META-INF/jars/} members must go. The jars under {@code META-INF/jarjar/} stay in
     * the relaxed copy - they are the FML mod's own dependencies - and so must their declarations;
     * dropping the whole metadata file left those jars orphaned and the mod died with
     * {@code NoClassDefFoundError: com/moandjiezana/toml/Toml} (chunksfadein).
     */
    static byte[] filterJarJarMetadata(java.util.zip.ZipFile zip, java.util.zip.ZipEntry entry,
            java.util.Set<String> droppedJars) {
        try (var in = zip.getInputStream(entry)) {
            var root = com.google.gson.JsonParser.parseReader(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var jars = root.getAsJsonArray("jars");
            if (jars == null) {
                return null;
            }
            var kept = new com.google.gson.JsonArray();
            for (var element : jars) {
                if (element.isJsonObject()) {
                    var path = element.getAsJsonObject().get("path");
                    if (path != null && path.isJsonPrimitive() && droppedJars.contains(path.getAsString())) {
                        continue;
                    }
                }
                kept.add(element);
            }
            if (kept.isEmpty()) {
                return null;
            }
            root.add("jars", kept);
            return root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            // Unreadable metadata: keep the old conservative behaviour and omit it.
            return null;
        }
    }

}