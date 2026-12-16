/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client.gui;

import com.google.common.collect.Iterables;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.fabricbridge.FabricBridgeHooks;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.common.CreativeModeTabRegistry;
import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
public final class CreativeModeTabPageManager {
    private static final int TABS_PER_ROW = 5;
    private static final int TABS_PER_PAGE = TABS_PER_ROW * 2;
    private static final int NAV_BTN_Y_OFF = 50;
    private static final int NAV_BTN_SIZE = 20;

    private final CreativeModeInventoryScreen owner;
    private final Runnable rebuildWidgets;
    private final List<List<CreativeModeTab>> pages = new ArrayList<>();
    private final Button buttonDecrement;
    private final Button buttonIncrement;
    private List<CreativeModeTab> currentPage = List.of();
    private int currentPageIdx = 0;
    /// NeoFobric: the creative-tab search box's text, and the tab the pages are built around - a query
    /// change has to rebuild the pages without the screen handing the selection over again.
    private String query = "";
    private CreativeModeTab lastSelectedTab;

    public CreativeModeTabPageManager(CreativeModeInventoryScreen owner, Runnable rebuildWidgets) {
        this.owner = owner;
        this.rebuildWidgets = rebuildWidgets;
        Button decrement = Button.builder(ClientHooks.getPageButtonComponent(true), this::decrementPage).size(NAV_BTN_SIZE, NAV_BTN_SIZE).build();
        Button increment = Button.builder(ClientHooks.getPageButtonComponent(false), this::incrementPage).size(NAV_BTN_SIZE, NAV_BTN_SIZE).build();
        // NeoFobric: when Fabric's creative-tab module is present, use its page arrows. They drive
        // the same page manager through the bridged FabricCreativeModeInventoryScreen interface, and
        // Fabric-facing code (including Fabric's client gametest) recognizes the button class.
        Object[] fabricButtons = FabricBridgeHooks.createFabricCreativePageButtons(owner, 0, 0, 0, 0);
        if (fabricButtons != null && fabricButtons.length == 2
                && fabricButtons[0] instanceof Button previous && fabricButtons[1] instanceof Button next) {
            decrement = previous;
            increment = next;
        }
        this.buttonDecrement = decrement;
        this.buttonIncrement = increment;
    }

    public void update(CreativeModeTab selectedTab, boolean initial) {
        this.lastSelectedTab = selectedTab;
        List<List<CreativeModeTab>> newPages = new ArrayList<>();
        List<CreativeModeTab> page = new ReferenceArrayList<>(TABS_PER_PAGE);
        int selectedPageIndex = 0;
        // NeoFobric: the tab search box filters and sorts the list; with an empty query and the default
        // settings this is the registry's own sorted list.
        for (CreativeModeTab tab : CreativeTabSearch.tabsFor(this.query)) {
            if (!tab.shouldDisplay()) {
                continue;
            }
            if (tab == selectedTab) {
                selectedPageIndex = newPages.size();
            }
            page.add(tab);
            if (page.size() == TABS_PER_PAGE) {
                newPages.add(page);
                page = new ReferenceArrayList<>(TABS_PER_PAGE);
            }
        }
        if (!page.isEmpty() || newPages.isEmpty()) {
            newPages.add(page);
        }
        if (!newPages.equals(pages)) {
            pages.clear();
            pages.addAll(newPages);
            setPage(selectedPageIndex, !initial);
        }
    }

    /// NeoFobric: what the creative-tab search box typed. Rebuilds the pages around the tab that is
    /// selected now; when the filter drops that tab, the first tab of the new pages is selected.
    public void setQuery(String query) {
        String next = query == null ? "" : query;
        if (next.equals(this.query)) {
            return;
        }
        this.query = next;
        CreativeModeTab selected = this.lastSelectedTab;
        this.update(selected != null ? selected : this.currentTabsFirst(), false);
    }

    /// {@return the query the pages were built for}
    public String getQuery() {
        return this.query;
    }

    private @org.jspecify.annotations.Nullable CreativeModeTab currentTabsFirst() {
        var tabs = this.getCurrentTabs().iterator();
        return tabs.hasNext() ? tabs.next() : null;
    }

    public boolean hasMultiplePages() {
        return pages.size() > 1;
    }

    /// NeoFobric: the page queries Fabric's creative-tab API is routed onto (see the creative inventory
    /// screen's forwarders) - everything below is a read-only or bounds-checked view of this manager's
    /// own state, so a Fabric mod sees and switches exactly the pages the screen shows.
    public boolean switchToPage(int page) {
        if (page < 0 || page >= pages.size()) {
            return false;
        }
        setPage(page, true);
        return true;
    }

    public int getCurrentPageIndex() {
        return currentPageIdx;
    }

    public int getPageCount() {
        return pages.size();
    }

    public List<CreativeModeTab> getTabsOnPage(int page) {
        if (page < 0 || page >= pages.size()) {
            return List.of();
        }
        // NeoFobric: the default tabs (hotbar, search, op blocks, inventory) are shown on every
        // page by getCurrentTabs, so Fabric's page API must report them on every page as well.
        List<CreativeModeTab> tabs = new ArrayList<>(pages.get(page));
        for (CreativeModeTab tab : CreativeModeTabRegistry.getDefaultTabs()) {
            if (tab.shouldDisplay() && !tabs.contains(tab)) {
                tabs.add(tab);
            }
        }
        return List.copyOf(tabs);
    }

    public int getPageOf(CreativeModeTab tab) {
        if (CreativeModeTabRegistry.getDefaultTabs().contains(tab)) {
            return currentPageIdx;
        }
        for (int i = 0; i < pages.size(); i++) {
            if (pages.get(i).contains(tab)) {
                return i;
            }
        }
        return -1;
    }

    public Iterable<CreativeModeTab> getCurrentTabs() {
        return Iterables.filter(Iterables.concat(currentPage, CreativeModeTabRegistry.getDefaultTabs()), CreativeModeTab::shouldDisplay);
    }

    public boolean isTop(CreativeModeTab tab) {
        int idx = currentPage.indexOf(tab);
        if (idx != -1) {
            return idx < TABS_PER_ROW;
        }
        return tab.row() == CreativeModeTab.Row.TOP;
    }

    public int getColumn(CreativeModeTab tab) {
        int idx = currentPage.indexOf(tab);
        if (idx != -1) {
            return idx % TABS_PER_ROW;
        }
        return tab.column();
    }

    public void addNavButtons(Consumer<AbstractWidget> widgetAppender) {
        if (!hasMultiplePages()) {
            return;
        }

        buttonDecrement.setPosition(owner.getLeftPos(), owner.getTopPos() - NAV_BTN_Y_OFF);
        buttonIncrement.setPosition(owner.getLeftPos() + owner.getImageWidth() - NAV_BTN_SIZE, owner.getTopPos() - NAV_BTN_Y_OFF);
        widgetAppender.accept(buttonDecrement);
        widgetAppender.accept(buttonIncrement);
    }

    public Component getPageIndicator() {
        return Component.literal(String.format("%d / %d", currentPageIdx + 1, pages.size()));
    }

    private void decrementPage(Button btn) {
        if (currentPageIdx > 0) {
            setPage(currentPageIdx - 1, true);
        }
    }

    private void incrementPage(Button btn) {
        if (currentPageIdx < pages.size() - 1) {
            setPage(currentPageIdx + 1, true);
        }
    }

    private void setPage(int page, boolean reInit) {
        currentPageIdx = page;
        currentPage = pages.get(currentPageIdx);
        buttonDecrement.active = page > 0;
        buttonIncrement.active = page < pages.size() - 1;

        if (reInit) {
            GuiEventListener focused = owner.getFocused();
            rebuildWidgets.run();
            // Widget re-init resets focus -> copy previous focus when keyboard was used to ensure
            // the user can continue switching pages without manually re-focusing the nav button
            if (Minecraft.getInstance().getLastInputType().isKeyboard()) {
                owner.setFocused(focused);
            }
        }
    }
}
