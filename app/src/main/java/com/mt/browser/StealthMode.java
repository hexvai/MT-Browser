package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Stealth Mode: a single global, persistent switch that completely disables
 * the MediaSniff engine and the Developer Tools inspection hooks.
 *
 * <p>When ON:
 * <ul>
 *   <li>no media/inspector JavaScript is injected (document-start or
 *       evaluateJavascript),</li>
 *   <li>the {@code MTMedia} JavaScript interface is not exposed to pages
 *       (and is removed from existing WebViews),</li>
 *   <li>no media URL monitoring or inspector recording happens in
 *       {@code shouldInterceptRequest} (AdBlock interception is normal
 *       browsing and stays on),</li>
 *   <li>sniffer probes are cancelled and captured media/inspector data is
 *       cleared,</li>
 *   <li>WebView remote debugging is off.</li>
 * </ul>
 *
 * <p>Already-loaded pages cannot be un-injected without a reload, so turning
 * stealth on runs a kill-switch script that restores the original
 * fetch/XHR/JSON.parse/atob/CryptoJS/WebCrypto/EME/history functions where
 * our wrapper is still the installed one and makes every remaining hook a
 * no-op. The fully clean state (no injected script at all) applies from the
 * next navigation; no reload is forced.
 *
 * <p>This is not invisibility: websites can still fingerprint the browser
 * through the user agent, WebView feature surface, timing and other signals
 * that have nothing to do with MediaSniff. User-installed userscripts and
 * AdBlock cosmetic/scriptlet injection are separate, user-controlled
 * features and keep working.
 *
 * <p>The flag is global (not per browser profile) so it cannot silently
 * change when switching profiles, and it is cached in a volatile field so
 * the intercept thread can read it without touching SharedPreferences.
 */
final class StealthMode {

    private static final String PREFS = "stealth_mode";
    private static final String KEY_ENABLED = "enabled";

    private static volatile boolean enabled;
    private static volatile boolean loaded;

    private StealthMode() {
    }

    /** Loads the persisted flag. Call before any WebView/tab is created. */
    static void init(@NonNull Context context) {
        try {
            enabled = prefs(context).getBoolean(KEY_ENABLED, false);
        } catch (RuntimeException ignored) {
            enabled = false;
        }
        loaded = true;
        applyRemoteDebugging();
    }

    static boolean isEnabled() {
        return enabled;
    }

    /** Persists the flag; applying it to live WebViews is the caller's job. */
    static void setEnabled(@NonNull Context context, boolean value) {
        enabled = value;
        loaded = true;
        try {
            prefs(context).edit().putBoolean(KEY_ENABLED, value).apply();
        } catch (RuntimeException ignored) {
            // The in-memory flag still applies for this process.
        }
        applyRemoteDebugging();
    }

    /**
     * Remote (chrome://inspect) debugging is never enabled in this app, in
     * release or debug builds; stealth keeps it explicitly off so no code
     * path can turn it on while the user expects a clean WebView.
     */
    static void applyRemoteDebugging() {
        try {
            WebView.setWebContentsDebuggingEnabled(false);
        } catch (Throwable ignored) {
            // No WebView provider: nothing to configure.
        }
    }

    @NonNull
    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------
    // Gating decisions (pure, unit-tested)
    // ------------------------------------------------------------------

    /** Media/inspector JS injection (document-start and fallback). */
    static boolean shouldInjectHooks(boolean stealth) {
        return !stealth;
    }

    /** Exposing the MTMedia JavaScript interface to pages. */
    static boolean shouldExposeBridge(boolean stealth) {
        return !stealth;
    }

    /** Sniffer URL monitoring + inspector/resource recording in intercept. */
    static boolean shouldRecordRequests(boolean stealth) {
        return !stealth;
    }

    /** Floating sniffer button. */
    static boolean shouldShowFloatingButton(boolean stealth) {
        return !stealth;
    }

    /** Developer Tools / Page resources / media list entry points. */
    static boolean devToolsAllowed(boolean stealth) {
        return !stealth;
    }

    /**
     * Kill-switch for a page that already received the hook script: restores
     * originals (registered by the script itself) and deletes our markers.
     * A no-op on pages that never got the script.
     */
    @NonNull
    static String killSwitchScript() {
        return "(function(){try{if(window.__mtmKill){window.__mtmKill();}}"
                + "catch(e){}})();";
    }

    /** True for pages where re-injecting hooks after stealth-off is safe. */
    static boolean isInjectablePage(@Nullable String url) {
        return url != null
                && (url.startsWith("http://") || url.startsWith("https://"));
    }
}
