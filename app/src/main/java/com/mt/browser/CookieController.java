package com.mt.browser;
import android.net.Uri;import android.webkit.CookieManager;import android.webkit.WebStorage;
import android.widget.TextView;import android.widget.Toast;
import androidx.annotation.NonNull;import androidx.annotation.Nullable;
import androidx.webkit.Profile;
/** Cookie/profile scoping: normal vs isolated incognito profile stores. */
final class CookieController {
    private final MainActivity host;
    CookieController(MainActivity host){this.host=host;}
    /** Cookie lookup scoped to the tab's WebKit profile; default manager for normal host.tabs. */
    @Nullable
    String resolveCookieForUrl(@Nullable Tab tab, @Nullable String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        try {
            if (tab != null && tab.profileBound) {
                // Strictly profile-scoped: never fall back to the default CookieManager.
                Profile profile = profileForTab(tab);
                if (profile == null) {
                    return null;
                }
                return profile.getCookieManager().getCookie(url);
            }
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception e) {
            return null;
        }
    }

    /** Profile backing an isolated private tab, or null for normal/fallback host.tabs. */
    @Nullable
    Profile profileForTab(@Nullable Tab tab) {
        if (tab == null || !tab.profileBound) {
            return null;
        }
        if (tab.webView != null) {
            Profile live = IncognitoProfile.boundProfile(tab.webView);
            if (live != null && !"Default".equals(live.getName())) {
                if (tab.incognito) {
                    host.incognitoProfile = live;
                }
                return live;
            }
        }
        return tab.incognito ? activeIncognitoProfile() : null;
    }

    /** Returns the private profile already resident in this process, if any. */
    @Nullable
    private Profile activeIncognitoProfile() {
        if (host.incognitoProfile != null) {
            return host.incognitoProfile;
        }
        host.incognitoProfile = IncognitoProfile.getLoadedProfile();
        return host.incognitoProfile;
    }

    /** CookieManager scoped to the tab's profile (default manager for normal host.tabs). */
    @NonNull
    CookieManager cookieManagerForTab(@Nullable Tab tab) {
        Profile profile = profileForTab(tab);
        if (profile != null) {
            try {
                return profile.getCookieManager();
            } catch (Exception ignored) {
                // Fall through to the default manager only if the provider failed.
            }
        }
        return CookieManager.getInstance();
    }

    /** WebStorage scoped to the tab's profile (default for normal tabs). */
    @NonNull
    WebStorage webStorageForTab(@Nullable Tab tab) {
        Profile profile = profileForTab(tab);
        if (profile != null) {
            try {
                return profile.getWebStorage();
            } catch (Exception ignored) {
                // Fall through to the default store only if the provider failed.
            }
        }
        return WebStorage.getInstance();
    }

    void clearIncognitoProfileData() {
        host.permissionManager.sitePermissions().clearSession();
        Profile profile = activeIncognitoProfile();
        if (profile != null) {
            IncognitoProfile.clearData(profile);
        }
    }

    void applyCookieSettings() {
        try {
            boolean accept = host.browserSettings.isAcceptCookies();
            CookieManager normal = CookieManager.getInstance();
            normal.setAcceptCookie(accept);
            for (Tab tab : host.tabs) {
                if (tab.webView == null) {
                    continue;
                }
                CookieManager manager = cookieManagerForTab(tab);
                if (manager != normal) {
                    manager.setAcceptCookie(accept);
                }
                manager.setAcceptThirdPartyCookies(tab.webView,
                        !tab.incognito && host.browserSettings.isThirdPartyCookies());
            }
        } catch (Exception ignored) {
        }
    }

    void updateCookieSummary(@Nullable TextView summary) {
        if (summary == null) {
            return;
        }
        String url = host.webView == null ? null : host.webView.getUrl();
        if (url == null || url.isEmpty()) {
            summary.setText(R.string.no_site_loaded);
            return;
        }
        String hostName = host.extractDomain(url);
        if (hostName.isEmpty()) {
            hostName = url;
        }
        String cookie = cookieManagerForTab(host.getActiveTab()).getCookie(url);
        int count = cookie == null || cookie.trim().isEmpty()
                ? 0 : cookie.split(";").length;
        summary.setText(host.getString(R.string.cookie_summary, count, hostName));
    }

    /** Site cookies now live in the unified Website Data inspector. */
    void showSiteCookiesDialog() {
        host.showWebsiteData();
    }

    void clearSiteDataFor(@Nullable String url) {
        // CookieManager is process-global: wiping cookies here would log the
        // same site out in normal host.tabs too, so only origin storage is cleared.
        if (url == null || url.isEmpty()) {
            return;
        }
        try {
            Uri uri = Uri.parse(url);
            if (uri.getScheme() != null && uri.getHost() != null) {
                WebStorage.getInstance().deleteOrigin(
                        uri.getScheme() + "://" + uri.getHost());
            }
        } catch (Exception ignored) {
        }
    }

    /** Flushes both the normal and (if loaded) isolated private cookie store. */
    void flushCookies() {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }
        Profile profile = activeIncognitoProfile();
        if (profile != null) {
            try {
                profile.getCookieManager().flush();
            } catch (Exception ignored) {
            }
        }
    }

}
