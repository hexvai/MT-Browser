package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.List;
import java.util.Locale;

/**
 * Owns browser preferences (theme, search engine, cookie/privacy toggles, floating media)
 * and the settings, appearance, filter-list and data-clearing UI.
 */
final class BrowserSettings {

    private static final String PREF_BROWSER_SETTINGS = "browser_settings";
    private static final String KEY_SEARCH_ENGINE = "search_engine";
    private static final String KEY_ACCEPT_COOKIES = "accept_cookies";
    private static final String KEY_THIRD_PARTY_COOKIES = "third_party_cookies";
    private static final String KEY_DNT = "dnt";
    private static final String KEY_CLEAR_COOKIES_ON_EXIT = "clear_cookies_on_exit";
    private static final String KEY_FLOATING_MEDIA = "floating_media_enabled";
    private static final String KEY_THEME_MODE = "theme_mode";
    private static final int DEFAULT_SEARCH_ENGINE = 1;
    private static final String SEARCH_URL = "https://duckduckgo.com/?q=";

    private final MainActivity host;
    private SharedPreferences prefs;

    BrowserSettings(@NonNull MainActivity host) {
        // Only store the host here: this object is built during MainActivity's field
        // initialization, before the activity is attached to a base Context. Opening
        // SharedPreferences must wait until first use (after attach) or getSharedPreferences
        // throws a NullPointerException and the app crashes on launch.
        this.host = host;
    }

    SharedPreferences prefs() {
        if (prefs == null) {
            try {
                prefs = host.getSharedPreferences(PREF_BROWSER_SETTINGS,
                        MainActivity.MODE_PRIVATE);
            } catch (RuntimeException ignored) {
                // Activity not attached yet; caller will retry after onCreate.
            }
        }
        return prefs;
    }

    boolean isAcceptCookies() {
        return prefs() == null || prefs().getBoolean(KEY_ACCEPT_COOKIES, true);
    }

    boolean isThirdPartyCookies() {
        return prefs() == null || prefs().getBoolean(KEY_THIRD_PARTY_COOKIES, true);
    }

    boolean isDnt() {
        return prefs() != null && prefs().getBoolean(KEY_DNT, false);
    }

    boolean isClearCookiesOnExit() {
        return prefs() != null && prefs().getBoolean(KEY_CLEAR_COOKIES_ON_EXIT, false);
    }

    boolean isFloatingMediaEnabled() {
        return prefs() == null || prefs().getBoolean(KEY_FLOATING_MEDIA, true);
    }

    int searchEngine() {
        return prefs() == null ? DEFAULT_SEARCH_ENGINE
                : prefs().getInt(KEY_SEARCH_ENGINE, DEFAULT_SEARCH_ENGINE);
    }

    String searchEngineName() {
        int engine = searchEngine();
        return engine == 1 ? "Google" : engine == 2 ? "Bing" : "DuckDuckGo";
    }

    String searchUrlFor(@NonNull String value) {
        int engine = searchEngine();
        String searchUrl = engine == 1
                ? "https://www.google.com/search?q="
                : engine == 2 ? "https://www.bing.com/search?q=" : SEARCH_URL;
        try {
            return searchUrl + URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return searchUrl + value;
        }
    }

    int themeMode() {
        return prefs() == null ? 0 : prefs().getInt(KEY_THEME_MODE, 0);
    }

    void setThemeMode(int mode) {
        if (prefs() != null) {
            prefs().edit().putInt(KEY_THEME_MODE, mode).apply();
        }
    }

    // ------------------------------------------------------------------
    // Preference-backed feature getters used by the activity
    // ------------------------------------------------------------------



    // ------------------------------------------------------------------
    // Settings / filter-list UI (moved from MainActivity)
    // ------------------------------------------------------------------

    /** Settings: ad blocking, blocked hosts, filter lists, and browsing data. */
    void showSettingsDialog() {
        if (host.adBlocker == null) {
            return;
        }
        View content = host.getLayoutInflater().inflate(R.layout.dialog_settings, null);
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        dialog.setContentView(content);

        // AdBlock switch
        com.google.android.material.switchmaterial.SwitchMaterial toggle =
                content.findViewById(R.id.settingsAdblock);
        toggle.setChecked(host.adBlocker.isEnabled());
        toggle.setOnCheckedChangeListener((button, checked) -> {
            host.adBlocker.setEnabled(checked);
        });

        // Blocked-host input.
        final com.google.android.material.textfield.TextInputLayout hostInputLayout =
                content.findViewById(R.id.settingsHostInputLayout);
        final com.google.android.material.textfield.TextInputEditText hostInput =
                content.findViewById(R.id.settingsHostInput);
        final LinearLayout hostContainer = content.findViewById(R.id.settingsHostContainer);
        fillHostRows(hostContainer);

        if (hostInputLayout != null) {
            hostInputLayout.setEndIconOnClickListener(v -> {
                String value = hostInput.getText() == null ? ""
                        : hostInput.getText().toString().trim().toLowerCase(Locale.ROOT);
                if (!isValidHost(value)) {
                    Toast.makeText(host, R.string.invalid_host, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (host.adBlocker.addCustomHost(value)) {
                    hostInput.setText("");
                    fillHostRows(hostContainer);
                    Toast.makeText(host, R.string.host_added, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(host, R.string.host_exists, Toast.LENGTH_SHORT).show();
                }
            });
        }

        // Filter list management entry.
        TextView filterSummary = content.findViewById(R.id.settingsFilterSummary);
        updateFilterSummary(filterSummary);
        View manageFilters = content.findViewById(R.id.settingsFilterListsBtn);
        if (manageFilters != null) {
            manageFilters.setOnClickListener(v -> {
                dialog.dismiss();
                showFilterListsDialog();
            });
        }

        // Blocking strength preset.
        TextView presetSummary = content.findViewById(R.id.settingsFilterPresetSummary);
        updateFilterPresetSummary(presetSummary);
        View presetBtn = content.findViewById(R.id.settingsFilterPresetBtn);
        if (presetBtn != null) {
            presetBtn.setOnClickListener(v ->
                    showFilterPresetDialog(presetSummary, filterSummary));
        }

        View downloadsBtn = content.findViewById(R.id.settingsDownloadsBtn);
        if (downloadsBtn != null) {
            downloadsBtn.setOnClickListener(v -> {
                dialog.dismiss();
                host.openDownloads();
            });
        }

        // Cookies & site data.
        com.google.android.material.switchmaterial.SwitchMaterial acceptCookies =
                content.findViewById(R.id.settingsAcceptCookies);
        com.google.android.material.switchmaterial.SwitchMaterial thirdParty =
                content.findViewById(R.id.settingsThirdPartyCookies);
        com.google.android.material.switchmaterial.SwitchMaterial dnt =
                content.findViewById(R.id.settingsDnt);
        com.google.android.material.switchmaterial.SwitchMaterial clearOnExit =
                content.findViewById(R.id.settingsClearCookiesOnExit);
        TextView cookieSummary = content.findViewById(R.id.settingsCookieSummary);

        if (acceptCookies != null) {
            acceptCookies.setChecked(isAcceptCookies());
            acceptCookies.setOnCheckedChangeListener((button, checked) -> {
                prefs().edit().putBoolean(KEY_ACCEPT_COOKIES, checked).apply();
                host.applyCookieSettings();
                host.updateCookieSummary(cookieSummary);
            });
        }
        if (thirdParty != null) {
            thirdParty.setChecked(isThirdPartyCookies());
            thirdParty.setOnCheckedChangeListener((button, checked) -> {
                prefs().edit().putBoolean(KEY_THIRD_PARTY_COOKIES, checked).apply();
                host.applyCookieSettings();
            });
        }
        if (dnt != null) {
            dnt.setChecked(isDnt());
            dnt.setOnCheckedChangeListener((button, checked) ->
                    prefs().edit().putBoolean(KEY_DNT, checked).apply());
        }
        if (clearOnExit != null) {
            clearOnExit.setChecked(isClearCookiesOnExit());
            clearOnExit.setOnCheckedChangeListener((button, checked) ->
                    prefs().edit().putBoolean(KEY_CLEAR_COOKIES_ON_EXIT, checked).apply());
        }
        host.updateCookieSummary(cookieSummary);
        View siteCookiesBtn = content.findViewById(R.id.settingsSiteCookiesBtn);
        if (siteCookiesBtn != null) {
            siteCookiesBtn.setOnClickListener(v -> {
                dialog.dismiss();
                host.showSiteCookiesDialog();
            });
        }

        // Floating media button.
        com.google.android.material.switchmaterial.SwitchMaterial floating =
                content.findViewById(R.id.settingsFloatingMedia);
        if (floating != null) {
            floating.setChecked(isFloatingMediaEnabled());
            floating.setOnCheckedChangeListener((button, checked) -> {
                prefs().edit().putBoolean(KEY_FLOATING_MEDIA, checked).apply();
                host.updateFloatingMediaVisibility();
            });
        }

        // Download connections.
        TextView connectionsSummary =
                content.findViewById(R.id.settingsDownloadConnectionsSummary);
        updateDownloadConnectionsSummary(connectionsSummary);
        View connectionsBtn = content.findViewById(R.id.settingsDownloadConnectionsBtn);
        if (connectionsBtn != null) {
            connectionsBtn.setOnClickListener(v -> showDownloadConnectionsDialog(connectionsSummary));
        }
        View clearDownloadsBtn =
                content.findViewById(R.id.settingsClearCompletedDownloadsBtn);
        if (clearDownloadsBtn != null) {
            clearDownloadsBtn.setOnClickListener(v -> {
                FastDownloadManager.get(host).clearFinished();
                Toast.makeText(host, R.string.clear_completed_downloads_done,
                        Toast.LENGTH_SHORT).show();
            });
        }

        View closeBtn = content.findViewById(R.id.settingsCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }
        setupSettingsButtons(content, dialog);
        dialog.show();
    }

    boolean isNightModeActive() {
        int mode = prefs() == null ? 0 : prefs().getInt(KEY_THEME_MODE, 0);
        if (mode == 2) {
            return true;
        }
        if (mode == 1) {
            return false;
        }
        int ui = host.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return ui == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    void showSearchEngineDialog() {
        String[] engines = {"DuckDuckGo", "Google", "Bing"};
        int selected = searchEngine();
        final int clamped = Math.max(0, Math.min(selected, engines.length - 1));
        new AlertDialog.Builder(host)
                .setTitle(R.string.search_engine)
                .setSingleChoiceItems(engines, clamped, (dialog, which) -> {
                    prefs().edit().putInt(KEY_SEARCH_ENGINE, which).apply();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void applyThemeMode() {
        int mode = prefs() == null ? 0 : prefs().getInt(KEY_THEME_MODE, 0);
        int nightMode = mode == 1 ? AppCompatDelegate.MODE_NIGHT_NO
                : mode == 2 ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        AppCompatDelegate.setDefaultNightMode(nightMode);
    }

    void showAppearanceDialog() {
        String[] options = {host.getString(R.string.theme_system),
                host.getString(R.string.theme_light), host.getString(R.string.theme_dark)};
        int selected = prefs().getInt(KEY_THEME_MODE, 0);
        new AlertDialog.Builder(host)
                .setTitle(R.string.appearance)
                .setSingleChoiceItems(options, selected, (dialog, which) -> {
                    prefs().edit().putInt(KEY_THEME_MODE, which).apply();
                    dialog.dismiss();
                    applyThemeMode();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void showClearBrowsingDataDialog() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.clear_browsing_data)
                .setMessage(R.string.clear_history_confirm)
                .setPositiveButton(R.string.clear, (dialog, which) -> {
                    host.historyStore.clearAll(success -> {
                        if (!success) {
                            android.util.Log.e("MTBrowser", "Clearing browsing history failed");
                        }
                    });
                    clearCache();
                    WebStorage.getInstance().deleteAllData();
                    // Isolated private profile gets the same clear-browsing-data wipe.
                    host.clearIncognitoProfileData();
                    for (Tab tab : host.tabs) {
                        if (tab.webView != null) {
                            tab.webView.clearHistory();
                            tab.webView.clearFormData();
                        }
                    }
                    CookieManager.getInstance().removeAllCookies(cleared -> {
                        CookieManager.getInstance().flush();
                        host.runOnUiThread(() -> Toast.makeText(host,
                                R.string.cookies_cleared, Toast.LENGTH_SHORT).show());
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void showAboutDialog() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.about_browser)
                .setMessage(host.getString(R.string.app_name) + " · " + BuildConfig.VERSION_NAME)
                .setPositiveButton(R.string.close, null)
                .show();
    }

    void updateFilterSummary(@Nullable TextView summary) {
        if (summary == null || host.adBlocker == null) {
            return;
        }
        summary.setText(host.getString(R.string.filter_lists_summary,
                host.adBlocker.getFilterSources().size(), formatBytes(host.adBlocker.getFilterCacheSize())));
    }

    void updateFilterPresetSummary(@Nullable TextView summary) {
        if (summary == null || host.adBlocker == null) {
            return;
        }
        summary.setText(host.getString(R.string.filter_preset_summary,
                filterPresetLabel(host.adBlocker.getFilterPreset())));
    }

    @NonNull
    String filterPresetLabel(@Nullable String preset) {
        if (FilterListLoader.PRESET_LIGHT.equals(preset)) {
            return host.getString(R.string.filter_preset_light);
        }
        if (FilterListLoader.PRESET_STRICT.equals(preset)) {
            return host.getString(R.string.filter_preset_strict);
        }
        return host.getString(R.string.filter_preset_standard);
    }

    /** Chooses how many built-in filter lists are active. */
    void showFilterPresetDialog(@Nullable TextView presetSummary,
                                        @Nullable TextView filterSummary) {
        if (host.adBlocker == null) {
            return;
        }
        final String[] values = {
                FilterListLoader.PRESET_LIGHT,
                FilterListLoader.PRESET_STANDARD,
                FilterListLoader.PRESET_STRICT
        };
        final String[] labels = {
                host.getString(R.string.filter_preset_light),
                host.getString(R.string.filter_preset_standard),
                host.getString(R.string.filter_preset_strict)
        };
        final String[] descriptions = {
                host.getString(R.string.filter_preset_light_desc),
                host.getString(R.string.filter_preset_standard_desc),
                host.getString(R.string.filter_preset_strict_desc)
        };
        String[] options = new String[values.length];
        int checked = 1;
        String current = host.adBlocker.getFilterPreset();
        for (int i = 0; i < values.length; i++) {
            options[i] = host.getString(R.string.filter_preset_option, labels[i], descriptions[i]);
            if (values[i].equals(current)) {
                checked = i;
            }
        }

        new AlertDialog.Builder(host)
                .setTitle(R.string.filter_strength)
                .setSingleChoiceItems(options, checked, (dialog, which) -> {
                    host.adBlocker.setFilterPreset(values[which]);
                    updateFilterPresetSummary(presetSummary);
                    updateFilterSummary(filterSummary);
                    Toast.makeText(host,
                            host.getString(R.string.filter_preset_changed, labels[which]),
                            Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    @NonNull
    static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** Screen for adding, removing, and refreshing ad-block filter list URLs. */
    void showFilterListsDialog() {
        if (host.adBlocker == null) {
            return;
        }
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        View content = host.getLayoutInflater().inflate(R.layout.dialog_filter_lists, null);
        dialog.setContentView(content);

        LinearLayout list = content.findViewById(R.id.filterSourceList);
        TextView summary = content.findViewById(R.id.filterSummary);
        TextView count = content.findViewById(R.id.filterListCount);
        TextView updateAll = content.findViewById(R.id.filterUpdateAll);
        TextView restoreDefaults = content.findViewById(R.id.filterRestoreDefaults);
        ProgressBar progress = content.findViewById(R.id.filterUpdateProgress);
        TextInputLayout inputLayout = content.findViewById(R.id.filterSourceInputLayout);
        TextInputEditText input = content.findViewById(R.id.filterSourceInput);

        renderFilterSources(dialog, list, summary, count);

        View closeBtn = content.findViewById(R.id.filterCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }

        inputLayout.setEndIconOnClickListener(v -> {
            String value = input.getText() == null ? "" : input.getText().toString().trim();
            String lower = value.toLowerCase(Locale.ROOT);
            Uri parsed = Uri.parse(value);
            if (!lower.startsWith("https://") || parsed.getHost() == null
                    || parsed.getUserInfo() != null) {
                Toast.makeText(host, R.string.invalid_host, Toast.LENGTH_SHORT).show();
                return;
            }
            if (host.adBlocker.addFilterSource(value)) {
                input.setText("");
                renderFilterSources(dialog, list, summary, count);
                Toast.makeText(host, R.string.source_added, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(host, R.string.source_exists, Toast.LENGTH_SHORT).show();
            }
        });

        updateAll.setOnClickListener(v -> {
            progress.setVisibility(View.VISIBLE);
            updateAll.setEnabled(false);
            restoreDefaults.setEnabled(false);
            host.adBlocker.refreshAllFilters((updated, failed) -> host.runOnUiThread(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                progress.setVisibility(View.GONE);
                updateAll.setEnabled(true);
                restoreDefaults.setEnabled(true);
                renderFilterSources(dialog, list, summary, count);
                Toast.makeText(host, failed > 0
                                ? host.getString(R.string.filter_update_partial, updated, failed)
                                : host.getString(R.string.filter_updated_count, updated),
                        Toast.LENGTH_SHORT).show();
            }));
        });

        restoreDefaults.setOnClickListener(v -> {
            host.adBlocker.restoreDefaultSources();
            renderFilterSources(dialog, list, summary, count);
            Toast.makeText(host, R.string.defaults_restored, Toast.LENGTH_SHORT).show();
        });

        dialog.show();
    }

    void renderFilterSources(@NonNull BottomSheetDialog dialog,
                                     @NonNull LinearLayout container,
                                     @NonNull TextView summary,
                                     @NonNull TextView count) {
        container.removeAllViews();
        List<String> sources = host.adBlocker.getFilterSources();
        String summaryText = host.getString(R.string.filter_lists_summary,
                sources.size(), formatBytes(host.adBlocker.getFilterCacheSize()));
        summary.setText(summaryText);
        count.setText(summaryText);

        if (sources.isEmpty()) {
            TextView empty = new TextView(host);
            empty.setText(R.string.filter_empty);
            empty.setTextColor(host.getColor(R.color.mt_on_surface_variant));
            empty.setTextSize(13f);
            empty.setPadding(host.dp(12), host.dp(16), host.dp(12), host.dp(16));
            container.addView(empty);
            return;
        }

        for (final String source : sources) {
            View row = host.getLayoutInflater().inflate(R.layout.item_filter_source, container, false);
            TextView urlView = row.findViewById(R.id.filterSourceUrl);
            TextView statusView = row.findViewById(R.id.filterSourceStatus);
            ImageButton update = row.findViewById(R.id.filterSourceUpdate);
            ImageButton remove = row.findViewById(R.id.filterSourceRemove);

            urlView.setText(source);
            statusView.setText(describeFilterSource(source));

            update.setOnClickListener(v -> {
                statusView.setText(R.string.filter_updating);
                update.setEnabled(false);
                host.adBlocker.refreshFilterSource(source, (updated, failed) -> host.runOnUiThread(() -> {
                    if (!dialog.isShowing()) {
                        return;
                    }
                    renderFilterSources(dialog, container, summary, count);
                    Toast.makeText(host, failed > 0
                                    ? host.getString(R.string.filter_update_partial, updated, failed)
                                    : host.getString(R.string.filter_updated_count, updated),
                            Toast.LENGTH_SHORT).show();
                }));
            });

            remove.setOnClickListener(v -> {
                host.adBlocker.removeFilterSource(source);
                renderFilterSources(dialog, container, summary, count);
                Toast.makeText(host, R.string.filter_source_removed, Toast.LENGTH_SHORT).show();
            });

            container.addView(row);
        }
    }

    @NonNull
    String describeFilterSource(@NonNull String source) {
        StringBuilder status = new StringBuilder();
        if (host.adBlocker.isDefaultSource(source)) {
            status.append(host.getString(R.string.filter_builtin)).append(" \u2022 ");
        }
        long updated = host.adBlocker.getSourceLastUpdated(source);
        if (host.adBlocker.isSourceCached(source) && updated > 0) {
            status.append(host.getString(R.string.filter_status_updated, relativeTime(updated)));
        } else {
            status.append(host.getString(R.string.filter_status_not_cached));
        }
        return status.toString();
    }

    @NonNull
    String relativeTime(long timestamp) {
        long diff = Math.max(0, System.currentTimeMillis() - timestamp);
        if (diff < 60_000L) {
            return host.getString(R.string.time_just_now);
        }
        if (diff < 3_600_000L) {
            return host.getString(R.string.time_minutes_ago, diff / 60_000L);
        }
        if (diff < 86_400_000L) {
            return host.getString(R.string.time_hours_ago, diff / 3_600_000L);
        }
        return host.getString(R.string.time_days_ago, diff / 86_400_000L);
    }

    /** Wires the history and browsing-data actions inside the settings sheet. */
    void setupSettingsButtons(@NonNull View content, @NonNull BottomSheetDialog dialog) {
        View historyBtn = content.findViewById(R.id.settingsHistoryBtn);
        if (historyBtn != null) {
            historyBtn.setOnClickListener(v -> {
                dialog.dismiss();
                host.browserController.showHistoryDialog();
            });
        }

        View clearHistoryBtn = content.findViewById(R.id.settingsClearHistoryBtn);
        if (clearHistoryBtn != null) {
            clearHistoryBtn.setOnClickListener(v -> {
                dialog.dismiss();
                host.browserController.showClearHistoryRangeDialog(null);
            });
        }

        View clearCacheBtn = content.findViewById(R.id.settingsClearCacheBtn);
        if (clearCacheBtn != null) {
            clearCacheBtn.setOnClickListener(v -> clearCache());
        }

        View clearCookiesBtn = content.findViewById(R.id.settingsClearCookiesBtn);
        if (clearCookiesBtn != null) {
            clearCookiesBtn.setOnClickListener(v -> confirmClearCookies());
        }
    }

    void clearCache() {
        boolean any = false;
        for (Tab tab : host.tabs) {
            if (tab.webView != null) {
                tab.webView.clearCache(true);
                any = true;
            }
        }
        if (any) {
            Toast.makeText(host, R.string.cache_cleared, Toast.LENGTH_SHORT).show();
        }
    }

    void confirmClearCookies() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.clear_cookies)
                .setMessage(R.string.clear_cookies_confirm)
                .setPositiveButton(R.string.clear, (dialog, which) ->
                        CookieManager.getInstance().removeAllCookies(value -> host.runOnUiThread(() -> {
                            CookieManager.getInstance().flush();
                            host.clearIncognitoProfileData();
                            Toast.makeText(host, R.string.cookies_cleared,
                                    Toast.LENGTH_SHORT).show();
                        })))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    static boolean isValidHost(@NonNull String value) {
        if (value.isEmpty() || value.length() > 253 || value.contains(" ")
                || value.contains("/") || value.contains(":") || value.startsWith("*")
                || value.startsWith(".") || value.endsWith(".")) {
            return false;
        }
        return value.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");
    }

    void fillHostRows(@NonNull LinearLayout container) {
        container.removeAllViews();
        List<String> hosts = host.adBlocker.getCustomHosts();
        if (hosts.isEmpty()) {
            container.addView(emptySettingRow(R.string.no_custom_hosts));
            return;
        }
        for (final String blockedHost : hosts) {
            container.addView(settingRow(blockedHost, v -> {
                host.adBlocker.removeCustomHost(blockedHost);
                fillHostRows(container);
            }));
        }
    }

    @NonNull
    TextView emptySettingRow(int textRes) {
        TextView view = new TextView(host);
        view.setText(textRes);
        view.setTextSize(13f);
        view.setTextColor(host.getColor(R.color.mt_on_surface_variant));
        view.setPadding(host.dp(4), host.dp(8), host.dp(4), host.dp(8));
        return view;
    }

    @NonNull
    View settingRow(@NonNull String text, @Nullable View.OnClickListener onRemove) {
        View row = host.getLayoutInflater().inflate(R.layout.item_source, null);
        TextView label = row.findViewById(R.id.sourceText);
        label.setText(text);
        View remove = row.findViewById(R.id.btnRemoveSource);
        if (onRemove == null) {
            // Built-in entries stay fixed: show a lock-ish hint instead of a delete button.
            remove.setVisibility(View.GONE);
        } else {
            remove.setVisibility(View.VISIBLE);
            remove.setOnClickListener(onRemove);
        }
        return row;
    }

    void updateDownloadConnectionsSummary(@Nullable TextView summary) {
        if (summary == null) {
            return;
        }
        summary.setText(host.getString(R.string.download_connections_summary,
                FastDownloadManager.get(host).getConnections()));
    }

    void showDownloadConnectionsDialog(@Nullable TextView summary) {
        final int[] values = {4, 8, 12, 16};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = host.getString(R.string.connections_option, values[i]);
        }
        int current = FastDownloadManager.get(host).getConnections();
        int selected = 1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) {
                selected = i;
                break;
            }
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.download_connections)
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    FastDownloadManager.get(host).setConnections(values[which]);
                    updateDownloadConnectionsSummary(summary);
                    dialog.dismiss();
                    Toast.makeText(host,
                            host.getString(R.string.connections_updated, values[which]),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
