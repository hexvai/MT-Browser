package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Stealth Mode: a single global, persistent switch that disables ONLY the
 * MediaSniff engine. Developer Tools (network/decryption/JSON/source
 * inspection, Page resources) stay fully on.
 *
 * <p>When ON:
 * <ul>
 *   <li>the injected hook is the inspector-only variant: fetch/XHR/
 *       JSON.parse/atob/CryptoJS/WebCrypto capture keeps working, but there
 *       is no media scan, no media observers, no MPD polling and no
 *       EME/SourceBuffer media hooks,</li>
 *   <li>the {@code MTMedia} JavaScript interface stays exposed for
 *       DevTools; its media report methods no-op (native guard),</li>
 *   <li>{@code shouldInterceptRequest} skips media URL monitoring but keeps
 *       inspector/resource recording and AdBlock interception,</li>
 *   <li>sniffer probes are cancelled, captured media/ClearKeys are cleared,
 *       the floating sniffer button is hidden and the media list / Capture
 *       media entry points show a disabled-by-stealth message,</li>
 *   <li>WebView remote debugging is off (it is never enabled in this app).</li>
 * </ul>
 *
 * <p>Toggling on a loaded page runs a media kill-switch script that stops
 * the media observers/timers and restores the EME/SourceBuffer/history
 * originals where our wrapper is still installed; the inspector wrappers
 * are left untouched, so DevTools capture has no gap and nothing is
 * double-wrapped. Toggling off re-installs the media parts into the loaded
 * page. No reload is forced either way.
 *
 * <p>Honest limit: because DevTools stay on, the inspector hook script and
 * the {@code MTMedia} interface are still present in pages, so a website
 * can detect those; stealth only removes the media-sniffing surface. Sites
 * can also fingerprint the browser through the user agent, WebView feature
 * surface, timing and other signals. User-installed userscripts and AdBlock
 * cosmetic/scriptlet injection are separate, user-controlled features and
 * keep working.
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

    /** Media parts of the hook script (scan/observers/EME/SourceBuffer). */
    static boolean shouldInjectMediaHooks(boolean stealth) {
        return !stealth;
    }

    /** Inspector parts of the hook script: DevTools stay on in stealth. */
    static boolean shouldInjectInspectorHooks(boolean stealth) {
        return true;
    }

    /** Exposing the MTMedia interface: needed by DevTools, always on. */
    static boolean shouldExposeBridge(boolean stealth) {
        return true;
    }

    /** Sniffer URL monitoring in shouldInterceptRequest. */
    static boolean shouldRecordMediaRequests(boolean stealth) {
        return !stealth;
    }

    /** Inspector/resource recording in shouldInterceptRequest: always on. */
    static boolean shouldRecordInspectorRequests(boolean stealth) {
        return true;
    }

    /** Floating sniffer button. */
    static boolean shouldShowFloatingButton(boolean stealth) {
        return !stealth;
    }

    /** Developer Tools / Page resources entry points: always allowed. */
    static boolean devToolsAllowed(boolean stealth) {
        return true;
    }

    /** Media list / Capture media entry points. */
    static boolean mediaCaptureAllowed(boolean stealth) {
        return !stealth;
    }

    /**
     * Media kill-switch for a page that already received the full hook
     * script: stops media observers/timers, restores EME/SourceBuffer/
     * history originals and deletes the media markers. Inspector wrappers
     * stay installed. A no-op on pages without the script.
     */
    @NonNull
    static String mediaKillSwitchScript() {
        return "(function(){try{if(window.__mtmKillMedia)"
                + "{window.__mtmKillMedia();}}catch(e){}})();";
    }

    /**
     * Re-installs the media parts into a loaded page after stealth is
     * turned off. A no-op when media is already on or the page never got
     * the hook script (the caller then injects the full script, which
     * itself no-ops if the hook is already present).
     */
    @NonNull
    static String mediaOnScript() {
        return "(function(){try{if(window.__mtmMediaOn)"
                + "{window.__mtmMediaOn();}}catch(e){}})();";
    }

    /** True for pages where toggling media hooks in-place is safe. */
    static boolean isInjectablePage(@Nullable String url) {
        return url != null
                && (url.startsWith("http://") || url.startsWith("https://"));
    }
}
