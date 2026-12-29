package com.mt.browser;

import java.net.URI;
import java.util.Locale;

/**
 * Pure decisions for {@code WebViewClient.onReceivedSslError}.
 *
 * <p>The handler must always cancel; the only question is whether the error
 * belongs to the main page being loaded (show the error page / HTTPS-upgrade
 * warning) or to a subresource (cancel silently, leave the page open).
 * {@code SslError} carries no main-frame flag, so the failing URL is matched
 * against the tracked main-page URL of the tab. {@code view.getUrl()} is
 * never consulted: during a navigation it can still be the old page.
 */
final class SslErrorLogic {

    // android.net.http.SslError primary-error codes, duplicated as plain ints
    // so this class stays unit-testable without the Android runtime.
    static final int SSL_NOTYETVALID = 0;
    static final int SSL_EXPIRED = 1;
    static final int SSL_IDMISMATCH = 2;
    static final int SSL_UNTRUSTED = 3;
    static final int SSL_DATE_INVALID = 4;
    static final int SSL_INVALID = 5;

    private SslErrorLogic() {
    }

    /**
     * True when {@code errorUrl} is the tracked main page.
     *
     * <p>Normalization: scheme/host lower-cased, default port dropped,
     * empty path treated as "/", fragment ignored. An exact normalized
     * match (query included) is a match. Same scheme/host/port/path with a
     * different query is also a match: a server redirect can add or change
     * query parameters after the tracked URL was recorded, and a
     * subresource sharing the page's exact path is not a realistic shape
     * (assets live at their own paths). A different host or path is a
     * subresource and never matches.
     */
    static boolean matchesMainPage(String errorUrl, String trackedMainPageUrl) {
        Parts error = parse(errorUrl);
        Parts tracked = parse(trackedMainPageUrl);
        if (error == null || tracked == null) {
            return false;
        }
        return error.scheme.equals(tracked.scheme)
                && error.host.equals(tracked.host)
                && error.port == tracked.port
                && error.path.equals(tracked.path);
    }

    /** Host of a URL for the error page, or "" when it cannot be parsed. */
    static String hostOf(String url) {
        Parts parts = parse(url);
        return parts == null ? "" : parts.host;
    }

    /** Stable reason key for a SslError primary-error code. */
    static String reasonKey(int primaryError) {
        switch (primaryError) {
            case SSL_EXPIRED:
                return "expired";
            case SSL_NOTYETVALID:
                return "not_yet_valid";
            case SSL_IDMISMATCH:
                return "wrong_host";
            case SSL_UNTRUSTED:
                return "untrusted";
            case SSL_DATE_INVALID:
                return "bad_date";
            case SSL_INVALID:
            default:
                return "invalid";
        }
    }

    private static final class Parts {
        final String scheme;
        final String host;
        final int port;
        final String path;

        Parts(String scheme, String host, int port, String path) {
            this.scheme = scheme;
            this.host = host;
            this.port = port;
            this.path = path;
        }
    }

    private static Parts parse(String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) {
                return null;
            }
            scheme = scheme.toLowerCase(Locale.US);
            host = host.toLowerCase(Locale.US);
            int port = uri.getPort();
            if (port == defaultPort(scheme)) {
                port = -1;
            }
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            return new Parts(scheme, host, port, path);
        } catch (Exception e) {
            return null;
        }
    }

    private static int defaultPort(String scheme) {
        if ("https".equals(scheme)) {
            return 443;
        }
        if ("http".equals(scheme)) {
            return 80;
        }
        return -1;
    }
}
