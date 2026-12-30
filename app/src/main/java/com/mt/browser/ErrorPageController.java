package com.mt.browser;
import android.webkit.WebView;import android.webkit.WebViewClient;
import androidx.annotation.NonNull;
/** In-tab error pages (null-origin) and WebView error-code messages. */
final class ErrorPageController {
    private final MainActivity host;
    ErrorPageController(MainActivity host){this.host=host;}
    void showErrorPage(@NonNull WebView view, @NonNull String url, @NonNull String message) {
        if (view != host.webView || url == null) return;
        loadErrorPage(view, url, message);
    }

    /**
     * Error page inside a background tab: the tab shows the failure when the
     * user switches to it, without hijacking the active tab's UI.
     */
    void showErrorPageInTab(@NonNull WebView view, @NonNull String url,
                            @NonNull String message) {
        if (url == null) return;
        loadErrorPage(view, url, message);
    }

    private void loadErrorPage(@NonNull WebView view, @NonNull String url,
                               @NonNull String message) {
        String errorHtml = buildErrorPage(url, message);
        // Null base: the error page must not run in the failing site's origin
        // (no site cookies, no bridge trust). Retry/Home are plain links.
        view.loadDataWithBaseURL("about:blank", errorHtml, "text/html", "UTF-8", null);
    }

    @NonNull
    private String buildErrorPage(@NonNull String url, @NonNull String message) {
        // Clean, minimal error page matching app design
        return "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width, initial-scale=1.0'>"
                + "<style>body{font-family:system-ui,sans-serif;margin:0;padding:40px 20px;text-align:center;background:var(--bg, #fafafa);color:var(--fg, #1a1a1a);}"
                + "@media (prefers-color-scheme: dark){body{--bg:#121212;--fg:#e0e0e0;}}"
                + "h1{font-size:22px;margin:0 0 12px;font-weight:600;}p{font-size:15px;margin:0 0 24px;opacity:0.8;}"
                + ".url{font-family:monospace;font-size:13px;opacity:0.6;margin-bottom:32px;word-break:break-all;}"
                + "button{background:var(--accent, #6200ee);color:white;border:none;border-radius:8px;padding:14px 28px;font-size:15px;font-weight:600;margin:0 8px;min-width:120px;}"
                + "button.secondary{background:transparent;border:1px solid var(--fg, #1a1a1a);color:var(--fg, #1a1a1a);}"
                + "@media (prefers-color-scheme: dark){button.secondary{border-color:#e0e0e0;color:#e0e0e0;}}"
                + "</style></head><body>"
                + "<h1>" + escapeHtml(message) + "</h1>"
                + "<p class='url'>" + escapeHtml(url) + "</p>"
                + "<a href='" + escapeHtml(url) + "'><button>"
                + escapeHtml(host.getString(R.string.retry)) + "</button></a>"
                + "<a href='mtbrowser://home'><button class='secondary'>"
                + escapeHtml(host.getString(R.string.home)) + "</button></a>"
                + "</body></html>";
    }

    @NonNull
    private String escapeHtml(@NonNull String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    @NonNull
    String getErrorMessage(int errorCode) {
        switch (errorCode) {
            case WebViewClient.ERROR_HOST_LOOKUP:
            case WebViewClient.ERROR_CONNECT:
            case WebViewClient.ERROR_TIMEOUT:
            case WebViewClient.ERROR_IO:
                return host.getString(R.string.error_no_internet);
            case WebViewClient.ERROR_FAILED_SSL_HANDSHAKE:
                return host.getString(R.string.error_ssl);
            case WebViewClient.ERROR_AUTHENTICATION:
            case WebViewClient.ERROR_PROXY_AUTHENTICATION:
                return host.getString(R.string.error_client);
            case WebViewClient.ERROR_TOO_MANY_REQUESTS:
                return host.getString(R.string.error_server);
            default:
                return host.getString(R.string.error_unknown);
        }
    }

}
