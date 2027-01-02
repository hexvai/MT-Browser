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
    private static final String KEY_HTTPS_FIRST = "https_first";
    private static final String KEY_HTTPS_HTTP_HOSTS = "https_http_allowed_hosts";
    private static final String KEY_NATIVE_MEDIA_CAPTURE = "native_media_capture_enabled";
    private static final String KEY_LOCAL_PROXY = "local_proxy_enabled";
    private static final String KEY_NETWORK_INSPECTOR = "network_inspector_enabled";
    /** Hot-path caches so intercept/proxy threads avoid SharedPreferences. */
    private volatile boolean captureFlagsLoaded;
    private volatile boolean nativeMediaCaptureEnabled = true;
    private volatile boolean localProxyEnabled = false;
    private volatile boolean networkInspectorEnabled = true;
    /** Private-tab HTTP exceptions: memory only, never persisted. */
    private final java.util.Set<String> sessionHttpHosts = new java.util.HashSet<>();
    private static final int DEFAULT_SEARCH_ENGINE = 1;
    private static final String SEARCH_URL = "https://duckduckgo.com/?q=";

    private final MainActivity host;
    private SharedPreferences prefs;
    private String prefsProfileId;

    BrowserSettings(@NonNull MainActivity host) {
        // Only store the host here: this object is built during MainActivity's field
        // initialization, before the activity is attached to a base Context. Opening
        // SharedPreferences must wait until first use (after attach) or getSharedPreferences
        // throws a NullPointerException and the app crashes on launch.
        this.host = host;
    }

    SharedPreferences prefs() {
        try {
            // Settings are per browser profile (Phase 2); default keeps legacy name.
            String profileId = BrowserProfiles.activeId(host);
            if (prefs == null || !profileId.equals(prefsProfileId)) {
                prefs = host.getSharedPreferences(
                        BrowserProfiles.prefsName(PREF_BROWSER_SETTINGS, profileId),
                        MainActivity.MODE_PRIVATE);
                prefsProfileId = profileId;
                captureFlagsLoaded = false;
            }
        } catch (RuntimeException ignored) {
            // Activity not attached yet; caller will retry after onCreate.
        }
        return prefs;
    }

    boolean isAcceptCookies() {
        return prefs() == null || prefs().getBoolean(KEY_ACCEPT_COOKIES, true);
    }

    boolean isThirdPartyCookies() {
        return prefs() == null || prefs().getBoolean(KEY_THIRD_PARTY_COOKIES, true);
    }

    void setThirdPartyCookies(boolean value) {
        if (prefs() != null) {
            prefs().edit().putBoolean(KEY_THIRD_PARTY_COOKIES, value).apply();
        }
    }

    boolean isDnt() {
        return prefs() != null && prefs().getBoolean(KEY_DNT, false);
    }

    boolean isClearCookiesOnExit() {
        return prefs() != null && prefs().getBoolean(KEY_CLEAR_COOKIES_ON_EXIT, false);
    }

    /** HTTPS-first is on by default; LAN/local hosts are exempt in HttpsFirst. */
    boolean isHttpsFirstEnabled() {
        return prefs() == null || prefs().getBoolean(KEY_HTTPS_FIRST, true);
    }

    java.util.Set<String> httpAllowedHosts(boolean incognito) {
        java.util.Set<String> hosts = new java.util.HashSet<>(sessionHttpHosts);
        if (!incognito && prefs() != null) {
            hosts.addAll(prefs().getStringSet(KEY_HTTPS_HTTP_HOSTS,
                    java.util.Collections.emptySet()));
        }
        return hosts;
    }

    void allowHttpHost(@NonNull String host, boolean incognito) {
        String key = host.toLowerCase(java.util.Locale.ROOT);
        sessionHttpHosts.add(key);
        if (!incognito && prefs() != null) {
            java.util.Set<String> saved = new java.util.HashSet<>(
                    prefs().getStringSet(KEY_HTTPS_HTTP_HOSTS,
                            java.util.Collections.emptySet()));
            saved.add(key);
            prefs().edit().putStringSet(KEY_HTTPS_HTTP_HOSTS, saved).apply();
        }
    }


    // ---- v1.13 preferences ----
    boolean isRestoreTabsEnabled() {
        return prefs() == null || prefs().getBoolean("restore_tabs", true);
    }
    void setRestoreTabsEnabled(boolean v) { if (prefs()!=null) prefs().edit().putBoolean("restore_tabs", v).apply(); }

    boolean isClipboardSuggestionEnabled() {
        return prefs() == null || prefs().getBoolean("clipboard_suggestion", true);
    }
    void setClipboardSuggestionEnabled(boolean v) { if (prefs()!=null) prefs().edit().putBoolean("clipboard_suggestion", v).apply(); }

    int textZoom() { return prefs()==null?100:Math.max(50,Math.min(200,prefs().getInt("text_zoom",100))); }
    void setTextZoom(int v) { if (prefs()!=null) prefs().edit().putInt("text_zoom",Math.max(50,Math.min(200,v))).apply(); }
    int textZoomForHost(String host) {
        if (prefs()==null||host==null) return textZoom();
        return prefs().getInt("text_zoom_"+host.toLowerCase(java.util.Locale.ROOT), textZoom());
    }
    void setTextZoomForHost(String host,int v) {
        if (prefs()!=null&&host!=null) prefs().edit().putInt("text_zoom_"+host.toLowerCase(java.util.Locale.ROOT),Math.max(50,Math.min(200,v))).apply();
    }

    boolean isForceZoomEnabled() { return prefs()!=null && prefs().getBoolean("force_zoom",false); }
    void setForceZoomEnabled(boolean v) { if (prefs()!=null) prefs().edit().putBoolean("force_zoom",v).apply(); }

    boolean isToolbarTop() { return prefs()!=null && prefs().getBoolean("toolbar_top",false); }
    void setToolbarTop(boolean v) { if (prefs()!=null) prefs().edit().putBoolean("toolbar_top",v).apply(); }

    boolean homeShowLogo() { return prefs()==null||prefs().getBoolean("home_logo",true); }
    boolean homeShowSearch() { return prefs()==null||prefs().getBoolean("home_search",true); }
    boolean homeShowSpeedDial() { return prefs()==null||prefs().getBoolean("home_speeddial",true); }
    void setHomeToggle(String key,boolean v){ if(prefs()!=null) prefs().edit().putBoolean(key,v).apply(); }
    int homeSearchPosition() { return prefs()==null?1:prefs().getInt("home_search_pos",1); } // 0 top 1 center 2 bottom
    void setHomeSearchPosition(int v){ if(prefs()!=null) prefs().edit().putInt("home_search_pos",v).apply(); }
    String homeWallpaper() { return prefs()==null?null:prefs().getString("home_wallpaper",null); }
    void setHomeWallpaper(String v){ if(prefs()!=null){ if(v==null) prefs().edit().remove("home_wallpaper").apply(); else prefs().edit().putString("home_wallpaper",v).apply(); } }

    boolean isUserScriptsEnabled() { return prefs()!=null && prefs().getBoolean("user_scripts",false); }
    void setUserScriptsEnabled(boolean v){ if(prefs()!=null) prefs().edit().putBoolean("user_scripts",v).apply(); }
    boolean userScriptsWarned() { return prefs()!=null && prefs().getBoolean("user_scripts_warned",false); }
    void setUserScriptsWarned(){ if(prefs()!=null) prefs().edit().putBoolean("user_scripts_warned",true).apply(); }

    boolean onboardingShown() { return prefs()!=null && prefs().getBoolean("onboarding_shown",false); }
    /** True when settings from a previous install exist (upgrading user). */
    boolean hasExistingSettings() {
        if (prefs() == null) return false;
        for (String key : prefs().getAll().keySet()) {
            if (!"onboarding_shown".equals(key)) return true;
        }
        return false;
    }
    void setOnboardingShown(){ if(prefs()!=null) prefs().edit().putBoolean("onboarding_shown",true).apply(); }

    /** Custom search engines JSON: [{name,keyword,template}] */
    String customEnginesJson() { return prefs()==null?"[]":prefs().getString("custom_engines","[]"); }
    void setCustomEnginesJson(String json){ if(prefs()!=null) prefs().edit().putString("custom_engines",json).apply(); }
    String defaultCustomEngineKeyword() { return prefs()==null?null:prefs().getString("default_custom_engine",null); }
    void setDefaultCustomEngineKeyword(String k){ if(prefs()!=null){ if(k==null) prefs().edit().remove("default_custom_engine").apply(); else prefs().edit().putString("default_custom_engine",k).apply(); } }

    java.util.Map<String,String> customKeywordTemplates() {
        java.util.Map<String,String> map = new java.util.LinkedHashMap<>();
        try {
            org.json.JSONArray array = new org.json.JSONArray(customEnginesJson());
            for (int i=0;i<array.length();i++) {
                org.json.JSONObject o = array.optJSONObject(i);
                if (o!=null) map.put(o.optString("keyword","").toLowerCase(java.util.Locale.ROOT),
                        o.optString("template",""));
            }
        } catch (Exception ignored) {}
        return map;
    }

    boolean isFloatingMediaEnabled() {
        return prefs() == null || prefs().getBoolean(KEY_FLOATING_MEDIA, true);
    }

    // ---- Independent capture/proxy/inspector settings ----
    private void loadCaptureFlags() {
        synchronized (this) {
            if (captureFlagsLoaded) {
                return;
            }
            SharedPreferences p = prefs();
            if (p == null) {
                return;
            }
            nativeMediaCaptureEnabled = p.getBoolean(KEY_NATIVE_MEDIA_CAPTURE, true);
            localProxyEnabled = p.getBoolean(KEY_LOCAL_PROXY, false);
            networkInspectorEnabled = p.getBoolean(KEY_NETWORK_INSPECTOR, true);
            captureFlagsLoaded = true;
        }
    }

    boolean isNativeMediaCaptureEnabled() {
        loadCaptureFlags();
        return nativeMediaCaptureEnabled;
    }

    void setNativeMediaCaptureEnabled(boolean value) {
        nativeMediaCaptureEnabled = value;
        captureFlagsLoaded = true;
        if (prefs() != null) {
            prefs().edit().putBoolean(KEY_NATIVE_MEDIA_CAPTURE, value).apply();
        }
    }

    boolean isLocalProxyEnabled() {
        loadCaptureFlags();
        return localProxyEnabled;
    }

    void setLocalProxyEnabled(boolean value) {
        localProxyEnabled = value;
        captureFlagsLoaded = true;
        if (prefs() != null) {
            prefs().edit().putBoolean(KEY_LOCAL_PROXY, value).apply();
        }
    }

    boolean isNetworkInspectorEnabled() {
        loadCaptureFlags();
        return networkInspectorEnabled;
    }

    void setNetworkInspectorEnabled(boolean value) {
        networkInspectorEnabled = value;
        captureFlagsLoaded = true;
        if (prefs() != null) {
            prefs().edit().putBoolean(KEY_NETWORK_INSPECTOR, value).apply();
        }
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
        String keywordUrl = SearchEngines.resolveKeyword(value, customKeywordTemplates());
        if (keywordUrl != null) {
            return keywordUrl;
        }
        String customDefault = defaultCustomEngineKeyword();
        if (customDefault != null) {
            String template = customKeywordTemplates().get(
                    customDefault.toLowerCase(java.util.Locale.ROOT));
            if (template != null && SearchEngines.isValidTemplate(template)) {
                return SearchEngines.fill(template, value);
            }
        }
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

        // HTTPS-first.
        com.google.android.material.switchmaterial.SwitchMaterial httpsFirst =
                content.findViewById(R.id.settingsHttpsFirst);
        if (httpsFirst != null) {
            httpsFirst.setChecked(isHttpsFirstEnabled());
            httpsFirst.setOnCheckedChangeListener((button, checked) -> {
                if (prefs() != null) {
                    prefs().edit().putBoolean(KEY_HTTPS_FIRST, checked).apply();
                }
            });
        }

        View sitePermissionsBtn = content.findViewById(R.id.settingsSitePermissionsBtn);
        if (sitePermissionsBtn != null) {
            sitePermissionsBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showSitePermissionsDialog();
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
        View extraContainer = content.findViewById(R.id.settingsExtraContainer);
        if (extraContainer instanceof LinearLayout) {
            host.settingsExtras.populate((LinearLayout) extraContainer, dialog);
        }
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


    /** Saved camera/mic/location decisions per site, with revoke. */
    void showSitePermissionsDialog() {
        android.widget.LinearLayout content = new android.widget.LinearLayout(host);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        content.setPadding(host.dp(16), host.dp(16), host.dp(16), host.dp(16));
        android.widget.EditText search = new android.widget.EditText(host);
        search.setHint(R.string.search_sites_hint);
        search.setSingleLine(true);
        content.addView(search);
        android.widget.ScrollView scroll = new android.widget.ScrollView(host);
        android.widget.LinearLayout list = new android.widget.LinearLayout(host);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(list);
        content.addView(scroll, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, host.dp(360)));
        android.widget.TextView revokeAll = new android.widget.TextView(host);
        revokeAll.setText(R.string.revoke_all);
        revokeAll.setTextSize(15f);
        revokeAll.setPadding(host.dp(8), host.dp(14), host.dp(8), host.dp(8));
        revokeAll.setTextColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorError));
        revokeAll.setClickable(true);
        revokeAll.setFocusable(true);
        content.addView(revokeAll);

        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        dialog.setContentView(content);
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            list.removeAllViews();
            String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            java.util.List<SitePermissions.Site> sites =
                    host.permissionManager.sitePermissions().sites();
            int shown = 0;
            for (SitePermissions.Site site : sites) {
                if (!query.isEmpty() && !site.origin.contains(query)) {
                    continue;
                }
                shown++;
                android.widget.LinearLayout row = new android.widget.LinearLayout(host);
                row.setOrientation(android.widget.LinearLayout.VERTICAL);
                row.setPadding(host.dp(8), host.dp(12), host.dp(8), host.dp(12));
                row.setClickable(true);
                row.setFocusable(true);
                android.widget.TextView name = new android.widget.TextView(host);
                name.setText(site.origin);
                name.setTextSize(16f);
                name.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurface));
                row.addView(name);
                android.widget.TextView states = new android.widget.TextView(host);
                states.setText(permissionSummary(site));
                states.setTextSize(13f);
                states.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                row.addView(states);
                row.setOnClickListener(v -> showSitePermissionEditor(site, render[0]));
                list.addView(row);
            }
            if (shown == 0) {
                android.widget.TextView empty = new android.widget.TextView(host);
                empty.setText(R.string.site_permissions_empty);
                empty.setPadding(host.dp(8), host.dp(20), host.dp(8), host.dp(20));
                empty.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                list.addView(empty);
            }
            revokeAll.setVisibility(sites.isEmpty()
                    ? android.view.View.GONE : android.view.View.VISIBLE);
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                render[0].run();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        revokeAll.setOnClickListener(v -> new AlertDialog.Builder(host)
                .setTitle(R.string.revoke_all)
                .setMessage(R.string.revoke_all_confirm)
                .setPositiveButton(R.string.revoke_all, (d, w) -> {
                    host.permissionManager.sitePermissions().revokeAll();
                    render[0].run();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show());
        render[0].run();
        dialog.show();
    }

    private String permissionSummary(SitePermissions.Site site) {
        StringBuilder out = new StringBuilder();
        int[] labels = {R.string.permission_camera, R.string.permission_microphone,
                R.string.permission_location};
        for (int i = 0; i < SitePermissions.ALL.length; i++) {
            int state = site.state(SitePermissions.ALL[i]);
            if (state == SitePermissions.ASK) {
                continue;
            }
            if (out.length() > 0) {
                out.append(" · ");
            }
            out.append(host.getString(labels[i])).append(": ")
                    .append(host.getString(state == SitePermissions.ALLOW
                            ? R.string.permission_allowed : R.string.permission_blocked));
        }
        return out.toString();
    }

    private void showSitePermissionEditor(SitePermissions.Site site, Runnable refresh) {
        int[] labels = {R.string.permission_camera, R.string.permission_microphone,
                R.string.permission_location};
        String[] rows = new String[4];
        for (int i = 0; i < 3; i++) {
            int state = site.state(SitePermissions.ALL[i]);
            rows[i] = host.getString(labels[i]) + ": " + host.getString(
                    state == SitePermissions.ALLOW ? R.string.permission_allowed
                            : state == SitePermissions.BLOCK
                            ? R.string.permission_blocked : R.string.permission_ask);
        }
        rows[3] = host.getString(R.string.revoke_site);
        new AlertDialog.Builder(host)
                .setTitle(site.origin)
                .setItems(rows, (dialog, which) -> {
                    if (which == 3) {
                        host.permissionManager.sitePermissions().revokeSite(site.origin);
                    } else {
                        int current = site.state(SitePermissions.ALL[which]);
                        int next = current == SitePermissions.ASK
                                ? SitePermissions.ALLOW
                                : current == SitePermissions.ALLOW
                                ? SitePermissions.BLOCK : SitePermissions.ASK;
                        host.permissionManager.sitePermissions().set(site.origin,
                                SitePermissions.ALL[which], next, false);
                    }
                    refresh.run();
                })
                .show();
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
