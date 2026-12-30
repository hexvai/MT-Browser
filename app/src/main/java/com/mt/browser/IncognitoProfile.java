package com.mt.browser;

import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

/**
 * Helpers for the isolated WebKit profile used by private/incognito tabs.
 *
 * <p>When the WebView provider supports {@link WebViewFeature#MULTI_PROFILE}, private
 * tabs are bound to a dedicated profile whose cookie jar, web storage, geolocation
 * permissions and HTTP cache are completely separate from the normal browsing profile.
 * The profile is persisted by Chromium, so:
 * <ul>
 *     <li>its data is wiped when the last private tab closes, and</li>
 *     <li>any leftovers from a killed process are deleted at the next process start
 *     before the profile is loaded into memory.</li>
 * </ul>
 *
 * <p>Older WebView providers without multi-profile support simply fall back to the
 * default profile; private tabs still stay out of history and are never restored.
 */
final class IncognitoProfile {

    private static final String TAG = "IncognitoProfile";

    /** Fixed name; never the "Default" profile. */
    static final String PROFILE_NAME = "incognito";

    private IncognitoProfile() {
    }

    static boolean isSupported() {
        try {
            return WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Binds {@code webView} to the private profile. Must be called immediately after
     * creating the WebView, before any settings, clients or JavaScript are attached.
     *
     * @return the bound profile, or {@code null} when the provider does not support
     *         multi-profile (the caller then keeps the legacy fallback behaviour)
     */
    @Nullable
    static Profile bind(@NonNull WebView webView) {
        return bindNamed(webView, PROFILE_NAME);
    }

    /** Binds a WebView to a named profile (custom browser profiles, Phase 2). */
    @Nullable
    static Profile bindNamed(@NonNull WebView webView, @NonNull String name) {
        if (!isSupported()) {
            return null;
        }
        try {
            WebViewCompat.setProfile(webView, name);
            return WebViewCompat.getProfile(webView);
        } catch (Throwable t) {
            Log.w(TAG, "WebView profile unavailable: " + name, t);
            return null;
        }
    }

    /** The profile a WebView is bound to, whatever its name, or null. */
    @Nullable
    static Profile boundProfile(@NonNull WebView webView) {
        if (!isSupported()) {
            return null;
        }
        try {
            return WebViewCompat.getProfile(webView);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Deletes a named profile's data. A resident profile cannot be deleted, so
     * fall back to wiping its cookies/storage and report that honestly.
     *
     * @return true when the profile itself was deleted
     */
    static boolean deleteNamed(@NonNull String name) {
        if (!isSupported() || PROFILE_NAME.equals(name)) {
            return false;
        }
        try {
            ProfileStore.getInstance().deleteProfile(name);
            return true;
        } catch (IllegalStateException resident) {
            try {
                Profile profile = ProfileStore.getInstance().getProfile(name);
                clearData(profile);
            } catch (Throwable ignored) {
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns the private profile only when {@code webView} is actually bound to it. */
    @Nullable
    static Profile profileOf(@NonNull WebView webView) {
        if (!isSupported()) {
            return null;
        }
        try {
            Profile profile = WebViewCompat.getProfile(webView);
            if (profile != null && PROFILE_NAME.equals(profile.getName())) {
                return profile;
            }
        } catch (Throwable ignored) {
            // Destroyed or unsupported WebView: treat as not profile-scoped.
        }
        return null;
    }

    /** Returns the already-resident private profile without creating one. */
    @Nullable
    static Profile getLoadedProfile() {
        if (!isSupported()) {
            return null;
        }
        try {
            return ProfileStore.getInstance().getProfile(PROFILE_NAME);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Deletes private-profile data left over from a previous process. Must run in
     * {@code Application.onCreate} before the private profile is loaded into memory
     * (deleting a resident profile throws {@link IllegalStateException}).
     */
    static void cleanupStaleOnStartup() {
        if (!isSupported()) {
            return;
        }
        try {
            ProfileStore.getInstance().deleteProfile(PROFILE_NAME);
        } catch (IllegalStateException alreadyLoaded) {
            // Chromium already made the profile resident; wipe its data instead.
            clearData(getLoadedOrCreate());
        } catch (Throwable t) {
            Log.w(TAG, "Could not clean stale private profile", t);
        }
    }

    @Nullable
    private static Profile getLoadedOrCreate() {
        try {
            ProfileStore store = ProfileStore.getInstance();
            Profile profile = store.getProfile(PROFILE_NAME);
            return profile != null ? profile : store.getOrCreateProfile(PROFILE_NAME);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Wipes cookies, web storage and geolocation grants of the private profile without
     * touching the default profile used by normal tabs.
     */
    static void clearData(@Nullable Profile profile) {
        if (profile == null) {
            return;
        }
        try {
            profile.getWebStorage().deleteAllData();
        } catch (Throwable t) {
            Log.w(TAG, "Could not clear private web storage", t);
        }
        try {
            profile.getGeolocationPermissions().clearAll();
        } catch (Throwable t) {
            Log.w(TAG, "Could not clear private geolocation permissions", t);
        }
        try {
            final CookieManager cookies = profile.getCookieManager();
            cookies.removeAllCookies(removed -> {
                try {
                    cookies.flush();
                } catch (Throwable ignored) {
                    // Profile/WebView already gone.
                }
            });
            cookies.flush();
        } catch (Throwable t) {
            Log.w(TAG, "Could not clear private cookies", t);
        }
    }
}
