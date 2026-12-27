package com.mt.browser;

import android.app.role.RoleManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** v1.13 settings rows and dialogs, kept out of BrowserSettings. */
final class SettingsExtras {
    private final MainActivity host;
    private final BrowserSettings settings;

    SettingsExtras(@NonNull MainActivity host) {
        this.host = host;
        this.settings = host.browserSettings;
    }

    // ---- row builders ----
    private TextView label(String text, float size, boolean muted) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(host.resolveThemeColor(muted
                ? com.google.android.material.R.attr.colorOnSurfaceVariant
                : com.google.android.material.R.attr.colorOnSurface));
        return view;
    }

    private LinearLayout rowBase() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(host.dp(56));
        row.setPadding(host.dp(16), host.dp(8), host.dp(16), host.dp(8));
        return row;
    }

    private void addSwitchRow(LinearLayout container, int titleRes, Integer summaryRes,
                              boolean checked, java.util.function.Consumer<Boolean> onChange) {
        LinearLayout row = rowBase();
        LinearLayout texts = new LinearLayout(host);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(label(host.getString(titleRes), 16, false));
        if (summaryRes != null) {
            texts.addView(label(host.getString(summaryRes), 13, true));
        }
        row.addView(texts);
        SwitchMaterial toggle = new SwitchMaterial(host);
        toggle.setChecked(checked);
        toggle.setContentDescription(host.getString(titleRes));
        toggle.setOnCheckedChangeListener((b, v) -> onChange.accept(v));
        row.addView(toggle);
        container.addView(row);
        addDivider(container);
    }

    private void addNavRow(LinearLayout container, int titleRes, String summary,
                           View.OnClickListener click) {
        LinearLayout row = rowBase();
        row.setBackgroundResource(android.R.drawable.list_selector_background);
        row.setClickable(true);
        row.setFocusable(true);
        LinearLayout texts = new LinearLayout(host);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(label(host.getString(titleRes), 16, false));
        if (summary != null && !summary.isEmpty()) {
            texts.addView(label(summary, 13, true));
        }
        row.addView(texts);
        TextView chevron = label("›", 22, true);
        row.addView(chevron);
        row.setOnClickListener(click);
        container.addView(row);
        addDivider(container);
    }

    private void addDivider(LinearLayout container) {
        View divider = new View(host);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        divider.setBackgroundColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorOutlineVariant));
        container.addView(divider);
    }

    private void addSection(LinearLayout container, int titleRes) {
        TextView title = label(host.getString(titleRes), 13, false);
        title.setTextColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorPrimary));
        title.setPadding(host.dp(4), host.dp(20), host.dp(4), host.dp(8));
        container.addView(title);
    }

    /** Appends all v1.13 rows into the settings scroll content. */
    void populate(@NonNull LinearLayout container, @NonNull BottomSheetDialog dialog) {
        addSection(container, R.string.settings_more);
        LinearLayout group = new LinearLayout(host);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackgroundResource(R.drawable.bg_settings_group);
        container.addView(group);

        addSwitchRow(group, R.string.restore_tabs, R.string.restore_tabs_summary,
                settings.isRestoreTabsEnabled(), settings::setRestoreTabsEnabled);
        addSwitchRow(group, R.string.clipboard_suggestion, null,
                settings.isClipboardSuggestionEnabled(),
                settings::setClipboardSuggestionEnabled);
        addNavRow(group, R.string.text_size, settings.textZoom() + "%", v -> {
            dialog.dismiss();
            showTextSizeDialog();
        });
        addSwitchRow(group, R.string.force_zoom, R.string.force_zoom_summary,
                settings.isForceZoomEnabled(), v -> {
                    settings.setForceZoomEnabled(v);
                    if (v && host.webView != null) {
                        host.webView.evaluateJavascript(
                                WebViewFactory.FORCE_ZOOM_JS, null);
                    }
                });
        addNavRow(group, R.string.toolbar_position,
                host.getString(settings.isToolbarTop()
                        ? R.string.toolbar_top : R.string.toolbar_bottom), v -> {
                    new AlertDialog.Builder(host)
                            .setTitle(R.string.toolbar_position)
                            .setSingleChoiceItems(new CharSequence[]{
                                            host.getString(R.string.toolbar_bottom),
                                            host.getString(R.string.toolbar_top)},
                                    settings.isToolbarTop() ? 1 : 0,
                                    (d, which) -> {
                                        settings.setToolbarTop(which == 1);
                                        host.applyToolbarPosition();
                                        d.dismiss();
                                        dialog.dismiss();
                                    })
                            .show();
                });
        addNavRow(group, R.string.home_customize, null, v -> {
            dialog.dismiss();
            showHomeCustomizeDialog();
        });
        addNavRow(group, R.string.search_engines, null, v -> {
            dialog.dismiss();
            showSearchEnginesDialog();
        });
        addNavRow(group, R.string.default_browser,
                host.getString(isDefaultBrowser()
                        ? R.string.default_browser_is : R.string.default_browser_not),
                v -> {
                    dialog.dismiss();
                    showDefaultBrowserDialog();
                });
        addNavRow(group, R.string.secure_dns, null, v -> {
            dialog.dismiss();
            showSecureDnsDialog();
        });
        addNavRow(group, R.string.statistics, null, v -> {
            dialog.dismiss();
            showStatisticsDialog();
        });

        // Downloads: folder by type, schedule, speed limit.
        FastDownloadManager downloads = FastDownloadManager.get(host);
        addSwitchRow(group, R.string.download_folder_by_type, null,
                downloads.isFolderByType(), downloads::setFolderByType);
        addNavRow(group, R.string.download_schedule,
                downloads.isScheduleEnabled()
                        ? String.format(Locale.US, "%02d:%02d",
                                downloads.scheduleStartHour(),
                                downloads.scheduleStartMinute())
                        : host.getString(R.string.state_off), v -> {
                    dialog.dismiss();
                    showScheduleDialog(downloads);
                });
        addNavRow(group, R.string.download_speed_limit,
                downloads.speedLimitBps() == 0 ? host.getString(R.string.state_off)
                        : BlockStats.formatBytes(downloads.speedLimitBps()) + "/s",
                v -> {
                    dialog.dismiss();
                    showSpeedLimitDialog(downloads);
                });

        // User scripts: master toggle default OFF with warning.
        addSwitchRow(group, R.string.user_scripts, null,
                settings.isUserScriptsEnabled(), v -> {
                    if (v && !settings.userScriptsWarned()) {
                        new AlertDialog.Builder(host)
                                .setTitle(R.string.user_scripts)
                                .setMessage(R.string.user_scripts_warning)
                                .setPositiveButton(R.string.state_on, (d, w) -> {
                                    settings.setUserScriptsWarned();
                                    settings.setUserScriptsEnabled(true);
                                    host.webViewFactory.onAdblockChanged();
                                })
                                .setNegativeButton(R.string.cancel, (d, w) -> {
                                    settings.setUserScriptsEnabled(false);
                                })
                                .show();
                    } else {
                        settings.setUserScriptsEnabled(v);
                        host.webViewFactory.onAdblockChanged();
                    }
                });
        addNavRow(group, R.string.user_scripts, null, v -> {
            dialog.dismiss();
            showUserScriptsDialog();
        });
        addNavRow(group, R.string.introduction, null, v -> {
            dialog.dismiss();
            showOnboarding(false);
        });
    }

    // ---- text size ----
    void showTextSizeDialog() {
        Tab tab = host.getActiveTab();
        String hostName = tab == null ? null : tab.pageHost;
        int current = settings.textZoomForHost(hostName);
        int[] values = {50, 75, 90, 100, 110, 125, 150, 175, 200};
        CharSequence[] labels = new CharSequence[values.length];
        int selected = 3;
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] + "%";
            if (values[i] == current) selected = i;
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.text_size)
                .setSingleChoiceItems(labels, selected, (d, which) -> {
                    int value = values[which];
                    settings.setTextZoom(value);
                    if (hostName != null && !hostName.isEmpty()) {
                        settings.setTextZoomForHost(hostName, value);
                    }
                    host.webViewFactory.applyTextZoomToAll();
                    d.dismiss();
                })
                .show();
    }

    // ---- home customize ----
    void showHomeCustomizeDialog() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(8));
        addSwitchRow(box, R.string.home_show_logo, null, settings.homeShowLogo(), v -> {
            settings.setHomeToggle("home_logo", v);
            host.applyHomeCustomize();
        });
        addSwitchRow(box, R.string.home_show_search, null, settings.homeShowSearch(), v -> {
            settings.setHomeToggle("home_search", v);
            host.applyHomeCustomize();
        });
        addSwitchRow(box, R.string.home_show_speed_dial, null,
                settings.homeShowSpeedDial(), v -> {
                    settings.setHomeToggle("home_speeddial", v);
                    host.applyHomeCustomize();
                });
        addNavRow(box, R.string.home_search_position, null, v -> {
            new AlertDialog.Builder(host)
                    .setTitle(R.string.home_search_position)
                    .setSingleChoiceItems(new CharSequence[]{
                                    host.getString(R.string.position_top),
                                    host.getString(R.string.position_center),
                                    host.getString(R.string.position_bottom)},
                            settings.homeSearchPosition(), (d, which) -> {
                                settings.setHomeSearchPosition(which);
                                host.applyHomeCustomize();
                                d.dismiss();
                            })
                    .show();
        });
        addNavRow(box, R.string.home_wallpaper_pick, null, v -> host.pickWallpaper());
        if (settings.homeWallpaper() != null) {
            addNavRow(box, R.string.home_wallpaper_remove, null, v -> {
                settings.setHomeWallpaper(null);
                host.applyHomeCustomize();
            });
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.home_customize)
                .setView(box)
                .setPositiveButton(R.string.done, null)
                .show();
    }

    // ---- search engines ----
    void showSearchEnginesDialog() {
        List<JSONObject> engines = customEngines();
        List<String> labels = new ArrayList<>();
        for (JSONObject engine : engines) {
            labels.add(engine.optString("name") + "  (" + engine.optString("keyword") + ")");
        }
        labels.add(host.getString(R.string.search_engine_add));
        new AlertDialog.Builder(host)
                .setTitle(R.string.search_engines)
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    if (which == engines.size()) {
                        editSearchEngine(null);
                    } else {
                        JSONObject engine = engines.get(which);
                        new AlertDialog.Builder(host)
                                .setTitle(engine.optString("name"))
                                .setItems(new CharSequence[]{
                                        host.getString(R.string.search_engine_set_default),
                                        host.getString(R.string.edit),
                                        host.getString(R.string.delete)}, (dd, w) -> {
                                    if (w == 0) {
                                        settings.setDefaultCustomEngineKeyword(
                                                engine.optString("keyword"));
                                    } else if (w == 1) {
                                        editSearchEngine(engine);
                                    } else {
                                        engines.remove(engine);
                                        saveCustomEngines(engines);
                                        if (engine.optString("keyword").equals(
                                                settings.defaultCustomEngineKeyword())) {
                                            settings.setDefaultCustomEngineKeyword(null);
                                        }
                                    }
                                })
                                .show();
                    }
                })
                .show();
    }

    private List<JSONObject> customEngines() {
        List<JSONObject> engines = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(settings.customEnginesJson());
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o != null) engines.add(o);
            }
        } catch (Exception ignored) {}
        return engines;
    }

    private void saveCustomEngines(List<JSONObject> engines) {
        JSONArray array = new JSONArray();
        for (JSONObject engine : engines) array.put(engine);
        settings.setCustomEnginesJson(array.toString());
    }

    private void editSearchEngine(JSONObject existing) {
        LinearLayout box = formBox();
        EditText name = field(box, R.string.search_engine_name,
                existing == null ? "" : existing.optString("name"));
        EditText keyword = field(box, R.string.search_engine_keyword,
                existing == null ? "" : existing.optString("keyword"));
        EditText template = field(box, R.string.search_engine_url,
                existing == null ? "" : existing.optString("template"));
        new AlertDialog.Builder(host)
                .setTitle(R.string.search_engine_add)
                .setView(box)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String kw = keyword.getText().toString().trim()
                            .toLowerCase(Locale.ROOT);
                    String tpl = template.getText().toString().trim();
                    List<JSONObject> engines = customEngines();
                    boolean conflict = SearchEngines.BUILTIN_KEYWORDS.containsKey(kw);
                    for (JSONObject e : engines) {
                        if (e != existing && kw.equals(e.optString("keyword"))) {
                            conflict = true;
                        }
                    }
                    if (kw.isEmpty() || kw.contains(" ") || conflict
                            || !SearchEngines.isValidTemplate(tpl)) {
                        Toast.makeText(host, R.string.search_engine_invalid,
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    try {
                        JSONObject engine = existing == null ? new JSONObject() : existing;
                        engine.put("name", name.getText().toString().trim());
                        engine.put("keyword", kw);
                        engine.put("template", tpl);
                        if (existing == null) engines.add(engine);
                        saveCustomEngines(engines);
                    } catch (Exception ignored) {}
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- download schedule / speed ----
    void showScheduleDialog(FastDownloadManager downloads) {
        boolean enabled = downloads.isScheduleEnabled();
        new AlertDialog.Builder(host)
                .setTitle(R.string.download_schedule)
                .setItems(new CharSequence[]{
                        host.getString(enabled ? R.string.state_off : R.string.state_on),
                        String.format(Locale.US, "%02d:%02d",
                                downloads.scheduleStartHour(),
                                downloads.scheduleStartMinute())}, (d, which) -> {
                    if (which == 0) {
                        downloads.setSchedule(!enabled, downloads.scheduleStartHour(),
                                downloads.scheduleStartMinute(),
                                downloads.scheduleEndHour(),
                                downloads.scheduleEndMinute());
                    } else {
                        new android.app.TimePickerDialog(host, (view, hour, minute) ->
                                downloads.setSchedule(true, hour, minute,
                                        downloads.scheduleEndHour(),
                                        downloads.scheduleEndMinute()),
                                downloads.scheduleStartHour(),
                                downloads.scheduleStartMinute(), false).show();
                    }
                })
                .show();
    }

    void showSpeedLimitDialog(FastDownloadManager downloads) {
        long[] values = {0, 128 * 1024, 256 * 1024, 512 * 1024,
                1024 * 1024, 2 * 1024 * 1024};
        CharSequence[] labels = new CharSequence[values.length];
        int selected = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] == 0 ? host.getString(R.string.state_off)
                    : BlockStats.formatBytes(values[i]) + "/s";
            if (values[i] == downloads.speedLimitBps()) selected = i;
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.download_speed_limit)
                .setSingleChoiceItems(labels, selected, (d, which) -> {
                    downloads.setSpeedLimitBps(values[which]);
                    d.dismiss();
                })
                .show();
    }

    // ---- user scripts ----
    void showUserScriptsDialog() {
        UserScripts store = new UserScripts(host);
        List<UserScripts.Script> scripts = store.all();
        List<String> labels = new ArrayList<>();
        for (UserScripts.Script script : scripts) {
            labels.add((script.enabled ? "● " : "○ ")
                    + (script.name.isEmpty() ? script.pattern : script.name));
        }
        labels.add(host.getString(R.string.user_script_add));
        new AlertDialog.Builder(host)
                .setTitle(R.string.user_scripts)
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    if (which == scripts.size()) {
                        editUserScript(store, scripts, null);
                    } else {
                        UserScripts.Script script = scripts.get(which);
                        new AlertDialog.Builder(host)
                                .setTitle(script.name)
                                .setItems(new CharSequence[]{
                                        host.getString(script.enabled
                                                ? R.string.state_off : R.string.state_on),
                                        host.getString(R.string.edit),
                                        host.getString(R.string.delete)}, (dd, w) -> {
                                    if (w == 0) {
                                        script.enabled = !script.enabled;
                                        store.save(scripts);
                                        host.webViewFactory.onAdblockChanged();
                                    } else if (w == 1) {
                                        editUserScript(store, scripts, script);
                                    } else {
                                        scripts.remove(script);
                                        store.save(scripts);
                                        host.webViewFactory.onAdblockChanged();
                                    }
                                })
                                .show();
                    }
                })
                .show();
    }

    private void editUserScript(UserScripts store, List<UserScripts.Script> scripts,
                                UserScripts.Script existing) {
        ScrollView scroll = new ScrollView(host);
        LinearLayout box = formBox();
        scroll.addView(box);
        EditText name = field(box, R.string.user_script_name,
                existing == null ? "" : existing.name);
        EditText pattern = field(box, R.string.user_script_pattern,
                existing == null ? "" : existing.pattern);
        EditText js = field(box, R.string.user_script_js,
                existing == null ? "" : existing.js);
        js.setMinLines(4);
        EditText css = field(box, R.string.user_script_css,
                existing == null ? "" : existing.css);
        css.setMinLines(2);
        SwitchMaterial atStart = new SwitchMaterial(host);
        atStart.setText(R.string.user_script_at_start);
        atStart.setChecked(existing == null || existing.atStart);
        box.addView(atStart);
        SwitchMaterial allowPrivate = new SwitchMaterial(host);
        allowPrivate.setText(R.string.user_script_allow_private);
        allowPrivate.setChecked(existing != null && existing.allowPrivate);
        box.addView(allowPrivate);
        new AlertDialog.Builder(host)
                .setTitle(R.string.user_scripts)
                .setView(scroll)
                .setPositiveButton(R.string.save, (d, w) -> {
                    UserScripts.Script script = existing == null
                            ? new UserScripts.Script() : existing;
                    if (script.id == null) script.id = "s" + System.currentTimeMillis();
                    script.name = name.getText().toString().trim();
                    script.pattern = pattern.getText().toString().trim();
                    script.js = js.getText().toString();
                    script.css = css.getText().toString();
                    script.atStart = atStart.isChecked();
                    script.allowPrivate = allowPrivate.isChecked();
                    if (existing == null) scripts.add(script);
                    store.save(scripts);
                    host.webViewFactory.onAdblockChanged();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- secure DNS (honest: system Private DNS) ----
    void showSecureDnsDialog() {
        String status;
        if (Build.VERSION.SDK_INT >= 28) {
            status = host.getString(R.string.secure_dns_inactive);
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        host.getSystemService(Context.CONNECTIVITY_SERVICE);
                Network network = cm == null ? null : cm.getActiveNetwork();
                LinkProperties props = network == null ? null
                        : cm.getLinkProperties(network);
                if (props != null && props.isPrivateDnsActive()) {
                    String server = props.getPrivateDnsServerName();
                    status = host.getString(R.string.secure_dns_active,
                            server == null ? "" : server);
                }
            } catch (Exception ignored) {}
        } else {
            status = host.getString(R.string.secure_dns_unknown);
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.secure_dns)
                .setMessage(status + "\n\n" + host.getString(R.string.secure_dns_explain)
                        + "\n\none.one.one.one\ndns.google")
                .setPositiveButton(R.string.secure_dns_open_settings, (d, w) -> {
                    try {
                        host.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                    } catch (Exception e) {
                        try {
                            host.startActivity(new Intent(Settings.ACTION_SETTINGS));
                        } catch (Exception ignored) {}
                    }
                })
                .setNeutralButton(R.string.secure_dns_copy_provider, (d, w) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            host.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(
                                ClipData.newPlainText("dns", "one.one.one.one"));
                    }
                })
                .setNegativeButton(R.string.done, null)
                .show();
    }

    // ---- default browser ----
    boolean isDefaultBrowser() {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = (RoleManager) host.getSystemService(RoleManager.class);
            return roles != null && roles.isRoleHeld(RoleManager.ROLE_BROWSER);
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com"));
        android.content.pm.ResolveInfo info = host.getPackageManager()
                .resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        return info != null && host.getPackageName().equals(info.activityInfo.packageName);
    }

    void requestDefaultBrowser() {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = (RoleManager) host.getSystemService(RoleManager.class);
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_BROWSER)
                    && !roles.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                host.startActivityForResult(
                        roles.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 7001);
                return;
            }
        }
        try {
            host.startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
        } catch (Exception e) {
            try {
                host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:" + host.getPackageName())));
            } catch (Exception ignored) {}
        }
    }

    void showDefaultBrowserDialog() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.default_browser)
                .setMessage(isDefaultBrowser() ? R.string.default_browser_is
                        : R.string.default_browser_not)
                .setPositiveButton(R.string.default_browser_set,
                        (d, w) -> requestDefaultBrowser())
                .setNegativeButton(R.string.not_now, null)
                .show();
    }

    // ---- statistics ----
    void showStatisticsDialog() {
        StatsStore stats = StatsStore.get(host);
        stats.flush();
        StringBuilder message = new StringBuilder();
        message.append(host.getString(R.string.stats_blocked_today, stats.todayBlocked()))
                .append('\n')
                .append(host.getString(R.string.stats_blocked_all, stats.lifetimeBlocked()))
                .append('\n')
                .append(host.getString(R.string.stats_popups, stats.lifetimePopups()))
                .append('\n')
                .append(host.getString(R.string.stats_data_saved,
                        BlockStats.formatBytes(stats.lifetimeBytes())))
                .append("\n\n");
        long max = 1;
        for (Map.Entry<String, Long> day : stats.last7Days()) {
            max = Math.max(max, day.getValue());
        }
        for (Map.Entry<String, Long> day : stats.last7Days()) {
            int bars = (int) Math.round(day.getValue() * 20.0 / max);
            message.append(day.getKey().substring(5)).append(' ');
            for (int i = 0; i < bars; i++) message.append('█');
            message.append(' ').append(day.getValue()).append('\n');
        }
        List<Map.Entry<String, Long>> top = stats.topHosts(5);
        if (!top.isEmpty()) {
            message.append('\n').append(host.getString(R.string.stats_top_hosts)).append('\n');
            for (Map.Entry<String, Long> entry : top) {
                message.append(entry.getKey()).append(" — ")
                        .append(entry.getValue()).append('\n');
            }
        }
        message.append('\n').append(host.getString(R.string.stats_estimate_note));
        new AlertDialog.Builder(host)
                .setTitle(R.string.statistics)
                .setMessage(message.toString())
                .setPositiveButton(R.string.done, null)
                .setNeutralButton(R.string.stats_reset, (d, w) ->
                        new AlertDialog.Builder(host)
                                .setTitle(R.string.stats_reset)
                                .setPositiveButton(R.string.delete,
                                        (dd, ww) -> stats.reset())
                                .setNegativeButton(R.string.cancel, null)
                                .show())
                .show();
    }

    // ---- onboarding (includes default-browser step) ----
    void showOnboarding(boolean firstRun) {
        String[][] pages = {
                {host.getString(R.string.onboarding_welcome_title),
                        host.getString(R.string.onboarding_welcome_body)},
                {host.getString(R.string.default_browser),
                        host.getString(R.string.default_browser_not)},
                {host.getString(R.string.onboarding_video_title),
                        host.getString(R.string.onboarding_video_body)},
                {host.getString(R.string.onboarding_block_title),
                        host.getString(R.string.onboarding_block_body)},
        };
        showOnboardingPage(pages, 0, firstRun);
    }

    private void showOnboardingPage(String[][] pages, int index, boolean firstRun) {
        boolean last = index == pages.length - 1;
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < pages.length; i++) {
            dots.append(i == index ? "● " : "○ ");
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(host)
                .setTitle(pages[index][0])
                .setMessage(pages[index][1] + "\n\n" + dots)
                .setCancelable(false)
                .setPositiveButton(last ? R.string.onboarding_start
                        : R.string.onboarding_next, (d, w) -> {
                    if (last) {
                        settings.setOnboardingShown();
                    } else {
                        showOnboardingPage(pages, index + 1, firstRun);
                    }
                })
                .setNegativeButton(R.string.onboarding_skip,
                        (d, w) -> settings.setOnboardingShown());
        if (index == 1 && !isDefaultBrowser()) {
            builder.setNeutralButton(R.string.default_browser_set, (d, w) -> {
                requestDefaultBrowser();
                showOnboardingPage(pages, index + 1, firstRun);
            });
        }
        builder.show();
    }

    // ---- form helpers ----
    private LinearLayout formBox() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(8));
        return box;
    }

    private EditText field(LinearLayout box, int hintRes, String value) {
        EditText field = new EditText(host);
        field.setHint(hintRes);
        field.setText(value == null ? "" : value);
        box.addView(field);
        return field;
    }
}
