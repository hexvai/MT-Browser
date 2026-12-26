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

    /** Premium dark glass menu: 4-column cards grouped into primary and utility sections. */
    void showMainMenu() {
        if (host.adBlocker == null) {
            return;
        }
        Tab activeMenuTab = host.getActiveTab();
        boolean browsing = activeMenuTab != null && !activeMenuTab.start && host.webView != null;
        boolean night = host.browserSettings.isNightModeActive();
        boolean snifferOn = activeMenuTab != null && activeMenuTab.sniffer != null
                && activeMenuTab.sniffer.isEnabled();

        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        View content = host.getLayoutInflater().inflate(R.layout.dialog_main_menu, null);
        TextView subtitle = content.findViewById(R.id.menuSubtitle);
        if (subtitle != null) {
            String hostName = browsing ? host.extractDomain(activeMenuTab.url) : "";
            subtitle.setText(hostName == null || hostName.isEmpty()
                    ? host.getString(R.string.menu_subtitle)
                    : host.getString(R.string.menu_subtitle_host, hostName));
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

        // Primary browser actions.
        java.util.List<MenuGlassSpec> primary = new java.util.ArrayList<>();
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
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_bookmark_plus,
                host.getString(R.string.add_bookmark), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.showBookmarkDialog(null);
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
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_languages,
                host.getString(R.string.translate_page), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.translateCurrentPage();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_monitor,
                host.getString(R.string.desktop_site),
                activeMenuTab != null && activeMenuTab.desktopSite, v -> {
            dialog.dismiss(); if (browsing) host.browserController.toggleDesktopSite();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_cast,
                host.getString(R.string.capture_media), snifferOn, v -> {
            Tab tab = host.getActiveTab();
            if (tab != null && tab.sniffer != null) {
                tab.sniffer.setEnabled(!tab.sniffer.isEnabled());
                host.updateMediaButton(tab.sniffer.size());
            }
            dialog.dismiss();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_file_code,
                host.getString(R.string.view_page_source), false, v -> {
            dialog.dismiss(); if (browsing) host.browserController.showPageSourceDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_film,
                host.getString(R.string.view_page_resources), false, v -> {
            dialog.dismiss(); host.browserController.showMediaListDialog();
        }));

        // Utility and settings actions.
        java.util.List<MenuGlassSpec> utility = new java.util.ArrayList<>();
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                adblockLabel(), host.adBlocker.isEnabled(), v -> {
            host.adBlocker.toggle(); host.browserController.updateShieldIcon(); dialog.dismiss();
        }));
        Tab current = host.tabManager.findTab(host.webView);
        String site = current == null ? null : current.pageHost;
        if (browsing && site != null && !site.isEmpty() && host.adBlocker.isEnabled()) {
            boolean allowed = host.adBlocker.isSiteAllowed(site);
            utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                    host.getString(R.string.disable_adblock_site), allowed, v -> {
                host.adBlocker.toggleSiteAllowed(site);
                dialog.dismiss();
                host.webView.reload();
            }));
        }
        if (browsing && current != null && site != null && !site.isEmpty()
                && host.adBlocker.isEnabled() && !host.adBlocker.isSiteAllowed(site)) {
            utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                    host.getString(R.string.block_element), false, v -> {
                dialog.dismiss();
                host.webViewFactory.startElementPicker(current);
            }));
            if (!host.adBlocker.hiddenElements(site).isEmpty()) {
                utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                        host.getString(R.string.reset_hidden_elements), false, v -> {
                    dialog.dismiss();
                    host.adBlocker.clearHiddenElements(site);
                    host.webView.reload();
                }));
            }
        }
        if (browsing && current != null) {
            utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                    host.getString(R.string.block_log), false, v -> {
                dialog.dismiss();
                showBlockLog(current);
            }));
        }
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_list_filter,
                host.getString(R.string.manage_filter_lists), false, v -> {
            dialog.dismiss(); host.browserSettings.showFilterListsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_wrench,
                host.getString(R.string.tools), false, v -> {
            dialog.dismiss(); host.browserSettings.showSettingsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_settings,
                host.getString(R.string.settings_short), false, v -> {
            dialog.dismiss(); host.browserSettings.showSettingsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_search,
                host.getString(R.string.search_engine), false, v -> {
            dialog.dismiss(); host.browserSettings.showSearchEngineDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_palette,
                host.getString(R.string.appearance), false, v -> {
            dialog.dismiss(); host.browserSettings.showAppearanceDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_cookie,
                host.getString(R.string.clear_cookies), false, v -> {
            dialog.dismiss(); host.browserSettings.confirmClearCookies();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_trash,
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

        addGlassMenuSection(container, host.getString(R.string.menu_section_primary),
                primary, compact, wide);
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
                parent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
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
                });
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
            icon.setColorFilter(0xFFFFFFFF);
            label.setTextColor(0xFFF5F8FF);
        } else {
            cell.setBackgroundResource(R.drawable.bg_menu_card);
            iconWrap.setBackgroundResource(purpleAccent
                    ? R.drawable.bg_menu_icon_purple : R.drawable.bg_menu_icon);
            icon.setColorFilter(purpleAccent ? 0xFFC7B7FF : 0xFFAFC6FF);
            label.setTextColor(0xFFDDE5F7);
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




    void showMenuPage(LinearLayout[] pages, TextView[] dotViews, int index) {
        int active = host.resolveThemeColor(com.google.android.material.R.attr.colorOnSurface);
        int inactive = host.resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurfaceVariant);
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            dotViews[i].setTextColor(i == index ? active : inactive);
            dotViews[i].setAlpha(i == index ? 1f : 0.4f);
        }
    }


    void addMenuGridRow(LinearLayout page, View... cells) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (View cell : cells) {
            row.addView(cell, new LinearLayout.LayoutParams(
                    0, host.dp(74), 1f));
        }
        page.addView(row);
    }


    View menuCell(int iconRes, String label, boolean active,
                          View.OnClickListener click) {
        int color = host.resolveThemeColor(active
                ? com.google.android.material.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurface);
        LinearLayout cell = new LinearLayout(host);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(android.view.Gravity.CENTER);
        cell.setPadding(host.dp(2), host.dp(8), host.dp(2), host.dp(8));
        cell.setBackgroundResource(android.R.drawable.list_selector_background);
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setContentDescription(label);
        ImageView icon = new ImageView(host);
        icon.setImageResource(iconRes);
        icon.setColorFilter(color);
        cell.addView(icon, new LinearLayout.LayoutParams(host.dp(24), host.dp(24)));
        TextView text = new TextView(host);
        text.setText(label);
        text.setTextSize(12);
        text.setTextColor(color);
        text.setGravity(android.view.Gravity.CENTER);
        text.setMaxLines(2);
        text.setPadding(0, host.dp(6), 0, 0);
        cell.addView(text);
        cell.setOnClickListener(click);
        return cell;
    }


    void addMenuSection(@NonNull LinearLayout container, int titleRes) {
        View section = host.getLayoutInflater().inflate(R.layout.menu_section, container, false);
        TextView title = section.findViewById(R.id.menuSectionTitle);
        title.setText(titleRes);
        container.addView(section);
    }


    /** Four primary actions pinned to the top of the menu. */
    void addQuickActions(@NonNull LinearLayout container,
                                 @NonNull BottomSheetDialog dialog) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(4));
        container.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addQuickAction(row, R.drawable.ic_new_tab, host.getString(R.string.new_tab), v -> {
            dialog.dismiss();
            if (host.tabManager.addStartTab(true) == null) {
                Toast.makeText(host, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        });
        addQuickAction(row, R.drawable.ic_switch_incognito,
                host.getString(R.string.private_tab_short), v -> {
            dialog.dismiss();
            host.tabManager.addPrivateTab();
        });
        addQuickAction(row, R.drawable.ic_history, host.getString(R.string.history), v -> {
            dialog.dismiss();
            host.browserController.showHistoryDialog();
        });
        addQuickAction(row, R.drawable.ic_download, host.getString(R.string.downloads), v -> {
            dialog.dismiss();
            host.openDownloads();
        });
    }


    void addQuickAction(@NonNull LinearLayout row, int iconRes, @NonNull String label,
                                @NonNull View.OnClickListener click) {
        View tile = host.getLayoutInflater().inflate(R.layout.menu_quick_action, row, false);
        ImageView icon = tile.findViewById(R.id.quickActionIcon);
        icon.setImageResource(iconRes);
        TextView text = tile.findViewById(R.id.quickActionLabel);
        text.setText(label);
        tile.setOnClickListener(click);
        row.addView(tile);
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
}
