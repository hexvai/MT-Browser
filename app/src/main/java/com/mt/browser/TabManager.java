package com.mt.browser;

import android.app.AlertDialog;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns tab lifecycle and the tab overview: creation, switching, popup-opener
 * return, release/cleanup, previews, overview grid and save/restore of normal tabs.
 */
final class TabManager {
    final TabPreviewCapture previewCapture;

    private static final int MENU_TAB_CLOSE_ALL = 1;
    static final int TAB_PREVIEW_WIDTH_PX = 280;
    static final int TAB_PREVIEW_MAX_HEIGHT_PX = 500;
    /**
     * Live normal-tab WebViews kept in RAM (active + most recent). Older tabs
     * hibernate: state saved, WebView destroyed, restored on select. Private
     * tabs are exempt — hibernating would lose their isolated profile session.
     */
    static final int MAX_LIVE_TABS = 5;

    private final MainActivity host;
    private AppCompatDialog tabSwitcherDialog;
    private AppCompatDialog tabActionSheet;
    private TabOverviewAdapter tabOverviewAdapter;
    private RecyclerView tabOverviewGrid;
    private TextView tabOverviewCount;
    /** Overview search filter (title/URL); empty shows every tab. */
    private String tabSearchQuery = "";
    /** Multi-select mode: selected tabs for bulk close / move-to-group. */
    private final java.util.Set<Tab> selectedTabs = new java.util.HashSet<>();
    private boolean selectionMode = false;
    private View tabSelectionBar;
    private TextView tabSelectionCount;
    private Snackbar undoSnackbar;
    // Lazily created on first use: TabManager is built during MainActivity field
    // initialization, before the activity is attached to a base Context, so
    // opening SharedPreferences in the constructor crashes on launch
    // (getApplicationContext() is null until attach). Same pattern as
    // BrowserSettings.prefs() and PermissionManager.sitePermissions().
    private TabSessionStore sessionStore;
    private List<TabSession.Group> groups;

    private TabSessionStore sessionStore() {
        if (sessionStore == null) {
            sessionStore = new TabSessionStore(host);
        }
        return sessionStore;
    }

    private List<TabSession.Group> groups() {
        if (groups == null) {
            groups = sessionStore().groups();
        }
        return groups;
    }
    final android.os.Handler sessionHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable sessionSaveRunnable = this::saveSessionNow;

    /** In-memory snapshot of a tab closed from the overview, for Undo. Never persisted. */
    private static final class ClosedTab {
        int index;
        String url;
        String title;
        boolean incognito;
        boolean desktopSite;
        boolean start;
        boolean wasActive;
        boolean wasOnlyTab;
        Bitmap preview;
    }

    TabManager(@NonNull MainActivity host) {
        // Only store the host here: see sessionStore()/groups() lazy-init note.
        this.host = host;
        this.previewCapture = new TabPreviewCapture(host, this);
    }

    void schedulePreviewCapture(@Nullable Tab tab) {
        previewCapture.schedulePreviewCapture(tab);
    }

    void captureTabPreview(@Nullable Tab tab) {
        previewCapture.captureTabPreview(tab);
    }

    /**
     * Tabs shown in the grid: pinned section first, then the rest;
     * collapsed-group tabs and search non-matches are hidden.
     */
    @NonNull
    List<Tab> visibleTabs() {
        List<String> groupIds = new ArrayList<>();
        List<Boolean> pinned = new ArrayList<>();
        List<Boolean> incognito = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        for (Tab tab : host.tabs) {
            groupIds.add(tab.incognito ? null : tab.groupId);
            pinned.add(tab.pinned);
            incognito.add(tab.incognito);
            titles.add(tab.title);
            urls.add(tab.url);
        }
        List<Tab> visible = new ArrayList<>();
        for (int index : TabSession.orderedVisibleIndices(groupIds, groups(),
                pinned, incognito, titles, urls, tabSearchQuery)) {
            visible.add(host.tabs.get(index));
        }
        return visible;
    }

    /** Adapter position of a tab, accounting for section header rows. */
    int overviewPositionOf(@NonNull Tab tab) {
        if (tabOverviewAdapter == null) {
            return -1;
        }
        return tabOverviewAdapter.positionOf(tab);
    }

    @Nullable
    TabSession.Group groupById(@Nullable String id) {
        if (id == null) {
            return null;
        }
        for (TabSession.Group group : groups()) {
            if (id.equals(group.id)) {
                return group;
            }
        }
        return null;
    }

    /** Debounced normal-tab session save for cold-start restore. */
    void scheduleSessionSave() {
        sessionHandler.removeCallbacks(sessionSaveRunnable);
        sessionHandler.postDelayed(sessionSaveRunnable, 600L);
    }

    void saveSessionNow() {
        List<TabSession.Entry> entries = new ArrayList<>();
        int active = 0;
        Tab activeTab = host.getActiveTab();
        for (Tab tab : host.tabs) {
            if (tab.incognito) {
                continue; // private tabs are never persisted
            }
            if (tab == activeTab) {
                active = entries.size();
            }
            TabSession.Entry entry = new TabSession.Entry();
            entry.url = tab.start || tab.url == null ? "" : tab.url;
            entry.title = tab.title == null ? "" : tab.title;
            entry.start = tab.start;
            entry.desktop = tab.desktopSite;
            entry.groupId = tab.groupId;
            entry.pinned = tab.pinned && TabSession.canPin(tab.incognito);
            entries.add(entry);
        }
        sessionStore().saveSession(entries, active);
        sessionStore().saveGroups(groups());
    }

    /** Cold-start restore when no instance-state bundle exists. */
    boolean restoreSession() {
        List<TabSession.Entry> entries = sessionStore().session();
        if (entries.isEmpty()) {
            return false;
        }
        int count = Math.min(entries.size(), MainActivity.MAX_TABS);
        int active = Math.max(0, Math.min(sessionStore().activeIndex(), count - 1));
        int base = host.tabs.size(); // private tabs may already be open (profile switch)
        for (int i = 0; i < count; i++) {
            TabSession.Entry entry = entries.get(i);
            WebView wv = host.webViewFactory.createWebView(false);
            Tab tab = new Tab(wv);
            tab.profileId = BrowserProfiles.activeId(host);
            tab.profileBound = isBoundToProfile(wv, tab.profileId);
            tab.url = entry.url == null ? "" : entry.url;
            tab.pageHost = host.extractDomain(tab.url);
            tab.title = entry.title == null || entry.title.isEmpty()
                    ? host.getString(R.string.new_tab) : entry.title;
            tab.start = entry.start || tab.url.isEmpty();
            tab.groupId = groupById(entry.groupId) != null ? entry.groupId : null;
            tab.pinned = entry.pinned;
            tab.sniffer = host.createSniffer(tab);
            host.tabs.add(tab);
            host.webViewFactory.installScriptlets(tab);
            host.webContainer.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            wv.setVisibility(View.GONE);
            if (entry.desktop) {
                tab.desktopSite = true;
                tab.mobileUserAgent = wv.getSettings().getUserAgentString();
                wv.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
            }
            if (!tab.start && !tab.url.isEmpty()) {
                if (i == active) {
                    wv.loadUrl(tab.url);
                } else {
                    tab.pendingUrl = tab.url;
                }
            }
        }
        long now = System.currentTimeMillis();
        for (int i = base; i < host.tabs.size(); i++) {
            host.tabs.get(i).lastUsedAt = now - Math.abs(i - base - active) * 1000L;
        }
        rebuildTabStrip();
        selectTab(base + active); // also enforces the live-tab limit
        return true;
    }

    void recordRecentlyClosed(@NonNull Tab tab) {
        if (tab.incognito || tab.start) {
            return;
        }
        List<TabSession.Closed> closed = sessionStore().recentlyClosed();
        TabSession.addClosed(closed, tab.url, tab.title, System.currentTimeMillis());
        sessionStore().saveRecentlyClosed(closed);
    }


    /** Keeps the overview grid columns in sync with the current screen width. */
    void updateOverviewSpanCount() {
        if (tabOverviewGrid != null && tabSwitcherDialog != null
                && tabSwitcherDialog.isShowing()) {
            if (tabOverviewGrid.getLayoutManager() instanceof GridLayoutManager) {
                ((GridLayoutManager) tabOverviewGrid.getLayoutManager())
                        .setSpanCount(calculateTabGridSpanCount());
            }
        }
    }

    /** Dismisses any open tab action sheet / overview; used when the activity is destroyed. */
    void dismissDialogs() {
        if (tabActionSheet != null) {
            tabActionSheet.dismiss();
            tabActionSheet = null;
        }
        if (tabSwitcherDialog != null) {
            tabSwitcherDialog.dismiss();
            tabSwitcherDialog = null;
        }
    }

    /** Releases every tab's WebView/resources and clears the tab list. */
    void releaseAllTabs() {
        for (Tab tab : new ArrayList<>(host.tabs)) {
            releaseTab(tab);
        }
        host.tabs.clear();
        host.activeTabIndex = -1;
        host.webView = null;
        host.mediaSniffer = null;
    }

    /** True when the WebView is bound to the named profile for {@code profileId}. */
    static boolean isBoundToProfile(@NonNull WebView wv, @Nullable String profileId) {
        String webName = BrowserProfiles.webProfileName(profileId);
        if (webName == null) {
            return false;
        }
        androidx.webkit.Profile bound = IncognitoProfile.boundProfile(wv);
        return bound != null && webName.equals(bound.getName());
    }

    /**
     * Phase 2 profile switch: the caller has already saved the old profile's
     * session and set the new active profile. Normal tabs are closed and the
     * new profile's saved tabs restored; private tabs are left untouched.
     */
    void swapTabsForProfileSwitch() {
        java.util.List<Tab> normal = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (!tab.incognito) {
                normal.add(tab);
            }
        }
        for (Tab tab : normal) {
            host.tabs.remove(tab);
            releaseTab(tab);
        }
        host.activeTabIndex = -1;
        host.webView = null;
        groups = null; // tab groups are per profile
        boolean restored = host.browserSettings.isRestoreTabsEnabled()
                && restoreSession();
        if (!restored && host.tabs.isEmpty()) {
            addStartTab(true);
        } else if (!restored) {
            // Only private tabs remain: open a start tab for the new profile.
            addStartTab(true);
        }
        rebuildTabStrip();
    }

    @Nullable
    Tab findTab(@NonNull WebView wv) {
        for (Tab tab : host.tabs) {
            if (tab.webView == wv) {
                return tab;
            }
        }
        return null;
    }

    @Nullable
    Tab addTab(@NonNull String url, boolean foreground) {
        return addTab(url, foreground, false);
    }

    /** Opens a URL in a new tab; private stays private when incognito. */
    @Nullable
    Tab addTab(@NonNull String url, boolean foreground, boolean incognito) {
        String original = url;
        String upgraded = HttpsFirst.upgrade(url,
                host.browserSettings.isHttpsFirstEnabled(),
                host.browserSettings.httpAllowedHosts(incognito));
        if (upgraded != null) {
            url = upgraded;
        }
        if (host.adBlocker != null) {
            url = host.adBlocker.cleanUrl(url, null);
        }
        WebView wv = host.webViewFactory.createWebView(incognito);
        Tab tab = addTabWithWebView(wv, url, foreground, true, incognito);
        if (tab != null && upgraded != null) {
            tab.httpsUpgradeFrom = original;
        }
        if (tab == null) {
            discardUnusedWebView(wv);
        }
        return tab;
    }

    @Nullable
    Tab addStartTab(boolean foreground) {
        return addStartTab(foreground, false);
    }

    @Nullable
    Tab addStartTab(boolean foreground, boolean incognito) {
        WebView wv = host.webViewFactory.createWebView(incognito);
        Tab tab = addTabWithWebView(wv, null, foreground, false, incognito);
        if (tab == null) {
            discardUnusedWebView(wv);
        }
        return tab;
    }

    /** Destroys a WebView that could not become a tab (e.g. tab limit reached). */
    void discardUnusedWebView(@Nullable WebView wv) {
        if (wv == null) {
            return;
        }
        try {
            host.webContainer.removeView(wv);
            wv.stopLoading();
            wv.setWebChromeClient(null);
            wv.setWebViewClient(null);
            wv.removeJavascriptInterface(MediaBridge.NAME);
            wv.destroy();
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    Tab addTabWithWebView(@NonNull WebView wv, @Nullable String url,
                                  boolean foreground, boolean load, boolean incognito) {
        if (host.tabs.size() >= MainActivity.MAX_TABS) {
            return null;
        }
        Tab tab = new Tab(wv);
        tab.incognito = incognito;
        tab.incognitoProfile = incognito && IncognitoProfile.profileOf(wv) != null;
        tab.profileId = incognito ? BrowserProfiles.PRIVATE_ID
                : BrowserProfiles.activeId(host);
        tab.profileBound = isBoundToProfile(wv, tab.profileId);
        tab.url = url == null ? "" : url;
        tab.pageHost = host.extractDomain(tab.url);
        tab.start = url == null || url.isEmpty();
        tab.title = host.getString(incognito ? R.string.private_tab : R.string.new_tab);
        tab.sniffer = host.createSniffer(tab);
        host.tabs.add(tab);
        host.webViewFactory.installScriptlets(tab);

        host.webContainer.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setVisibility(View.GONE);

        rebuildTabStrip();

        if (foreground || host.activeTabIndex < 0) {
            selectTab(host.tabs.indexOf(tab));
        } else {
            enforceLiveTabLimit(MAX_LIVE_TABS);
        }
        if (load && url != null && tab.webView != null) {
            tab.webView.loadUrl(url);
        }
        return tab;
    }

    void selectTab(int index) {
        if (index < 0 || index >= host.tabs.size()) {
            return;
        }
        Tab next = host.tabs.get(index);
        // No screenshot work on the switch path: previews are captured after
        // page load (schedulePreviewCapture) instead of synchronously here.
        wakeTab(next);
        next.lastUsedAt = System.currentTimeMillis();
        host.activeTabIndex = index;
        for (int i = 0; i < host.tabs.size(); i++) {
            WebView wv = host.tabs.get(i).webView;
            if (wv == null) {
                continue; // hibernated
            }
            wv.setVisibility(i == index ? View.VISIBLE : View.GONE);
            if (i == index) {
                wv.onResume();
            } else {
                wv.onPause();
            }
        }
        host.webView = host.tabs.get(index).webView;
        Tab selected = host.tabs.get(index);
        if (selected.pendingUrl != null && !selected.pendingUrl.isEmpty()) {
            String toLoad = selected.pendingUrl;
            selected.pendingUrl = null;
            if (!selected.start) {
                selected.webView.loadUrl(toLoad);
            }
        }
        int progress = host.webView.getProgress();
        if (progress > 0 && progress < 100) {
            host.progressBar.setProgress(progress);
            host.showProgress();
        } else {
            host.hideProgress();
        }

        Tab tab = host.tabs.get(index);
        host.mediaSniffer = tab.sniffer;
        host.ensureTabCapture(tab);
        host.updateMediaButton(host.mediaCountForTab(tab));
        host.urlBar.clearFocus();
        host.urlBar.setText(tab.start || tab.url == null ? "" : tab.url);
        host.browserController.updateGoButton();
        host.updateIncognitoChip();
        host.browserController.applyStartScreen(tab);
        host.browserController.updateShieldIcon();
        enforceLiveTabLimit(MAX_LIVE_TABS);
    }

    // ------------------------------------------------------------------
    // Tab hibernation (RAM): keep the most recent few WebViews alive
    // ------------------------------------------------------------------

    /**
     * Hibernates least-recently-used normal tabs until at most {@code keepLive}
     * normal WebViews (including the active one) remain alive. Private tabs
     * are exempt and do not count against the budget.
     */
    void enforceLiveTabLimit(int keepLive) {
        Tab active = host.getActiveTab();
        int budget = keepLive - (active != null && !active.incognito
                && active.webView != null ? 1 : 0);
        List<Long> lastUsed = new ArrayList<>();
        List<Boolean> eligible = new ArrayList<>();
        for (Tab tab : host.tabs) {
            lastUsed.add(tab.lastUsedAt);
            eligible.add(!tab.incognito && tab != active && tab.webView != null);
        }
        for (int victim : TabLru.chooseVictims(lastUsed, eligible, Math.max(0, budget))) {
            hibernateTab(host.tabs.get(victim));
        }
    }

    /** Saves state and destroys the tab's WebView. Tab data/preview survive. */
    void hibernateTab(@NonNull Tab tab) {
        WebView wv = tab.webView;
        if (wv == null || tab.incognito || tab == host.getActiveTab()) {
            return;
        }
        if (!tab.start && tab.pendingUrl == null) {
            try {
                Bundle state = new Bundle();
                wv.saveState(state);
                tab.savedWebState = state;
            } catch (Throwable ignored) {
                tab.savedWebState = null; // fall back to URL reload on wake
            }
        }
        host.webViewFactory.removeScriptlets(tab);
        tab.webView = null;
        tab.hibernated = true;
        tab.cosmeticInjected = false;
        // Sniffer (captured media/keys) is kept; its bridge rebinds on wake.
        try {
            host.webContainer.removeView(wv);
            wv.stopLoading();
            wv.setWebChromeClient(null);
            wv.setWebViewClient(null);
            wv.removeJavascriptInterface(MediaBridge.NAME);
            wv.destroy();
        } catch (Throwable ignored) {
        }
    }

    /** Recreates a hibernated tab's WebView and restores its page. */
    void wakeTab(@NonNull Tab tab) {
        if (tab.webView != null) {
            tab.hibernated = false;
            return;
        }
        WebView wv = host.webViewFactory.createWebView(tab.incognito);
        tab.webView = wv;
        tab.hibernated = false;
        tab.incognitoProfile = tab.incognito
                && IncognitoProfile.profileOf(wv) != null;
        tab.profileBound = isBoundToProfile(wv, tab.profileId);
        if (tab.sniffer != null) {
            Object bridge = wv.getTag();
            if (bridge instanceof MediaBridge) {
                if (!StealthMode.isEnabled()) {
                    ((MediaBridge) bridge).setSniffer(tab.sniffer);
                }
                ((MediaBridge) bridge).setResourceLog(tab.resources);
                ((MediaBridge) bridge).setInspectorLog(tab.inspector);
            }
        } else {
            tab.sniffer = host.createSniffer(tab);
        }
        host.ensureTabCapture(tab);
        host.webViewFactory.installScriptlets(tab);
        host.webContainer.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setVisibility(View.GONE);
        if (tab.desktopSite) {
            tab.mobileUserAgent = wv.getSettings().getUserAgentString();
            wv.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
        }
        if (tab.start) {
            return;
        }
        boolean restored = false;
        if (tab.savedWebState != null) {
            try {
                restored = wv.restoreState(tab.savedWebState) != null;
            } catch (Throwable ignored) {
                restored = false;
            }
            tab.savedWebState = null;
        }
        if (!restored) {
            String toLoad = tab.pendingUrl != null && !tab.pendingUrl.isEmpty()
                    ? tab.pendingUrl : tab.url;
            tab.pendingUrl = null;
            if (toLoad != null && !toLoad.isEmpty()) {
                wv.loadUrl(toLoad);
            }
        } else {
            tab.pendingUrl = null;
        }
    }

    /**
     * System memory pressure: keep only the active tab (plus one recent tab on
     * milder levels), drop hibernated previews, and shed WebView cache.
     */
    void onTrimMemory(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            enforceLiveTabLimit(1);
        } else if (level
                >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            enforceLiveTabLimit(2);
        } else {
            return;
        }
        for (Tab tab : host.tabs) {
            if (tab.hibernated) {
                tab.preview = null;
            }
        }
        Tab active = host.getActiveTab();
        if (active != null && active.webView != null) {
            try {
                active.webView.clearCache(false);
            } catch (Throwable ignored) {
            }
        }
    }

    /** True when {@code tab} is a popup whose opener tab is still open. */
    boolean canReturnToOpener(@Nullable Tab tab) {
        if (tab == null || !tab.isPopup) {
            return false;
        }
        Tab opener = tab.opener;
        return opener != null && opener != tab && host.tabs.contains(opener);
    }

    /**
     * Closes a popup tab and returns to the tab that opened it, instead of leaving
     * the user on the popup's start screen. Works for both Back on an active popup
     * and a background popup closing itself through {@code window.close()}.
     */
    boolean closePopupToOpener(@NonNull Tab popup) {
        Tab opener = popup.opener;
        if (!popup.isPopup || opener == null || opener == popup
                || !host.tabs.contains(opener)) {
            return false;
        }
        int popupIndex = host.tabs.indexOf(popup);
        if (popupIndex < 0) {
            return false;
        }
        boolean wasActive = popupIndex == host.activeTabIndex;
        popup.opener = null;
        popup.isPopup = false;
        host.tabs.remove(popupIndex);
        releaseTab(popup);
        if (wasActive) {
            host.activeTabIndex = -1;
            rebuildTabStrip();
            int openerIndex = host.tabs.indexOf(opener);
            if (openerIndex >= 0) {
                selectTab(openerIndex);
            } else if (host.tabs.isEmpty()) {
                addStartTab(true);
            } else {
                selectTab(Math.min(popupIndex, host.tabs.size() - 1));
            }
        } else {
            if (popupIndex < host.activeTabIndex) {
                host.activeTabIndex--;
            }
            rebuildTabStrip();
        }
        notifyTabOverviewRemoved(popupIndex);
        return true;
    }

    /** Releases every resource owned by a permanently closed tab. */
    void releaseTab(@NonNull Tab tab) {
        // Popups still open lose their opener instead of holding a dead tab reference.
        for (Tab other : host.tabs) {
            if (other != tab && other.opener == tab) {
                other.opener = null;
            }
        }
        host.webViewFactory.removeScriptlets(tab);
        if (tab.sniffer != null) {
            tab.sniffer.release();
            tab.sniffer = null;
        }
        if (tab.nativeCapture != null) {
            tab.nativeCapture.release();
            tab.nativeCapture = null;
        }
        if (tab.mediaRepository != null) {
            tab.mediaRepository.release();
            tab.mediaRepository = null;
        }
        tab.inspector.clearAll();
        tab.resources.clear();
        tab.preview = null;
        tab.previewUnavailable = false;
        tab.hibernated = false;
        tab.savedWebState = null;
        WebView wv = tab.webView;
        tab.webView = null;
        if (wv == null) {
            return;
        }
        if (tab.incognito) {
            if (tab.incognitoProfile) {
                // Isolated private profile: clear only host WebView's profile cache, and
                // wipe all profile cookies/storage once the last private tab is gone.
                // Normal browsing's default profile is never touched.
                try {
                    wv.clearCache(true);
                } catch (Exception ignored) {
                }
                if (!hasOtherPrivateTab(tab)) {
                    host.clearIncognitoProfileData();
                }
            } else {
                // Legacy fallback (no MULTI_PROFILE): preserve the previous behaviour
                // without wiping the process-wide cookie jar used by normal host.tabs.
                host.clearSiteDataFor(tab.url);
                try {
                    wv.clearCache(true);
                } catch (Exception ignored) {
                }
            }
        }
        host.webContainer.removeView(wv);
        wv.stopLoading();
        wv.setWebChromeClient(null);
        wv.setWebViewClient(null);
        wv.removeJavascriptInterface(MediaBridge.NAME);
        wv.destroy();
    }

    boolean hasOtherPrivateTab(@NonNull Tab closing) {
        for (Tab other : host.tabs) {
            if (other != closing && other.incognito && other.webView != null) {
                return true;
            }
        }
        return false;
    }





    void closeTab(int index) {
        if (index < 0 || index >= host.tabs.size()) {
            return;
        }
        Tab removed = host.tabs.remove(index);
        recordRecentlyClosed(removed);
        releaseTab(removed);

        if (host.tabs.isEmpty()) {
            host.activeTabIndex = -1;
            host.webView = null;
            rebuildTabStrip();
            addStartTab(true);
            if (tabOverviewAdapter != null && tabSwitcherDialog != null
                    && tabSwitcherDialog.isShowing()) {
                tabOverviewAdapter.notifyDataSetChanged();
            }
            return;
        }

        int newActive;
        if (index < host.activeTabIndex) {
            newActive = host.activeTabIndex - 1;
        } else if (index == host.activeTabIndex) {
            newActive = Math.min(index, host.tabs.size() - 1);
        } else {
            newActive = host.activeTabIndex;
        }
        host.activeTabIndex = -1;
        rebuildTabStrip();
        selectTab(newActive);
        notifyTabOverviewRemoved(index);
    }

    /** Keeps a visible overview grid in sync when a tab closes from any path. */
    void notifyTabOverviewRemoved(int index) {
        if (tabOverviewAdapter == null || tabSwitcherDialog == null
                || !tabSwitcherDialog.isShowing()) {
            return;
        }
        tabOverviewAdapter.notifyDataSetChanged();
    }

    /** Refreshes one card when its title or URL changes while the overview is open. */
    void refreshTabCard(@Nullable Tab tab) {
        if (tab == null || tabOverviewAdapter == null || tabSwitcherDialog == null
                || !tabSwitcherDialog.isShowing()) {
            return;
        }
        int index = overviewPositionOf(tab);
        if (index >= 0) {
            tabOverviewAdapter.notifyItemChanged(index);
        }
    }

    void rebuildTabStrip() {
        scheduleSessionSave();
        if (host.btnTabs == null) {
            return;
        }
        TextView tabCountText = host.findViewById(R.id.tabCountText);
        if (tabCountText != null) {
            tabCountText.setText(String.valueOf(host.tabs.size()));
        }
        host.btnTabs.setContentDescription(host.getResources().getQuantityString(
                R.plurals.tab_count_desc, host.tabs.size(), host.tabs.size()));

        TextView navTabsBadge = host.findViewById(R.id.navTabsBadge);
        if (navTabsBadge != null) {
            int count = host.tabs.size();
            if (count > 1) {
                navTabsBadge.setText(String.valueOf(count));
                navTabsBadge.setVisibility(View.VISIBLE);
            } else {
                navTabsBadge.setVisibility(View.GONE);
            }
        }
        if (tabOverviewCount != null && tabSwitcherDialog != null
                && tabSwitcherDialog.isShowing()) {
            updateTabOverviewHeader();
        }
    }

    /** Full-screen premium tab overview: preview grid, swipe/X to close, long-press actions. */
    void showTabsDialog() {
        if (host.tabs.isEmpty()) {
            addStartTab(true);
            return;
        }
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            if (tabOverviewAdapter != null) {
                tabOverviewAdapter.notifyDataSetChanged();
            }
            updateTabOverviewHeader();
            return;
        }

        // Refresh the active preview asynchronously; never block opening.
        schedulePreviewCapture(host.getActiveTab());

        final AppCompatDialog dialog = new AppCompatDialog(
                host, R.style.Theme_MTBrowser_TabSwitcher);
        tabSwitcherDialog = dialog;
        View content = dialog.getLayoutInflater().inflate(R.layout.dialog_tabs, null);
        View overflowBtn = content.findViewById(R.id.tabOverviewOverflow);
        View newTabBtn = content.findViewById(R.id.tabOverviewNewTab);
        RecyclerView grid = content.findViewById(R.id.tabOverviewGrid);
        tabOverviewCount = content.findViewById(R.id.tabOverviewCount);
        tabOverviewGrid = grid;

        GridLayoutManager layoutManager =
                new GridLayoutManager(host, calculateTabGridSpanCount());
        grid.setLayoutManager(layoutManager);
        grid.setItemAnimator(new DefaultItemAnimator());
        grid.setHasFixedSize(false);
        grid.setClipToPadding(false);
        grid.setClipChildren(false);

        TabOverviewAdapter adapter = new TabOverviewAdapter(dialog);
        tabOverviewAdapter = adapter;
        grid.setAdapter(adapter);
        layoutManager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                return adapter.isHeader(position)
                        ? layoutManager.getSpanCount() : 1;
            }
        });
        android.widget.EditText searchInput = content.findViewById(R.id.tabSearchInput);
        searchInput.setText(tabSearchQuery);
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence text, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(android.text.Editable text) {
                tabSearchQuery = text == null ? "" : text.toString();
                if (tabOverviewAdapter != null) {
                    tabOverviewAdapter.notifyDataSetChanged();
                }
            }
        });
        tabSelectionBar = content.findViewById(R.id.tabSelectionBar);
        tabSelectionCount = content.findViewById(R.id.tabSelectionCount);
        content.findViewById(R.id.tabSelectionDone)
                .setOnClickListener(v -> exitSelectionMode());
        content.findViewById(R.id.tabSelectionClose)
                .setOnClickListener(v -> bulkCloseSelected());
        content.findViewById(R.id.tabSelectionMoveGroup)
                .setOnClickListener(v -> chooseGroupForTabs(
                        new ArrayList<>(selectedTabs)));
        updateSelectionBar();
        new ItemTouchHelper(new TabSwipeCallback()).attachToRecyclerView(grid);

        newTabBtn.setOnClickListener(v -> {
            if (host.tabs.size() >= MainActivity.MAX_TABS) {
                Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            if (addStartTab(true) == null) {
                Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        });
        overflowBtn.setOnClickListener(v -> showTabOverviewMenu(dialog, overflowBtn));

        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        dialog.setContentView(content);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(d -> {
            if (tabSwitcherDialog == dialog) {
                tabSwitcherDialog = null;
                tabOverviewAdapter = null;
                tabOverviewGrid = null;
                tabOverviewCount = null;
                tabSelectionBar = null;
                tabSelectionCount = null;
                selectionMode = false;
                selectedTabs.clear();
                tabSearchQuery = "";
            }
            if (tabActionSheet != null && tabActionSheet.isShowing()) {
                tabActionSheet.dismiss();
            }
            host.setBottomNavActive(R.id.navHome);
        });

        populateGroupChips(content);
        updateTabOverviewHeader();
        host.setBottomNavActive(R.id.navTabs);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0xFF05070D));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            WindowCompat.setDecorFitsSystemWindows(window, false);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(0xFF05070D);
            window.setNavigationBarColor(0xFF05070D);
            WindowInsetsControllerCompat controller =
                    WindowCompat.getInsetsController(window, window.getDecorView());
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
        dialog.show();
    }

    /** Phones always use a 2-column grid; wide tablets get 3–4 columns. */
    int calculateTabGridSpanCount() {
        Configuration cfg = host.getResources().getConfiguration();
        if (cfg.smallestScreenWidthDp < 600) {
            return 2;
        }
        return cfg.screenWidthDp >= 900 ? 4 : 3;
    }

    void updateTabOverviewHeader() {
        if (tabOverviewCount == null) {
            return;
        }
        int count = host.tabs.size();
        tabOverviewCount.setText(String.valueOf(count));
        tabOverviewCount.setContentDescription(host.getResources().getQuantityString(
                R.plurals.tab_count_desc, count, count));
    }

    void showTabOverviewMenu(@NonNull AppCompatDialog overview, @NonNull View anchor) {
        PopupMenu popup = new PopupMenu(overview.getContext(), anchor);
        MenuItem closeAll = popup.getMenu().add(Menu.NONE, MENU_TAB_CLOSE_ALL, 0,
                R.string.tab_overview_close_all);
        closeAll.setIcon(R.drawable.ic_lucide_trash);
        popup.getMenu().add(Menu.NONE, 2, 1, R.string.tab_recently_closed);
        popup.getMenu().add(Menu.NONE, 3, 2, R.string.tab_group_new);
        popup.getMenu().add(Menu.NONE, 4, 3, R.string.tab_select);
        popup.getMenu().add(Menu.NONE, 5, 4, R.string.tab_close_duplicates);
        popup.getMenu().add(Menu.NONE, 6, 5, R.string.tab_session_save);
        popup.getMenu().add(Menu.NONE, 7, 6, R.string.tab_sessions);
        popup.setForceShowIcon(true);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == MENU_TAB_CLOSE_ALL) {
                confirmCloseAllTabs(overview);
                return true;
            }
            if (item.getItemId() == 2) {
                showRecentlyClosed();
                return true;
            }
            if (item.getItemId() == 3) {
                promptNewGroup(null);
                return true;
            }
            if (item.getItemId() == 4) {
                enterSelectionMode(null);
                return true;
            }
            if (item.getItemId() == 5) {
                closeDuplicateTabs();
                return true;
            }
            if (item.getItemId() == 6) {
                promptSaveNamedSession();
                return true;
            }
            if (item.getItemId() == 7) {
                showNamedSessions();
                return true;
            }
            return false;
        });
        popup.show();
    }

    void confirmCloseAllTabs(@NonNull AppCompatDialog overview) {
        if (host.tabs.isEmpty()) {
            return;
        }
        int closable = 0;
        boolean hasPinned = false;
        for (Tab tab : host.tabs) {
            if (tab.pinned && !tab.incognito) {
                hasPinned = true;
            } else {
                closable++;
            }
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(
                overview.getContext())
                .setTitle(R.string.tab_close_all_title)
                .setMessage(hasPinned
                        ? host.getString(R.string.tab_close_all_keep_pinned, closable)
                        : host.getString(R.string.tab_close_all_message, host.tabs.size()))
                .setPositiveButton(R.string.tab_close_all_confirm,
                        (d, which) -> closeAllTabsFromOverview())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Close-all keeps pinned tabs open (private tabs are never pinned). */
    void closeAllTabsFromOverview() {
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
        List<Tab> closing = new ArrayList<>();
        List<Tab> kept = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (tab.pinned && !tab.incognito) {
                kept.add(tab);
            } else {
                closing.add(tab);
            }
        }
        host.tabs.clear();
        host.tabs.addAll(kept);
        host.activeTabIndex = -1;
        host.webView = null;
        host.mediaSniffer = null;
        for (Tab tab : closing) {
            recordRecentlyClosed(tab);
            releaseTab(tab);
        }
        rebuildTabStrip();
        if (kept.isEmpty()) {
            addStartTab(true);
        } else {
            selectTab(0);
        }
    }

    /** Closes one tab from the overview while keeping the switcher open when useful. */
    void closeTabFromOverview(int index) {
        if (index < 0 || index >= host.tabs.size()) {
            return;
        }
        Tab closing = host.tabs.get(index);
        ClosedTab snapshot = new ClosedTab();
        snapshot.index = index;
        snapshot.url = closing.url;
        snapshot.title = closing.title;
        snapshot.incognito = closing.incognito;
        snapshot.desktopSite = closing.desktopSite;
        snapshot.start = closing.start;
        snapshot.wasActive = index == host.activeTabIndex;
        snapshot.wasOnlyTab = host.tabs.size() == 1;
        // releaseTab only drops the reference (no recycle), so the bitmap stays valid.
        snapshot.preview = closing.preview;

        closeTab(index);
        boolean overviewOpen = tabSwitcherDialog != null && tabSwitcherDialog.isShowing();
        if (host.tabs.size() <= 1 && overviewOpen) {
            tabSwitcherDialog.dismiss();
            overviewOpen = false;
        }
        showUndoCloseSnackbar(snapshot, overviewOpen);
    }

    private void showUndoCloseSnackbar(@NonNull ClosedTab snapshot, boolean overviewOpen) {
        View anchor = overviewOpen && tabOverviewGrid != null
                ? tabOverviewGrid
                : host.findViewById(R.id.root);
        if (anchor == null) {
            anchor = host.browserRoot;
        }
        if (anchor == null) {
            return;
        }
        if (undoSnackbar != null) {
            undoSnackbar.dismiss();
        }
        Snackbar snackbar = Snackbar.make(anchor, R.string.tab_closed, 5000);
        snackbar.setAction(R.string.undo, v -> restoreClosedTab(snapshot));
        if (!overviewOpen && host.bottomToolbar != null
                && host.bottomToolbar.getVisibility() == View.VISIBLE) {
            snackbar.setAnchorView(host.bottomToolbar);
        }
        undoSnackbar = snackbar;
        snackbar.show();
    }

    /** Recreates a tab closed from the overview at its original position. */
    private void restoreClosedTab(@NonNull ClosedTab snapshot) {
        // Closing the only tab left a fresh start tab behind; undo replaces it.
        boolean replacePlaceholder = snapshot.wasOnlyTab && host.tabs.size() == 1
                && host.tabs.get(0).start && !snapshot.start;
        if (!replacePlaceholder && host.tabs.size() >= MainActivity.MAX_TABS) {
            Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        Tab restored = addStartTab(false, snapshot.incognito);
        if (restored == null) {
            Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        host.tabs.remove(restored);
        if (replacePlaceholder) {
            Tab placeholder = host.tabs.remove(0);
            releaseTab(placeholder);
            host.activeTabIndex = -1;
        }
        int insertAt = Math.max(0, Math.min(snapshot.index, host.tabs.size()));
        host.tabs.add(insertAt, restored);

        restored.start = snapshot.start;
        restored.url = snapshot.url == null ? "" : snapshot.url;
        restored.pageHost = host.extractDomain(restored.url);
        restored.title = snapshot.title == null || snapshot.title.isEmpty()
                ? host.getString(snapshot.incognito
                        ? R.string.private_tab : R.string.new_tab)
                : snapshot.title;
        restored.preview = snapshot.preview;
        if (snapshot.desktopSite) {
            restored.desktopSite = true;
            restored.mobileUserAgent = restored.webView.getSettings().getUserAgentString();
            restored.webView.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
        }
        if (!restored.start && !restored.url.isEmpty()) {
            restored.webView.loadUrl(restored.url);
        }

        rebuildTabStrip();
        if (tabOverviewAdapter != null && tabSwitcherDialog != null
                && tabSwitcherDialog.isShowing()) {
            // Section headers/search make raw indices unsafe for notify*.
            tabOverviewAdapter.notifyDataSetChanged();
            updateTabOverviewHeader();
            int pos = overviewPositionOf(restored);
            if (pos >= 0 && tabOverviewGrid != null) {
                tabOverviewGrid.smoothScrollToPosition(pos);
            }
        }
        if (snapshot.wasActive || replacePlaceholder) {
            selectTab(insertAt);
        } else if (insertAt <= host.activeTabIndex) {
            host.activeTabIndex++;
            rebuildTabStrip();
        }
    }

    void duplicateTabFromOverview(@NonNull Tab source) {
        if (!host.tabs.contains(source)) {
            return;
        }
        if (host.tabs.size() >= MainActivity.MAX_TABS) {
            Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        Tab copy = addStartTab(false, source.incognito);
        if (copy != null && !source.incognito) {
            copy.groupId = source.groupId; // duplicate joins the same group, unpinned
        }
        if (copy == null) {
            Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        if (source.desktopSite) {
            copy.desktopSite = true;
            copy.mobileUserAgent = copy.webView.getSettings().getUserAgentString();
            copy.webView.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
        }
        String sourceTitle = source.title == null ? "" : source.title;
        if (!source.start && source.url != null && !source.url.trim().isEmpty()) {
            copy.start = false;
            copy.url = source.url;
            copy.pageHost = host.extractDomain(copy.url);
            copy.title = sourceTitle.isEmpty() ? copy.url : sourceTitle;
            copy.webView.loadUrl(copy.url);
        } else {
            copy.title = sourceTitle.isEmpty() ? host.getString(R.string.new_tab) : sourceTitle;
        }
        if (tabOverviewAdapter != null) {
            tabOverviewAdapter.notifyDataSetChanged();
            updateTabOverviewHeader();
            int pos = overviewPositionOf(copy);
            if (pos >= 0 && tabOverviewGrid != null) {
                tabOverviewGrid.smoothScrollToPosition(pos);
            }
        }
    }

    /** Closes every tab except the chosen one and switches to it. */
    void closeOtherTabsFromOverview(@NonNull Tab keep) {
        if (!host.tabs.contains(keep)) {
            return;
        }
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
        List<Tab> closing = new ArrayList<>();
        for (Tab tab : host.tabs) {
            // Pinned tabs survive close-others too, like close-all.
            if (tab != keep && !(tab.pinned && !tab.incognito)) {
                closing.add(tab);
            }
        }
        for (Tab tab : closing) {
            host.tabs.remove(tab);
            releaseTab(tab);
        }
        host.activeTabIndex = -1;
        host.webView = null;
        host.mediaSniffer = null;
        rebuildTabStrip();
        int keepIndex = host.tabs.indexOf(keep);
        if (keepIndex >= 0) {
            selectTab(keepIndex);
        } else {
            addStartTab(true);
        }
    }

    /** Dark bottom action sheet shown when a tab card is long-pressed. */


    // ---- Phase 3: pin / multi-select / bulk / duplicates / named sessions ----

    void togglePin(@NonNull Tab tab) {
        if (!TabSession.canPin(tab.incognito)) {
            Toast.makeText(host, R.string.tab_private_no_pin, Toast.LENGTH_SHORT).show();
            return;
        }
        tab.pinned = !tab.pinned;
        refreshTabOverview();
    }

    void enterSelectionMode(@Nullable Tab initial) {
        selectionMode = true;
        selectedTabs.clear();
        if (initial != null) {
            selectedTabs.add(initial);
        }
        updateSelectionBar();
        if (tabOverviewAdapter != null) {
            tabOverviewAdapter.notifyDataSetChanged();
        }
    }

    void exitSelectionMode() {
        selectionMode = false;
        selectedTabs.clear();
        updateSelectionBar();
        if (tabOverviewAdapter != null) {
            tabOverviewAdapter.notifyDataSetChanged();
        }
    }

    void toggleSelected(@NonNull Tab tab) {
        if (!selectedTabs.remove(tab)) {
            selectedTabs.add(tab);
        }
        updateSelectionBar();
        int pos = overviewPositionOf(tab);
        if (pos >= 0 && tabOverviewAdapter != null) {
            tabOverviewAdapter.notifyItemChanged(pos);
        }
    }

    void updateSelectionBar() {
        if (tabSelectionBar == null) {
            return;
        }
        tabSelectionBar.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        if (tabSelectionCount != null) {
            tabSelectionCount.setText(host.getString(
                    R.string.tab_selected_count, selectedTabs.size()));
        }
    }

    /** Bulk close: explicit selection, so pinned tabs in it do close. */
    void bulkCloseSelected() {
        if (selectedTabs.isEmpty()) {
            return;
        }
        List<Tab> closing = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (selectedTabs.contains(tab)) {
                closing.add(tab);
            }
        }
        exitSelectionMode();
        closeTabsBulk(closing);
    }

    /** Closes a set of tabs, keeping a sane active tab and overview state. */
    void closeTabsBulk(@NonNull List<Tab> closing) {
        if (closing.isEmpty()) {
            return;
        }
        Tab active = host.getActiveTab();
        boolean activeClosing = closing.contains(active);
        for (Tab tab : closing) {
            recordRecentlyClosed(tab);
            host.tabs.remove(tab);
            selectedTabs.remove(tab);
            releaseTab(tab);
        }
        if (host.tabs.isEmpty()) {
            host.activeTabIndex = -1;
            rebuildTabStrip();
            addStartTab(true);
        } else if (activeClosing) {
            host.activeTabIndex = -1;
            rebuildTabStrip();
            selectTab(0);
        } else {
            host.activeTabIndex = host.tabs.indexOf(active);
            rebuildTabStrip();
        }
        refreshTabOverview();
    }

    /** Close duplicate tabs (pinned keeper preferred, never closes pinned). */
    void closeDuplicateTabs() {
        List<String> urls = new ArrayList<>();
        List<Boolean> pinned = new ArrayList<>();
        List<Boolean> incognito = new ArrayList<>();
        List<Boolean> start = new ArrayList<>();
        for (Tab tab : host.tabs) {
            urls.add(tab.url);
            pinned.add(tab.pinned);
            incognito.add(tab.incognito);
            start.add(tab.start);
        }
        List<Integer> indices = TabSession.duplicateIndicesToClose(
                urls, pinned, incognito, start);
        if (indices.isEmpty()) {
            Toast.makeText(host, R.string.tab_no_duplicates, Toast.LENGTH_SHORT).show();
            return;
        }
        List<Tab> closing = new ArrayList<>();
        for (int index : indices) {
            closing.add(host.tabs.get(index));
        }
        closeTabsBulk(closing);
        Toast.makeText(host, host.getString(R.string.tab_duplicates_closed,
                closing.size()), Toast.LENGTH_SHORT).show();
    }

    /** Move-to-group for one or many tabs (private tabs are skipped). */
    void chooseGroupForTabs(@NonNull List<Tab> tabs) {
        List<Tab> movable = new ArrayList<>();
        for (Tab tab : tabs) {
            if (!tab.incognito) {
                movable.add(tab);
            }
        }
        if (movable.isEmpty()) {
            return;
        }
        List<String> labels = new ArrayList<>();
        labels.add(host.getString(R.string.tab_group_none));
        for (TabSession.Group group : groups()) {
            labels.add(group.name);
        }
        labels.add(host.getString(R.string.tab_group_new));
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_move_group)
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    if (which == labels.size() - 1) {
                        promptNewGroupForTabs(movable);
                        return;
                    }
                    String groupId = which == 0 ? null : groups().get(which - 1).id;
                    for (Tab tab : movable) {
                        tab.groupId = groupId;
                    }
                    exitSelectionMode();
                    refreshTabOverview();
                })
                .show();
    }

    void promptNewGroupForTabs(@NonNull List<Tab> tabs) {
        android.widget.EditText input = new android.widget.EditText(host);
        input.setHint(R.string.tab_group_name);
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_group_new)
                .setView(input)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = host.getString(R.string.tab_group_new);
                    }
                    TabSession.Group group = new TabSession.Group(
                            "g" + System.currentTimeMillis(), name,
                            TabSession.nextColor(groups()), false);
                    groups().add(group);
                    for (Tab tab : tabs) {
                        if (!tab.incognito) {
                            tab.groupId = group.id;
                        }
                    }
                    exitSelectionMode();
                    refreshTabOverview();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Current normal tabs as session entries (private tabs excluded). */
    @NonNull
    List<TabSession.Entry> currentSessionEntries() {
        List<TabSession.Entry> entries = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (tab.incognito) {
                continue;
            }
            TabSession.Entry entry = new TabSession.Entry();
            entry.url = tab.start || tab.url == null ? "" : tab.url;
            entry.title = tab.title == null ? "" : tab.title;
            entry.start = tab.start;
            entry.desktop = tab.desktopSite;
            entry.groupId = tab.groupId;
            entry.pinned = tab.pinned;
            entries.add(entry);
        }
        return entries;
    }

    void promptSaveNamedSession() {
        android.widget.EditText input = new android.widget.EditText(host);
        input.setHint(R.string.tab_session_name);
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_session_save)
                .setView(input)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = host.getString(R.string.tab_session_save);
                    }
                    List<TabSession.NamedSession> sessions =
                            sessionStore().namedSessions();
                    TabSession.NamedSession session = new TabSession.NamedSession();
                    session.id = "s" + System.currentTimeMillis();
                    session.name = name;
                    session.createdAt = System.currentTimeMillis();
                    session.entries.addAll(currentSessionEntries());
                    sessions.add(0, session);
                    while (sessions.size() > TabSession.MAX_NAMED_SESSIONS) {
                        sessions.remove(sessions.size() - 1);
                    }
                    sessionStore().saveNamedSessions(sessions);
                    Toast.makeText(host, R.string.tab_session_saved,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void showNamedSessions() {
        List<TabSession.NamedSession> sessions = sessionStore().namedSessions();
        if (sessions.isEmpty()) {
            Toast.makeText(host, R.string.tab_session_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] labels = new CharSequence[sessions.size()];
        for (int i = 0; i < sessions.size(); i++) {
            TabSession.NamedSession session = sessions.get(i);
            labels[i] = session.name + " · " + host.getString(
                    R.string.tab_session_tabs_count, session.entries.size());
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_sessions)
                .setItems(labels, (d, which) -> {
                    TabSession.NamedSession session = sessions.get(which);
                    new AlertDialog.Builder(host)
                            .setTitle(session.name)
                            .setItems(new CharSequence[]{
                                    host.getString(R.string.tab_session_restore),
                                    host.getString(R.string.tab_session_delete)},
                                    (dd, action) -> {
                                        if (action == 0) {
                                            restoreNamedSession(session);
                                        } else {
                                            sessions.remove(session);
                                            sessionStore().saveNamedSessions(sessions);
                                        }
                                    })
                            .show();
                })
                .show();
    }

    /**
     * Appends a saved session's tabs lazily (pendingUrl, loaded on first
     * select; hibernation still caps live WebViews). Respects MAX_TABS.
     */
    void restoreNamedSession(@NonNull TabSession.NamedSession session) {
        int added = 0;
        for (TabSession.Entry entry : session.entries) {
            if (host.tabs.size() >= MainActivity.MAX_TABS) {
                break;
            }
            WebView wv = host.webViewFactory.createWebView(false);
            Tab tab = new Tab(wv);
            tab.profileId = BrowserProfiles.activeId(host);
            tab.profileBound = isBoundToProfile(wv, tab.profileId);
            tab.url = entry.url == null ? "" : entry.url;
            tab.pageHost = host.extractDomain(tab.url);
            tab.title = entry.title == null || entry.title.isEmpty()
                    ? host.getString(R.string.new_tab) : entry.title;
            tab.start = entry.start || tab.url.isEmpty();
            tab.groupId = groupById(entry.groupId) != null ? entry.groupId : null;
            tab.pinned = entry.pinned;
            tab.sniffer = host.createSniffer(tab);
            host.tabs.add(tab);
            host.webViewFactory.installScriptlets(tab);
            host.webContainer.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            wv.setVisibility(View.GONE);
            if (entry.desktop) {
                tab.desktopSite = true;
                tab.mobileUserAgent = wv.getSettings().getUserAgentString();
                wv.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
            }
            if (!tab.start && !tab.url.isEmpty()) {
                tab.pendingUrl = tab.url; // lazy: loads on first select
            }
            added++;
        }
        rebuildTabStrip();
        refreshTabOverview();
        Toast.makeText(host, added < session.entries.size()
                        ? host.getString(R.string.tab_limit)
                        : host.getString(R.string.tab_session_restored),
                Toast.LENGTH_SHORT).show();
    }

    void refreshTabOverview() {
        if (tabOverviewAdapter != null) {
            tabOverviewAdapter.notifyDataSetChanged();
        }
        updateTabOverviewHeader();
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()
                && tabSwitcherDialog.getWindow() != null) {
            View content = tabSwitcherDialog.getWindow().getDecorView();
            populateGroupChips(content);
        }
        scheduleSessionSave();
    }

    void populateGroupChips(@NonNull View root) {
        LinearLayout row = root.findViewById(R.id.tabGroupChips);
        if (row == null) {
            return;
        }
        row.removeAllViews();
        row.setVisibility(groups().isEmpty() ? View.GONE : View.VISIBLE);
        float density = host.getResources().getDisplayMetrics().density;
        for (TabSession.Group group : groups()) {
            int count = 0;
            for (Tab tab : host.tabs) {
                if (!tab.incognito && group.id.equals(tab.groupId)) {
                    count++;
                }
            }
            TextView chip = new TextView(host);
            chip.setText((group.collapsed ? "▸ " : "▾ ") + group.name + " (" + count + ")");
            chip.setTextColor(0xFFFFFFFF);
            chip.setTextSize(13f);
            chip.setPadding((int) (14 * density), (int) (8 * density),
                    (int) (14 * density), (int) (8 * density));
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(group.color);
            bg.setCornerRadius(20 * density);
            chip.setBackground(bg);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginEnd((int) (8 * density));
            chip.setLayoutParams(params);
            chip.setOnClickListener(v -> {
                group.collapsed = !group.collapsed;
                refreshTabOverview();
            });
            chip.setOnLongClickListener(v -> {
                showGroupOptions(group);
                return true;
            });
            row.addView(chip);
        }
    }

    void promptNewGroup(@Nullable Tab assign) {
        android.widget.EditText input = new android.widget.EditText(host);
        input.setHint(R.string.tab_group_name);
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_group_new)
                .setView(input)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = host.getString(R.string.tab_group_new);
                    }
                    TabSession.Group group = new TabSession.Group(
                            "g" + System.currentTimeMillis(), name,
                            TabSession.nextColor(groups()), false);
                    groups().add(group);
                    if (assign != null && !assign.incognito) {
                        assign.groupId = group.id;
                    }
                    refreshTabOverview();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void chooseGroupForTab(@NonNull Tab tab) {
        List<String> labels = new ArrayList<>();
        for (TabSession.Group group : groups()) {
            labels.add(group.name);
        }
        labels.add(host.getString(R.string.tab_group_new));
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_group_add)
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    if (which == groups().size()) {
                        promptNewGroup(tab);
                    } else {
                        tab.groupId = groups().get(which).id;
                        refreshTabOverview();
                    }
                })
                .show();
    }

    void showGroupOptions(@NonNull TabSession.Group group) {
        CharSequence[] items = {
                host.getString(R.string.tab_group_rename),
                host.getString(R.string.tab_group_color),
                host.getString(R.string.tab_group_close_all),
                host.getString(R.string.tab_group_delete)};
        new AlertDialog.Builder(host)
                .setTitle(group.name)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        android.widget.EditText input = new android.widget.EditText(host);
                        input.setText(group.name);
                        input.setSingleLine(true);
                        new AlertDialog.Builder(host)
                                .setTitle(R.string.tab_group_rename)
                                .setView(input)
                                .setPositiveButton(R.string.save, (dd, ww) -> {
                                    String name = input.getText().toString().trim();
                                    if (!name.isEmpty()) {
                                        group.name = name;
                                    }
                                    refreshTabOverview();
                                })
                                .setNegativeButton(R.string.cancel, null)
                                .show();
                    } else if (which == 1) {
                        int colorIndex = 0;
                        for (int i = 0; i < TabSession.GROUP_COLORS.length; i++) {
                            if (TabSession.GROUP_COLORS[i] == group.color) {
                                colorIndex = i;
                            }
                        }
                        group.color = TabSession.GROUP_COLORS[
                                (colorIndex + 1) % TabSession.GROUP_COLORS.length];
                        refreshTabOverview();
                    } else if (which == 2) {
                        closeGroupTabs(group);
                    } else {
                        new AlertDialog.Builder(host)
                                .setTitle(R.string.tab_group_delete)
                                .setMessage(R.string.tab_group_delete_confirm)
                                .setPositiveButton(R.string.delete, (dd, ww) -> {
                                    for (Tab tab : host.tabs) {
                                        if (group.id.equals(tab.groupId)) {
                                            tab.groupId = null;
                                        }
                                    }
                                    groups().remove(group);
                                    refreshTabOverview();
                                })
                                .setNegativeButton(R.string.cancel, null)
                                .show();
                    }
                })
                .show();
    }

    void closeGroupTabs(@NonNull TabSession.Group group) {
        List<Tab> closing = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (!tab.incognito && group.id.equals(tab.groupId)) {
                closing.add(tab);
            }
        }
        if (closing.isEmpty()) {
            return;
        }
        Tab active = host.getActiveTab();
        boolean activeClosing = closing.contains(active);
        for (Tab tab : closing) {
            recordRecentlyClosed(tab);
            host.tabs.remove(tab);
            releaseTab(tab);
        }
        if (host.tabs.isEmpty()) {
            host.activeTabIndex = -1;
            rebuildTabStrip();
            addStartTab(true);
        } else if (activeClosing) {
            host.activeTabIndex = -1;
            rebuildTabStrip();
            selectTab(0);
        } else {
            host.activeTabIndex = host.tabs.indexOf(active);
            rebuildTabStrip();
        }
        refreshTabOverview();
        // Undo reopens the group tabs from recently-closed data.
        Snackbar.make(host.findViewById(android.R.id.content),
                        R.string.tab_closed, Snackbar.LENGTH_LONG)
                .setAction(R.string.undo, v -> {
                    for (Tab tab : closing) {
                        if (host.tabs.size() < MainActivity.MAX_TABS && tab.url != null
                                && !tab.url.isEmpty()) {
                            Tab reopened = addTab(tab.url, false);
                            if (reopened != null) {
                                reopened.groupId = group.id;
                            }
                        }
                    }
                    refreshTabOverview();
                })
                .show();
    }

    void showRecentlyClosed() {
        List<TabSession.Closed> closed = sessionStore().recentlyClosed();
        if (closed.isEmpty()) {
            Toast.makeText(host, R.string.tab_recently_closed_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] labels = new CharSequence[closed.size() + 1];
        for (int i = 0; i < closed.size(); i++) {
            TabSession.Closed entry = closed.get(i);
            labels[i] = entry.title == null || entry.title.isEmpty() ? entry.url : entry.title;
        }
        labels[closed.size()] = host.getString(R.string.tab_recently_closed_clear);
        new AlertDialog.Builder(host)
                .setTitle(R.string.tab_recently_closed)
                .setItems(labels, (d, which) -> {
                    if (which == closed.size()) {
                        sessionStore().clearRecentlyClosed();
                        return;
                    }
                    if (tabSwitcherDialog != null) {
                        tabSwitcherDialog.dismiss();
                    }
                    if (addTab(closed.get(which).url, true) == null) {
                        Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    void showTabActions(@NonNull final Tab tab) {
        if (tabSwitcherDialog == null || !tabSwitcherDialog.isShowing()) {
            return;
        }
        if (!host.tabs.contains(tab)) {
            return;
        }
        if (tabActionSheet != null && tabActionSheet.isShowing()) {
            tabActionSheet.dismiss();
        }
        final AppCompatDialog sheet = new AppCompatDialog(
                host, R.style.Theme_MTBrowser_TabActionSheet);
        tabActionSheet = sheet;
        View content = sheet.getLayoutInflater().inflate(R.layout.dialog_tab_actions, null);
        ImageView favicon = content.findViewById(R.id.tabActionFavicon);
        TextView titleView = content.findViewById(R.id.tabActionTitle);
        TextView domainView = content.findViewById(R.id.tabActionDomain);
        LinearLayout actionList = content.findViewById(R.id.tabActionList);

        bindTabFavicon(favicon, tab);
        titleView.setText(tabOverviewTitle(tab));
        domainView.setText(tabOverviewDomain(tab));
        final boolean hasUrl = !tab.start && tab.url != null && !tab.url.trim().isEmpty();

        addTabAction(sheet, actionList, R.drawable.ic_lucide_duplicate,
                R.string.tab_action_duplicate, false, v -> {
                    sheet.dismiss();
                    duplicateTabFromOverview(tab);
                });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_share,
                R.string.tab_action_share, false, v -> {
                    sheet.dismiss();
                    if (hasUrl) {
                        host.shareText(tab.url);
                    } else {
                        Toast.makeText(host, R.string.tab_no_link, Toast.LENGTH_SHORT).show();
                    }
                });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_copy,
                R.string.tab_action_copy_url, false, v -> {
                    sheet.dismiss();
                    if (hasUrl) {
                        host.copyToClipboard(tab.url);
                    } else {
                        Toast.makeText(host, R.string.tab_no_link, Toast.LENGTH_SHORT).show();
                    }
                });
        if (!tab.incognito) {
            addTabAction(sheet, actionList, R.drawable.ic_lucide_folder,
                    tab.groupId == null ? R.string.tab_group_add : R.string.tab_group_remove,
                    false, v -> {
                        sheet.dismiss();
                        if (tab.groupId == null) {
                            chooseGroupForTab(tab);
                        } else {
                            tab.groupId = null;
                            scheduleSessionSave();
                            refreshTabOverview();
                        }
                    });
        }
        if (!tab.incognito) {
            addTabAction(sheet, actionList, R.drawable.ic_lucide_pin,
                    tab.pinned ? R.string.tab_unpin : R.string.tab_pin, false, v -> {
                        sheet.dismiss();
                        togglePin(tab);
                    });
            addTabAction(sheet, actionList, R.drawable.ic_lucide_folder,
                    R.string.tab_move_group, false, v -> {
                        sheet.dismiss();
                        chooseGroupForTabs(java.util.Collections.singletonList(tab));
                    });
        }
        addTabAction(sheet, actionList, R.drawable.ic_check_white,
                R.string.tab_select, false, v -> {
            sheet.dismiss();
            enterSelectionMode(tab);
        });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_close_others,
                R.string.tab_action_close_others, true, v -> {
                    sheet.dismiss();
                    closeOtherTabsFromOverview(tab);
                });

        sheet.setContentView(content);
        sheet.setCancelable(true);
        sheet.setCanceledOnTouchOutside(true);
        final int baseTop = content.getPaddingTop();
        final int baseBottom = content.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            // Keep the sheet card colour behind the navigation bar, rows above it.
            v.setPadding(bars.left, baseTop, bars.right, baseBottom + bars.bottom);
            return insets;
        });
        sheet.setOnDismissListener(d -> {
            if (tabActionSheet == sheet) {
                tabActionSheet = null;
            }
        });

        Window window = sheet.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.BOTTOM);
            WindowCompat.setDecorFitsSystemWindows(window, false);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.dimAmount = 0.6f;
            window.setAttributes(lp);
        }
        sheet.show();
    }

    void addTabAction(@NonNull AppCompatDialog sheet, @NonNull LinearLayout list,
                              int iconRes, int labelRes, boolean danger,
                              @NonNull View.OnClickListener click) {
        View row = sheet.getLayoutInflater().inflate(R.layout.item_tab_action, list, false);
        ImageView icon = row.findViewById(R.id.tabActionIcon);
        TextView label = row.findViewById(R.id.tabActionLabel);
        icon.setImageResource(iconRes);
        icon.setColorFilter(host.getColor(danger
                ? R.color.tab_switcher_danger : R.color.tab_switcher_icon));
        label.setText(labelRes);
        if (danger) {
            label.setTextColor(host.getColor(R.color.tab_switcher_danger_text));
        }
        row.setOnClickListener(click);
        list.addView(row);
    }

    void bindTabFavicon(@NonNull ImageView target, @NonNull Tab tab) {
        String url = tab.url == null ? "" : tab.url;
        if (tab.start || url.isEmpty()) {
            target.setTag(R.id.favicon_tag, null);
            target.setImageResource(R.drawable.ic_tab_fallback_globe);
            return;
        }
        if (host.faviconLoader != null) {
            host.faviconLoader.load(url, target, R.drawable.ic_tab_fallback_globe);
        } else {
            target.setTag(R.id.favicon_tag, null);
            target.setImageResource(R.drawable.ic_tab_fallback_globe);
        }
    }

    @NonNull
    String tabOverviewTitle(@NonNull Tab tab) {
        String title = tab.title == null ? "" : tab.title.trim();
        if (title.isEmpty() || title.startsWith("http://") || title.startsWith("https://")) {
            String domain = host.extractDomain(tab.url);
            if (!domain.isEmpty()) {
                title = domain;
            }
        }
        if (title.isEmpty()) {
            title = tab.start ? host.getString(R.string.new_tab) : host.getString(R.string.tab_start_page);
        }
        return title;
    }

    @NonNull
    String tabOverviewDomain(@NonNull Tab tab) {
        if (tab.start || tab.url == null || tab.url.trim().isEmpty()) {
            return host.getString(R.string.tab_start_page);
        }
        String domain = host.extractDomain(tab.url);
        return domain.isEmpty() ? tab.url.trim() : domain;
    }

    /**
     * Two-column card grid bound live to the existing {@link MainActivity#tabs}
     * list, with a Pinned section header when pinned tabs are visible.
     */
    private final class TabOverviewAdapter
            extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private static final int TYPE_HEADER = 0;
        private static final int TYPE_TAB = 1;
        private final AppCompatDialog dialog;

        TabOverviewAdapter(@NonNull AppCompatDialog dialog) {
            this.dialog = dialog;
        }

        /** Rows: section-header strings interleaved with tabs. */
        @NonNull
        List<Object> rows() {
            List<Tab> visible = visibleTabs();
            List<Object> rows = new ArrayList<>();
            boolean hasPinned = false;
            boolean hasRest = false;
            for (Tab tab : visible) {
                if (tab.pinned && !tab.incognito) {
                    hasPinned = true;
                } else {
                    hasRest = true;
                }
            }
            boolean pinnedHeaderAdded = false;
            boolean restHeaderAdded = false;
            for (Tab tab : visible) {
                boolean isPinned = tab.pinned && !tab.incognito;
                if (isPinned && hasPinned && !pinnedHeaderAdded) {
                    rows.add(host.getString(R.string.tab_pinned_section));
                    pinnedHeaderAdded = true;
                }
                if (!isPinned && hasPinned && hasRest && !restHeaderAdded) {
                    rows.add(host.getString(R.string.tab_all_section));
                    restHeaderAdded = true;
                }
                rows.add(tab);
            }
            return rows;
        }

        boolean isHeader(int position) {
            List<Object> rows = rows();
            return position >= 0 && position < rows.size()
                    && rows.get(position) instanceof String;
        }

        @Nullable
        Tab tabAt(int position) {
            List<Object> rows = rows();
            if (position < 0 || position >= rows.size()) {
                return null;
            }
            Object row = rows.get(position);
            return row instanceof Tab ? (Tab) row : null;
        }

        int positionOf(@NonNull Tab tab) {
            List<Object> rows = rows();
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i) == tab) {
                    return i;
                }
            }
            return -1;
        }

        @Override
        public int getItemViewType(int position) {
            return isHeader(position) ? TYPE_HEADER : TYPE_TAB;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent,
                                                          int viewType) {
            if (viewType == TYPE_HEADER) {
                TextView header = new TextView(host);
                float density = host.getResources().getDisplayMetrics().density;
                header.setPadding((int) (14 * density), (int) (10 * density),
                        (int) (14 * density), (int) (4 * density));
                header.setTextSize(13f);
                header.setTypeface(header.getTypeface(),
                        android.graphics.Typeface.BOLD);
                header.setTextColor(host.getColor(R.color.tab_switcher_text_secondary));
                header.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                return new HeaderHolder(header);
            }
            View card = dialog.getLayoutInflater().inflate(R.layout.item_tab, parent, false);
            return new TabCardHolder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder,
                                     int position) {
            Object row = rows().get(position);
            if (holder instanceof HeaderHolder) {
                ((HeaderHolder) holder).label.setText((String) row);
                return;
            }
            Tab tab = (Tab) row;
            ((TabCardHolder) holder).bind(tab,
                    host.tabs.indexOf(tab) == host.activeTabIndex);
        }

        @Override
        public int getItemCount() {
            return rows().size();
        }

        final class HeaderHolder extends RecyclerView.ViewHolder {
            final TextView label;

            HeaderHolder(@NonNull View itemView) {
                super(itemView);
                label = (TextView) itemView;
            }
        }

        final class TabCardHolder extends RecyclerView.ViewHolder {
            final TextView title;
            final TextView domain;
            final ImageView preview;
            final ImageView placeholder;
            final ImageView favicon;
            final View activeDot;
            final View privateIcon;
            final View pinIcon;
            final View selectedCheck;
            final ImageButton close;
            Tab boundTab;

            TabCardHolder(@NonNull View itemView) {
                super(itemView);
                title = itemView.findViewById(R.id.tabTitle);
                domain = itemView.findViewById(R.id.tabDomain);
                preview = itemView.findViewById(R.id.tabPreviewImage);
                placeholder = itemView.findViewById(R.id.tabPreviewPlaceholder);
                favicon = itemView.findViewById(R.id.tabFavicon);
                activeDot = itemView.findViewById(R.id.tabActiveDot);
                privateIcon = itemView.findViewById(R.id.tabPrivateIcon);
                pinIcon = itemView.findViewById(R.id.tabPinIcon);
                selectedCheck = itemView.findViewById(R.id.tabSelectedCheck);
                close = itemView.findViewById(R.id.btnCloseTab);

                itemView.setOnClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null) {
                        return;
                    }
                    if (selectionMode) {
                        toggleSelected(target);
                        return;
                    }
                    int index = host.tabs.indexOf(target);
                    if (index < 0) {
                        return;
                    }
                    // Switching must reuse the existing WebView so page state and scroll survive.
                    dialog.dismiss();
                    selectTab(index);
                });
                itemView.setOnLongClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null || !host.tabs.contains(target)) {
                        return true;
                    }
                    showTabActions(target);
                    return true;
                });
                close.setOnClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null) {
                        return;
                    }
                    int index = host.tabs.indexOf(target);
                    if (index >= 0) {
                        closeTabFromOverview(index);
                    }
                });
            }

            void bind(@NonNull Tab tab, boolean selected) {
                boundTab = tab;
                String titleText = tabOverviewTitle(tab);
                String domainText = tabOverviewDomain(tab);
                title.setText(titleText);
                domain.setText(domainText);
                activeDot.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
                privateIcon.setVisibility(tab.incognito ? View.VISIBLE : View.GONE);
                pinIcon.setVisibility(tab.pinned && !tab.incognito
                        ? View.VISIBLE : View.GONE);
                boolean checked = selectionMode && selectedTabs.contains(tab);
                selectedCheck.setVisibility(checked ? View.VISIBLE : View.GONE);
                close.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
                bindTabFavicon(favicon, tab);

                itemView.setBackgroundResource(selected || checked
                        ? R.drawable.bg_tab_card_active : R.drawable.bg_tab_card);
                itemView.setElevation(host.dp(selected ? 4 : 2));

                String desc = titleText + ", " + domainText;
                if (selected) {
                    desc += ", " + host.getString(R.string.tab_overview_current);
                }
                itemView.setContentDescription(desc);

                if (tab.preview != null) {
                    preview.setImageBitmap(tab.preview);
                    preview.setVisibility(View.VISIBLE);
                    placeholder.setVisibility(View.GONE);
                } else {
                    preview.setImageDrawable(null);
                    preview.setVisibility(View.GONE);
                    placeholder.setVisibility(View.VISIBLE);
                    if (!tab.start && !tab.previewUnavailable && tab.pendingUrl == null
                            && tab.webView != null) {
                        final Tab target = tab;
                        itemView.post(() -> {
                            if (target.webView == null || target.preview != null
                                    || target.start
                                    || target.webView.getProgress() < 100) {
                                return;
                            }
                            if (tabSwitcherDialog == null || !tabSwitcherDialog.isShowing()) {
                                return;
                            }
                            if (!host.tabs.contains(target)) {
                                return;
                            }
                            captureTabPreview(target);
                            if (target.preview != null && tabOverviewAdapter != null) {
                                int index = overviewPositionOf(target);
                                if (index >= 0) {
                                    tabOverviewAdapter.notifyItemChanged(index);
                                }
                            }
                        });
                    }
                }
            }
        }
    }

    /** Horizontal swipe-to-dismiss with a subtle red reveal and X cue. */
    private final class TabSwipeCallback extends ItemTouchHelper.SimpleCallback {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint xPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float radius = host.dp(18);
        private final float inset = host.dp(1);
        private final float xInset = host.dp(28);
        private final float xHalf = host.dp(7);

        TabSwipeCallback() {
            super(0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT);
            xPaint.setStyle(Paint.Style.STROKE);
            xPaint.setStrokeWidth(host.dp(2));
            xPaint.setStrokeCap(Paint.Cap.ROUND);
            xPaint.setColor(0xFFFF7A82);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView recyclerView,
                              @NonNull RecyclerView.ViewHolder viewHolder,
                              @NonNull RecyclerView.ViewHolder target) {
            return false;
        }

        @Override
        public int getSwipeDirs(@NonNull RecyclerView recyclerView,
                                @NonNull RecyclerView.ViewHolder viewHolder) {
            if (selectionMode || tabOverviewAdapter == null
                    || tabOverviewAdapter.isHeader(
                    viewHolder.getBindingAdapterPosition())) {
                return 0;
            }
            return super.getSwipeDirs(recyclerView, viewHolder);
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
            int position = viewHolder.getBindingAdapterPosition();
            if (position == RecyclerView.NO_POSITION || tabOverviewAdapter == null) {
                return;
            }
            Tab tab = tabOverviewAdapter.tabAt(position);
            if (tab != null) {
                closeTabFromOverview(host.tabs.indexOf(tab));
            }
        }

        @Override
        public void onChildDraw(@NonNull Canvas c, @NonNull RecyclerView recyclerView,
                                @NonNull RecyclerView.ViewHolder viewHolder,
                                float dX, float dY, int actionState,
                                boolean isCurrentlyActive) {
            View item = viewHolder.itemView;
            if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0f) {
                float progress = Math.min(1f,
                        Math.abs(dX) / Math.max(1f, item.getWidth() * 0.45f));
                float left = item.getLeft() + inset;
                float top = item.getTop() + inset;
                float right = item.getRight() - inset;
                float bottom = item.getBottom() - inset;
                bgPaint.setColor(Color.argb(Math.round(52 * progress), 255, 90, 99));
                c.drawRoundRect(left, top, right, bottom, radius, radius, bgPaint);
                xPaint.setAlpha(Math.round(235 * progress));
                float cx = dX > 0 ? left + xInset : right - xInset;
                float cy = (top + bottom) / 2f;
                c.drawLine(cx - xHalf, cy - xHalf, cx + xHalf, cy + xHalf, xPaint);
                c.drawLine(cx + xHalf, cy - xHalf, cx - xHalf, cy + xHalf, xPaint);
            }
            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState,
                    isCurrentlyActive);
        }
    }

    void addPrivateTab() {
        if (host.tabs.size() >= MainActivity.MAX_TABS) {
            Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        // Creates the WebView directly on the isolated private profile (when supported)
        // before any settings/client/setup calls.
        Tab tab = addStartTab(true, true);
        if (tab == null) {
            return;
        }
        selectTab(host.tabs.indexOf(tab));
        host.updateIncognitoChip();
        Toast.makeText(host, R.string.private_tab_created, Toast.LENGTH_LONG).show();
    }

    void saveState(@NonNull Bundle outState) {
        // Private tabs are never persisted. WebView state bundles are large,
        // so only the active tab keeps one; others restore by URL lazily.
        java.util.List<Tab> savable = new ArrayList<>();
        for (Tab tab : host.tabs) {
            if (!tab.incognito) {
                savable.add(tab);
            }
        }
        Tab active = host.getActiveTab();
        outState.putInt("tabCount", savable.size());
        outState.putInt("activeTab", Math.max(0, savable.indexOf(active)));
        for (int i = 0; i < savable.size(); i++) {
            Tab tab = savable.get(i);
            if (tab == active && !tab.start && tab.webView != null) {
                Bundle webState = new Bundle();
                tab.webView.saveState(webState);
                outState.putBundle("tabState" + i, webState);
            }
            outState.putString("tabUrl" + i, tab.start ? "" : tab.url);
            outState.putString("tabTitle" + i, tab.title);
            outState.putBoolean("tabStart" + i, tab.start);
            outState.putBoolean("tabDesktop" + i, tab.desktopSite);
            outState.putString("tabGroup" + i, tab.groupId);
            outState.putBoolean("tabPinned" + i, tab.pinned);
        }
    }

    boolean restoreTabs(@Nullable Bundle state) {
        if (state == null) {
            return false;
        }
        int count = Math.min(state.getInt("tabCount", 0), MainActivity.MAX_TABS);
        if (count <= 0) {
            return false;
        }
        int active = Math.max(0, Math.min(state.getInt("activeTab", 0), count - 1));
        for (int i = 0; i < count; i++) {
            String url = state.getString("tabUrl" + i, "");
            String title = state.getString("tabTitle" + i, host.getString(R.string.new_tab));
            boolean start = state.getBoolean("tabStart" + i, url == null || url.isEmpty());
            boolean desktop = state.getBoolean("tabDesktop" + i, false);
            Bundle webState = state.getBundle("tabState" + i);

            WebView wv = host.webViewFactory.createWebView(false);
            Tab tab = new Tab(wv);
            tab.profileId = BrowserProfiles.activeId(host);
            tab.profileBound = isBoundToProfile(wv, tab.profileId);
            tab.url = url == null ? "" : url;
            tab.pageHost = host.extractDomain(tab.url);
            tab.title = title;
            tab.start = start;
            String restoredGroup = state.getString("tabGroup" + i);
            tab.groupId = groupById(restoredGroup) != null ? restoredGroup : null;
            tab.pinned = state.getBoolean("tabPinned" + i, false);
            tab.sniffer = host.createSniffer(tab);
            host.tabs.add(tab);
            host.webViewFactory.installScriptlets(tab);
            host.webContainer.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            wv.setVisibility(View.GONE);
            if (desktop) {
                tab.desktopSite = true;
                tab.mobileUserAgent = wv.getSettings().getUserAgentString();
                wv.getSettings().setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
            }
            if (!start && !tab.url.isEmpty()) {
                if (i == active) {
                    boolean restored = webState != null && wv.restoreState(webState) != null;
                    if (!restored) {
                        wv.loadUrl(tab.url);
                    }
                } else {
                    tab.pendingUrl = tab.url; // lazy: loads on first select
                }
            }
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < host.tabs.size(); i++) {
            host.tabs.get(i).lastUsedAt = now - Math.abs(i - active) * 1000L;
        }
        rebuildTabStrip();
        selectTab(active); // also enforces the live-tab limit
        return true;
    }

}
