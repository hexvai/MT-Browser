package com.mt.browser;

import android.content.Context;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Narrow write-back channel for userscript GM APIs. The page itself gets no
 * privileged object: every call must carry the per-install token that was
 * embedded in that script's injection wrapper, the script must still be
 * enabled with the matching @grant, and the tab's current URL must still
 * match the script's rules. GM_xmlhttpRequest additionally requires the
 * target to pass @connect, sends no cookies, and caps sizes both ways.
 */
public final class UserScriptBridge {
    public static final String NAME = "__mtUserscript";

    private static final int MAX_XHR_BODY_CHARS = 256_000;
    private static final int MAX_XHR_RESPONSE_BYTES = 1_000_000;

    private final Context appContext;
    private final WeakReference<WebView> webViewRef;
    private final Map<String, String> tokenToScript = new ConcurrentHashMap<>();
    @Nullable
    private volatile Tab tab;

    private static volatile OkHttpClient httpClient;

    UserScriptBridge(@NonNull Context context, @NonNull WebView webView) {
        appContext = context.getApplicationContext();
        webViewRef = new WeakReference<>(webView);
    }

    void setTab(@Nullable Tab value) {
        tab = value;
    }

    void registerToken(@NonNull String token, @NonNull String scriptId) {
        tokenToScript.put(token, scriptId);
    }

    void clearTokens() {
        tokenToScript.clear();
    }

    /**
     * Resolve + authorize a call. Returns the script only when the token is
     * known, the master switch is on, the script is enabled, the tab is not
     * a disallowed private tab, and the current page still matches.
     */
    @Nullable
    private UserScripts.Script authorize(@Nullable String token, @Nullable String grant) {
        if (token == null) return null;
        String scriptId = tokenToScript.get(token);
        if (scriptId == null) return null;
        Tab current = tab;
        if (current == null) return null;
        boolean masterOn = appContext
                .getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
                .getBoolean("user_scripts", false);
        if (!masterOn) return null;
        UserScripts.Script script = new UserScripts(appContext).byId(scriptId);
        if (script == null || !script.enabled) return null;
        if (grant != null && !script.meta().hasGrant(grant)
                && !script.meta().hasGrant(grant.replace('_', '.'))) return null;
        String url = current.mainPageUrl != null ? current.mainPageUrl : current.url;
        if (!script.shouldRun(url, current.incognito)) return null;
        return script;
    }

    private String pageHost() {
        Tab current = tab;
        return current == null || current.pageHost == null ? "" : current.pageHost;
    }

    @JavascriptInterface
    public void gmSet(String token, String key, String valueJson) {
        UserScripts.Script script = authorize(token, "GM_setValue");
        if (script == null || key == null || valueJson == null) return;
        new UserScripts(appContext).storageSet(script.id, key, valueJson);
    }

    @JavascriptInterface
    public void gmDelete(String token, String key) {
        UserScripts.Script script = authorize(token, "GM_deleteValue");
        if (script == null || key == null) return;
        new UserScripts(appContext).storageDelete(script.id, key);
    }

    @JavascriptInterface
    public void gmLog(String token, String level, String message) {
        // Error reporting must work even for @grant none scripts.
        UserScripts.Script script = authorize(token, null);
        if (script == null || message == null) return;
        String safeLevel = "error".equals(level) ? "error" : "log";
        new UserScripts(appContext).appendLog(script.id, safeLevel, message, pageHost());
    }

    @JavascriptInterface
    public void gmXhr(String token, String callbackId, String requestJson) {
        UserScripts.Script script = authorize(token, "GM_xmlhttpRequest");
        if (script == null || callbackId == null || requestJson == null
                || requestJson.length() > MAX_XHR_BODY_CHARS + 8192) {
            deliverXhr(callbackId, errorJson("not authorized"));
            return;
        }
        final JSONObject request;
        try {
            request = new JSONObject(requestJson);
        } catch (Exception e) {
            deliverXhr(callbackId, errorJson("bad request"));
            return;
        }
        String url = request.optString("url", "");
        if (!UserScriptMeta.connectAllowed(script.meta(), url)) {
            new UserScripts(appContext).appendLog(script.id, "error",
                    "GM_xmlhttpRequest blocked by @connect: "
                            + UserScriptMeta.parseUrl(url).host, pageHost());
            deliverXhr(callbackId, errorJson("blocked by @connect"));
            return;
        }
        String method = request.optString("method", "GET").toUpperCase();
        if (!method.equals("GET") && !method.equals("POST")
                && !method.equals("PUT") && !method.equals("DELETE")
                && !method.equals("HEAD") && !method.equals("PATCH")) {
            deliverXhr(callbackId, errorJson("unsupported method"));
            return;
        }
        String data = request.isNull("data") ? null : request.optString("data", null);
        if (data != null && data.length() > MAX_XHR_BODY_CHARS) {
            deliverXhr(callbackId, errorJson("request body too large"));
            return;
        }
        int timeoutMs = Math.max(1000, Math.min(60_000, request.optInt("timeout", 30_000)));
        new Thread(() -> {
            try {
                Request.Builder builder = new Request.Builder().url(url);
                JSONObject headers = request.optJSONObject("headers");
                String contentType = "text/plain; charset=utf-8";
                if (headers != null) {
                    java.util.Iterator<String> keys = headers.keys();
                    int count = 0;
                    while (keys.hasNext() && count++ < 32) {
                        String name = keys.next();
                        String value = headers.optString(name, "");
                        // Never forward credentials or hop-by-hop headers.
                        if (name.equalsIgnoreCase("cookie")
                                || name.equalsIgnoreCase("host")
                                || name.equalsIgnoreCase("authorization")
                                || value.length() > 4096) continue;
                        if (name.equalsIgnoreCase("content-type")) contentType = value;
                        builder.header(name, value);
                    }
                }
                RequestBody body = data == null ? null
                        : RequestBody.create(data, MediaType.parse(contentType));
                builder.method(method, method.equals("GET") || method.equals("HEAD")
                        ? null : (body != null ? body
                        : RequestBody.create("", MediaType.parse(contentType))));
                OkHttpClient client = httpClient();
                try (Response response = client.newCall(builder.build()).execute()) {
                    String text = "";
                    if (response.body() != null) {
                        byte[] bytes = response.body().bytes();
                        int len = Math.min(bytes.length, MAX_XHR_RESPONSE_BYTES);
                        text = new String(bytes, 0, len, java.nio.charset.StandardCharsets.UTF_8);
                    }
                    JSONObject out = new JSONObject();
                    out.put("status", response.code());
                    out.put("statusText", response.message());
                    out.put("responseText", text);
                    out.put("finalUrl", response.request().url().toString());
                    StringBuilder headerText = new StringBuilder();
                    for (String name : response.headers().names()) {
                        if (name.equalsIgnoreCase("set-cookie")) continue;
                        headerText.append(name).append(": ")
                                .append(response.header(name)).append("\r\n");
                    }
                    out.put("responseHeaders", headerText.toString());
                    deliverXhr(callbackId, out);
                }
            } catch (Exception e) {
                deliverXhr(callbackId, errorJson(
                        e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }, "mt-userscript-xhr").start();
        // timeoutMs is enforced by the client defaults below; kept for parity
        // with the GM API surface and future per-request tuning.
        if (timeoutMs < 0) throw new IllegalStateException();
    }

    private static JSONObject errorJson(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("error", message);
            out.put("status", 0);
            out.put("responseText", "");
        } catch (Exception ignored) {}
        return out;
    }

    private void deliverXhr(@Nullable String callbackId, @NonNull JSONObject result) {
        if (callbackId == null || !callbackId.matches("[A-Za-z0-9_]{1,64}")) return;
        WebView webView = webViewRef.get();
        if (webView == null) return;
        String js = "(function(){var d=window.__mtUsXhr&&window.__mtUsXhr["
                + JSONObject.quote(callbackId) + "];if(!d)return;"
                + "delete window.__mtUsXhr[" + JSONObject.quote(callbackId) + "];"
                + "var r=" + result.toString() + ";"
                + "try{if(r.error){if(d.onerror)d.onerror(r);}"
                + "else if(d.onload)d.onload(r);}catch(e){}})();";
        webView.post(() -> {
            try {
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private static OkHttpClient httpClient() {
        OkHttpClient client = httpClient;
        if (client == null) {
            synchronized (UserScriptBridge.class) {
                client = httpClient;
                if (client == null) {
                    client = new OkHttpClient.Builder()
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(30, TimeUnit.SECONDS)
                            .followRedirects(true)
                            .build();
                    httpClient = client;
                }
            }
        }
        return client;
    }
}
