package com.mt.browser;
import android.net.Uri;import android.webkit.CookieManager;import android.webkit.WebStorage;
import android.widget.TextView;import android.widget.Toast;
import androidx.annotation.NonNull;import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;import androidx.webkit.Profile;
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
            if (tab != null && tab.incognito && tab.incognitoProfile) {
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
        if (tab == null || !tab.incognito || !tab.incognitoProfile) {
            return null;
        }
        if (tab.webView != null) {
            Profile live = IncognitoProfile.profileOf(tab.webView);
            if (live != null) {
                host.incognitoProfile = live;
                return live;
            }
        }
        return activeIncognitoProfile();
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
    private CookieManager cookieManagerForTab(@Nullable Tab tab) {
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

    void showSiteCookiesDialog() {
        final Tab originTab = host.getActiveTab();
        String url = host.webView == null ? null : host.webView.getUrl();
        if (url == null || url.isEmpty()) {
            Toast.makeText(host, R.string.no_site_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        String cookie = cookieManagerForTab(originTab).getCookie(url);
        if (cookie == null || cookie.trim().isEmpty()) {
            Toast.makeText(host, R.string.no_site_cookies, Toast.LENGTH_SHORT).show();
            return;
        }
        String hostName = host.extractDomain(url);
        if (hostName.isEmpty()) {
            hostName = url;
        }
        new AlertDialog.Builder(host)
                .setTitle(host.getString(R.string.site_cookies_title, hostName))
                .setMessage(maskCookies(cookie))
                .setPositiveButton(R.string.clear, (dialog, which) -> {
                    clearCookiesForUrl(url, originTab);
                    Toast.makeText(host, R.string.site_cookies_cleared,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.close, null)
                .show();
    }

    @NonNull
    private String maskCookies(@NonNull String cookie) {
        StringBuilder out = new StringBuilder();
        for (String part : cookie.split(";")) {
            String name = part.split("=", 2)[0].trim();
            if (!name.isEmpty()) {
                if (out.length() > 0) out.append("\n");
                out.append(name).append(" = ••••");
            }
        }
        return out.toString();
    }

    private void clearCookiesForUrl(@Nullable String url, @Nullable Tab tab) {
        if (url == null || url.isEmpty()) {
            return;
        }
        try {
            CookieManager manager = cookieManagerForTab(tab);
            String cookie = manager.getCookie(url);
            if (cookie != null) {
                for (String part : cookie.split(";")) {
                    String name = part.split("=", 2)[0].trim();
                    if (!name.isEmpty()) {
                        String hostName = Uri.parse(url).getHost();
                        String[] paths = {"/", Uri.parse(url).getPath()};
                        for (String path : paths) {
                            if (path == null || path.isEmpty()) continue;
                            manager.setCookie(url, name + "=; Max-Age=0; path=" + path);
                            if (hostName != null) {
                                manager.setCookie(url, name + "=; Max-Age=0; path=" + path
                                        + "; domain=" + hostName);
                                manager.setCookie(url, name + "=; Max-Age=0; path=" + path
                                        + "; domain=." + hostName);
                            }
                        }
                    }
                }
            }
            manager.flush();
        } catch (Exception ignored) {
        }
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
