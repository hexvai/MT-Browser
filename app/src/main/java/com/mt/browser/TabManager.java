package com.mt.browser;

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

    private static final int MENU_TAB_CLOSE_ALL = 1;
    private static final int TAB_PREVIEW_WIDTH_PX = 280;
    private static final int TAB_PREVIEW_MAX_HEIGHT_PX = 500;

    private final MainActivity host;
    private AppCompatDialog tabSwitcherDialog;
    private AppCompatDialog tabActionSheet;
    private TabOverviewAdapter tabOverviewAdapter;
    private RecyclerView tabOverviewGrid;
    private TextView tabOverviewCount;
    private Snackbar undoSnackbar;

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
        this.host = host;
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
        if (host.adBlocker != null) {
            url = host.adBlocker.cleanUrl(url, null);
        }
        WebView wv = host.webViewFactory.createWebView(false);
        Tab tab = addTabWithWebView(wv, url, foreground, true, false);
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
        }
        if (load && url != null) {
            wv.loadUrl(url);
        }
        return tab;
    }

    void selectTab(int index) {
        if (index < 0 || index >= host.tabs.size()) {
            return;
        }
        Tab previous = host.getActiveTab();
        Tab next = host.tabs.get(index);
        if (previous != null && previous != next && host.tabs.contains(previous)) {
            // Keep a screenshot of the page we are leaving for the tab overview.
            captureTabPreview(previous);
        }
        host.activeTabIndex = index;
        for (int i = 0; i < host.tabs.size(); i++) {
            WebView wv = host.tabs.get(i).webView;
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
        host.updateMediaButton(tab.sniffer == null ? 0 : tab.sniffer.groupedSize());
        host.urlBar.clearFocus();
        host.urlBar.setText(tab.start || tab.url == null ? "" : tab.url);
        host.browserController.updateGoButton();
        host.updateIncognitoChip();
        host.browserController.applyStartScreen(tab);
        host.browserController.updateShieldIcon();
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
        tab.preview = null;
        tab.previewUnavailable = false;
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

    /** Grabs a small software-rendered screenshot of the tab's current viewport. */
    void captureTabPreview(@Nullable Tab tab) {
        if (tab == null || tab.start || tab.previewUnavailable) {
            return;
        }
        WebView wv = tab.webView;
        if (wv == null || tab.pendingUrl != null) {
            return;
        }
        int width = wv.getWidth();
        int height = wv.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        try {
            int outWidth = TAB_PREVIEW_WIDTH_PX;
            int outHeight = Math.max(1, Math.round(outWidth * (height / (float) width)));
            if (outHeight > TAB_PREVIEW_MAX_HEIGHT_PX) {
                outHeight = TAB_PREVIEW_MAX_HEIGHT_PX;
                outWidth = Math.max(1, Math.round(outHeight * (width / (float) height)));
            }
            Bitmap bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(0xFF0A101C);
            canvas.scale(outWidth / (float) width, outHeight / (float) height);
            wv.draw(canvas);
            // Some WebView builds cannot rasterise into a software canvas and leave
            // the backing colour untouched. Treat that as "no preview yet" instead of
            // showing an empty dark rectangle.
            boolean hasContent = false;
            int stepX = Math.max(1, outWidth / 8);
            int stepY = Math.max(1, outHeight / 12);
            for (int y = 2; y < outHeight && !hasContent; y += stepY) {
                for (int x = 2; x < outWidth; x += stepX) {
                    if (bitmap.getPixel(x, y) != 0xFF0A101C) {
                        hasContent = true;
                        break;
                    }
                }
            }
            if (!hasContent) {
                bitmap.recycle();
                return;
            }
            tab.preview = bitmap;
        } catch (Throwable t) {
            tab.previewUnavailable = true;
            android.util.Log.w("MTBrowser", "Tab preview capture failed", t);
        }
    }

    void closeTab(int index) {
        if (index < 0 || index >= host.tabs.size()) {
            return;
        }
        Tab removed = host.tabs.remove(index);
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
        tabOverviewAdapter.notifyItemRemoved(index);
        if (!host.tabs.isEmpty()) {
            tabOverviewAdapter.notifyItemRangeChanged(0, host.tabs.size());
        }
    }

    /** Refreshes one card when its title or URL changes while the overview is open. */
    void refreshTabCard(@Nullable Tab tab) {
        if (tab == null || tabOverviewAdapter == null || tabSwitcherDialog == null
                || !tabSwitcherDialog.isShowing()) {
            return;
        }
        int index = host.tabs.indexOf(tab);
        if (index >= 0) {
            tabOverviewAdapter.notifyItemChanged(index);
        }
    }

    void rebuildTabStrip() {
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

        // Refresh the screenshot of the page currently on screen before covering it.
        captureTabPreview(host.getActiveTab());

        final AppCompatDialog dialog = new AppCompatDialog(
                host, R.style.Theme_MTBrowser_TabSwitcher);
        tabSwitcherDialog = dialog;
        View content = dialog.getLayoutInflater().inflate(R.layout.dialog_tabs, null);
        View overflowBtn = content.findViewById(R.id.tabOverviewOverflow);
        View newTabBtn = content.findViewById(R.id.tabOverviewNewTab);
        RecyclerView grid = content.findViewById(R.id.tabOverviewGrid);
        tabOverviewCount = content.findViewById(R.id.tabOverviewCount);
        tabOverviewGrid = grid;

        grid.setLayoutManager(new GridLayoutManager(host, calculateTabGridSpanCount()));
        grid.setItemAnimator(new DefaultItemAnimator());
        grid.setHasFixedSize(false);
        grid.setClipToPadding(false);
        grid.setClipChildren(false);

        TabOverviewAdapter adapter = new TabOverviewAdapter(dialog);
        tabOverviewAdapter = adapter;
        grid.setAdapter(adapter);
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
            }
            if (tabActionSheet != null && tabActionSheet.isShowing()) {
                tabActionSheet.dismiss();
            }
            host.setBottomNavActive(R.id.navHome);
        });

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
        popup.setForceShowIcon(true);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == MENU_TAB_CLOSE_ALL) {
                confirmCloseAllTabs(overview);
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
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(
                overview.getContext())
                .setTitle(R.string.tab_close_all_title)
                .setMessage(host.getString(R.string.tab_close_all_message, host.tabs.size()))
                .setPositiveButton(R.string.tab_close_all_confirm,
                        (d, which) -> closeAllTabsFromOverview())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void closeAllTabsFromOverview() {
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
        List<Tab> all = new ArrayList<>(host.tabs);
        host.tabs.clear();
        host.activeTabIndex = -1;
        host.webView = null;
        host.mediaSniffer = null;
        for (Tab tab : all) {
            releaseTab(tab);
        }
        rebuildTabStrip();
        addStartTab(true);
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
            tabOverviewAdapter.notifyItemInserted(insertAt);
            tabOverviewAdapter.notifyItemRangeChanged(0, host.tabs.size());
            updateTabOverviewHeader();
            if (tabOverviewGrid != null) {
                tabOverviewGrid.smoothScrollToPosition(insertAt);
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
            int pos = host.tabs.indexOf(copy);
            if (pos >= 0) {
                tabOverviewAdapter.notifyItemInserted(pos);
                updateTabOverviewHeader();
                if (tabOverviewGrid != null) {
                    tabOverviewGrid.smoothScrollToPosition(pos);
                }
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
            if (tab != keep) {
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

    /** Two-column card grid bound live to the existing {@link MainActivity#tabs} list. */
    private final class TabOverviewAdapter extends RecyclerView.Adapter<TabOverviewAdapter.TabCardHolder> {

        private final AppCompatDialog dialog;

        TabOverviewAdapter(@NonNull AppCompatDialog dialog) {
            this.dialog = dialog;
        }

        @NonNull
        @Override
        public TabCardHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View card = dialog.getLayoutInflater().inflate(R.layout.item_tab, parent, false);
            return new TabCardHolder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull TabCardHolder holder, int position) {
            if (position < 0 || position >= host.tabs.size()) {
                return;
            }
            holder.bind(host.tabs.get(position), position == host.activeTabIndex);
        }

        @Override
        public int getItemCount() {
            return host.tabs.size();
        }

        final class TabCardHolder extends RecyclerView.ViewHolder {
            final TextView title;
            final TextView domain;
            final ImageView preview;
            final ImageView placeholder;
            final ImageView favicon;
            final View activeDot;
            final View privateIcon;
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
                close = itemView.findViewById(R.id.btnCloseTab);

                itemView.setOnClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null) {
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
                bindTabFavicon(favicon, tab);

                itemView.setBackgroundResource(selected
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
                                int index = host.tabs.indexOf(target);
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
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
            int position = viewHolder.getBindingAdapterPosition();
            if (position == RecyclerView.NO_POSITION) {
                return;
            }
            closeTabFromOverview(position);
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
            if (tab == active && !tab.start) {
                Bundle webState = new Bundle();
                tab.webView.saveState(webState);
                outState.putBundle("tabState" + i, webState);
            }
            outState.putString("tabUrl" + i, tab.start ? "" : tab.url);
            outState.putString("tabTitle" + i, tab.title);
            outState.putBoolean("tabStart" + i, tab.start);
            outState.putBoolean("tabDesktop" + i, tab.desktopSite);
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
            tab.url = url == null ? "" : url;
            tab.pageHost = host.extractDomain(tab.url);
            tab.title = title;
            tab.start = start;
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
        rebuildTabStrip();
        selectTab(active);
        return true;
    }

}
