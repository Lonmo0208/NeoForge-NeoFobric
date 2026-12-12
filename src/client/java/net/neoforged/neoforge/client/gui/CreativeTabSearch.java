/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client.gui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.neoforge.common.CreativeModeTabRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Sorting and filtering for the creative inventory's tab pages.
///
/// The page manager already splits the tabs into pages of ten; this class decides which tabs those
/// pages contain. By default the vanilla category tabs keep their own order and stay in front, every
/// other tab is matched against the search box's query and sorted by the configured key, which is what
/// makes a mod-heavy tab row usable. The defaults reproduce upstream's order for the vanilla tabs and
/// sort the rest alphabetically, the way the 26.3 implementation did.
public final class CreativeTabSearch {
    /** Diagnostic switch: {@code -Dneofobric.debugCreativeTabs=true} logs the filtered list. */
    private static final boolean DEBUG = Boolean.getBoolean("neofobric.debugCreativeTabs");
    private static final Logger LOGGER = LoggerFactory.getLogger("NeoForge/CreativeTabSearch");

    /** Query of the last time the creative screen was open, so reopening it can keep the filter. */
    private static String lastSearch = "";

    private CreativeTabSearch() {}

    public static String getLastSearch() {
        return lastSearch;
    }

    public static void setLastSearch(@Nullable String search) {
        lastSearch = search == null ? "" : search;
    }

    /// {@return the query the next screen should start with}
    public static String getInitialSearch() {
        return CreativeTabSearchConfig.get().saveLastSearch() ? lastSearch : "";
    }

    /// {@return the tabs the page manager should paginate for this query}
    ///
    /// Vanilla category tabs lead in their own order unless the config sorts them in, then every
    /// remaining tab is filtered by the query and sorted by the configured key. An empty query with the
    /// default settings keeps every tab, so the screen behaves like upstream until the box is used.
    public static List<CreativeModeTab> tabsFor(@Nullable String query) {
        CreativeTabSearchConfig.Settings settings = CreativeTabSearchConfig.get();
        String text = query == null ? "" : query.trim();
        boolean filtered = !text.isEmpty();

        List<CreativeModeTab> sorted = CreativeModeTabRegistry.getSortedCreativeModeTabs();
        Set<CreativeModeTab> vanillaSet = new HashSet<>(CreativeModeTabRegistry.getVanillaTabs());

        List<CreativeModeTab> result = new ArrayList<>(sorted.size());
        List<CreativeModeTab> vanilla = new ArrayList<>();
        List<CreativeModeTab> rest = new ArrayList<>();
        for (CreativeModeTab tab : sorted) {
            if (settings.sortVanillaTabs() || !vanillaSet.contains(tab)) {
                rest.add(tab);
            } else {
                vanilla.add(tab);
            }
        }
        if (!settings.sortVanillaTabs()) {
            // Vanilla tabs keep their own (already ordered) list rather than the sorted mirror of it:
            // getSortedCreativeModeTabs() interleaves them with modded tabs, and the ordering JSON may
            // move them.
            vanilla.clear();
            for (CreativeModeTab tab : CreativeModeTabRegistry.getVanillaTabs()) {
                if (!vanillaSet.contains(tab)) {
                    continue;
                }
                vanilla.add(tab);
            }
        }

        Comparator<CreativeModeTab> comparator = comparator(settings);
        if (comparator != null) {
            rest.sort(comparator);
        }
        result.addAll(vanilla);
        result.addAll(rest);

        if (filtered) {
            result.removeIf(tab -> !matches(settings, text, tab));
        }
        if (DEBUG) {
            LOGGER.info("[NeoForge] creative tab pages for query '{}': {} tab(s){}", text, result.size(),
                    filtered ? " (filtered)" : "");
        }
        return result;
    }

    private static @Nullable Comparator<CreativeModeTab> comparator(CreativeTabSearchConfig.Settings settings) {
        Comparator<CreativeModeTab> comparator = switch (settings.sortBy()) {
            case DISPLAY_NAME -> Comparator.comparing(tab -> tab.getDisplayName().getString().toLowerCase(Locale.ROOT));
            case REGISTRY_NAME -> Comparator.comparing(tab -> CreativeModeTabRegistry.getName(tab).toString());
        };
        return settings.descending() ? comparator.reversed() : comparator;
    }

    private static boolean matches(CreativeTabSearchConfig.Settings settings, String query, CreativeModeTab tab) {
        for (CreativeTabSearchConfig.SearchField field : settings.searchFields()) {
            String key = switch (field) {
                case DISPLAY_NAME -> tab.getDisplayName().getString();
                case REGISTRY_NAME -> CreativeModeTabRegistry.getName(tab).toString();
            };
            if (settings.searchMode().test(query, key)) {
                return true;
            }
        }
        return false;
    }
}
