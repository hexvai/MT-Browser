package com.mt.browser;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.switchmaterial.SwitchMaterial;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Tampermonkey-inspired userscript manager: install from .user.js URL,
 * import/export, enable/disable, metadata+source editor, per-script logs
 * and storage. All local; scripts are untrusted and every install shows
 * name/version/matches/grants with a warning before anything is saved.
 */
final class UserscriptManagerController {
    private final MainActivity host;
    @Nullable
    private UserScripts.Script pendingExport;
    private boolean exportAllPending;

    UserscriptManagerController(@NonNull MainActivity host) {
        this.host = host; // store only; no Context use before attach
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    private int dp(int value) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, float size, boolean muted, boolean bold) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(muted ? UiTokens.mutedColor(night()) : UiTokens.textColor(night()));
        if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        return view;
    }

    private TextView action(String label, View.OnClickListener listener) {
        TextView view = text(label, UiTokens.TEXT_BUTTON, false, false);
        view.setTextColor(UiTokens.accentColor(night()));
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(UiTokens.TOUCH_TARGET));
        view.setPadding(dp(12), dp(8), dp(12), dp(8));
        view.setOnClickListener(listener);
        return view;
    }

    void show() {
        UserScripts store = new UserScripts(host);
        List<UserScripts.Script> scripts = store.all();
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));

        // Global master switch (default OFF preserved).
        LinearLayout masterRow = new LinearLayout(host);
        masterRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView masterLabel = text(host.getString(R.string.userscripts_master),
                UiTokens.TEXT_BUTTON, false, true);
        masterRow.addView(masterLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchMaterial master = new SwitchMaterial(host);
        master.setChecked(host.browserSettings.isUserScriptsEnabled());
        master.setOnCheckedChangeListener((button, checked) -> {
            if (checked && !host.browserSettings.userScriptsWarned()) {
                new AlertDialog.Builder(host)
                        .setTitle(R.string.userscripts)
                        .setMessage(R.string.user_scripts_warning)
                        .setPositiveButton(R.string.state_on, (d, w) -> {
                            host.browserSettings.setUserScriptsWarned();
                            host.browserSettings.setUserScriptsEnabled(true);
                            host.webViewFactory.onAdblockChanged();
                        })
                        .setNegativeButton(R.string.cancel, (d, w) -> master.setChecked(false))
                        .show();
            } else {
                host.browserSettings.setUserScriptsEnabled(checked);
                host.webViewFactory.onAdblockChanged();
            }
        });
        masterRow.addView(master);
        box.addView(masterRow);
        box.addView(text(host.getString(R.string.userscripts_hint),
                UiTokens.TEXT_SMALL, true, false));

        // Install actions.
        LinearLayout actions = new LinearLayout(host);
        actions.addView(action(host.getString(R.string.userscript_install_url),
                v -> promptInstallUrl()));
        actions.addView(action(host.getString(R.string.userscript_import),
                v -> host.userscriptImportLauncher.launch(
                        new String[]{"text/javascript", "application/javascript", "text/plain", "*/*"})));
        actions.addView(action(host.getString(R.string.userscript_paste),
                v -> promptPaste()));
        actions.addView(action(host.getString(R.string.userscript_export_all),
                v -> {
                    exportAllPending = true;
                    pendingExport = null;
                    host.userscriptExportLauncher.launch("mt-userscripts.zip");
                }));
        ScrollView actionScroll = new ScrollView(host);
        // Horizontal strip via nested linear layout in a horizontal scroll view.
        android.widget.HorizontalScrollView hScroll =
                new android.widget.HorizontalScrollView(host);
        hScroll.addView(actions);
        box.addView(hScroll);

        if (scripts.isEmpty()) {
            box.addView(text(host.getString(R.string.userscripts_empty),
                    UiTokens.TEXT_BUTTON, true, false));
        }
        for (UserScripts.Script script : scripts) {
            box.addView(scriptRow(store, script));
        }

        ScrollView scroll = new ScrollView(host);
        scroll.addView(box);
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscripts)
                .setView(scroll)
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private View scriptRow(UserScripts store, UserScripts.Script script) {
        UserScriptMeta.Meta meta = script.meta();
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout top = new LinearLayout(host);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(host);
        labels.setOrientation(LinearLayout.VERTICAL);
        String title = meta.displayName()
                + (meta.version.isEmpty() ? "" : "  v" + meta.version);
        labels.addView(text(title, UiTokens.TEXT_BUTTON, false, true));
        String summary = UserScriptMeta.runAtName(meta.runAt) + " · "
                + (meta.matches.isEmpty() && meta.includes.isEmpty()
                        ? host.getString(R.string.userscript_no_match)
                        : String.join(", ", meta.matches.isEmpty()
                                ? meta.includes : meta.matches));
        TextView summaryView = text(summary, UiTokens.TEXT_SMALL, true, false);
        summaryView.setMaxLines(2);
        summaryView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(summaryView);
        top.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchMaterial toggle = new SwitchMaterial(host);
        toggle.setChecked(script.enabled);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            List<UserScripts.Script> scripts = store.all();
            for (UserScripts.Script s : scripts) {
                if (s.id.equals(script.id)) s.enabled = checked;
            }
            store.save(scripts);
            host.webViewFactory.onAdblockChanged();
        });
        top.addView(toggle);
        row.addView(top);
        row.setOnClickListener(v -> showScriptActions(script));
        return row;
    }

    private void showScriptActions(UserScripts.Script script) {
        UserScriptMeta.Meta meta = script.meta();
        CharSequence[] items = {
                host.getString(R.string.userscript_edit_source),
                host.getString(R.string.userscript_permissions),
                host.getString(R.string.userscript_logs),
                host.getString(R.string.userscript_storage),
                host.getString(R.string.userscript_export),
                host.getString(R.string.userscript_duplicate),
                host.getString(R.string.delete)};
        new AlertDialog.Builder(host)
                .setTitle(meta.displayName())
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: editSource(script); break;
                        case 1: editPermissions(script); break;
                        case 2: showLogs(script); break;
                        case 3: showStorage(script); break;
                        case 4:
                            pendingExport = script;
                            exportAllPending = false;
                            host.userscriptExportLauncher.launch(
                                    safeFileName(meta.displayName()) + ".user.js");
                            break;
                        case 5: duplicate(script); break;
                        case 6: confirmDelete(script); break;
                        default: break;
                    }
                })
                .show();
    }

    private static String safeFileName(String name) {
        String safe = name.replaceAll("[^A-Za-z0-9._-]+", "-");
        return safe.isEmpty() ? "userscript" : safe;
    }

    private void duplicate(UserScripts.Script script) {
        UserScripts store = new UserScripts(host);
        String source = script.source.replaceFirst(
                "(?m)^(//\\s*@name\\s+).*$", "$1" + script.meta().displayName() + " copy");
        UserScripts.Script copy = store.install(source, script.installedFrom);
        List<UserScripts.Script> scripts = store.all();
        for (UserScripts.Script s : scripts) {
            if (s.id.equals(copy.id)) {
                s.enabled = script.enabled;
                s.allowPrivate = script.allowPrivate;
                s.css = script.css;
                s.extraAllow.addAll(script.extraAllow);
                s.extraDeny.addAll(script.extraDeny);
            }
        }
        store.save(scripts);
        host.webViewFactory.onAdblockChanged();
        toast(R.string.userscript_duplicated);
    }

    private void confirmDelete(UserScripts.Script script) {
        new AlertDialog.Builder(host)
                .setTitle(R.string.delete)
                .setMessage(script.meta().displayName())
                .setPositiveButton(R.string.delete, (d, w) -> {
                    new UserScripts(host).delete(script);
                    host.webViewFactory.onAdblockChanged();
                    toast(R.string.userscript_deleted);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- install flows ----

    private void promptInstallUrl() {
        EditText input = new EditText(host);
        input.setHint("https://example.com/script.user.js");
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_install_url)
                .setView(input)
                .setPositiveButton(R.string.userscript_install, (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (!UserScriptMeta.isWebUrl(url)) {
                        toast(R.string.userscript_bad_url);
                        return;
                    }
                    fetchAndConfirm(url);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void fetchAndConfirm(String url) {
        toast(R.string.userscript_downloading);
        new Thread(() -> {
            try {
                OkHttpClient client = new OkHttpClient.Builder()
                        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                        .build();
                try (Response response = client.newCall(
                        new Request.Builder().url(url).build()).execute()) {
                    if (!response.isSuccessful() || response.body() == null) {
                        throw new java.io.IOException("HTTP " + response.code());
                    }
                    byte[] bytes = readCapped(response.body().byteStream(),
                            UserScripts.MAX_SOURCE_CHARS);
                    String source = new String(bytes,
                            java.nio.charset.StandardCharsets.UTF_8);
                    host.runOnUiThread(() -> confirmInstall(source, url));
                }
            } catch (Exception e) {
                host.runOnUiThread(() -> toast(R.string.userscript_download_failed));
            }
        }, "mt-userscript-fetch").start();
    }

    private void promptPaste() {
        EditText input = editorField("");
        input.setHint("// ==UserScript== …");
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_paste)
                .setView(input)
                .setPositiveButton(R.string.userscript_install, (d, w) ->
                        confirmInstall(input.getText().toString(), "paste"))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void onImportResult(@Nullable Uri uri) {
        if (uri == null) return;
        new Thread(() -> {
            try (InputStream in = host.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("no stream");
                String source = new String(
                        readCapped(in, UserScripts.MAX_SOURCE_CHARS),
                        java.nio.charset.StandardCharsets.UTF_8);
                host.runOnUiThread(() -> confirmInstall(source, "import"));
            } catch (Exception e) {
                host.runOnUiThread(() -> toast(R.string.userscript_download_failed));
            }
        }, "mt-userscript-import").start();
    }

    private static byte[] readCapped(InputStream in, int maxChars)
            throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            total += read;
            if (total > maxChars * 2) throw new java.io.IOException("too large");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /** Strong untrusted-code warning + metadata summary before saving. */
    private void confirmInstall(String source, String installedFrom) {
        if (source == null || source.trim().isEmpty()
                || source.length() > UserScripts.MAX_SOURCE_CHARS) {
            toast(R.string.userscript_invalid);
            return;
        }
        UserScriptMeta.Meta meta = UserScriptMeta.parse(source);
        List<String> problems = UserScriptMeta.validate(meta);
        StringBuilder message = new StringBuilder();
        message.append(host.getString(R.string.userscript_install_warning)).append("\n\n");
        message.append(meta.displayName());
        if (!meta.version.isEmpty()) message.append("  v").append(meta.version);
        if (!meta.author.isEmpty()) message.append("\n").append(meta.author);
        if (!meta.description.isEmpty()) message.append("\n").append(meta.description);
        message.append("\n\n").append(host.getString(R.string.userscript_runs_on)).append(": ");
        List<String> patterns = new ArrayList<>(meta.matches);
        patterns.addAll(meta.includes);
        message.append(patterns.isEmpty() ? "—" : String.join(", ", patterns));
        if (!meta.excludes.isEmpty()) {
            message.append("\n").append(host.getString(R.string.userscript_excludes))
                    .append(": ").append(String.join(", ", meta.excludes));
        }
        message.append("\n").append(host.getString(R.string.userscript_grants)).append(": ")
                .append(meta.grantNone() ? "none" : String.join(", ", meta.grants));
        if (!meta.connects.isEmpty()) {
            message.append("\n@connect: ").append(String.join(", ", meta.connects));
        }
        message.append("\n@run-at: ").append(UserScriptMeta.runAtName(meta.runAt));
        if (!problems.isEmpty()) {
            message.append("\n\n⚠ ").append(String.join("\n⚠ ", problems));
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_install)
                .setMessage(message.toString())
                .setPositiveButton(R.string.userscript_install, (d, w) -> {
                    new UserScripts(host).install(source, installedFrom);
                    host.webViewFactory.onAdblockChanged();
                    toast(R.string.userscript_installed);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- editor / permissions / logs / storage ----

    private EditText editorField(String initial) {
        EditText input = new EditText(host);
        input.setText(initial);
        input.setTypeface(android.graphics.Typeface.MONOSPACE);
        input.setTextSize(13f);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setMinLines(12);
        return input;
    }

    private void editSource(UserScripts.Script script) {
        EditText input = editorField(script.source);
        ScrollView scroll = new ScrollView(host);
        scroll.addView(input);
        new AlertDialog.Builder(host)
                .setTitle(script.meta().displayName())
                .setView(scroll)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String source = input.getText().toString();
                    List<String> problems = UserScriptMeta.validate(
                            UserScriptMeta.parse(source));
                    if (source.length() > UserScripts.MAX_SOURCE_CHARS) {
                        toast(R.string.userscript_invalid);
                        return;
                    }
                    UserScripts store = new UserScripts(host);
                    List<UserScripts.Script> scripts = store.all();
                    for (UserScripts.Script s : scripts) {
                        if (s.id.equals(script.id)) s.setSource(source);
                    }
                    store.save(scripts);
                    host.webViewFactory.onAdblockChanged();
                    if (!problems.isEmpty()) {
                        Toast.makeText(host, String.join("\n", problems),
                                Toast.LENGTH_LONG).show();
                    } else {
                        toast(R.string.userscript_saved);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void editPermissions(UserScripts.Script script) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));
        box.addView(text(host.getString(R.string.userscript_allow_domains),
                UiTokens.TEXT_SMALL, true, false));
        EditText allow = new EditText(host);
        allow.setText(UserScriptMeta.joinList(script.extraAllow));
        allow.setHint("example.com, *.example.org");
        box.addView(allow);
        box.addView(text(host.getString(R.string.userscript_deny_domains),
                UiTokens.TEXT_SMALL, true, false));
        EditText deny = new EditText(host);
        deny.setText(UserScriptMeta.joinList(script.extraDeny));
        deny.setHint("bank.example.com");
        box.addView(deny);
        SwitchMaterial allowPrivate = new SwitchMaterial(host);
        allowPrivate.setText(R.string.user_script_allow_private);
        allowPrivate.setChecked(script.allowPrivate);
        box.addView(allowPrivate);
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_permissions)
                .setView(box)
                .setPositiveButton(R.string.save, (d, w) -> {
                    UserScripts store = new UserScripts(host);
                    List<UserScripts.Script> scripts = store.all();
                    for (UserScripts.Script s : scripts) {
                        if (s.id.equals(script.id)) {
                            s.extraAllow.clear();
                            s.extraAllow.addAll(UserScriptMeta.splitList(
                                    allow.getText().toString()));
                            s.extraDeny.clear();
                            s.extraDeny.addAll(UserScriptMeta.splitList(
                                    deny.getText().toString()));
                            s.allowPrivate = allowPrivate.isChecked();
                        }
                    }
                    store.save(scripts);
                    host.webViewFactory.onAdblockChanged();
                    toast(R.string.userscript_saved);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showLogs(UserScripts.Script script) {
        UserScripts store = new UserScripts(host);
        List<UserScripts.LogEntry> logs = store.logs(script.id);
        StringBuilder body = new StringBuilder();
        SimpleDateFormat format = new SimpleDateFormat("HH:mm:ss", Locale.US);
        if (logs.isEmpty()) body.append(host.getString(R.string.userscript_logs_empty));
        for (UserScripts.LogEntry entry : logs) {
            body.append(format.format(new Date(entry.time)))
                    .append(" [").append(entry.level).append("] ");
            if (!entry.host.isEmpty()) body.append(entry.host).append(" — ");
            body.append(entry.message).append('\n');
        }
        TextView view = text(body.toString(), UiTokens.TEXT_SMALL, false, false);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView scroll = new ScrollView(host);
        scroll.addView(view);
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_logs)
                .setView(scroll)
                .setPositiveButton(R.string.userscript_clear, (d, w) -> {
                    store.clearLogs(script.id);
                    toast(R.string.userscript_saved);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showStorage(UserScripts.Script script) {
        UserScripts store = new UserScripts(host);
        JSONObject storage = store.storage(script.id);
        StringBuilder body = new StringBuilder();
        if (storage.length() == 0) {
            body.append(host.getString(R.string.userscript_storage_empty));
        }
        Iterator<String> keys = storage.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String value = String.valueOf(storage.opt(key));
            if (value.length() > 200) value = value.substring(0, 200) + "…";
            body.append(key).append(" = ").append(value).append('\n');
        }
        TextView view = text(body.toString(), UiTokens.TEXT_SMALL, false, false);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView scroll = new ScrollView(host);
        scroll.addView(view);
        new AlertDialog.Builder(host)
                .setTitle(R.string.userscript_storage)
                .setView(scroll)
                .setPositiveButton(R.string.userscript_clear, (d, w) -> {
                    store.storageClear(script.id);
                    toast(R.string.userscript_saved);
                })
                .setNeutralButton(R.string.userscript_copy, (d, w) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            host.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText(
                                "userscript-storage", storage.toString()));
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- export ----

    void onExportResult(@Nullable Uri uri) {
        if (uri == null) return;
        UserScripts.Script single = pendingExport;
        boolean all = exportAllPending;
        pendingExport = null;
        exportAllPending = false;
        new Thread(() -> {
            try (OutputStream out = host.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("no stream");
                if (all) {
                    try (ZipOutputStream zip = new ZipOutputStream(out)) {
                        for (UserScripts.Script script : new UserScripts(host).all()) {
                            zip.putNextEntry(new ZipEntry(
                                    safeFileName(script.meta().displayName()) + ".user.js"));
                            zip.write(script.source.getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8));
                            zip.closeEntry();
                        }
                    }
                } else if (single != null) {
                    out.write(single.source.getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
                }
                host.runOnUiThread(() -> toast(R.string.userscript_exported));
            } catch (Exception e) {
                host.runOnUiThread(() -> toast(R.string.userscript_download_failed));
            }
        }, "mt-userscript-export").start();
    }

    private void toast(int resId) {
        Toast.makeText(host, resId, Toast.LENGTH_SHORT).show();
    }
}
