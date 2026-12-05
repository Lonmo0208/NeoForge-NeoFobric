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
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.neoforge.common.CreativeModeTabRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sorting and filtering for the creative inventory's tab pages.
 *
 * <p>NeoForge already splits the creative tabs into pages of ten ({@link CreativeTabsScreenPage});
 * this class decides which tabs those pages contain. By default the ten vanilla category tabs keep
 * their own first page (so the familiar layout is unchanged), while every other tab is matched
 * against the search box's query and sorted by the configured key, which is what makes a mod-heavy
 * tab row usable.
 */
public final class CreativeTabSearch {
    /** The screen shows at most ten tabs per page: five above and five below the panel. */
    private static final int TABS_PER_PAGE = 10;

    /** Diagnostic switch: {@code -Dneofobric.debugCreativeTabs=true} logs the built pages. */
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

    /** {@return the query the next screen should start with} */
    public static String getInitialSearch() {
        return CreativeTabSearchConfig.get().saveLastSearch() ? lastSearch : "";
    }

    /**
     * Builds the creative inventory's tab pages: the vanilla tabs keep a first page of their own
     * unless {@code sortVanillaTabs} is enabled, every other tab is filtered by the query and sorted
     * by the configured key, and the result is chunked into pages of ten.
     *
     * <p>Never returns an empty list: when the filter matches nothing the result is a single page
     * without tabs, which still carries the four default tabs (hotbar/search/inventory/op) the page
     * class appends to every page.
     */
    public static List<CreativeTabsScreenPage> buildPages(@Nullable String query) {
        return buildPages(CreativeModeTabRegistry.getSortedCreativeModeTabs(), query);
    }

    /**
     * Same as {@link #buildPages(String)}, over a tab list the caller already sorted.
     *
     * <p>The overload exists so the creative screen keeps the call to
     * {@code CreativeModeTabRegistry.getSortedCreativeModeTabs()} inside its own {@code init}: other
     * mods inject at that call (polytone's empty-tab filter does), and moving it into this class made
     * their injection scan find no target.
     */
    public static List<CreativeTabsScreenPage> buildPages(List<CreativeModeTab> sortedTabs, @Nullable String query) {
        CreativeTabSearchConfig.Settings settings = CreativeTabSearchConfig.get();
        String text = query == null ? "" : query.trim();

        List<CreativeModeTab> vanilla = settings.sortVanillaTabs() ? List.of() : CreativeModeTabRegistry.getVanillaTabs();
        Set<CreativeModeTab> vanillaSet = new HashSet<>(vanilla);

        List<CreativeModeTab> firstPage = new ArrayList<>();
        for (CreativeModeTab tab : vanilla) {
            if (tab.hasAnyItems()) {
                firstPage.add(tab);
            }
        }

        List<CreativeModeTab> rest = new ArrayList<>();
        for (CreativeModeTab tab : sortedTabs) {
            if (!tab.hasAnyItems() || CreativeModeTabRegistry.getDefaultTabs().contains(tab)) {
                continue;
            }
            // The vanilla tabs already sit on their preserved first page; searching never moves them.
            if (!vanillaSet.isEmpty() && vanillaSet.contains(tab)) {
                continue;
            }
            if (!text.isEmpty() && !matches(settings, tab, text)) {
                continue;
            }
            rest.add(tab);
        }
        rest.sort(comparator(settings));

        List<CreativeTabsScreenPage> pages = new ArrayList<>();
        addPages(pages, firstPage);
        addPages(pages, rest);
        if (pages.isEmpty()) {
            pages.add(new CreativeTabsScreenPage(List.of()));
        }
        if (DEBUG) {
            LOGGER.info("[NeoForge] creative tab pages (query='{}', preserveVanilla={}, vanillaTabs={}, pages={})", text,
                    !settings.sortVanillaTabs(), vanilla.size(), pages.size());
            for (int i = 0; i < pages.size(); i++) {
                StringBuilder line = new StringBuilder();
                for (CreativeModeTab tab : pages.get(i).getTabs()) {
                    if (!line.isEmpty()) {
                        line.append(" | ");
                    }
                    line.append(tab.getDisplayName().getString()).append(" (").append(registryId(tab)).append(')');
                }
                LOGGER.info("[NeoForge]   page {}: {}", i + 1, line);
            }
        }
        return pages;
    }

    private static void addPages(List<CreativeTabsScreenPage> pages, List<CreativeModeTab> tabs) {
        for (int start = 0; start < tabs.size(); start += TABS_PER_PAGE) {
            int end = Math.min(start + TABS_PER_PAGE, tabs.size());
            pages.add(new CreativeTabsScreenPage(List.copyOf(tabs.subList(start, end))));
        }
    }

    private static Comparator<CreativeModeTab> comparator(CreativeTabSearchConfig.Settings settings) {
        Comparator<CreativeModeTab> comparator = Comparator
                .comparing((CreativeModeTab tab) -> sortKey(settings, tab), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(CreativeTabSearch::registryId, String.CASE_INSENSITIVE_ORDER);
        return settings.descending() ? comparator.reversed() : comparator;
    }

    private static String sortKey(CreativeTabSearchConfig.Settings settings, CreativeModeTab tab) {
        return switch (settings.sortBy()) {
            case DISPLAY_NAME -> tab.getDisplayName().getString();
            case REGISTRY_NAME -> registryId(tab);
        };
    }

    private static boolean matches(CreativeTabSearchConfig.Settings settings, CreativeModeTab tab, String query) {
        for (CreativeTabSearchConfig.SearchField field : settings.searchFields()) {
            String key = switch (field) {
                case DISPLAY_NAME -> tab.getDisplayName().getString();
                case REGISTRY_NAME -> registryId(tab);
            };
            if (!key.isEmpty() && settings.searchMode().test(query, key)) {
                return true;
            }
        }
        return false;
    }

    private static String registryId(CreativeModeTab tab) {
        Identifier id = CreativeModeTabRegistry.getName(tab);
        return id == null ? "" : id.toString().toLowerCase(Locale.ROOT);
    }
}
