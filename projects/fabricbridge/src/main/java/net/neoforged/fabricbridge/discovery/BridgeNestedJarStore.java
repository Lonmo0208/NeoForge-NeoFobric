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

/** Extracts, prunes and repacks the nested jars of Fabric mod jars in the bridge cache. */
final class BridgeNestedJarStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeNestedJarStore.class);

    private BridgeNestedJarStore() {}

    /**
     * {@return the mod id when it is usable as a cache directory name, otherwise null}
     *
     * <p>Mod ids arrive from a jar's own {@code fabric.mod.json}, so they are attacker-controlled
     * input: an id like {@code ../../Downloads} would walk out of the cache directory the moment it
     * is resolved into a path.
     */
    static String safeCacheId(String modId) {
        return modId != null && MOD_ID.matcher(modId).matches() ? modId : null;
    }

    /**
     * {@return the plain file name of a nested jar entry, or null when it is not one}
     *
     * <p>The same trust question as {@link #safeCacheId}: an entry name is split on both separators
     * (a zip may use either), must come back a plain name, and must not carry {@code ..} or the
     * drive/stream separator {@code :} into a write.
     */
    static String safeNestedFileName(String nestedJar) {
        var name = nestedJar == null ? "" : nestedJar;
        var slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf(':') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf('/') >= 0) {
            return null;
        }
        return name;
    }

    static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not delete {}", path, e);
        }
    }

    /**
     * Removes cached nested jars that the parent no longer ships.
     *
     * <p>Extraction only ever writes (a jar the parent still ships is replaced when the parent is
     * newer), so a module the parent used to bundle stayed in the cache forever. After a mod update
     * that dropped or bumped a nested library, both copies were found as mods: Distant Horizons' old
     * Fabric API module was still extracted while the standalone Fabric API brought the newer one, and
     * the duplicate registration split the resource-condition types from the copy that parses data
     * files - every conditioned recipe and worldgen file was skipped with "Unknown resource condition
     * key". The cache directory belongs to one parent, so anything in it that the current nested list
     * does not name is a leftover.
     */
    static void pruneNestedCache(FabricModInfo info) {
        var cacheId = safeCacheId(info.modId());
        if (cacheId == null || !NESTED_CACHE_PRUNED.add(cacheId)) {
            return;
        }
        var dir = getCacheDirectory().resolve(cacheId);
        if (!Files.isDirectory(dir)) {
            return;
        }
        var wanted = new java.util.HashSet<String>();
        for (var nestedJar : info.nestedJarPaths()) {
            var name = safeNestedFileName(nestedJar);
            if (name == null) {
                continue;
            }
            wanted.add(name);
            // The patcher writes its rewritten copy next to the extracted one.
            wanted.add(name + ".neofobric-realigned.jar");
            wanted.add(name + ".neofobric-realigned.jar.neofobric-stamp");
        }
        var removed = 0;
        try (var files = Files.list(dir)) {
            for (var file : (Iterable<Path>) files::iterator) {
                if (!wanted.contains(file.getFileName().toString())) {
                    deleteQuietly(file);
                    removed++;
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[NeoFobric] Could not prune the nested jar cache of {}", info.modId(), e);
        }
        if (removed > 0) {
            LOGGER.info("[NeoFobric] Removed {} cached nested jar(s) of {} that the mod no longer ships",
                    removed, info.modId());
        }
    }

    static Path extractNestedJar(Path parentPath, FabricModInfo parentInfo, String nestedJar) throws IOException {
        byte[] nestedBytes;
        try (var jar = JarContents.ofPath(parentPath)) {
            nestedBytes = BridgeFabricModLocator.readJarEntryAllowingBadSignature(parentPath, jar, nestedJar);
        }
        if (nestedBytes == null) {
            throw new IOException("Nested jar " + nestedJar + " does not exist in " + parentPath);
        }

        var fileName = safeNestedFileName(nestedJar);
        var cacheId = safeCacheId(parentInfo.modId());
        if (fileName == null || cacheId == null) {
            throw new IOException("Refusing to extract nested jar '" + nestedJar + "' of mod '"
                    + parentInfo.modId() + "': the entry name or the mod id is not usable as a file name");
        }

        var targetDir = getCacheDirectory().resolve(cacheId);
        Files.createDirectories(targetDir);
        var target = targetDir.resolve(fileName);

        // Re-extract when the source jar changes so upstream mod updates are picked up. The size is
        // deliberately not compared: the cached copy may carry a Mixin handler realignment, which
        // changes its length without the source having changed. An updated source jar is newer than
        // the cache, so it still triggers a fresh extraction and a fresh realignment pass.
        if (!Files.exists(target)
                || Files.getLastModifiedTime(parentPath).toMillis() > Files.getLastModifiedTime(target).toMillis()) {
            // Write beside the target and move into place: a kill mid-write left a truncated cached jar
            // whose fresh mtime made the check above skip re-extraction forever.
            var temporary = Files.createTempFile(targetDir, fileName, ".tmp");
            try {
                Files.write(temporary, nestedBytes);
                try {
                    Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException
                        | java.nio.file.FileAlreadyExistsException e) {
                    try {
                        Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AccessDeniedException denied) {
                        // The cached copy is open in another instance sharing this game directory.
                        target = MixinJarPatcher.moveAside(temporary, target);
                    }
                } catch (java.nio.file.AccessDeniedException denied) {
                    target = MixinJarPatcher.moveAside(temporary, target);
                }
            } catch (IOException e) {
                Files.deleteIfExists(temporary);
                throw e;
            }
        }
        return target;
    }

    /**
     * {@return the directory extracted nested jars are cached in}
     */
    static Path getCacheDirectory() {
        return FMLPaths.GAMEDIR.get().resolve(".neofobric").resolve("processedMods");
    }

    /**
     * Replaces the nested jars inside a rewritten parent jar with the copies that were rewritten too.
     *
     * <p>Nested jars are extracted and patched as mods of their own, but the parent jar still carries the
     * original bytes of each one. fabric-loader reads mods from the parent (it unpacks {@code META-INF/jars}
     * entries itself), so anything a pass changed inside a nested jar - a rewritten mixin, a shaded class -
     * only takes effect if the same bytes are also inside the parent. A parent that needed no rewrite of its
     * own gets a rewritten copy here for exactly that reason.
     */
    static void injectPatchedNestedJars(Map<Path, FabricModInfo> fabricJars,
            Map<Path, Path> realignedJars) {
        var injected = 0;
        for (var entry : fabricJars.entrySet()) {
            var parent = entry.getKey();
            var info = entry.getValue();
            if (info.nestedJarPaths().isEmpty()) {
                continue;
            }
            var replacements = new java.util.HashMap<>(nestedReplacements(info.modId(), info.nestedJarPaths()));
            // A nested copy of a platform-provided mod is replaced as well: the parent has to carry the
            // copy without entrypoints, or fabric-loader reads the original one out of the parent and
            // runs an initialiser that belongs to the platform build (see BridgeFabricModLocator.platformDuplicateNestedJars).
            var neutralised = BridgeFabricModLocator.platformDuplicateNestedJars.get(parent);
            if (neutralised != null) {
                replacements.putAll(neutralised);
            }
            if (replacements.isEmpty()) {
                continue;
            }
            try {
                var target = realignedJars.get(parent);
                if (target == null) {
                    target = MixinJarPatcher.realignedPath(parent);
                    // Copy beside the destination and move into place, so a crash never leaves a
                    // half-written parent jar where the cache stamp expects a complete one.
                    var copy = target.resolveSibling(target.getFileName() + ".copying");
                    Files.copy(parent, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException
                            | java.nio.file.FileAlreadyExistsException e) {
                        try {
                            Files.move(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (java.nio.file.AccessDeniedException denied) {
                            // The previous realigned copy is still open (Windows refuses to replace
                            // it). The rewritten nested jars have to travel inside *some* copy, so the
                            // new one lands beside it - see MixinJarPatcher.moveAside. Continuing with
                            // the locked file would mean writing into a handle this process cannot get.
                            target = MixinJarPatcher.moveAside(copy, target);
                        }
                    } catch (java.nio.file.AccessDeniedException denied) {
                        target = MixinJarPatcher.moveAside(copy, target);
                    }
                }
                var repack = replaceNestedEntries(target, replacements);
                target = repack.parent();
                if (!target.equals(MixinJarPatcher.realignedPath(parent))) {
                    // The rewritten parent landed beside the canonical (locked) copy, so the
                    // canonical file still carries the original nested jars. The cache stamp for
                    // the parent must not be trusted: the next launch has to redo this injection
                    // into the file it can actually replace.
                    MixinJarPatcher.invalidatePatchCache(parent);
                }
                if (repack.replaced() > 0) {
                    realignedJars.put(parent, target);
                    injected += repack.replaced();
                    LOGGER.info("[NeoFobric] Carried {} rewritten nested jar(s) inside {}", repack.replaced(),
                            target.getFileName());
                }
            } catch (Exception e) {
                // Continuing here loaded the parent with its original nested jars - every rewrite made
                // for those mods silently missing, with the resulting failure far from this point.
                throw new RuntimeException(
                        "NeoFobric could not carry the rewritten nested jars of " + parent + " along", e);
            }
        }
        if (injected > 0) {
            LOGGER.info("[NeoFobric] {} rewritten nested jar(s) now travel inside their parent jars", injected);
        }
    }

    static Map<String, Path> nestedReplacements(String parentModId,
            java.util.List<String> nestedJarPaths) {
        var replacements = new java.util.HashMap<String, Path>();
        var cacheId = safeCacheId(parentModId);
        if (cacheId == null) {
            return replacements;
        }
        for (var nested : nestedJarPaths) {
            var fileName = safeNestedFileName(nested);
            if (fileName == null) {
                continue;
            }
            var patched = getCacheDirectory().resolve(cacheId)
                    .resolve(fileName + ".neofobric-realigned.jar");
            if (Files.isRegularFile(patched)) {
                replacements.put(nested, patched);
            }
        }
        return replacements;
    }

    /**
     * Repacks {@code parentRealigned} with the rewritten nested jars.
     *
     * <p>{@return the file the repacked parent actually landed on (it differs from the argument when the
     * canonical copy is open in another process and had to be moved aside) and how many nested entries
     * were replaced}
     */
    static RepackResult replaceNestedEntries(Path parentRealigned,
            Map<String, Path> replacements) throws IOException {
        var temporary = parentRealigned.resolveSibling(parentRealigned.getFileName() + ".repacking");
        var replaced = 0;
        try (var zip = new java.util.zip.ZipFile(parentRealigned.toFile());
                var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(temporary))) {
            var it = zip.entries();
            while (it.hasMoreElements()) {
                var entry = it.nextElement();
                var patched = replacements.get(entry.getName());
                var outEntry = new java.util.zip.ZipEntry(entry.getName());
                if (entry.getMethod() == java.util.zip.ZipEntry.STORED && patched == null) {
                    outEntry.setMethod(java.util.zip.ZipEntry.STORED);
                    outEntry.setSize(entry.getSize());
                    outEntry.setCompressedSize(entry.getSize());
                    outEntry.setCrc(entry.getCrc());
                }
                out.putNextEntry(outEntry);
                if (patched != null) {
                    Files.copy(patched, out);
                    replaced++;
                } else if (!entry.isDirectory()) {
                    try (var in = zip.getInputStream(entry)) {
                        in.transferTo(out);
                    }
                }
                out.closeEntry();
            }
        }
        try {
            Files.move(temporary, parentRealigned, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException
                | java.nio.file.FileAlreadyExistsException e) {
            try {
                Files.move(temporary, parentRealigned, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AccessDeniedException denied) {
                // The realigned parent is open in another instance sharing this game directory
                // (Windows refuses to replace it). Land the repacked copy beside it - the caller
                // invalidates the patch cache so the next launch redoes this into the canonical file.
                parentRealigned = MixinJarPatcher.moveAside(temporary, parentRealigned);
            }
        } catch (java.nio.file.AccessDeniedException denied) {
            parentRealigned = MixinJarPatcher.moveAside(temporary, parentRealigned);
        }
        return new RepackResult(parentRealigned, replaced);
    }

    static record RepackResult(Path parent, int replaced) {
    }

    static final java.util.regex.Pattern MOD_ID = java.util.regex.Pattern.compile("[a-z0-9_.-]+");

    static final java.util.Set<String> NESTED_CACHE_PRUNED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

}