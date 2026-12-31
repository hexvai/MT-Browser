package com.mt.browser;

import android.app.Application;
import android.graphics.Color;
import android.util.Log;
import android.webkit.WebView;

/**
 * Application entry point. Warms up the WebView provider once during process
 * start so the first real tab does not pay the full Chromium initialisation
 * cost. The throw-away instance is always destroyed in {@code finally}.
 */
public final class MTBrowserApp extends Application {

    private static final String TAG = "MTBrowserApp";

    @Override
    public void onCreate() {
        super.onCreate();
        // Stealth Mode flag + remote-debugging-off before any WebView exists.
        StealthMode.init(this);
        // Must run before any WebView/profile is created in this process: removes any
        // private-profile leftovers from a previous process that was killed.
        IncognitoProfile.cleanupStaleOnStartup();
        prewarmWebView();
    }

    private void prewarmWebView() {
        WebView warm = null;
        try {
            warm = new WebView(this);
            warm.setBackgroundColor(Color.TRANSPARENT);
        } catch (Throwable t) {
            // A missing/updated WebView provider must not stop the app from starting.
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "WebView prewarm failed", t);
            }
        } finally {
            if (warm != null) {
                try {
                    warm.destroy();
                } catch (Throwable ignored) {
                    // Nothing to do.
                }
            }
        }
    }
}
