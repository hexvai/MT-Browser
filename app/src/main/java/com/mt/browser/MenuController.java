package com.mt.browser;

import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the browser's main menu sheet: menu spec model, glass card layout and the
 * primary/utility action lists, delegating feature actions back to the activity.
 */
final class MenuController {

    private final MainActivity host;

    MenuController(@NonNull MainActivity host) {
        this.host = host;
    }

    /** Glass menu (light and dark palettes via menu_* colors): 4-column cards grouped into primary and utility sections. */
    void showMainMenu() {
        if (host.adBlocker == null) {
            return;
        }
        Tab activeMenuTab = host.getActiveTab();
        boolean browsing = activeMenuTab != null && !activeMenuTab.start && host.webView != null;
        boolean night = host.browserSettings.isNightModeActive();
        boolean stealth = StealthMode.isEnabled();
        boolean snifferOn = !stealth && activeMenuTab != null
                && activeMenuTab.sniffer != null
                && activeMenuTab.sniffer.isEnabled();

        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        View content = host.getLayoutInflater().inflate(R.layout.dialog_main_menu, null);
        TextView subtitle = content.findViewById(R.id.menuSubtitle);
        if (subtitle != null) {
            // Host only; no generic subtitle clutter on the start page.
            String hostName = browsing ? host.extractDomain(activeMenuTab.url) : "";
            if (hostName == null || hostName.isEmpty()) {
                subtitle.setVisibility(View.GONE);
            } else {
                subtitle.setText(hostName);
            }
        }
        View closeBtn = content.findViewById(R.id.menuClose);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }

        android.util.DisplayMetrics metrics = host.getResources().getDisplayMetrics();
        float widthDp = metrics.widthPixels / metrics.density;
        boolean compact = widthDp < 360f;
        boolean wide = widthDp >= 480f;

        android.widget.ScrollView scroll = content.findViewById(R.id.menuScroll);
        LinearLayout container = content.findViewById(R.id.menuContainer);

        // Browse: everyday navigation. Tools/Privacy stay separate from browsing.
        java.util.List<MenuGlassSpec> primary = new java.util.ArrayList<>();
        java.util.List<MenuGlassSpec> tools = new java.util.ArrayList<>();
        java.util.List<MenuGlassSpec> privacy = new java.util.ArrayList<>();
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_moon,
                host.getString(R.string.night_mode), night, v -> {
            host.browserSettings.setThemeMode(night ? 1 : 2);
            dialog.dismiss();
            host.browserSettings.applyThemeMode();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_bookmark,
                host.getString(R.string.bookmarks), false, v -> {
            dialog.dismiss(); host.browserController.showBookmarksDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_history,
                host.getString(R.string.history), false, v -> {
            dialog.dismiss(); host.browserController.showHistoryDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_download,
                host.getString(R.string.downloads), false, v -> {
            dialog.dismiss(); host.openDownloads();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_ghost,
                host.getString(R.string.incognito_mode),
                activeMenuTab != null && activeMenuTab.incognito, v -> {
            dialog.dismiss(); host.tabManager.addPrivateTab();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_square_plus,
                host.getString(R.string.new_tab), false, v -> {
            dialog.dismiss();
            if (host.tabManager.addStartTab(true) == null) {
                Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_layers,
                host.getString(R.string.tabs), false, v -> {
            dialog.dismiss(); host.tabManager.showTabsDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_share,
                host.getString(R.string.share), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.shareCurrentPage();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_text_search,
                host.getString(R.string.find_in_page), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.showFindInPageDialog();
        }));
        boolean translated = activeMenuTab != null && activeMenuTab.translated;
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_languages,
                host.getString(translated
                        ? R.string.translate_show_original
                        : R.string.translate_page), translated, v -> {
            dialog.dismiss(); if (browsing) host.browserController.translateCurrentPage();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_languages,
                host.getString(R.string.translate_selection), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.translateSelection();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_monitor,
                host.getString(R.string.desktop_site),
                activeMenuTab != null && activeMenuTab.desktopSite, v -> {
            dialog.dismiss(); if (browsing) host.browserController.toggleDesktopSite();
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_cast,
                host.getString(R.string.capture_media), snifferOn, v -> {
            dialog.dismiss();
            if (StealthMode.isEnabled()) {
                Toast.makeText(host, R.string.stealth_capture_disabled,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            Tab tab = host.getActiveTab();
            if (tab != null && tab.sniffer != null) {
                tab.captureEnabled = !tab.sniffer.isEnabled();
                tab.sniffer.setEnabled(tab.captureEnabled);
                host.updateMediaButton(host.mediaCountForTab(tab));
            }
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_file_code,
                host.getString(R.string.view_page_source), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.showDevTools(
                    NetworkInspectorController.Section.SOURCE);
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_film,
                host.getString(R.string.view_page_resources), false, v -> {
            dialog.dismiss(); host.browserController.showDevTools(
                    NetworkInspectorController.Section.MEDIA);
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_list,
                host.getString(R.string.page_resources), false, v -> {
            dialog.dismiss(); host.browserController.showPageResources();
        }));

        // Utility and settings actions.
        java.util.List<MenuGlassSpec> utility = new java.util.ArrayList<>();
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                adblockLabel(), host.adBlocker.isEnabled(), v -> {
            dialog.dismiss();
            showShieldDialog(browsing);
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_settings,
                host.getString(R.string.settings_short), false, v -> {
            dialog.dismiss(); host.browserSettings.showSettingsDialog();
        }));
        BrowserProfiles.Profile activeProfile =
                BrowserProfiles.byId(host, BrowserProfiles.activeId(host));
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_ghost,
                host.getString(R.string.profiles) + ": "
                        + (activeProfile == null ? "" : activeProfile.name),
                false, v -> {
            dialog.dismiss(); host.profileController.show();
        }));
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                host.getString(R.string.privacy_dashboard), false, v -> {
            dialog.dismiss(); host.privacyDashboard.show();
        }));
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_ghost,
                host.getString(R.string.stealth_mode), stealth, v -> {
            dialog.dismiss();
            host.setStealthMode(!StealthMode.isEnabled());
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_file_code,
                host.getString(R.string.userscripts), false, v -> {
            dialog.dismiss(); host.userscriptManager.show();
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_book_open,
                host.getString(R.string.reader_saved), false, v -> {
            dialog.dismiss(); host.browserController.showSavedArticles();
        }));
        tools.add(new MenuGlassSpec(R.drawable.ic_lucide_globe,
                host.getString(R.string.web_apps), false, v -> {
            dialog.dismiss(); host.browserController.showWebApps();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_search,
                host.getString(R.string.search_engine), false, v -> {
            dialog.dismiss(); host.browserSettings.showSearchEngineDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_palette,
                host.getString(R.string.appearance), false, v -> {
            dialog.dismiss(); host.browserSettings.showAppearanceDialog();
        }));
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_cookie,
                host.getString(R.string.clear_cookies), false, v -> {
            dialog.dismiss(); host.browserSettings.confirmClearCookies();
        }));
        privacy.add(new MenuGlassSpec(R.drawable.ic_lucide_trash,
                host.getString(R.string.clear_browsing_data), false, v -> {
            dialog.dismiss(); host.browserSettings.showClearBrowsingDataDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_info,
                host.getString(R.string.about_browser), false, v -> {
            dialog.dismiss(); host.browserSettings.showAboutDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_power,
                host.getString(R.string.exit_browser), false, v -> {
            dialog.dismiss(); host.confirmExit();
        }));

        // Page controls, always in the same place at the top. Hidden on the home
        // screen, where Reload/Add bookmark would be no-ops.
        if (browsing) {
            java.util.List<MenuGlassSpec> page = new java.util.ArrayList<>();
            page.add(new MenuGlassSpec(R.drawable.ic_back,
                    host.getString(R.string.menu_back), false, v -> {
                dialog.dismiss(); if (host.btnBack != null) host.btnBack.performClick();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_forward,
                    host.getString(R.string.menu_forward), false, v -> {
                dialog.dismiss(); if (host.btnForward != null) host.btnForward.performClick();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_reload,
                    host.getString(R.string.menu_reload), false, v -> {
                dialog.dismiss(); if (browsing) host.webView.reload();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_lucide_book_open,
                    host.getString(R.string.reader_mode), false, v -> {
                dialog.dismiss(); if (browsing) host.browserController.openReaderMode();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_lucide_file_down,
                    host.getString(R.string.save_as_pdf), false, v -> {
                dialog.dismiss(); if (browsing) host.browserController.savePageAsPdf();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_lucide_camera,
                    host.getString(R.string.full_page_screenshot), false, v -> {
                dialog.dismiss(); if (browsing) host.browserController.fullPageScreenshot();
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_lucide_bookmark_plus,
                    host.getString(R.string.add_bookmark), false, v -> {
                dialog.dismiss(); if (browsing) host.browserController.showBookmarkDialog(null);
            }));
            page.add(new MenuGlassSpec(R.drawable.ic_lucide_activity,
                    host.getString(R.string.network_inspector), false, v -> {
                dialog.dismiss(); host.browserController.showNetworkInspector();
            }));
            if (activeMenuTab.webAppId != null) {
                page.add(new MenuGlassSpec(R.drawable.ic_lucide_globe,
                        host.getString(R.string.webapp_exit), true, v -> {
                    dialog.dismiss();
                    host.webAppController.exitWebApp(activeMenuTab);
                }));
            } else {
                page.add(new MenuGlassSpec(R.drawable.ic_lucide_globe,
                        host.getString(R.string.webapp_install),
                        activeMenuTab.manifestUrl != null, v -> {
                    dialog.dismiss(); host.browserController.installWebApp();
                }));
            }
            addGlassMenuSection(container, host.getString(R.string.menu_section_page),
                    page, compact, wide);
        }

        addGlassMenuSection(container, host.getString(R.string.menu_section_primary),
                primary, compact, wide);
        addGlassMenuSection(container, host.getString(R.string.menu_section_tools),
                tools, compact, wide);
        addGlassMenuSection(container, host.getString(R.string.menu_section_privacy),
                privacy, compact, wide);
        addGlassMenuSection(container, host.getString(R.string.menu_section_utility),
                utility, compact, wide);

        dialog.setContentView(content);
        dialog.show();
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) {
            sheet.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
        com.google.android.material.bottomsheet.BottomSheetBehavior<FrameLayout> behavior =
                dialog.getBehavior();
        behavior.setSkipCollapsed(true);
        behavior.setState(
                com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        if (scroll != null) {
            scroll.post(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                View sheetView = dialog.findViewById(
                        com.google.android.material.R.id.design_bottom_sheet);
                if (sheetView == null || !(sheetView.getParent() instanceof View)) {
                    return;
                }
                View parent = (View) sheetView.getParent();
                host.fitSheetScrollHeight(dialog, content, scroll);
                final int[] lastSize = {parent.getWidth(), parent.getHeight()};
                View.OnLayoutChangeListener layoutListener =
                        (v, l, t, r, b, ol, ot, or, ob) -> {
                    int newWidth = r - l;
                    int newHeight = b - t;
                    if (newWidth == lastSize[0] && newHeight == lastSize[1]) {
                        return;
                    }
                    lastSize[0] = newWidth;
                    lastSize[1] = newHeight;
                    if (!dialog.isShowing()) {
                        return;
                    }
                    scroll.post(() -> host.fitSheetScrollHeight(dialog, content, scroll));
                        };
                parent.addOnLayoutChangeListener(layoutListener);
                // Do not leak a listener (capturing dialog/host) per menu open.
                dialog.setOnDismissListener(
                        d -> parent.removeOnLayoutChangeListener(layoutListener));
            });
        }
    }


    static final class MenuGlassSpec {
        final int iconRes;
        final String label;
        final boolean active;
        final View.OnClickListener click;

        MenuGlassSpec(int iconRes, String label, boolean active, View.OnClickListener click) {
            this.iconRes = iconRes;
            this.label = label;
            this.active = active;
            this.click = click;
        }
    }

    void addGlassMenuSection(@NonNull LinearLayout container, @NonNull String title,
                                     @NonNull java.util.List<MenuGlassSpec> specs,
                                     boolean compact, boolean wide) {
        View header = host.getLayoutInflater().inflate(R.layout.item_menu_section, container, false);
        TextView titleView = header.findViewById(R.id.menuSectionTitle);
        titleView.setText(title);
        container.addView(header);

        LinearLayout grid = new LinearLayout(host);
        grid.setOrientation(LinearLayout.VERTICAL);
        int hPad = host.dp(compact ? 8 : 16);
        grid.setPadding(hPad, 0, hPad, host.dp(4));
        container.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int cardMinHeight = host.dp(wide ? 96 : compact ? 82 : 88);
        int margin = host.dp(compact ? 2 : 4);
        for (int i = 0; i < specs.size(); i += 4) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.setMinimumHeight(cardMinHeight + margin * 2);
            for (int j = 0; j < 4; j++) {
                int idx = i + j;
                LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                cellParams.setMargins(margin, margin, margin, margin);
                if (idx < specs.size()) {
                    View cell = host.getLayoutInflater().inflate(
                            R.layout.item_menu_glass_card, row, false);
                    cell.setMinimumHeight(cardMinHeight);
                    bindGlassMenuCell(cell, specs.get(idx), idx % 2 == 1, compact, wide);
                    row.addView(cell, cellParams);
                } else {
                    row.addView(new View(host), cellParams);
                }
            }
            // Wrap content so taller labels (large fonts / narrow screens) are never clipped.
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }


    void bindGlassMenuCell(@NonNull View cell, @NonNull MenuGlassSpec spec,
                                   boolean purpleAccent, boolean compact, boolean wide) {
        FrameLayout iconWrap = cell.findViewById(R.id.menuCardIconWrap);
        ImageView icon = cell.findViewById(R.id.menuCardIcon);
        TextView label = cell.findViewById(R.id.menuCardLabel);
        icon.setImageResource(spec.iconRes);
        label.setText(spec.label);
        cell.setContentDescription(spec.label);

        if (spec.active) {
            cell.setBackgroundResource(R.drawable.bg_menu_card_active);
            iconWrap.setBackgroundResource(R.drawable.bg_menu_icon_active);
            icon.setColorFilter(ContextCompat.getColor(host, R.color.menu_icon_tint_active));
            label.setTextColor(ContextCompat.getColor(host, R.color.menu_label_active));
        } else {
            cell.setBackgroundResource(R.drawable.bg_menu_card);
            iconWrap.setBackgroundResource(purpleAccent
                    ? R.drawable.bg_menu_icon_purple : R.drawable.bg_menu_icon);
            icon.setColorFilter(ContextCompat.getColor(host, purpleAccent
                    ? R.color.menu_icon_tint_purple : R.color.menu_icon_tint));
            label.setTextColor(ContextCompat.getColor(host, R.color.menu_label));
        }

        if (compact) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f);
            label.setPadding(host.dp(1), 0, host.dp(1), 0);
            FrameLayout.LayoutParams iconParams =
                    (FrameLayout.LayoutParams) icon.getLayoutParams();
            iconParams.width = host.dp(18);
            iconParams.height = host.dp(18);
            icon.setLayoutParams(iconParams);
            ViewGroup.LayoutParams wrapParams = iconWrap.getLayoutParams();
            wrapParams.width = host.dp(36);
            wrapParams.height = host.dp(36);
            iconWrap.setLayoutParams(wrapParams);
            LinearLayout.LayoutParams labelParams =
                    (LinearLayout.LayoutParams) label.getLayoutParams();
            labelParams.topMargin = host.dp(6);
            label.setLayoutParams(labelParams);
        } else if (wide) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        }

        cell.setOnClickListener(spec.click);
    }




    /** "Ad blocking", plus how many requests were blocked on the open page. */
    private String adblockLabel() {
        String label = host.getString(R.string.adblock);
        Tab tab = host.tabManager.findTab(host.webView);
        int count = tab == null ? 0 : tab.blocked.get();
        return host.adBlocker.isEnabled() && count > 0 ? label + " (" + count + ")" : label;
    }

    /** Lists what was blocked on the page. Tapping an entry offers to allow its host. */
    private void showBlockLog(Tab tab) {
        String[] urls = tab.blockedUrls();
        com.google.android.material.dialog.MaterialAlertDialogBuilder log =
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(host)
                        .setTitle(R.string.block_log)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setNeutralButton(R.string.clear_allowed,
                                (d, which) -> host.adBlocker.clearAllowedHosts());
        if (urls.length == 0) {
            log.setMessage(R.string.block_log_empty);
        } else {
            log.setItems(urls, (d, which) -> {
                String blockedHost = android.net.Uri.parse(urls[which]).getHost();
                if (blockedHost == null) {
                    return;
                }
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(host)
                        .setTitle(blockedHost)
                        .setMessage(R.string.allow_host_question)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (confirm, button) -> {
                            host.adBlocker.allowHost(blockedHost);
                            // Give the background rebuild a moment before reloading.
                            host.webView.postDelayed(() -> host.webView.reload(), 1500);
                        })
                        .show();
            });
        }
        log.show();
    }

    /** Every ad-blocking control on one screen. */
    private void showShieldDialog(boolean browsing) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        boolean on = host.adBlocker.isEnabled();
        labels.add(host.getString(on ? R.string.shield_turn_off : R.string.shield_turn_on));
        actions.add(() -> {
            host.adBlocker.toggle();
            host.browserController.updateShieldIcon();
        });
        Tab tab = host.tabManager.findTab(host.webView);
        String site = tab == null ? null : tab.pageHost;
        if (browsing && on && site != null && !site.isEmpty()) {
            boolean allowed = host.adBlocker.isSiteAllowed(site);
            labels.add(host.getString(allowed
                    ? R.string.shield_enable_site : R.string.disable_adblock_site));
            actions.add(() -> {
                host.adBlocker.toggleSiteAllowed(site);
                host.browserController.updateShieldIcon();
                host.webView.reload();
            });
            if (!allowed) {
                labels.add(host.getString(R.string.block_element));
                actions.add(() -> host.webViewFactory.startElementPicker(tab));
                if (!host.adBlocker.hiddenElements(site).isEmpty()) {
                    labels.add(host.getString(R.string.reset_hidden_elements));
                    actions.add(() -> {
                        host.adBlocker.clearHiddenElements(site);
                        host.webView.reload();
                    });
                }
            }
        }
        if (browsing && tab != null) {
            labels.add(host.getString(R.string.block_log));
            actions.add(() -> showBlockLog(tab));
        }
        if (browsing) {
            labels.add(host.getString(R.string.website_data));
            actions.add(() -> host.showWebsiteData());
        }
        labels.add(host.getString(R.string.manage_filter_lists));
        actions.add(() -> host.browserSettings.showFilterListsDialog());
        labels.add(host.getString(R.string.privacy_dashboard));
        actions.add(() -> host.privacyDashboard.show());
        labels.add(host.getString(R.string.statistics));
        actions.add(() -> host.settingsExtras.showStatisticsDialog());

        StatsStore stats = StatsStore.get(host);
        int pageBlocked = tab == null ? 0 : tab.blocked.get();
        String statsLine = host.getString(R.string.stats_blocked_today, stats.todayBlocked())
                + " · " + host.getString(R.string.stats_blocked_all, stats.lifetimeBlocked())
                + " · ~" + BlockStats.formatBytes(stats.lifetimeBytes())
                + " (" + pageBlocked + " on this page)";
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(host)
                .setTitle(adblockLabel())
                .setMessage(statsLine)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .show();
    }
}
