package com.mt.browser;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Web App Manager (Phase 4): detects a page's Web App Manifest, shows an
 * install card, saves the app and pins an Android shortcut that opens MT
 * Browser in standalone-like minimal chrome scoped to the app.
 *
 * <p>Honesty: this is not a native PWA install. There is no service-worker
 * isolation guarantee; storage is the active browser profile's, shared
 * with normal tabs. The UI says so on the install card and manager.
 */
final class WebAppController {

    static final String EXTRA_WEBAPP_ID = "mt_webapp_id";
    static final String EXTRA_WEBAPP_SCOPE = "mt_webapp_scope";
    static final String EXTRA_WEBAPP_NAME = "mt_webapp_name";

    private static final String PREFS = "mt_webapps";
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_ICON_BYTES = 2 * 1024 * 1024;

    private final MainActivity host;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build();

    WebAppController(@NonNull MainActivity host) {
        this.host = host;
    }

    static final class SavedApp {
        String id = "";
        String name = "";
        String startUrl = "";
        String scope = "";
        String display = "";
        String themeColor = "";
        String iconUrl = "";
        String iconPath = "";
        String manifestUrl = "";
        long addedAt;
    }

    // ------------------------------------------------------------ detection

    /** Called from onPageFinished; cheap JS query, result cached on the tab. */
    void detectManifest(@NonNull Tab tab) {
        if (tab.webView == null || tab.start) {
            tab.manifestUrl = null;
            return;
        }
        tab.webView.evaluateJavascript(
                "(function(){var l=document.querySelector("
                        + "'link[rel~=\"manifest\"]');"
                        + "return l?l.href:'';})();",
                result -> {
                    String url = "";
                    try {
                        url = new org.json.JSONTokener(result)
                                .nextValue().toString().trim();
                    } catch (Exception ignored) {
                    }
                    tab.manifestUrl = url.startsWith("http") ? url : null;
                });
    }

    /** Menu "Install web app": detect (fresh if needed), fetch, show card. */
    void installCurrentPage() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.no_page_loaded,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (tab.manifestUrl != null) {
            fetchManifest(tab, tab.manifestUrl);
            return;
        }
        tab.webView.evaluateJavascript(
                "(function(){var l=document.querySelector("
                        + "'link[rel~=\"manifest\"]');"
                        + "return l?l.href:'';})();",
                result -> {
                    String url = "";
                    try {
                        url = new org.json.JSONTokener(result)
                                .nextValue().toString().trim();
                    } catch (Exception ignored) {
                    }
                    if (!url.startsWith("http")) {
                        Toast.makeText(host, R.string.webapp_not_detected,
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    tab.manifestUrl = url;
                    fetchManifest(tab, url);
                });
    }

    private void fetchManifest(Tab tab, String manifestUrl) {
        Toast.makeText(host, R.string.webapp_checking, Toast.LENGTH_SHORT)
                .show();
        bg.execute(() -> {
            WebAppLogic.Manifest manifest = null;
            String error = null;
            try {
                Request request = new Request.Builder().url(manifestUrl)
                        .header("Accept", "application/manifest+json, "
                                + "application/json")
                        .build();
                try (Response response = http.newCall(request).execute()) {
                    if (!response.isSuccessful() || response.body() == null) {
                        error = "HTTP " + response.code();
                    } else {
                        byte[] bytes = response.body().bytes();
                        if (bytes.length > MAX_MANIFEST_BYTES) {
                            error = "manifest too large";
                        } else {
                            manifest = WebAppLogic.parse(
                                    new String(bytes,
                                            java.nio.charset.StandardCharsets.UTF_8),
                                    manifestUrl);
                        }
                    }
                }
            } catch (Exception e) {
                error = e.getMessage();
            }
            WebAppLogic.Manifest result = manifest;
            String failure = error;
            host.runOnUiThread(() -> {
                if (result == null || !result.eligible()) {
                    Toast.makeText(host, failure == null
                                    ? host.getString(R.string.webapp_not_eligible)
                                    : host.getString(
                                            R.string.webapp_fetch_failed, failure),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                showInstallCard(tab, manifestUrl, result);
            });
        });
    }

    private void showInstallCard(Tab tab, String manifestUrl,
                                 WebAppLogic.Manifest manifest) {
        WebAppLogic.Icon icon = WebAppLogic.pickIcon(manifest.icons);
        LinearLayout box = columnBox();
        ImageView iconView = new ImageView(host);
        int iconSize = host.dp(56);
        iconView.setLayoutParams(new LinearLayout.LayoutParams(iconSize, iconSize));
        iconView.setImageResource(R.drawable.ic_lucide_globe);
        box.addView(iconView);
        if (icon != null) {
            loadIcon(icon.src, bitmap -> {
                if (bitmap != null) {
                    iconView.setImageBitmap(bitmap);
                }
            });
        }
        box.addView(text(manifest.displayName(), 18, false));
        if (!manifest.description.isEmpty()) {
            box.addView(text(manifest.description, 14, true));
        }
        box.addView(text(host.getString(R.string.webapp_start_url,
                manifest.startUrl), 13, true));
        box.addView(text(host.getString(R.string.webapp_display_mode,
                manifest.display.isEmpty() ? "browser" : manifest.display),
                13, true));
        if (!manifest.themeColor.isEmpty()) {
            box.addView(text(host.getString(R.string.webapp_theme_color,
                    manifest.themeColor), 13, true));
        }
        box.addView(text(host.getString(R.string.webapp_not_pwa_note),
                13, true));

        new AlertDialog.Builder(host)
                .setTitle(R.string.webapp_install)
                .setView(scroll(box))
                .setPositiveButton(R.string.webapp_add_home, (d, w) ->
                        saveAndPin(manifestUrl, manifest))
                .setNeutralButton(R.string.webapp_save_only, (d, w) ->
                        saveApp(manifestUrl, manifest, app ->
                                Toast.makeText(host, R.string.webapp_saved,
                                        Toast.LENGTH_SHORT).show()))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------ save/pin

    private interface SavedCallback {
        void onSaved(SavedApp app);
    }

    private void saveAndPin(String manifestUrl, WebAppLogic.Manifest manifest) {
        saveApp(manifestUrl, manifest, this::pinShortcut);
    }

    private void saveApp(String manifestUrl, WebAppLogic.Manifest manifest,
                         SavedCallback callback) {
        WebAppLogic.Icon icon = WebAppLogic.pickIcon(manifest.icons);
        SavedApp app = new SavedApp();
        app.id = WebAppLogic.idFor(manifest.startUrl);
        app.name = manifest.displayName();
        app.startUrl = manifest.startUrl;
        app.scope = manifest.scope;
        app.display = manifest.display;
        app.themeColor = manifest.themeColor;
        app.iconUrl = icon == null ? "" : icon.src;
        app.manifestUrl = manifestUrl;
        app.addedAt = System.currentTimeMillis();
        // Keep a user-renamed name when re-saving the same app.
        SavedApp existing = byId(app.id);
        if (existing != null && !existing.name.isEmpty()) {
            app.name = existing.name;
            app.iconPath = existing.iconPath;
        }
        if (app.iconUrl.isEmpty()) {
            persist(app);
            callback.onSaved(app);
            return;
        }
        loadIcon(app.iconUrl, bitmap -> {
            if (bitmap != null) {
                app.iconPath = storeIcon(app.id, bitmap);
            }
            persist(app);
            callback.onSaved(app);
        });
    }

    private void pinShortcut(SavedApp app) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(host)) {
            Toast.makeText(host, R.string.webapp_pin_unsupported,
                    Toast.LENGTH_LONG).show();
            return;
        }
        IconCompat icon = shortcutIcon(app);
        ShortcutInfoCompat shortcut = new ShortcutInfoCompat.Builder(host, app.id)
                .setShortLabel(app.name)
                .setLongLabel(app.name)
                .setIcon(icon)
                .setIntent(launchIntent(app))
                .build();
        boolean requested = ShortcutManagerCompat.requestPinShortcut(
                host, shortcut, null);
        Toast.makeText(host, requested
                        ? R.string.webapp_pin_requested
                        : R.string.webapp_pin_unsupported,
                Toast.LENGTH_LONG).show();
    }

    private IconCompat shortcutIcon(SavedApp app) {
        if (app.iconPath != null && !app.iconPath.isEmpty()) {
            Bitmap bitmap = BitmapFactory.decodeFile(app.iconPath);
            if (bitmap != null) {
                return IconCompat.createWithBitmap(bitmap);
            }
        }
        return IconCompat.createWithResource(host, R.drawable.ic_lucide_globe);
    }

    Intent launchIntent(SavedApp app) {
        Intent intent = new Intent(host, MainActivity.class);
        intent.setAction(Intent.ACTION_VIEW);
        intent.setData(Uri.parse(app.startUrl));
        intent.putExtra(EXTRA_WEBAPP_ID, app.id);
        intent.putExtra(EXTRA_WEBAPP_SCOPE, app.scope);
        intent.putExtra(EXTRA_WEBAPP_NAME, app.name);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return intent;
    }

    /** Opens a saved app in a standalone-like tab. */
    void openApp(SavedApp app) {
        Tab tab = host.tabManager.addTab(app.startUrl, true);
        if (tab == null) {
            host.browserController.loadInActiveTab(app.startUrl);
            tab = host.getActiveTab();
        }
        if (tab != null) {
            tab.webAppId = app.id;
            tab.webAppScope = app.scope;
            tab.webAppName = app.name;
            host.browserController.applyStartScreen(tab);
        }
        Toast.makeText(host, host.getString(R.string.webapp_opened, app.name),
                Toast.LENGTH_SHORT).show();
    }

    void exitWebApp(Tab tab) {
        if (tab == null) {
            return;
        }
        tab.webAppId = null;
        tab.webAppScope = null;
        tab.webAppName = null;
        host.browserController.applyStartScreen(tab);
        Toast.makeText(host, R.string.webapp_exited, Toast.LENGTH_SHORT).show();
    }

    // -------------------------------------------------------------- manager

    void showManager() {
        List<SavedApp> apps = list();
        LinearLayout box = columnBox();
        box.addView(text(host.getString(R.string.webapp_not_pwa_note),
                13, true));
        if (apps.isEmpty()) {
            box.addView(text(host.getString(R.string.webapp_none), 15, true));
        }
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(R.string.web_apps)
                .setView(scroll(box))
                .setNegativeButton(R.string.close, null)
                .create();
        for (SavedApp app : apps) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(host.dp(60));
            row.setPadding(0, host.dp(6), 0, host.dp(6));
            ImageView iconView = new ImageView(host);
            int size = host.dp(40);
            iconView.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            Bitmap bitmap = app.iconPath == null || app.iconPath.isEmpty()
                    ? null : BitmapFactory.decodeFile(app.iconPath);
            if (bitmap != null) {
                iconView.setImageBitmap(bitmap);
            } else {
                iconView.setImageResource(R.drawable.ic_lucide_globe);
            }
            row.addView(iconView);
            LinearLayout texts = new LinearLayout(host);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(host.dp(12), 0, 0, 0);
            texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            texts.addView(text(app.name, 16, false));
            texts.addView(text(app.startUrl, 12, true));
            row.addView(texts);
            row.setBackgroundResource(
                    android.R.drawable.list_selector_background);
            row.setClickable(true);
            row.setOnClickListener(v -> {
                dialog.dismiss();
                showAppActions(app);
            });
            box.addView(row);
        }
        dialog.show();
    }

    private void showAppActions(SavedApp app) {
        new AlertDialog.Builder(host)
                .setTitle(app.name)
                .setMessage(app.startUrl + "\n"
                        + host.getString(R.string.webapp_display_mode,
                                app.display.isEmpty() ? "browser" : app.display))
                .setItems(new CharSequence[]{
                        host.getString(R.string.reader_open),
                        host.getString(R.string.webapp_add_home),
                        host.getString(R.string.webapp_rename),
                        host.getString(R.string.delete)}, (d, which) -> {
                    switch (which) {
                        case 0:
                            openApp(app);
                            break;
                        case 1:
                            pinShortcut(app);
                            break;
                        case 2:
                            renameApp(app);
                            break;
                        default:
                            removeApp(app);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void renameApp(SavedApp app) {
        EditText input = new EditText(host);
        input.setText(app.name);
        input.setSingleLine(true);
        input.setSelectAllOnFocus(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.webapp_rename)
                .setView(input)
                .setPositiveButton(R.string.done, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty()) {
                        app.name = name;
                        persist(app);
                        // Refresh the pinned shortcut label where possible.
                        try {
                            ShortcutManagerCompat.updateShortcuts(host,
                                    java.util.Collections.singletonList(
                                            new ShortcutInfoCompat.Builder(
                                                    host, app.id)
                                                    .setShortLabel(app.name)
                                                    .setLongLabel(app.name)
                                                    .setIcon(shortcutIcon(app))
                                                    .setIntent(launchIntent(app))
                                                    .build()));
                        } catch (Exception ignored) {
                        }
                    }
                    showManager();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void removeApp(SavedApp app) {
        new AlertDialog.Builder(host)
                .setTitle(R.string.delete)
                .setMessage(host.getString(R.string.webapp_remove_confirm,
                        app.name))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    List<SavedApp> apps = list();
                    apps.removeIf(a -> a.id.equals(app.id));
                    writeAll(apps);
                    if (app.iconPath != null && !app.iconPath.isEmpty()) {
                        //noinspection ResultOfMethodCallIgnored
                        new File(app.iconPath).delete();
                    }
                    try {
                        ShortcutManagerCompat.disableShortcuts(host,
                                java.util.Collections.singletonList(app.id),
                                host.getString(R.string.webapp_removed));
                    } catch (Exception ignored) {
                    }
                    Toast.makeText(host, R.string.webapp_removed,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------- store

    private SharedPreferences prefs() {
        return host.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    List<SavedApp> list() {
        List<SavedApp> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs().getString("apps", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                SavedApp app = new SavedApp();
                app.id = item.optString("id");
                app.name = item.optString("name");
                app.startUrl = item.optString("startUrl");
                app.scope = item.optString("scope");
                app.display = item.optString("display");
                app.themeColor = item.optString("themeColor");
                app.iconUrl = item.optString("iconUrl");
                app.iconPath = item.optString("iconPath");
                app.manifestUrl = item.optString("manifestUrl");
                app.addedAt = item.optLong("addedAt");
                if (!app.id.isEmpty() && !app.startUrl.isEmpty()) {
                    out.add(app);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    @Nullable
    SavedApp byId(String id) {
        for (SavedApp app : list()) {
            if (app.id.equals(id)) {
                return app;
            }
        }
        return null;
    }

    private void persist(SavedApp app) {
        List<SavedApp> apps = list();
        apps.removeIf(a -> a.id.equals(app.id));
        apps.add(0, app);
        writeAll(apps);
    }

    private void writeAll(List<SavedApp> apps) {
        try {
            JSONArray array = new JSONArray();
            for (SavedApp app : apps) {
                JSONObject item = new JSONObject();
                item.put("id", app.id);
                item.put("name", app.name);
                item.put("startUrl", app.startUrl);
                item.put("scope", app.scope);
                item.put("display", app.display);
                item.put("themeColor", app.themeColor);
                item.put("iconUrl", app.iconUrl);
                item.put("iconPath", app.iconPath);
                item.put("manifestUrl", app.manifestUrl);
                item.put("addedAt", app.addedAt);
                array.put(item);
            }
            prefs().edit().putString("apps", array.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- icons

    private interface IconCallback {
        void onIcon(@Nullable Bitmap bitmap);
    }

    private void loadIcon(String url, IconCallback callback) {
        bg.execute(() -> {
            Bitmap bitmap = null;
            try {
                Request request = new Request.Builder().url(url).build();
                try (Response response = http.newCall(request).execute()) {
                    if (response.isSuccessful() && response.body() != null) {
                        byte[] bytes = response.body().bytes();
                        if (bytes.length <= MAX_ICON_BYTES) {
                            bitmap = BitmapFactory.decodeByteArray(
                                    bytes, 0, bytes.length);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            Bitmap result = bitmap;
            host.runOnUiThread(() -> callback.onIcon(result));
        });
    }

    private String storeIcon(String id, Bitmap bitmap) {
        try {
            File dir = new File(host.getFilesDir(), "webapps");
            if (!dir.exists() && !dir.mkdirs()) {
                return "";
            }
            File file = new File(dir, id + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------- UI bits

    private LinearLayout columnBox() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = host.dp(20);
        box.setPadding(pad, host.dp(8), pad, host.dp(8));
        return box;
    }

    private ScrollView scroll(View content) {
        ScrollView scroll = new ScrollView(host);
        scroll.addView(content);
        return scroll;
    }

    private TextView text(String value, float size, boolean muted) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(host.resolveThemeColor(muted
                ? com.google.android.material.R.attr.colorOnSurfaceVariant
                : com.google.android.material.R.attr.colorOnSurface));
        view.setPadding(0, host.dp(4), 0, host.dp(4));
        return view;
    }
}
