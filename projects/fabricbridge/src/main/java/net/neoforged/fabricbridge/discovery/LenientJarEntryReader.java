package net.neoforged.fabricbridge.discovery;

import java.io.IOException;
import java.nio.file.Path;
import java.util.zip.ZipFile;

/**
 * Reads an entry from a jar while tolerating a jar signature whose digest no longer matches the
 * contents (for example a mod jar whose metadata was edited after signing).
 *
 * <p>FML's verifying jar reader throws {@code SecurityException: SHA-256 digest error for ...} for
 * such entries. Ignoring the whole jar over a stale signature is unnecessary, so warn and fall back
 * to an unverified zip read.
 */
final class LenientJarEntryReader {
    @FunctionalInterface
    interface EntryReader {
        byte[] read(String entry) throws IOException;
    }

    @FunctionalInterface
    interface WarningSink {
        void warn(String format, Object... args);
    }

    private LenientJarEntryReader() {
    }

    static byte[] read(Path path, String entry, EntryReader reader, WarningSink warning) throws IOException {
        try {
            return reader.read(entry);
        } catch (SecurityException e) {
            warning.warn("[NeoFobric] {} has a jar signature that no longer matches its contents while reading"
                    + " {} ({}) - ignoring its signature and loading it anyway",
                    path.getFileName(), entry, e.getMessage());
            try (var zip = new ZipFile(path.toFile())) {
                var zipEntry = zip.getEntry(entry);
                if (zipEntry == null) {
                    return null;
                }
                try (var in = zip.getInputStream(zipEntry)) {
                    return in.readAllBytes();
                }
            }
        }
    }
}
