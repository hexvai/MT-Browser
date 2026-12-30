package com.mt.browser;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Privacy Dashboard (Phase 2). Reuses the existing AdBlock block events
 * (StatsStore), the current page's PageResourceLog and Website Data cookie
 * logic — no duplicate engine. Every number states what was measured.
 */
final class PrivacyDashboardController {

    private final MainActivity host;

    PrivacyDashboardController(@NonNull MainActivity host) {
        this.host = host; // store only; no Context use before attach
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    private TextView text(String value, float size, boolean muted, boolean bold) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(muted ? UiTokens.mutedColor(night())
                : UiTokens.textColor(night()));
        if (bold) {
            view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        }
        return view;
    }

    private void section(LinearLayout box, String title) {
        TextView view = text(title, 13f, false, true);
        view.setTextColor(UiTokens.devToolsAccent(night()));
        view.setPadding(0, host.dp(16), 0, host.dp(4));
        box.addView(view);
    }

    private void row(LinearLayout box, String title, String subtitle,
                     String actionLabel, View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, host.dp(5), 0, host.dp(5));
        LinearLayout texts = new LinearLayout(host);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 15f, false, false));
        if (subtitle != null && !subtitle.isEmpty()) {
            texts.addView(text(subtitle, UiTokens.TEXT_SMALL, true, false));
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (actionLabel != null) {
            TextView action = text(actionLabel, UiTokens.TEXT_BUTTON, false, false);
            action.setTextColor(UiTokens.devToolsAccent(night()));
            action.setGravity(Gravity.CENTER);
            action.setMinHeight(host.dp(UiTokens.TOUCH_TARGET));
            action.setPadding(host.dp(10), host.dp(8), host.dp(10), host.dp(8));
            action.setOnClickListener(listener);
            row.addView(action);
        }
        box.addView(row);
    }

    void show() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(8));
        ScrollView scroll = new ScrollView(host);
        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(R.string.privacy_dashboard)
                .setView(scroll)
                .setNegativeButton(R.string.done, null)
                .create();
        render(box, dialog);
        dialog.show();
    }

    private void render(LinearLayout box, AlertDialog dialog) {
        box.removeAllViews();
        StatsStore stats = StatsStore.get(host);
        stats.flush();
        Tab tab = host.getActiveTab();
        String site = tab == null ? null : tab.pageHost;
        BrowserProfiles.Profile profile =
                BrowserProfiles.byId(host, BrowserProfiles.activeId(host));

        TextView note = text(host.getString(R.string.privacy_measured_note),
                UiTokens.TEXT_SMALL, true, false);
        box.addView(note);

        // ---- blocked trackers (existing AdBlock events) ----
        section(box, host.getString(R.string.privacy_blocked));
        row(box, host.getString(R.string.stats_blocked_today, stats.todayBlocked()),
                host.getString(R.string.stats_blocked_all, stats.lifetimeBlocked())
                        + " · " + host.getString(R.string.stats_popups,
                                stats.lifetimePopups())
                        + " · ~" + BlockStats.formatBytes(stats.lifetimeBytes())
                        + " " + host.getString(R.string.privacy_estimated),
                null, null);
        if (tab != null && site != null && !site.isEmpty()) {
            row(box, host.getString(R.string.privacy_this_page, tab.blocked.get()),
                    site, null, null);
        }
        List<Map.Entry<String, Long>> top = stats.topHosts(8);
        if (!top.isEmpty()) {
            section(box, host.getString(R.string.privacy_top_domains));
            for (Map.Entry<String, Long> entry : top) {
                row(box, entry.getKey(),
                        host.getString(R.string.privacy_blocked_count, entry.getValue()),
                        null, null);
            }
        }

        // ---- third-party overview for the current page ----
        if (tab != null && site != null && !site.isEmpty()) {
            PrivacyLogic.ThirdPartySummary summary = PrivacyLogic.summarize(
                    site, tab.resources.snapshot(), 8);
            section(box, host.getString(R.string.privacy_third_party));
            row(box, host.getString(R.string.privacy_third_party_summary,
                            summary.thirdParty, summary.total),
                    host.getString(R.string.privacy_third_party_detail,
                            summary.thirdPartyBlocked, summary.thirdPartyAllowed,
                            summary.firstPartyBlocked),
                    null, null);
            for (Map.Entry<String, int[]> entry : summary.topDomains) {
                row(box, entry.getKey(),
                        host.getString(R.string.privacy_allowed_blocked,
                                entry.getValue()[0], entry.getValue()[1]),
                        null, null);
            }
        }

        // ---- cookie overview (counts only, values never shown) ----
        section(box, host.getString(R.string.privacy_cookies));
        Map<String, Integer> cookieCounts = new LinkedHashMap<>();
        if (site != null && !site.isEmpty() && tab != null) {
            String header = host.cookieController.cookieManagerForTab(tab)
                    .getCookie("https://" + site + "/");
            cookieCounts.put(site, PrivacyLogic.cookieCount(header));
        }
        for (String domain : SiteDataLogic.domainsFromUrls(bookmarkUrls(), 12)) {
            if (cookieCounts.containsKey(domain)) {
                continue;
            }
            String header = host.cookieController.cookieManagerForTab(tab)
                    .getCookie("https://" + domain + "/");
            int count = PrivacyLogic.cookieCount(header);
            if (count > 0) {
                cookieCounts.put(domain, count);
            }
        }
        if (cookieCounts.isEmpty()) {
            row(box, host.getString(R.string.privacy_no_cookies), null, null, null);
        } else {
            for (Map.Entry<String, Integer> entry
                    : PrivacyLogic.topCounts(cookieCounts, 8)) {
                row(box, entry.getKey(),
                        host.getString(R.string.privacy_cookie_count, entry.getValue()),
                        null, null);
            }
        }
        row(box, host.getString(R.string.website_data), null,
                host.getString(R.string.open), v -> {
                    dialog.dismiss();
                    host.showWebsiteData();
                });

        // ---- site-specific privacy settings ----
        if (site != null && !site.isEmpty() && host.adBlocker != null) {
            section(box, host.getString(R.string.privacy_site_settings, site));
            boolean allowed = host.adBlocker.isSiteAllowed(site);
            row(box, host.getString(R.string.adblock),
                    host.getString(allowed ? R.string.privacy_site_allowed
                            : R.string.privacy_site_blocking),
                    host.getString(allowed ? R.string.state_on : R.string.state_off),
                    v -> {
                        host.adBlocker.toggleSiteAllowed(site);
                        host.browserController.updateShieldIcon();
                        if (host.webView != null) {
                            host.webView.reload();
                        }
                        render(box, dialog);
                    });
            row(box, host.getString(R.string.privacy_third_party_cookies),
                    host.getString(R.string.privacy_global_setting),
                    host.getString(host.browserSettings.isThirdPartyCookies()
                            ? R.string.state_on : R.string.state_off),
                    v -> {
                        host.browserSettings.setThirdPartyCookies(
                                !host.browserSettings.isThirdPartyCookies());
                        host.applyCookieSettings();
                        render(box, dialog);
                    });
            row(box, host.getString(R.string.privacy_permissions), null,
                    host.getString(R.string.open), v -> {
                        dialog.dismiss();
                        host.browserSettings.showSitePermissionsDialog();
                    });
        }

        // ---- profile + clear shortcuts ----
        section(box, host.getString(R.string.profiles));
        row(box, profile == null ? "" : profile.name,
                BrowserProfiles.isolationNote(IncognitoProfile.isSupported()),
                host.getString(R.string.open), v -> {
                    dialog.dismiss();
                    host.profileController.show();
                });
        section(box, host.getString(R.string.privacy_clear));
        row(box, host.getString(R.string.clear_browsing_data), null,
                host.getString(R.string.clear), v -> {
                    dialog.dismiss();
                    host.browserSettings.showClearBrowsingDataDialog();
                });
        row(box, host.getString(R.string.clear_cookies), null,
                host.getString(R.string.clear), v -> {
                    dialog.dismiss();
                    host.browserSettings.confirmClearCookies();
                });
        row(box, host.getString(R.string.stats_reset), null,
                host.getString(R.string.clear), v -> {
                    stats.reset();
                    Toast.makeText(host, R.string.privacy_stats_reset_done,
                            Toast.LENGTH_SHORT).show();
                    render(box, dialog);
                });
    }

    private List<String> bookmarkUrls() {
        java.util.List<String> urls = new java.util.ArrayList<>();
        if (host.bookmarkStore != null) {
            for (BookmarkStore.Bookmark bookmark : host.bookmarkStore.getAll()) {
                urls.add(bookmark.url);
            }
        }
        return urls;
    }
}
