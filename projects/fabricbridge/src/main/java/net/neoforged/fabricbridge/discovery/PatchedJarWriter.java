package net.neoforged.fabricbridge.discovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Writes the realigned jar copy atomically, stripping stale signatures when any entry changed. */
final class PatchedJarWriter {
    private PatchedJarWriter() {}

    /**
     * Writes {@code entries} and {@code patched} replacements to {@code patchedPath} through a temporary
     * file and an atomic move, falling back to {@link MixinJarPatcher#moveAside} when Windows refuses to
     * replace an open copy.
     *
     * @return the file the copy actually landed on
     */
    static Path writeRealignedCopy(Path jarPath, Path patchedPath,
            List<String> entries, Map<String, byte[]> patched) {
        try {
            Files.createDirectories(patchedPath.getParent());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to create the realigned-copy directory for " + jarPath, e);
        }
        Path temporary;
        try {
            temporary = Files.createTempFile(patchedPath.getParent(), patchedPath.getFileName().toString(), ".tmp");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to create a temporary realigned copy for " + jarPath, e);
        }
        try {
            try (var zip = new ZipFile(jarPath.toFile());
                    var out = new ZipOutputStream(Files.newOutputStream(temporary))) {
                // A patched class no longer matches the digests its manifest carries, and Mixin refuses to
                // apply a mixin whose digest does not check out ("SHA-384 digest error for ..."). The
                // signature files describe the unpatched jar as well, so they go too - a patched copy cannot
                // be verified either way.
                var signaturesStale = !patched.isEmpty();
                for (var name : entries) {
                    if (signaturesStale && JarEntryPolicy.isSignatureEntry(name)) {
                        continue;
                    }
                    var entry = zip.getEntry(name);
                    var replacement = patched.get(name);
                    if (signaturesStale && replacement == null
                            && "META-INF/MANIFEST.MF".equals(name) && entry != null) {
                        replacement = JarEntryPolicy.stripManifestDigests(zip, entry);
                    }
                    var outEntry = new ZipEntry(name);
                    if (entry != null && entry.getMethod() == ZipEntry.STORED && replacement == null) {
                        // Keep stored entries exactly as they are (size and CRC are mandatory then).
                        outEntry.setMethod(ZipEntry.STORED);
                        outEntry.setSize(entry.getSize());
                        outEntry.setCompressedSize(entry.getSize());
                        outEntry.setCrc(entry.getCrc());
                    }
                    out.putNextEntry(outEntry);
                    if (replacement != null) {
                        out.write(replacement);
                    } else if (entry != null) {
                        try (var in = zip.getInputStream(entry)) {
                            in.transferTo(out);
                        }
                    }
                    out.closeEntry();
                }
            }
            try {
                Files.move(temporary, patchedPath, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException
                    | java.nio.file.FileAlreadyExistsException e) {
                // Some Windows filesystems reject ATOMIC_MOVE when the target exists; a plain replace
                // still completes before the cache stamp is written.
                try {
                    Files.move(temporary, patchedPath, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AccessDeniedException denied) {
                    patchedPath = MixinJarPatcher.moveAside(temporary, patchedPath);
                }
            } catch (java.nio.file.AccessDeniedException denied) {
                // The previous realigned copy is still open somewhere in this process (Windows then
                // refuses to replace it). Writing the fully patched copy next to it keeps the launch going;
                // this is the normal state after a bridge update, when every cache entry is rebuilt at once.
                patchedPath = MixinJarPatcher.moveAside(temporary, patchedPath);
            }
        } catch (IOException e) {
            MixinJarPatcher.deleteQuietly(temporary);
            throw new java.io.UncheckedIOException(
                    "NeoFobric failed to write the realigned copy of " + jarPath, e);
        }
        return patchedPath;
    }
}