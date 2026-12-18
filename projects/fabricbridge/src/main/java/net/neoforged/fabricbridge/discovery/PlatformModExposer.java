package net.neoforged.fabricbridge.discovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Publishes NeoForge platform mods as Fabric view mods in the redirected mods folder. */
final class PlatformModExposer {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(PlatformModExposer.class);

    private PlatformModExposer() {}

    /**
     * Makes the platform's NeoForge mods visible to fabric-loader.
     *
     * <p>Fabric mods decide features by asking {@code FabricLoader.isModLoaded(...)} - Create's client
     * mixin plugin is the canonical example: with sodium loaded it adds its Sodium render helper, with
     * iris loaded it adds {@code IrisPipelinesMixin}, which registers Create's FRAPI pipelines
     * ("ponder:pipeline/*") with Iris so shader packs can map them to their programs. In this setup
     * sodium and iris are the <em>NeoForge</em> builds and are not Fabric mods, so the question
     * answered "no": Iris never learned those pipelines and fell back to the vanilla program for them
     * ("Missing program ponder:pipeline/entity_block_solid in override list"), which under a shader
     * pack renders the affected blocks unshaded - visible as transparent-with-shadows geometry.
     *
     * <p>The fix is not to fake containers: every NeoForge mod found in the platform mods folder gets
     * a one-file jar with a {@code fabric.mod.json} carrying its real id, version and name, written
     * into the redirected Fabric mods folder. fabric-loader's own discovery then resolves it like any
     * other mod, so {@code isModLoaded}, {@code getModContainer} and version-range dependency checks
     * all see the platform mods with their true metadata.
     *
     * <p>The loader-side ids ({@code neoforge}, {@code minecraft}, {@code forge}, ...) are left alone:
     * a Fabric mod asking about them would take loader-specific code paths that this bridge does not
     * provide, whereas sodium/iris-style content mods are exactly the ported counterpart the bridge
     * stands on. Ids already claimed by a real Fabric jar are skipped - the real mod wins.
     *
     * <p>When the jar is multi-loader (a {@code fabric.mod.json} sits next to the toml), the top-level
     * {@code custom} object of that file is carried into the synthetic metadata: custom values are
     * plain data, and Fabric-side code does read them across mods - Tapestry's platform adapter scans
     * every mod's {@code custom.tapestry.implementations} to find its platform methods and fails its
     * class init when the block is missing. Everything else of the Fabric side (entry points, mixins)
     * stays out: the FML side of the jar already runs those.
     */
    static void exposePlatformMods(Path modsDir, Path view, Map<Path, FabricModInfo> fabricJars) {
        var claimed = new java.util.HashSet<String>();
        for (var info : fabricJars.values()) {
            claimed.add(info.modId());
        }
        for (var info : FabricJarRegistry.getEntries().values()) {
            claimed.add(info.modId());
        }

        var blocked = java.util.Set.of("minecraft", "neoforge", "forge", "fml", "fabricloader", "java", "javafml", "lowcodefml");
        var exposed = new ArrayList<String>();
        try (var jars = Files.list(modsDir)) {
            for (var jarPath : (Iterable<Path>) jars::iterator) {
                if (!Files.isRegularFile(jarPath) || !jarPath.toString().endsWith(".jar")) {
                    continue;
                }
                // Multi-loader jars also carry a fabric.mod.json; its `custom` block is plain data that
                // Fabric-side lookups read (Tapestry's platform adapter is the canonical case - it scans
                // every Fabric mod's custom.tapestry.implementations to find its platform methods, and
                // with the block dropped it fails its own class init). Entry points and mixins stay out:
                // the FML side of the jar already runs those.
                //
                // When the toml carries [modproperties] for the mod, THOSE win over the fabric.mod.json
                // values: the mod properties name this platform's implementation classes (Tapestry again -
                // its Fabric adapter hands out implementations to code that runs on the FML side, and the
                // Fabric-named class fails the caller's cast), so the flavour that matches the loader the
                // jar actually runs under is the only one that composes.
                var customInner = readTopLevelCustomInner(jarPath);
                var platformMods = BridgeTomlSupport.readForgeModsDotToml(jarPath);
                for (var mod : platformMods) {
                    var id = mod[0];
                    if (id.isEmpty() || blocked.contains(id) || claimed.contains(id)) {
                        continue;
                    }
                    // NeoFobric: an id that is still not a plain mod id (an unparsed annotation, a stray
                    // character) is skipped instead of being used as a file name - one malformed mods.toml must
                    // not take the whole locator down, which is exactly what happened: an id of
                    // `"bagus_lib" #mandatory` threw InvalidPathException out of the discovery pass and the
                    // game never started.
                    if (!BridgeNestedJarStore.MOD_ID.matcher(id).matches()) {
                        LOGGER.warn("[NeoFobric] Ignoring the mod id '{}' in {} - it is not a plain mod id",
                                id, jarPath.getFileName());
                        continue;
                    }
                    var effectiveCustom = customInner;
                    try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                        var entry = zip.getEntry("META-INF/neoforge.mods.toml");
                        if (entry != null) {
                            var propsInner = BridgeTomlSupport.extractModPropertiesJson(new String(
                                    BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8), id);
                            if (propsInner != null) {
                                effectiveCustom = propsInner;
                            }
                        }
                    } catch (IOException ignored) {
                    }
                    var version = sanitizeFabricVersion(mod[1]);
                    var name = mod[2].isEmpty() ? id : mod[2];
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id,
                            version, name, effectiveCustom, jarPath, exposed);
                    BridgeFabricModLocator.exposeFabricIdAliases(view, id, version, name, claimed, exposed);
                }
                // The same data gap exists one level down: FML loads a nested jar through its own JarInJar
                // mechanics, so a multi-loader library shipped inside a platform mod (Tapestry inside
                // Camerapture) is invisible to Fabric-side custom-value lookups in exactly the same way.
                // Only jars FML itself owns are scanned: a nested jar inside a Fabric mod is not an FML
                // mod, and claiming it here would answer isModLoaded with a lie.
                if (!platformMods.isEmpty()) {
                    exposeNestedPlatformMods(jarPath, view, claimed, blocked, exposed);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.error("[NeoFobric] Failed to expose the NeoForge mods in {} to fabric-loader", modsDir, e);
            return;
        }
        if (!exposed.isEmpty()) {
            LOGGER.info("[NeoFobric] Exposed {} NeoForge mod(s) to fabric-loader (mods probing isModLoaded see them): {}",
                    exposed.size(), String.join(", ", exposed));
        }
    }

    /**
     * Exposes the {@code META-INF/jars} entries of a platform jar that FML loads as nested mods, but
     * only when the nested jar is itself multi-loader and carries custom values worth handing over -
     * bare nested mods keep the previous behaviour of staying invisible, so mod probing answers do not
     * change for the packs that have none of these libraries.
     */
    static void exposeNestedPlatformMods(Path jarPath, Path view, java.util.Set<String> claimed,
            java.util.Set<String> blocked, ArrayList<String> exposed) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var nestedEntries = zip.entries();
            while (nestedEntries.hasMoreElements()) {
                var entry = nestedEntries.nextElement();
                var name = entry.getName();
                if (!name.startsWith("META-INF/jars/") || !name.endsWith(".jar")) {
                    continue;
                }
                var nested = BridgeFabricModLocator.readEntry(zip, entry);
                var fabricModJson = FabricModScanner.readEntryTextFromZip(nested, "fabric.mod.json");
                if (fabricModJson == null) {
                    continue;
                }
                var customInner = extractTopLevelCustomInner(fabricModJson);
                var toml = FabricModScanner.readEntryTextFromZip(nested, "META-INF/neoforge.mods.toml");
                if (customInner == null) {
                    continue;
                }
                if (toml == null) {
                    // A Fabric-only library nested in a platform mod. FML loads it as a game library, but
                    // Fabric-side custom-value lookups (Tapestry reads every mod's "tapestry" block while
                    // selecting its platform implementation) never see it: the loader's nested-mod pass
                    // only runs for Fabric parents, and this parent is a platform shell. Expose it as its
                    // own Fabric view mod so those lookups answer, which is what Camerapture needs.
                    var idMatcher = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(fabricModJson);
                    if (!idMatcher.find()) {
                        continue;
                    }
                    var id = idMatcher.group(1);
                    if (id.isEmpty() || blocked.contains(id) || !BridgeNestedJarStore.MOD_ID.matcher(id).matches()) {
                        continue;
                    }
                    var versionMatcher = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"")
                            .matcher(fabricModJson);
                    var version = versionMatcher.find() ? sanitizeFabricVersion(versionMatcher.group(1)) : "unspecified";
                    var nameMatcher = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(fabricModJson);
                    var displayName = nameMatcher.find() ? nameMatcher.group(1) : id;
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id, version,
                            displayName, customInner, null, exposed);
                    continue;
                }
                for (var mod : BridgeTomlSupport.parseForgeModsDotToml(toml)) {
                    var id = mod[0];
                    // No "claimed" test here: the bridge's own discovery claims the nested Fabric jars of a
                    // platform mod (they have to join the composite module), but fabric-loader never sees
                    // them - the loader's nested-mod pass only runs for Fabric parents, and this parent is
                    // a platform shell. Its custom values then stay invisible to Fabric-side lookups
                    // (Tapestry inside Camerapture reads its own "tapestry" block that way), so the id being
                    // claimed is exactly the situation this exposure exists for.
                    if (id.isEmpty() || blocked.contains(id) || !BridgeNestedJarStore.MOD_ID.matcher(id).matches()) {
                        continue;
                    }
                    // Same flavour rule as the top-level jars: the toml's [modproperties] name the
                    // NeoForge implementations, which is the platform the code reading them runs on here.
                    var effectiveCustom = BridgeTomlSupport.extractModPropertiesJson(toml, id);
                    if (effectiveCustom == null) {
                        effectiveCustom = customInner;
                    }
                    writePlatformModJar(view.resolve("neofobric-platform-" + id + ".jar"), id,
                            sanitizeFabricVersion(mod[1]), mod[2].isEmpty() ? id : mod[2], effectiveCustom, null, exposed);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("[NeoFobric] Did not expose nested mods of {}", jarPath, e);
        }
    }

    /**
     * Writes the jar that stands in for a platform mod inside the Fabric mods view: the synthetic
     * {@code fabric.mod.json}, plus every resource of the real jar. The metadata carries no entry
     * points and no mixins (the FML side of the jar already runs those), but the files have to be
     * there: multi-loader libraries read their own defaults through the loader's mod container -
     * Yumi's {@code ModContainer.findPath}, which LambDynamicLights uses for its {@code .toml}, is
     * the canonical case - and against a metadata-only jar that lookup answers "broken distribution".
     * Byte-identical copies are safe to stack next to the FML-applied originals. A null
     * {@code sourceJar} writes the metadata alone, which is all a nested library needs.
     */
    static void writePlatformModJar(Path target, String id, String version, String name,
            String customInner, Path sourceJar, ArrayList<String> exposed) {
        writePlatformModJar(target, id, version, name, customInner, sourceJar, java.util.Set.of(), exposed);
    }

    static void writePlatformModJar(Path target, String id, String version, String name,
            String customInner, Path sourceJar, java.util.Collection<String> provides, ArrayList<String> exposed) {
        var customJson = customInner == null || customInner.isBlank()
                ? "{\"neofobric\":\"platform-mod\"}"
                // The original object's members are spliced in verbatim: the text is lifted from a
                // fabric.mod.json that already parsed, so it needs no re-encoding.
                : "{\"neofobric\":\"platform-mod\"," + customInner + "}";
        var providesJson = new StringBuilder();
        for (var provided : provides) {
            if (provided == null || provided.isBlank()) {
                continue;
            }
            if (providesJson.length() > 0) {
                providesJson.append(',');
            }
            providesJson.append('"').append(BridgeTomlSupport.escapeJson(provided)).append('"');
        }
        var metadata = ("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version
                + "\",\"name\":\"" + BridgeTomlSupport.escapeJson(name)
                + "\",\"environment\":\"*\""
                + (providesJson.length() > 0 ? ",\"provides\":[" + providesJson + "]" : "")
                + ",\"custom\":" + customJson + "}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (sourceJar == null) {
            try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
                out.putNextEntry(new java.util.zip.ZipEntry("fabric.mod.json"));
                out.write(metadata);
                out.closeEntry();
                exposed.add(id + " " + version);
            } catch (IOException e) {
                LOGGER.warn("[NeoFobric] Failed to write the Fabric view of platform mod {}", id, e);
            }
            return;
        }
        try (var source = new java.util.zip.ZipFile(sourceJar.toFile());
                var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new java.util.zip.ZipEntry("fabric.mod.json"));
            out.write(metadata);
            out.closeEntry();
            var entries = source.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var entryName = entry.getName();
                // Classes stay out (the FML module owns them, and a second copy would only invite
                // classloader ambiguity), META-INF carries signatures that would not match the new
                // jar, and fabric.mod.json is replaced by the metadata written above.
                if (entry.isDirectory() || entryName.endsWith(".class")
                        || entryName.startsWith("META-INF/") || entryName.equals("fabric.mod.json")) {
                    continue;
                }
                out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                try (var in = source.getInputStream(entry)) {
                    in.transferTo(out);
                }
                out.closeEntry();
            }
            exposed.add(id + " " + version);
        } catch (IOException e) {
            LOGGER.warn("[NeoFobric] Failed to write the Fabric view of platform mod {}", id, e);
        }
    }

    /**
     * {@return the members of the top-level {@code custom} object of the jar's {@code fabric.mod.json},
     * without the outer braces, or {@code null} when the jar has no such object}
     *
     * <p>A string-aware scan rather than a JSON tree: the goal is to splice the original text into the
     * synthetic metadata, and the object is found by tracking whether the parser is between a key and
     * its value, so a {@code "custom"} string that appears as a value elsewhere in the file is not
     * mistaken for the key.
     */
    static String readTopLevelCustomInner(Path jarPath) {
        try (var zip = new java.util.zip.ZipFile(jarPath.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }
            return extractTopLevelCustomInner(
                    new String(BridgeFabricModLocator.readEntry(zip, entry), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Extracts the inside of the top-level {@code "custom"} object, or {@code null} when the document
     * has none. Understands just enough JSON to walk past strings (with escapes) and nesting.
     */
    static String extractTopLevelCustomInner(String json) {
        int depth = 0;
        boolean expectKey = false;
        int i = 0;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = i + 1;
                while (end < json.length()) {
                    char e = json.charAt(end);
                    if (e == '\\') {
                        end += 2;
                        continue;
                    }
                    if (e == '"') {
                        break;
                    }
                    end++;
                }
                if (end >= json.length()) {
                    return null;
                }
                if (depth == 1 && expectKey && "custom".equals(json.substring(i + 1, end))) {
                    int v = end + 1;
                    while (v < json.length() && Character.isWhitespace(json.charAt(v))) v++;
                    if (v >= json.length() || json.charAt(v) != ':') {
                        return null;
                    }
                    v++;
                    while (v < json.length() && Character.isWhitespace(json.charAt(v))) v++;
                    if (v >= json.length() || json.charAt(v) != '{') {
                        return null;
                    }
                    int body = v + 1;
                    int balance = 1;
                    int j = body;
                    while (j < json.length() && balance > 0) {
                        char x = json.charAt(j);
                        if (x == '"') {
                            j++;
                            while (j < json.length()) {
                                char y = json.charAt(j);
                                if (y == '\\') {
                                    j += 2;
                                    continue;
                                }
                                if (y == '"') {
                                    break;
                                }
                                j++;
                            }
                        } else if (x == '{') {
                            balance++;
                        } else if (x == '}') {
                            balance--;
                        }
                        j++;
                    }
                    if (balance != 0) {
                        return null;
                    }
                    var inner = json.substring(body, j - 1).strip();
                    return inner.isEmpty() ? null : inner;
                }
                i = end + 1;
                continue;
            }
            if (c == '{') {
                depth++;
                expectKey = true;
            } else if (c == '}') {
                depth--;
            } else if (c == ',' && depth >= 1) {
                expectKey = true;
            } else if (c == ':' && depth >= 1) {
                expectKey = false;
            }
            i++;
        }
        return null;
    }

    /**
     * {@return the version as fabric-loader's version parser accepts it} FML versions are often
     * placeholders or loose strings ({@code ${file.jarVersion}); fabric-loader rejects anything that
     * is not a version, so those degrade to {@code 0.0.0} instead of failing resolution.
     */
    static String sanitizeFabricVersion(String version) {
        if (version == null || version.isBlank() || version.contains("${")) {
            return "0.0.0";
        }
        var cleaned = version.replaceAll("[^0-9A-Za-z.+_-]", "-");
        return cleaned.isEmpty() ? "0.0.0" : cleaned;
    }

}