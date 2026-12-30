package com.mt.browser;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.text.InputType;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Smart Translation (Phase 4). Provider interface with two implementations:
 * a user-configured LibreTranslate-compatible endpoint (endpoint + optional
 * API key entered in Settings, stored locally, never hardcoded) and the
 * Google Translate web fallback. Page text is uploaded only after explicit
 * consent for that provider host; private tabs ask every time and never
 * write translation history.
 */
final class TranslateController {

    interface Provider {
        String displayName();

        /** Host page text is sent to, for the consent dialog. */
        String consentHost();

        void translate(List<String> texts, String source, String target,
                       Callback callback);
    }

    interface Callback {
        void onResult(List<String> translated);

        void onError(String message);
    }

    static final String PROVIDER_NONE = "none";
    static final String PROVIDER_LIBRE = "libre";
    static final String PROVIDER_GOOGLE = "google";

    private static final String PREFS = "mt_translate";
    private static final int MAX_NODES = 400;
    private static final int MAX_PAGE_CHARS = 30_000;
    private static final int MAX_HISTORY = 50;

    private final MainActivity host;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();

    TranslateController(@NonNull MainActivity host) {
        this.host = host;
    }

    // ------------------------------------------------------------ settings

    private SharedPreferences prefs() {
        return host.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String providerType() {
        return prefs().getString("provider", PROVIDER_NONE);
    }

    String endpoint() {
        return prefs().getString("endpoint", "");
    }

    String targetLanguage() {
        String saved = prefs().getString("target", "");
        if (TranslateLogic.isKnownLanguage(saved)) {
            return saved;
        }
        String locale = TranslateLogic.baseCode(Locale.getDefault().getLanguage());
        return TranslateLogic.isKnownLanguage(locale) ? locale : "bn";
    }

    @Nullable
    private Provider provider() {
        if (PROVIDER_LIBRE.equals(providerType())) {
            String endpoint = TranslateLogic.cleanEndpoint(endpoint());
            if (endpoint.isEmpty()) {
                return null;
            }
            return new LibreProvider(endpoint, prefs().getString("api_key", ""));
        }
        return null;
    }

    private final class LibreProvider implements Provider {
        private final String endpoint;
        private final String apiKey;

        LibreProvider(String endpoint, String apiKey) {
            this.endpoint = endpoint;
            this.apiKey = apiKey == null ? "" : apiKey;
        }

        @Override
        public String displayName() {
            return "LibreTranslate (" + TranslateLogic.hostOf(endpoint) + ")";
        }

        @Override
        public String consentHost() {
            return TranslateLogic.hostOf(endpoint);
        }

        @Override
        public void translate(List<String> texts, String source, String target,
                              Callback callback) {
            bg.execute(() -> {
                try {
                    String body = TranslateLogic.libreRequestBody(
                            texts, source, target, apiKey);
                    Request request = new Request.Builder()
                            .url(endpoint + "/translate")
                            .post(RequestBody.create(body,
                                    MediaType.parse("application/json")))
                            .build();
                    try (Response response = http.newCall(request).execute()) {
                        String json = response.body() == null ? ""
                                : response.body().string();
                        if (json.length() > 2_000_000) {
                            json = json.substring(0, 2_000_000);
                        }
                        List<String> parsed = response.isSuccessful()
                                ? TranslateLogic.parseLibreResponse(
                                        json, texts.size())
                                : null;
                        if (parsed != null) {
                            host.runOnUiThread(() -> callback.onResult(parsed));
                        } else {
                            String error = TranslateLogic.libreError(json);
                            String message = !error.isEmpty() ? error
                                    : "HTTP " + response.code();
                            host.runOnUiThread(() -> callback.onError(message));
                        }
                    }
                } catch (IOException e) {
                    host.runOnUiThread(() -> callback.onError(
                            host.getString(R.string.translate_network_error)));
                }
            });
        }
    }

    // -------------------------------------------------------------- consent

    /**
     * Runs {@code action} after upload consent for {@code consentHost}.
     * Normal tabs remember consent per host; private tabs ask every time.
     */
    private void withConsent(String consentHost, boolean incognito,
                             Runnable action) {
        String key = "consent_" + consentHost;
        if (!incognito && prefs().getBoolean(key, false)) {
            action.run();
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.translate_consent_title)
                .setMessage(host.getString(incognito
                                ? R.string.translate_consent_private
                                : R.string.translate_consent_message,
                        consentHost))
                .setPositiveButton(R.string.translate_allow, (d, w) -> {
                    if (!incognito) {
                        prefs().edit().putBoolean(key, true).apply();
                    }
                    action.run();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------- page flow

    void translateCurrentPage() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        if (tab.translated) {
            restorePage(tab);
            return;
        }
        String type = providerType();
        if (PROVIDER_GOOGLE.equals(type)) {
            googleWebTranslate(tab);
            return;
        }
        Provider provider = provider();
        if (provider == null) {
            showSetupDialog();
            return;
        }
        withConsent(provider.consentHost(), tab.incognito,
                () -> collectAndTranslate(tab, provider));
    }

    private void googleWebTranslate(Tab tab) {
        String url = tab.webView.getUrl();
        if (url == null || !(url.startsWith("http://")
                || url.startsWith("https://"))) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        withConsent("translate.google.com", tab.incognito, () -> {
            try {
                host.browserController.loadInActiveTab(
                        "https://translate.google.com/translate?sl=auto&tl="
                                + targetLanguage() + "&u="
                                + URLEncoder.encode(url, "UTF-8"));
            } catch (Exception e) {
                Toast.makeText(host, R.string.error_unknown,
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static final String COLLECT_JS =
            "(function(){"
                    + "var skip={SCRIPT:1,STYLE:1,NOSCRIPT:1,CODE:1,PRE:1,"
                    + "TEXTAREA:1,INPUT:1,SELECT:1,OPTION:1};"
                    + "var nodes=[],texts=[],total=0;"
                    + "if(!document.body)return JSON.stringify({lang:'',texts:[]});"
                    + "var walker=document.createTreeWalker(document.body,"
                    + "NodeFilter.SHOW_TEXT,{acceptNode:function(n){"
                    + "var p=n.parentElement;"
                    + "if(!p||skip[p.tagName])return NodeFilter.FILTER_REJECT;"
                    + "var t=n.nodeValue;"
                    + "if(!t||t.trim().length<2)return NodeFilter.FILTER_REJECT;"
                    + "return NodeFilter.FILTER_ACCEPT;}});"
                    + "var n;while((n=walker.nextNode())&&nodes.length<"
                    + MAX_NODES + "&&total<" + MAX_PAGE_CHARS + "){"
                    + "nodes.push(n);texts.push(n.nodeValue);"
                    + "total+=n.nodeValue.length;}"
                    + "window.__mtTr={nodes:nodes,originals:texts.slice()};"
                    + "return JSON.stringify({lang:"
                    + "document.documentElement.lang||'',texts:texts});"
                    + "})();";

    private void collectAndTranslate(Tab tab, Provider provider) {
        tab.webView.evaluateJavascript(COLLECT_JS, result -> {
            List<String> texts = new ArrayList<>();
            String htmlLang = "";
            try {
                String json = new org.json.JSONTokener(result)
                        .nextValue().toString();
                JSONObject object = new JSONObject(json);
                htmlLang = object.optString("lang", "");
                JSONArray array = object.optJSONArray("texts");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        texts.add(array.optString(i, ""));
                    }
                }
            } catch (Exception ignored) {
            }
            if (texts.isEmpty()) {
                Toast.makeText(host, R.string.translate_no_text,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            StringBuilder sample = new StringBuilder();
            for (String text : texts) {
                sample.append(text).append(' ');
                if (sample.length() > 4000) break;
            }
            String source = TranslateLogic.detectLanguage(
                    htmlLang, sample.toString());
            String target = targetLanguage();
            if (!source.isEmpty() && source.equals(target)) {
                Toast.makeText(host, host.getString(
                                R.string.translate_already,
                                TranslateLogic.languageName(target)),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(host, R.string.translate_working,
                    Toast.LENGTH_SHORT).show();
            translateBatches(provider, texts, source, target,
                    new Callback() {
                        @Override
                        public void onResult(List<String> translated) {
                            applyTranslation(tab, translated, target);
                            if (!tab.incognito) {
                                addHistory(source, target,
                                        tab.title == null ? "" : tab.title,
                                        host.getString(
                                                R.string.translate_page_history,
                                                TranslateLogic.languageName(target)));
                            }
                        }

                        @Override
                        public void onError(String message) {
                            // Original page is untouched on any failure.
                            Toast.makeText(host, host.getString(
                                            R.string.translate_failed, message),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
        });
    }

    private void translateBatches(Provider provider, List<String> texts,
                                  String source, String target,
                                  Callback callback) {
        List<List<Integer>> batches = TranslateLogic.batches(texts, 40, 8000);
        List<String> results = new ArrayList<>(
                java.util.Collections.nCopies(texts.size(), ""));
        translateBatch(provider, texts, batches, 0, source, target, results,
                callback);
    }

    private void translateBatch(Provider provider, List<String> texts,
                                List<List<Integer>> batches, int index,
                                String source, String target,
                                List<String> results, Callback callback) {
        if (index >= batches.size()) {
            callback.onResult(results);
            return;
        }
        List<Integer> batch = batches.get(index);
        List<String> chunk = new ArrayList<>();
        for (int i : batch) {
            chunk.add(texts.get(i));
        }
        provider.translate(chunk, source, target, new Callback() {
            @Override
            public void onResult(List<String> translated) {
                for (int i = 0; i < batch.size(); i++) {
                    results.set(batch.get(i), translated.get(i));
                }
                translateBatch(provider, texts, batches, index + 1,
                        source, target, results, callback);
            }

            @Override
            public void onError(String message) {
                callback.onError(message);
            }
        });
    }

    private void applyTranslation(Tab tab, List<String> translated,
                                  String target) {
        JSONArray array = new JSONArray();
        for (String text : translated) {
            array.put(text);
        }
        String js = "(function(arr){var s=window.__mtTr;if(!s)return 0;"
                + "var c=0;for(var i=0;i<s.nodes.length&&i<arr.length;i++){"
                + "var orig=s.originals[i];"
                + "var lead=orig.match(/^\\s*/)[0];"
                + "var trail=orig.match(/\\s*$/)[0];"
                + "s.nodes[i].nodeValue=lead+String(arr[i]).trim()+trail;c++;}"
                + "return c;})(" + array.toString() + ");";
        tab.webView.evaluateJavascript(js, result -> {
            tab.translated = true;
            tab.translatedLang = target;
            Toast.makeText(host, host.getString(R.string.translate_done,
                            TranslateLogic.languageName(target)),
                    Toast.LENGTH_SHORT).show();
        });
    }

    private void restorePage(Tab tab) {
        String js = "(function(){var s=window.__mtTr;if(!s)return 0;"
                + "for(var i=0;i<s.nodes.length;i++){"
                + "s.nodes[i].nodeValue=s.originals[i];}return s.nodes.length;})();";
        tab.webView.evaluateJavascript(js, result -> {
            tab.translated = false;
            tab.translatedLang = null;
            Toast.makeText(host, R.string.translate_restored,
                    Toast.LENGTH_SHORT).show();
        });
    }

    // -------------------------------------------------------- selection flow

    void translateSelection() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        tab.webView.evaluateJavascript(
                "(function(){var s=window.getSelection();"
                        + "return s?s.toString():'';})();",
                result -> {
                    String selected = "";
                    try {
                        selected = new org.json.JSONTokener(result)
                                .nextValue().toString().trim();
                    } catch (Exception ignored) {
                    }
                    if (selected.isEmpty()) {
                        Toast.makeText(host, R.string.translate_select_first,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    showSelectionDialog(tab, selected);
                });
    }

    private void showSelectionDialog(Tab tab, String selected) {
        String source = TranslateLogic.detectLanguage("", selected);
        LinearLayout box = columnBox();
        TextView original = text(selected, 15, false);
        TextView resultView = text("", 15, false);
        resultView.setVisibility(View.GONE);
        TextView targetLabel = text(host.getString(R.string.translate_to,
                TranslateLogic.languageName(targetLanguage())), 14, true);
        box.addView(original);
        box.addView(targetLabel);
        box.addView(resultView);
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(R.string.translate_selection)
                .setView(scroll(box))
                .setPositiveButton(R.string.translate_action, null)
                .setNeutralButton(R.string.copy, (d, w) -> {
                    String value = resultView.getText().toString();
                    host.copyToClipboard(value.isEmpty() ? selected : value);
                })
                .setNegativeButton(R.string.close, null)
                .create();
        targetLabel.setOnClickListener(v -> pickLanguage(code -> {
            prefs().edit().putString("target", code).apply();
            targetLabel.setText(host.getString(R.string.translate_to,
                    TranslateLogic.languageName(code)));
        }));
        dialog.setOnShowListener(ignored ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(v -> {
                            Provider provider = provider();
                            if (provider == null) {
                                dialog.dismiss();
                                showSetupDialog();
                                return;
                            }
                            withConsent(provider.consentHost(), tab.incognito,
                                    () -> provider.translate(
                                            java.util.Collections
                                                    .singletonList(selected),
                                            source, targetLanguage(),
                                            new Callback() {
                                                @Override
                                                public void onResult(
                                                        List<String> translated) {
                                                    resultView.setText(
                                                            translated.get(0));
                                                    resultView.setVisibility(
                                                            View.VISIBLE);
                                                    if (!tab.incognito) {
                                                        addHistory(source,
                                                                targetLanguage(),
                                                                selected,
                                                                translated.get(0));
                                                    }
                                                }

                                                @Override
                                                public void onError(
                                                        String message) {
                                                    Toast.makeText(host,
                                                            host.getString(
                                                                    R.string.translate_failed,
                                                                    message),
                                                            Toast.LENGTH_LONG)
                                                            .show();
                                                }
                                            }));
                        }));
        dialog.show();
    }

    // -------------------------------------------------------------- history

    private SharedPreferences historyPrefs() {
        return host.getSharedPreferences(
                BrowserProfiles.prefsName("mt_translate_history",
                        BrowserProfiles.activeId(host)),
                Context.MODE_PRIVATE);
    }

    private void addHistory(String source, String target, String original,
                            String translated) {
        try {
            JSONArray array = new JSONArray(
                    historyPrefs().getString("entries", "[]"));
            JSONObject entry = new JSONObject();
            entry.put("source", source == null ? "" : source);
            entry.put("target", target);
            entry.put("original", cap(original, 500));
            entry.put("translated", cap(translated, 500));
            entry.put("at", System.currentTimeMillis());
            JSONArray next = new JSONArray();
            next.put(entry);
            for (int i = 0; i < array.length() && next.length() < MAX_HISTORY;
                 i++) {
                next.put(array.get(i));
            }
            historyPrefs().edit().putString("entries", next.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private static String cap(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    void showHistory() {
        try {
            JSONArray array = new JSONArray(
                    historyPrefs().getString("entries", "[]"));
            if (array.length() == 0) {
                Toast.makeText(host, R.string.translate_history_empty,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            CharSequence[] labels = new CharSequence[array.length()];
            for (int i = 0; i < array.length(); i++) {
                JSONObject entry = array.optJSONObject(i);
                labels[i] = TranslateLogic.languageName(
                        entry.optString("source")) + " → "
                        + TranslateLogic.languageName(entry.optString("target"))
                        + "\n" + entry.optString("original")
                        + "\n" + entry.optString("translated");
            }
            new AlertDialog.Builder(host)
                    .setTitle(R.string.translate_history)
                    .setItems(labels, (d, which) -> {
                        JSONObject entry = array.optJSONObject(which);
                        host.copyToClipboard(entry.optString("translated"));
                        Toast.makeText(host, R.string.inspector_copied,
                                Toast.LENGTH_SHORT).show();
                    })
                    .setNeutralButton(R.string.clear, (d, w) ->
                            historyPrefs().edit().remove("entries").apply())
                    .setNegativeButton(R.string.close, null)
                    .show();
        } catch (Exception e) {
            Toast.makeText(host, R.string.translate_history_empty,
                    Toast.LENGTH_SHORT).show();
        }
    }

    // --------------------------------------------------------- settings UI

    void showSetupDialog() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.translate_setup_title)
                .setMessage(R.string.translate_setup_message)
                .setPositiveButton(R.string.translate_setup_libre,
                        (d, w) -> showSettingsDialog())
                .setNeutralButton(R.string.translate_setup_google, (d, w) -> {
                    prefs().edit().putString("provider", PROVIDER_GOOGLE).apply();
                    Tab tab = host.getActiveTab();
                    if (tab != null && !tab.start) {
                        googleWebTranslate(tab);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void showSettingsDialog() {
        LinearLayout box = columnBox();
        String type = providerType();
        TextView providerRow = row(host.getString(R.string.translate_provider,
                PROVIDER_LIBRE.equals(type)
                        ? "LibreTranslate"
                        : PROVIDER_GOOGLE.equals(type)
                        ? "Google Translate (web)"
                        : host.getString(R.string.translate_provider_none)));
        providerRow.setOnClickListener(v -> new AlertDialog.Builder(host)
                .setTitle(R.string.translate_provider_title)
                .setSingleChoiceItems(new CharSequence[]{
                                host.getString(R.string.translate_provider_none),
                                "LibreTranslate",
                                "Google Translate (web)"},
                        PROVIDER_LIBRE.equals(providerType()) ? 1
                                : PROVIDER_GOOGLE.equals(providerType()) ? 2 : 0,
                        (d, which) -> {
                            prefs().edit().putString("provider",
                                    which == 1 ? PROVIDER_LIBRE
                                            : which == 2 ? PROVIDER_GOOGLE
                                            : PROVIDER_NONE).apply();
                            d.dismiss();
                            showSettingsDialog();
                        })
                .show());
        box.addView(providerRow);

        EditText endpointInput = input(endpoint(),
                host.getString(R.string.translate_endpoint_hint),
                InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(label(R.string.translate_endpoint));
        box.addView(endpointInput);
        EditText keyInput = input(prefs().getString("api_key", ""),
                host.getString(R.string.translate_api_key_hint),
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(label(R.string.translate_api_key));
        box.addView(keyInput);
        box.addView(text(host.getString(R.string.translate_key_note), 12, true));

        TextView targetRow = row(host.getString(R.string.translate_to,
                TranslateLogic.languageName(targetLanguage())));
        targetRow.setOnClickListener(v -> pickLanguage(code -> {
            prefs().edit().putString("target", code).apply();
            targetRow.setText(host.getString(R.string.translate_to,
                    TranslateLogic.languageName(code)));
        }));
        box.addView(targetRow);

        TextView historyRow = row(host.getString(R.string.translate_history));
        historyRow.setOnClickListener(v -> showHistory());
        box.addView(historyRow);

        new AlertDialog.Builder(host)
                .setTitle(R.string.translation)
                .setView(scroll(box))
                .setPositiveButton(R.string.done, (d, w) -> {
                    String cleaned = TranslateLogic.cleanEndpoint(
                            endpointInput.getText().toString());
                    prefs().edit()
                            .putString("endpoint", cleaned)
                            .putString("api_key",
                                    keyInput.getText().toString().trim())
                            .apply();
                    if (PROVIDER_LIBRE.equals(providerType())
                            && cleaned.isEmpty()) {
                        Toast.makeText(host,
                                R.string.translate_endpoint_invalid,
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void pickLanguage(java.util.function.Consumer<String> onPick) {
        CharSequence[] labels = new CharSequence[TranslateLogic.LANGUAGES.length];
        int selected = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = TranslateLogic.LANGUAGES[i][1]
                    + " (" + TranslateLogic.LANGUAGES[i][0] + ")";
            if (TranslateLogic.LANGUAGES[i][0].equals(targetLanguage())) {
                selected = i;
            }
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.translate_target_language)
                .setSingleChoiceItems(labels, selected, (d, which) -> {
                    onPick.accept(TranslateLogic.LANGUAGES[which][0]);
                    d.dismiss();
                })
                .show();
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
        view.setPadding(0, host.dp(6), 0, host.dp(6));
        return view;
    }

    private TextView label(int res) {
        return text(host.getString(res), 13, true);
    }

    private TextView row(String value) {
        TextView view = text(value, 16, false);
        view.setMinimumHeight(host.dp(52));
        view.setGravity(android.view.Gravity.CENTER_VERTICAL);
        view.setBackgroundResource(
                android.R.drawable.list_selector_background);
        view.setClickable(true);
        view.setFocusable(true);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return view;
    }

    private EditText input(String value, String hint, int type) {
        EditText input = new EditText(host);
        input.setText(value);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setInputType(type);
        return input;
    }
}
