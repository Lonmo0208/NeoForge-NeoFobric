/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client.gui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Settings for the creative inventory's tab sorting and tab search box.
 *
 * <p>Stored in {@code config/neofobric-creative-tabs.json}. The file is created with the defaults the
 * first time the creative screen opens, and re-read whenever its modification time changes, so editing
 * it takes effect the next time the inventory is opened without restarting the game.
 *
 * <pre>{@code
 * {
 *   "sortVanillaTabs": false,          // include the ten vanilla category tabs in the alphabetical order
 *   "sortDirection": "asc",            // "asc" or "desc"
 *   "sortBy": "display_name",          // "display_name" or "registry_name"
 *   "searchFields": ["display_name", "registry_name"],  // which keys the search box matches
 *   "searchMode": "contains",          // "contains", "starts" or "regex"
 *   "saveLastSearch": true             // keep the last query for the next time the screen opens
 * }
 * }</pre>
 */
public final class CreativeTabSearchConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoForge/CreativeTabSearch");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "neofobric-creative-tabs.json";

    private static volatile Settings settings = Settings.DEFAULT;
    private static long loadedModified = Long.MIN_VALUE;
    private static boolean announced;

    private CreativeTabSearchConfig() {}

    /** {@return the current settings, reloading the file if it changed since the last read} */
    public static Settings get() {
        Path file;
        try {
            file = FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
        } catch (Throwable t) {
            // Config dir not available (e.g. very early startup); fall back to the defaults.
            return settings;
        }
        try {
            if (!Files.isRegularFile(file)) {
                writeDefaults(file);
                loadedModified = -1L;
                settings = Settings.DEFAULT;
                return settings;
            }
            long modified = Files.getLastModifiedTime(file).toMillis();
            if (modified != loadedModified) {
                settings = read(file);
                loadedModified = modified;
                if (!announced) {
                    announced = true;
                    LOGGER.info("[NeoForge] Creative tab sorting/search settings loaded from {}", file);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[NeoForge] Could not read creative tab settings from {}; using defaults", file, e);
        }
        return settings;
    }

    private static Settings read(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        JsonObject json;
        try {
            json = GSON.fromJson(text, JsonObject.class);
        } catch (JsonParseException e) {
            LOGGER.warn("[NeoForge] Invalid JSON in {}; using defaults", file, e);
            return Settings.DEFAULT;
        }
        if (json == null) {
            return Settings.DEFAULT;
        }

        boolean sortVanilla = getBoolean(json, "sortVanillaTabs", Settings.DEFAULT.sortVanillaTabs());
        boolean descending = "desc".equalsIgnoreCase(getString(json, "sortDirection", "asc"));
        SortBy sortBy = SortBy.parse(getString(json, "sortBy", Settings.DEFAULT.sortBy().name()));
        SearchMode searchMode = SearchMode.parse(getString(json, "searchMode", Settings.DEFAULT.searchMode().name()));
        boolean saveLastSearch = getBoolean(json, "saveLastSearch", Settings.DEFAULT.saveLastSearch());

        List<SearchField> searchFields = new ArrayList<>();
        JsonElement fields = json.get("searchFields");
        if (fields != null && fields.isJsonArray()) {
            JsonArray array = fields.getAsJsonArray();
            for (JsonElement element : array) {
                if (!element.isJsonPrimitive()) {
                    continue;
                }
                SearchField field = SearchField.parse(element.getAsString());
                if (field != null && !searchFields.contains(field)) {
                    searchFields.add(field);
                }
            }
        }
        if (searchFields.isEmpty()) {
            searchFields.addAll(Settings.DEFAULT.searchFields());
        }
        return new Settings(sortVanilla, descending, sortBy, List.copyOf(searchFields), searchMode, saveLastSearch);
    }

    private static void writeDefaults(Path file) {
        JsonObject json = new JsonObject();
        json.addProperty("sortVanillaTabs", Settings.DEFAULT.sortVanillaTabs());
        json.addProperty("sortDirection", "asc");
        json.addProperty("sortBy", Settings.DEFAULT.sortBy().name().toLowerCase(Locale.ROOT));
        JsonArray fields = new JsonArray();
        for (SearchField field : Settings.DEFAULT.searchFields()) {
            fields.add(field.name().toLowerCase(Locale.ROOT));
        }
        json.add("searchFields", fields);
        json.addProperty("searchMode", Settings.DEFAULT.searchMode().name().toLowerCase(Locale.ROOT));
        json.addProperty("saveLastSearch", Settings.DEFAULT.saveLastSearch());
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(json) + System.lineSeparator(), StandardCharsets.UTF_8);
            LOGGER.info("[NeoForge] Wrote default creative tab settings to {}", file);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[NeoForge] Could not write default creative tab settings to {}", file, e);
        }
    }

    private static boolean getBoolean(JsonObject json, String key, boolean fallback) {
        JsonElement element = json.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsBoolean() : fallback;
    }

    private static String getString(JsonObject json, String key, String fallback) {
        JsonElement element = json.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : fallback;
    }

    /** Sorting/search settings as read from the config file. */
    public record Settings(boolean sortVanillaTabs, boolean descending, SortBy sortBy,
            List<SearchField> searchFields, SearchMode searchMode, boolean saveLastSearch) {
        public static final Settings DEFAULT = new Settings(false, false, SortBy.DISPLAY_NAME,
                List.of(SearchField.DISPLAY_NAME, SearchField.REGISTRY_NAME), SearchMode.CONTAINS, true);
    }

    /** Key a tab is sorted by. */
    public enum SortBy {
        /** The translated name shown on the tab button. */
        DISPLAY_NAME,
        /** The tab's registry id, e.g. {@code create:base}. */
        REGISTRY_NAME;

        static SortBy parse(String value) {
            if (value != null) {
                switch (value.toLowerCase(Locale.ROOT)) {
                    case "registry_name", "registry", "namespace", "registry_key" -> {
                        return REGISTRY_NAME;
                    }
                    case "display_name", "name" -> {
                        return DISPLAY_NAME;
                    }
                    default -> {}
                }
            }
            return DISPLAY_NAME;
        }
    }

    /** Text of a tab the search box compares the query against. */
    public enum SearchField {
        DISPLAY_NAME,
        REGISTRY_NAME;

        static SearchField parse(String value) {
            if (value != null) {
                switch (value.toLowerCase(Locale.ROOT)) {
                    case "display_name", "name" -> {
                        return DISPLAY_NAME;
                    }
                    case "registry_name", "registry", "namespace", "registry_key" -> {
                        return REGISTRY_NAME;
                    }
                    default -> {}
                }
            }
            return null;
        }
    }

    /** How the query is compared with a tab's key. */
    public enum SearchMode {
        /** The key contains the query (case-insensitive). */
        CONTAINS,
        /** The key starts with the query (case-insensitive). */
        STARTS,
        /** The key matches the query as a regular expression (case-insensitive). */
        REGEX;

        static SearchMode parse(String value) {
            if (value != null) {
                switch (value.toLowerCase(Locale.ROOT)) {
                    case "starts", "starts_with", "prefix" -> {
                        return STARTS;
                    }
                    case "regex", "regular_expression" -> {
                        return REGEX;
                    }
                    default -> {}
                }
            }
            return CONTAINS;
        }

        public boolean test(String query, String key) {
            String needle = query.toLowerCase(Locale.ROOT);
            String haystack = key.toLowerCase(Locale.ROOT);
            switch (this) {
                case CONTAINS:
                    return haystack.contains(needle);
                case STARTS:
                    return haystack.startsWith(needle);
                case REGEX:
                    try {
                        return Pattern.compile(query, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                                .matcher(key).find();
                    } catch (PatternSyntaxException e) {
                        return false;
                    }
                default:
                    return false;
            }
        }
    }
}
