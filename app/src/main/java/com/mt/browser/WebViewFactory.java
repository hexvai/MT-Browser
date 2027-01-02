package com.mt.browser;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.net.Uri;
import android.os.Message;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.Profile;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Creates configured WebViews and attaches browser clients, the media bridge,
 * download/long-press hooks, permission prompts, adblock injections and
 * per-profile cookie settings.
 */
final class WebViewFactory {

    private final MainActivity host;
    /** Userscript GM bridges by WebView (bound to a tab in installScriptlets). */
    private final Map<WebView, UserScriptBridge> userScriptBridges =
            Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * Document-start hook handlers by WebView, kept so a Stealth Mode
     * toggle can swap the registered variant (full vs inspector-only) on
     * live WebViews instead of only affecting newly created ones.
     */
    private final Map<WebView, androidx.webkit.ScriptHandler> mediaHandlers =
            Collections.synchronizedMap(new WeakHashMap<>());

    WebViewFactory(@NonNull MainActivity host) {
        this.host = host;
    }

    /** Rewrites viewport meta so pinch zoom works on user-scalable=no sites. */
    static final String FORCE_ZOOM_JS =
            "(function(){try{var m=document.querySelector('meta[name=viewport]');"
            + "if(!m){m=document.createElement('meta');m.name='viewport';"
            + "(document.head||document.documentElement).appendChild(m);}"
            + "var c=(m.getAttribute('content')||'')"
            + ".replace(/user-scalable\\s*=\\s*[^,]+/gi,'user-scalable=yes')"
            + ".replace(/maximum-scale\\s*=\\s*[^,]+/gi,'maximum-scale=10');"
            + "if(c.indexOf('user-scalable')<0)c+=(c?',':'')+'user-scalable=yes';"
            + "m.setAttribute('content',c);"
            + "new MutationObserver(function(){var mm=document.querySelector('meta[name=viewport]');"
            + "if(mm&&/user-scalable\\s*=\\s*no/i.test(mm.getAttribute('content')||''))"
            + "mm.setAttribute('content',mm.getAttribute('content')"
            + ".replace(/user-scalable\\s*=\\s*no/gi,'user-scalable=yes'));})"
            + ".observe(document.documentElement,{childList:true,subtree:true,attributes:true});"
            + "}catch(e){}})();";

    void applyTextZoom(@NonNull WebView view, @Nullable Tab tab) {
        String hostName = tab == null ? null : tab.pageHost;
        view.getSettings().setTextZoom(host.browserSettings.textZoomForHost(hostName));
    }

    void applyTextZoomToAll() {
        for (Tab tab : host.tabs) {
            if (tab.webView != null) {
                applyTextZoom(tab.webView, tab);
            }
        }
    }

    void setupWebViewSettings(@NonNull WebView wv) {
        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // Database storage is always on in modern WebView; no deprecated toggle.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setDefaultTextEncodingName("utf-8");
        settings.setSaveFormData(false); // never persist form/autofill data

        // Popups (window.open) are routed to background tabs by onCreateWindow below.
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);

        // A browser should not read local files or content providers.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setTextZoom(host.browserSettings.textZoom());
    }


    @NonNull
    WebView createWebView(boolean incognito) {
        WebView wv = new WebView(host);
        // Must be the very first WebView call: before settings, clients, script
        // interfaces or navigation (AndroidX WebKit's Profile contract).
        if (incognito) {
            Profile profile = IncognitoProfile.bind(wv);
            if (profile != null) {
                host.incognitoProfile = profile;
            }
        } else {
            // Custom browser profile (Phase 2): separate cookies/storage when
            // MULTI_PROFILE is supported; otherwise shared default profile.
            String webName = BrowserProfiles.webProfileName(
                    BrowserProfiles.activeId(host));
            if (webName != null) {
                IncognitoProfile.bindNamed(wv, webName);
            }
        }
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupWebViewSettings(wv);
        setupWebViewClients(wv, incognito);
        installMediaBridge(wv);
        return wv;
    }


    void setupWebViewClients(@NonNull final WebView wv, boolean incognito) {
        configureCookiesForNewWebView(wv, incognito);
        wv.addJavascriptInterface(new CosmeticBridge(), "__mtbCss");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri target = request.getUrl();
                if (request.isForMainFrame()) {
                    trackMainPage(view, target.toString());
                }
                if (request.isForMainFrame() && blockRedirect(view, request)) {
                    return true;
                }
                if (request.isForMainFrame() && upgradeNavigation(view, target.toString())) {
                    return true;
                }
                if (request.isForMainFrame() && cleanNavigation(view, target.toString())) {
                    return true;
                }
                if (request.isForMainFrame()
                        && leaveWebAppScope(view, target.toString())) {
                    return true;
                }
                return host.browserController.handleUri(target);
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                trackMainPage(view, url);
                if (upgradeNavigation(view, url)) {
                    return true;
                }
                if (cleanNavigation(view, url)) {
                    return true;
                }
                if (leaveWebAppScope(view, url)) {
                    return true;
                }
                return host.browserController.handleUri(Uri.parse(url));
            }

@Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                                WebResourceRequest request) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "shouldInterceptRequest: " + request.getUrl() + " mainFrame=" + request.isForMainFrame());
                Tab tab = host.tabManager.findTab(view);
                if (tab != null && request.isForMainFrame()
                        && blockPopup(tab, request.getUrl().toString())) {
                    recordResource(tab, request, true);
                    return host.adBlocker.emptyResponse();
                }
                if (tab != null && request.isForMainFrame()) {
                    // Main-frame request in flight, redirects included: this is
                    // the URL an SSL error must match to count as a page failure.
                    tab.pageCaptureStartedAt = System.currentTimeMillis();
                    tab.mainPageUrl = request.getUrl().toString();
                    // Cache the host once per navigation instead of parsing tab.url for
                    // every subresource request on host page.
                    tab.pageHost = host.extractDomain(request.getUrl().toString());
                    tab.clearBlocked();
                    tab.resources.clear();
                    // DevTools stay on in Stealth Mode: inspector session
                    // and resource recording are not gated by it.
                    tab.inspector.newSession(request.getUrl().toString(),
                            System.currentTimeMillis());
                    if (tab.mediaRepository != null) {
                        tab.mediaRepository.onMainFrame();
                    }
                    if (tab.nativeCapture != null) {
                        tab.nativeCapture.onMainFrameRequest(
                                request.getUrl().toString());
                    }
                    host.browserController.notifyBlockedCountChanged();
                    if (tab.sniffer != null
                            && StealthMode.shouldRecordMediaRequests(
                                    StealthMode.isEnabled())) {
                        // New top-level navigation: reset here, in request order, so the new
                        // page's early requests can never be wiped by a late onPageStarted.
                        tab.sniffer.onMainFrameRequest(request.getUrl(),
                                request.getRequestHeaders());
                    }
                    // Refresh the merged badge after both stores were reset.
                    host.onCapturedMediaChanged(tab);
                }
                WebResourceResponse replaced = host.adBlocker == null ? null
                        : host.adBlocker.intercept(request.getUrl().toString(),
                        tab == null ? null : tab.pageHost, request.isForMainFrame(),
                        tab != null && tab.incognito);
                // Status: non-null intercept result (empty/stand-in) = Blocked,
                // null (allowed/off/site-allowed) = Allowed. O(1) ring insert;
                // type detection happens at display time.
                if (tab != null) {
                    recordResource(tab, request, replaced != null);
                }
                if (replaced != null) {
                    if (tab != null) {
                        tab.logBlocked(request.getUrl().toString());
                        host.browserController.notifyBlockedCountChanged();
                    }
                    return replaced;
                }
                if (tab != null && tab.sniffer != null && !request.isForMainFrame()
                        && StealthMode.shouldRecordMediaRequests(
                                StealthMode.isEnabled())) {
                    tab.sniffer.onRequest(request.getUrl(), request.getRequestHeaders());
                }
                if (tab != null && tab.nativeCapture != null
                        && host.browserSettings.isNativeMediaCaptureEnabled()
                        && StealthMode.shouldRecordMediaRequests(
                                StealthMode.isEnabled())) {
                    // Independent metadata-only capture: no JS hooks involved.
                    tab.nativeCapture.onRequest(request.getUrl().toString(),
                            request.getMethod(), request.getRequestHeaders());
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageCommitVisible: " + url);
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(
                            MediaBridge.script(!StealthMode.isEnabled()), null);
                    if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Fallback script injection");
                }
                Tab tab = host.tabManager.findTab(view);
                if (tab != null && !tab.cosmeticInjected) {
                    tab.cosmeticInjected = true;
                    injectCosmeticCss(view);
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageStarted: " + url);
                Tab tab = host.tabManager.findTab(view);
                if (tab != null) {
                    tab.url = url;
                    tab.mainPageUrl = url;
                    tab.title = "";
                    tab.cosmeticInjected = false;
                    tab.translated = false;
                    tab.translatedLang = null;
                    tab.manifestUrl = null;
                    tab.pageHost = host.extractDomain(url);
                    tab.preview = null;
                    tab.previewUnavailable = false;
                    host.tabManager.refreshTabCard(tab);
                    if (!WebViewFeature.isFeatureSupported(
                            WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        // Safe fallback: document-start scripts run as early
                        // as the platform allows (page started).
                        injectUserScripts(view, tab,
                                UserScriptMeta.RunAt.DOCUMENT_START);
                    }
                }
                host.onFloatingUrlChanged(tab);
                if (view == host.webView) {
                    host.showProgress();
                    host.browserController.updateUrlBar(url);
                    host.browserController.updateGoButton();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageFinished: " + url);
                Tab tab = host.tabManager.findTab(view);
                if (tab != null) {
                    tab.url = url;
                    tab.pageHost = host.extractDomain(url);
                    if (url != null && url.startsWith("http")) {
                        tab.popupLoaded = true;
                    }
                    if (url != null && url.startsWith("https://")) {
                        tab.httpsUpgradeFrom = null;
                    }
                    if (tab.clearHistoryPending) {
                        tab.clearHistoryPending = false;
                        view.clearHistory();
                    }
                    host.tabManager.refreshTabCard(tab);
                }
                if (view == host.webView) {
                    host.hideProgress();
                    if (tab == null || !tab.start) {
                        host.browserController.updateUrlBar(url);
                    }
                    host.browserController.updateGoButton();

                    // Save to history (skip start screen, failed loads, private tabs)
                    if (tab != null && !tab.start && !tab.incognito
                            && url != null && !url.isEmpty()
                            && !url.startsWith("about:") && !url.startsWith("data:")
                            && !url.startsWith("javascript:")) {
                        String title = tab.title != null && !tab.title.isEmpty() ? tab.title : url;
                        host.historyStore.addVisit(title, url, false);
                    }
                }
                host.onFloatingUrlChanged(tab);
                if (StealthMode.shouldInjectMediaHooks(StealthMode.isEnabled())) {
                    view.evaluateJavascript("window.__mtmScan&&window.__mtmScan()", null);
                }
                if (tab == null || !tab.cosmeticInjected) {
                    injectCosmeticCss(view);
                }
                injectScriptletsFallback(view);
                applyTextZoom(view, tab);
                if (host.browserSettings.isForceZoomEnabled()) {
                    view.evaluateJavascript(FORCE_ZOOM_JS, null);
                }
                injectUserScripts(view, tab, UserScriptMeta.RunAt.DOCUMENT_END);
                injectUserScripts(view, tab, UserScriptMeta.RunAt.DOCUMENT_IDLE);
                host.tabManager.scheduleSessionSave();
                if (tab != null) {
                    // Preview off the tab-switch path: capture once loaded.
                    host.tabManager.schedulePreviewCapture(tab);
                    host.webAppController.detectManifest(tab);
                }
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                Tab tab = host.tabManager.findTab(view);
                if (tab != null) {
                    boolean spaNavigation = !isReload && url != null
                            && !url.equals(tab.url) && !tab.start;
                    tab.url = url;
                    tab.mainPageUrl = url;
                    if (spaNavigation) {
                        // SPA route change: re-arm the bounded media observers so
                        // a video appearing minutes later is caught without reload.
                        if (StealthMode.shouldInjectMediaHooks(
                                StealthMode.isEnabled())) {
                            view.evaluateJavascript(
                                    "window.__mtmRestart&&window.__mtmRestart()", null);
                        }
                        // Userscripts: re-evaluate matches for the new route;
                        // the wrapper guard prevents duplicate runs per URL.
                        injectUserScripts(view, tab, null);
                    }
                    tab.pageHost = host.extractDomain(url);
                    if (!isReload && !tab.start && !tab.incognito && url != null
                            && (url.startsWith("http://") || url.startsWith("https://"))) {
                        String title = tab.title != null && !tab.title.isEmpty() ? tab.title : url;
                        host.historyStore.addVisit(title, url, false);
                    }
                    host.tabManager.refreshTabCard(tab);
                }
                host.onFloatingUrlChanged(tab);
                if (view == host.webView) {
                    host.browserController.updateUrlBar(url);
                    host.browserController.updateGoButton();
                }
            }

            @android.annotation.TargetApi(26)
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onRenderProcessGone: didCrash=" + detail.didCrash() + " rendererPriorityAtExit=" + detail.rendererPriorityAtExit());
                Tab tab = host.tabManager.findTab(view);
                if (tab == null) {
                    host.webContainer.removeView(view);
                    view.setWebChromeClient(null);
                    view.setWebViewClient(null);
                    view.removeJavascriptInterface(MediaBridge.NAME);
                    view.removeJavascriptInterface(UserScriptBridge.NAME);
                    view.destroy();
                    return true;
                }
                final String url = tab.url;
                final int index = host.tabs.indexOf(tab);
                if (index < 0) {
                    host.webContainer.removeView(view);
                    view.destroy();
                    return true;
                }

                // Clean up the dead WebView
                host.webContainer.removeView(view);
                view.stopLoading();
                view.setWebChromeClient(null);
                view.setWebViewClient(null);
                view.removeJavascriptInterface(MediaBridge.NAME);
                view.removeJavascriptInterface(UserScriptBridge.NAME);
                view.destroy();

                // Remove script handler reference
                removeScriptlets(tab);

                // Create a new WebView for host tab and restore its full setup:
                // sniffer/bridge binding, scriptlets, desktop UA, private-tab flags.
                // Private host.tabs must be recreated directly on the private profile.
                final WebView newWebView = createWebView(tab.incognito);
                tab.webView = newWebView;
                tab.incognitoProfile = tab.incognito
                        && IncognitoProfile.profileOf(newWebView) != null;
                if (tab.sniffer != null) {
                    tab.sniffer.reset();
                    Object bridge = newWebView.getTag();
                    if (bridge instanceof MediaBridge) {
                        ((MediaBridge) bridge).setSniffer(tab.sniffer);
                        ((MediaBridge) bridge).setResourceLog(tab.resources);
                        ((MediaBridge) bridge).setInspectorLog(tab.inspector);
                    }
                } else {
                    tab.sniffer = host.createSniffer(tab);
                }
                host.ensureTabCapture(tab);
                installScriptlets(tab);
                if (tab.desktopSite) {
                    host.browserController.setDesktopSite(tab, true);
                }
                newWebView.setDownloadListener((dlUrl, ua, cd, mime, len) ->
                        host.browserController.enqueueDownload(dlUrl, ua, cd, mime, tab));

                // Re-add to container
                host.webContainer.addView(newWebView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                newWebView.setVisibility(index == host.activeTabIndex ? View.VISIBLE : View.GONE);

                // If host was the active tab, update references
                if (index == host.activeTabIndex) {
                    host.webView = newWebView;
                    host.mediaSniffer = tab.sniffer;
                    host.updateMediaButton(host.mediaCountForTab(tab));
                    host.browserController.applyStartScreen(tab);
                }

                // Reload the URL if it was a real page (not start screen)
                if (url != null && !url.isEmpty() && !url.startsWith("about:") && !tab.start) {
                    newWebView.post(() -> newWebView.loadUrl(url));
                }

                // Show a brief message
                host.runOnUiThread(() -> Toast.makeText(host,
                        host.getString(R.string.renderer_crashed), Toast.LENGTH_SHORT).show());

                return true; // We handled it, don't crash the app
            }

            @Override
            public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                // Only handle main-frame errors
                if (!request.isForMainFrame()) {
                    return;
                }
                String errorUrl = request.getUrl().toString();
                // Don't show error for blocked ad requests (they return 204/empty)
                if (errorUrl.startsWith("about:") || errorUrl.startsWith("data:") || errorUrl.startsWith("javascript:")) {
                    return;
                }
                Tab tab = host.tabManager.findTab(view);
                if (tab != null && tab.httpsUpgradeFrom != null
                        && errorUrl.startsWith("https://")) {
                    String original = tab.httpsUpgradeFrom;
                    tab.httpsUpgradeFrom = null;
                    host.browserController.showHttpsWarning(view, tab, original, false);
                    return;
                }
                host.showErrorPage(view, errorUrl, host.getErrorMessage(error.getErrorCode()));
            }

            @Override
            public void onReceivedHttpError(WebView view, android.webkit.WebResourceRequest request,
                                            android.webkit.WebResourceResponse errorResponse) {
                // Only handle main-frame HTTP errors
                if (!request.isForMainFrame()) {
                    return;
                }
                // Keep the server's own error page (404/403/login walls carry real
                // content and actions); only network failures get our error page.
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                // Always cancel, never proceed automatically.
                handler.cancel();
                // SslError has no main-frame flag. Match the failing URL
                // against the tracked main-page URL (redirects included);
                // view.getUrl() can still be the old page, so never use it.
                String errorUrl = error.getUrl();
                Tab tab = host.tabManager.findTab(view);
                if (tab == null
                        || !SslErrorLogic.matchesMainPage(errorUrl, tab.mainPageUrl)) {
                    // Subresource (or unknown tab): cancel silently and
                    // leave the page open.
                    return;
                }
                String message = sslErrorMessage(errorUrl, error.getPrimaryError());
                if (view != host.webView) {
                    // Background tab main-frame failure: put the error page
                    // in that tab without hijacking the active tab's UI.
                    tab.httpsUpgradeFrom = null;
                    host.showErrorPageInTab(view, errorUrl, message);
                    return;
                }
                if (tab.httpsUpgradeFrom != null && errorUrl.startsWith("https://")) {
                    String original = tab.httpsUpgradeFrom;
                    tab.httpsUpgradeFrom = null;
                    host.browserController.showHttpsWarning(view, tab, original, true);
                    return;
                }
                host.showErrorPage(view, errorUrl, message);
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (view != host.webView) {
                    return;
                }
                host.progressBar.setProgress(newProgress);
                if (newProgress >= 100) {
                    host.hideProgress();
                } else {
                    host.showProgress();
                }
                host.browserController.updateGoButton();
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                Tab tab = host.tabManager.findTab(view);
                if (tab == null) {
                    return;
                }
                String cleaned = title == null ? "" : title.trim();
                tab.title = cleaned.isEmpty() ? tab.url : cleaned;
                host.tabManager.refreshTabCard(tab);
                if (view == host.webView) {
                    host.browserController.updatePageTitle();
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, Message resultMsg) {
                if (!isUserGesture) {
                    Toast.makeText(host,
                            R.string.popup_blocked, Toast.LENGTH_SHORT).show();
                    return false;
                }
                if (host.tabs.size() >= MainActivity.MAX_TABS) {
                    Toast.makeText(host,
                            R.string.tab_limit, Toast.LENGTH_SHORT).show();
                    return false;
                }
                // Ad popups fire without a user gesture: keep them in the background so they
                // never steal focus from the page the user is reading.
                Tab opener = host.tabManager.findTab(view);
                if (opener != null && host.adBlocker != null && host.adBlocker.isEnabled()
                        && !host.adBlocker.isSiteAllowed(opener.pageHost)) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - opener.lastPopupAt < 1500) {
                        Toast.makeText(host, R.string.popup_blocked, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    opener.lastPopupAt = now;
                }
                // Popups opened from a private tab inherit its isolated profile and
                // stay out of history / saved tab state just like their opener.
                boolean privatePopup = opener != null && opener.incognito;
                WebView popup = createWebView(privatePopup);
                Tab tab = host.tabManager.addTabWithWebView(popup, null, isUserGesture, false, privatePopup);
                if (tab == null) {
                    popup.destroy();
                    return false;
                }
                // Remember which tab opened host popup so Back/window.close can return
                // there instead of showing the popup's start screen.
                tab.isPopup = true;
                tab.opener = opener;
                // The popup's URL arrives through the WebView transport, so never park it
                // on the start screen.
                tab.start = false;
                if (popup == host.webView) {
                    host.browserController.applyStartScreen(tab);
                }
                WebView.WebViewTransport transport =
                        (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(popup);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public void onCloseWindow(WebView window) {
                window.post(() -> {
                    Tab tab = host.tabManager.findTab(window);
                    if (tab == null) {
                        return;
                    }
                    // A popup closing itself returns to the tab that opened it.
                    if (host.tabManager.canReturnToOpener(tab) && host.tabManager.closePopupToOpener(tab)) {
                        return;
                    }
                    int index = host.tabs.indexOf(tab);
                    if (index >= 0) {
                        host.tabManager.closeTab(index);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                host.permissionManager.openFileChooser(callback, params);
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                if (view != host.webView || host.isFinishing()) {
                    result.cancel();
                    return true;
                }
                new AlertDialog.Builder(host)
                        .setTitle(host.hostLabel(url))
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                if (view != host.webView || host.isFinishing()) {
                    result.cancel();
                    return true;
                }
                new AlertDialog.Builder(host)
                        .setTitle(host.hostLabel(url))
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message,
                                      String defaultValue, JsPromptResult result) {
                Tab picking = host.tabManager.findTab(view);
                if (picking != null && picking.picking && message != null
                        && message.startsWith("mtb-pick:")) {
                    picking.picking = false;
                    host.adBlocker.hideElement(picking.pageHost, message.substring(9));
                    result.cancel();
                    return true;
                }
                if (view != host.webView || host.isFinishing()) {
                    result.cancel();
                    return true;
                }
                final EditText input = new EditText(host);
                input.setSingleLine(true);
                input.setText(defaultValue);
                new AlertDialog.Builder(host)
                        .setTitle(host.hostLabel(url))
                        .setMessage(message)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok,
                                (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                host.runOnUiThread(() -> host.permissionManager.handleWebPermission(request));
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback callback) {
                host.runOnUiThread(() -> host.permissionManager.handleGeolocationPrompt(origin, callback));
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (host.fullscreenView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                host.fullscreenView = view;
                host.fullscreenCallback = callback;
                host.fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                host.fullscreenContainer.setVisibility(View.VISIBLE);
                host.browserRoot.setVisibility(View.GONE);
                // Floating button hides in fullscreen video.
                host.updateFloatingMediaVisibility();
                host.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

                WindowInsetsControllerCompat controller =
                        WindowCompat.getInsetsController(host.getWindow(), host.getWindow().getDecorView());
                controller.hide(WindowInsetsCompat.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }

            @Override
            public void onHideCustomView() {
                host.exitFullscreen();
            }
        });

        wv.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                host.browserController.enqueueDownload(url, userAgent, contentDisposition, mimeType, host.tabManager.findTab(wv)));

        wv.setOnLongClickListener(v -> host.handleLongPress(wv));
    }


    /**
     * Exposes the JS bridge and installs the media hook at document start in every frame, so
     * extension-less HLS/MP4 (detected by Content-Type) and video src are captured as well.
     * The same hook also captures DASH (MPD) URLs and, silently, the ClearKey KID/key pair
     * from the page's EME calls so DASH streams can be decrypted in {@link PlayerActivity}.
     */
    @SuppressLint("JavascriptInterface")
    void installMediaBridge(@NonNull WebView wv) {
        MediaBridge bridge = new MediaBridge();
        wv.setTag(bridge);
        // Userscript GM write-back: token-gated, see UserScriptBridge.
        // User-installed userscripts are a separate user-controlled feature
        // and keep working in Stealth Mode.
        UserScriptBridge userScriptBridge = new UserScriptBridge(host, wv);
        wv.addJavascriptInterface(userScriptBridge, UserScriptBridge.NAME);
        userScriptBridges.put(wv, userScriptBridge);
        // The MTMedia interface stays exposed in Stealth Mode: Developer
        // Tools need it. Only the media parts are off (inspector-only hook
        // variant + native guards on the media report methods).
        wv.addJavascriptInterface(bridge, MediaBridge.NAME);
        registerHookScript(wv, StealthMode.isEnabled());
    }

    /**
     * (Re)registers the document-start hook in the variant matching the
     * stealth flag: full (media + inspector) or inspector-only. Replaces
     * any previously registered handler so the next navigation gets the
     * right variant.
     */
    private void registerHookScript(@NonNull WebView wv, boolean stealth) {
        androidx.webkit.ScriptHandler old = mediaHandlers.remove(wv);
        if (old != null) {
            try {
                old.remove();
            } catch (Exception ignored) {
                // WebView may already be gone.
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                mediaHandlers.put(wv, WebViewCompat.addDocumentStartJavaScript(
                        wv, MediaBridge.script(!stealth),
                        Collections.singleton("*")));
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Document-start script injected media=" + !stealth);
            } catch (Exception e) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Document-start script failed: " + e);
                // Falls back to onPageCommitVisible injection on the next page.
            }
        } else {
            if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "DOCUMENT_START_SCRIPT not supported");
        }
    }

    /**
     * Applies a Stealth Mode toggle to every live tab without reloading.
     * Stealth disables ONLY MediaSniff; Developer Tools stay on.
     *
     * <p>ON: disable + reset each sniffer (cancels pending probes, clears
     * captured media/ClearKeys), detach the bridge's media target, swap the
     * document-start hook to the inspector-only variant and run the media
     * kill-switch in loaded pages (stops media observers, restores
     * EME/SourceBuffer/history; inspector wrappers untouched). The MTMedia
     * interface, inspector/resource recording and DevTools UI stay working.
     *
     * <p>OFF: restore each tab's Capture choice, rebind the sniffer, swap
     * the document-start hook back to the full variant and re-install the
     * media parts into the loaded page, so capture resumes without reload.
     */
    void applyStealthMode(boolean stealth) {
        StealthMode.applyRemoteDebugging();
        for (Tab tab : new ArrayList<>(host.tabs)) {
            WebView wv = tab.webView;
            Object tag = wv == null ? null : wv.getTag();
            MediaBridge bridge = tag instanceof MediaBridge ? (MediaBridge) tag : null;
            if (stealth) {
                if (tab.sniffer != null) {
                    tab.captureEnabled = tab.sniffer.isEnabled();
                    tab.sniffer.setEnabled(false);
                    // reset() bumps the probe generation: pending content
                    // and metadata probes self-discard, captured media and
                    // ClearKey entries are cleared.
                    tab.sniffer.reset();
                }
                if (tab.nativeCapture != null) {
                    tab.nativeCapture.setEnabled(false);
                    tab.nativeCapture.clear();
                }
                if (tab.mediaRepository != null) {
                    tab.mediaRepository.clear();
                }
                tab.mediaCount = 0;
                if (bridge != null) {
                    bridge.detachMedia();
                }
                if (wv != null) {
                    registerHookScript(wv, true);
                    if (StealthMode.isInjectablePage(tab.url)) {
                        try {
                            wv.evaluateJavascript(
                                    StealthMode.mediaKillSwitchScript(), null);
                        } catch (Exception ignored) {
                        }
                    }
                }
            } else {
                if (tab.sniffer != null) {
                    tab.sniffer.setEnabled(tab.captureEnabled);
                }
                if (tab.nativeCapture != null) {
                    tab.nativeCapture.setEnabled(
                            host.browserSettings.isNativeMediaCaptureEnabled());
                }
                if (wv != null) {
                    registerHookScript(wv, false);
                    if (bridge != null && tab.sniffer != null) {
                        bridge.setSniffer(tab.sniffer);
                    }
                    if (StealthMode.isInjectablePage(tab.url)) {
                        try {
                            // Media-on for pages that already have the hook;
                            // the full script then no-ops. Pages without the
                            // hook get it installed whole.
                            wv.evaluateJavascript(StealthMode.mediaOnScript()
                                    + MediaBridge.script(true), null);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        host.updateFloatingMediaVisibility();
    }


    /**
     * Records one request for the Page resources screen. Runs on the
     * intercept thread: only cheap field reads plus the log's O(1) insert.
     * Only the two header values type detection needs are captured.
     */
    private void recordResource(@NonNull Tab tab,
                                @NonNull android.webkit.WebResourceRequest request,
                                boolean blocked) {
        String accept = null;
        String secFetchDest = null;
        java.util.Map<String, String> headers = request.getRequestHeaders();
        if (headers != null) {
            for (java.util.Map.Entry<String, String> header : headers.entrySet()) {
                String name = header.getKey();
                if (name == null) {
                    continue;
                }
                if (accept == null && "accept".equalsIgnoreCase(name)) {
                    accept = header.getValue();
                } else if (secFetchDest == null
                        && "sec-fetch-dest".equalsIgnoreCase(name)) {
                    secFetchDest = header.getValue();
                }
                if (accept != null && secFetchDest != null) {
                    break;
                }
            }
        }
        tab.resources.add(request.getUrl().toString(), request.getMethod(),
                request.isForMainFrame(), blocked, accept, secFetchDest,
                System.currentTimeMillis());
        // Network inspector: document + API-looking requests only, so the
        // bounded ring is not flooded with images/scripts. WebView exposes
        // no response body/status here; JS fetch/XHR entries carry those
        // and replace this placeholder when they arrive.
        boolean apiLike = request.isForMainFrame()
                || "empty".equalsIgnoreCase(secFetchDest == null ? "" : secFetchDest)
                || (accept != null && accept.toLowerCase(java.util.Locale.ROOT)
                        .contains("application/json"));
        if (apiLike && !blocked
                && host.browserSettings.isNetworkInspectorEnabled()) {
            StringBuilder formatted = new StringBuilder();
            if (headers != null) {
                for (java.util.Map.Entry<String, String> header : headers.entrySet()) {
                    if (header.getKey() == null) {
                        continue;
                    }
                    // Stored memory-only; sensitive values masked at
                    // display/export time by InspectorTools.
                    formatted.append(header.getKey()).append(": ")
                            .append(header.getValue())
                            .append('\n');
                    if (formatted.length() > InspectorLog.MAX_HEADER_CHARS) {
                        break;
                    }
                }
            }
            tab.inspector.addIntercept(request.getUrl().toString(),
                    request.getMethod(), formatted.toString().trim(),
                    System.currentTimeMillis());
        }
    }

    /** Injects the filter list's cosmetic (element-hiding) CSS into the page. */
    void injectCosmeticCss(@Nullable WebView view) {
        if (host.adBlocker == null || view == null) {
            return;
        }
        String url = view.getUrl();
        if (url == null || url.isEmpty()) {
            return;
        }
        String css = host.adBlocker.getCosmeticCss(url);
        // Page resources: one collapsed cosmetic entry with the selectors
        // actually injected on this page (generic + domain rules + user
        // hidden elements, exceptions already removed by the engine).
        // Source-list attribution is not retained by the engine, so the
        // selector itself is what is shown.
        Tab cosmeticTab = host.tabManager.findTab(view);
        if (cosmeticTab != null) {
            java.util.List<String> selectors = new java.util.ArrayList<>();
            for (String line : css.split("\n")) {
                int brace = line.indexOf("{display:none");
                if (brace > 0) {
                    selectors.add(line.substring(0, brace));
                }
            }
            cosmeticTab.resources.setCosmetic(url, selectors,
                    System.currentTimeMillis());
        }
        String js;
        if (css.isEmpty()) {
            // Remove a previously injected stylesheet when blocking is disabled.
            js = "(function(){var e=document.getElementById('mtb-cosmetic');"
                    + "if(e&&e.parentNode){e.parentNode.removeChild(e);}})();";
        } else {
            js = "(function(){var id='mtb-cosmetic';var e=document.getElementById(id);"
                    + "if(!e){e=document.createElement('style');e.id=id;"
                    + "(document.head||document.documentElement).appendChild(e);}"
                    + "e.textContent=" + org.json.JSONObject.quote(css) + ";})();";
        }
        view.evaluateJavascript(js, null);
    }


    /**
     * Installs the scriptlet runtime as a document-start script so it runs before page
     * scripts. Falls back to an on-page injection for older WebView versions.
     */
    private static final String PICKER_JS = "(function(){"
            + "var o=document.createElement('div');"
            + "o.style.cssText='position:fixed;inset:0;z-index:2147483647;background:rgba(33,150,243,.12)';"
            + "o.addEventListener('click',function(ev){ev.preventDefault();ev.stopPropagation();o.remove();"
            + "var e=document.elementFromPoint(ev.clientX,ev.clientY),p=[];"
            + "while(e&&e!==document.body&&e!==document.documentElement&&p.length<5){"
            + "if(e.id&&!/\\d{4}/.test(e.id)){p.unshift('#'+CSS.escape(e.id));break;}"
            + "var n=1,s=e;while((s=s.previousElementSibling)){if(s.tagName===e.tagName)n++;}"
            + "p.unshift(e.tagName.toLowerCase()+':nth-of-type('+n+')');e=e.parentElement;}"
            + "if(p.length){if(p[0][0]!=='#'&&e===document.body)p.unshift('body');"
            + "prompt('mtb-pick:'+p.join(' > '));}},true);"
            + "document.documentElement.appendChild(o);})();";

    /** The next tap on the page hides the tapped element on this site. */
    void startElementPicker(@NonNull Tab tab) {
        tab.picking = true;
        tab.webView.evaluateJavascript(PICKER_JS, null);
    }


    /** Hides ads before the page first draws. The later injection reuses the same style tag. */
    private static final String EARLY_CSS_JS = "(function(){try{"
            + "if(window!==window.top||!window.__mtbCss){return;}"
            + "var c=window.__mtbCss.get(location.href);if(!c){return;}"
            + "var add=function(){var r=document.head||document.documentElement;if(!r){return false;}"
            + "if(!document.getElementById('mtb-cosmetic')){var e=document.createElement('style');"
            + "e.id='mtb-cosmetic';e.textContent=c;r.appendChild(e);}return true;};"
            + "if(!add()){new MutationObserver(function(m,o){if(add()){o.disconnect();}})"
            + ".observe(document,{childList:true});}"
            + "}catch(e){}})();\n";

    /** Read-only bridge that gives the document-start script this page's hiding rules. */
    private final class CosmeticBridge {
        @android.webkit.JavascriptInterface
        public String get(String url) {
            AdBlocker blocker = host.adBlocker;
            return blocker == null ? "" : blocker.getCosmeticCss(url);
        }
    }


    /**
     * Standalone web-app scope: a main-frame navigation outside the app's
     * scope opens in a normal tab instead of leaving the app shell.
     * Server redirects do not pass through shouldOverrideUrlLoading, so a
     * redirect out of scope stays in the tab (documented limit).
     */
    private boolean leaveWebAppScope(@NonNull WebView view, @NonNull String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return false;
        }
        Tab tab = host.tabManager.findTab(view);
        if (tab == null || tab.webAppScope == null || tab.webAppScope.isEmpty()
                || WebAppLogic.inScope(url, tab.webAppScope)) {
            return false;
        }
        host.runOnUiThread(() -> {
            if (host.tabManager.addTab(url, true) == null) {
                host.browserController.loadInActiveTab(url);
            }
        });
        return true;
    }

    /** Records the main page being loaded, for SSL-error matching. */
    private void trackMainPage(@NonNull WebView view, String url) {
        if (url == null || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return;
        }
        Tab tab = host.tabManager.findTab(view);
        if (tab != null) {
            tab.mainPageUrl = url;
        }
    }

    /** "Certificate problem: host (reason)" for the SSL error page. */
    @NonNull
    private String sslErrorMessage(String errorUrl, int primaryError) {
        int reasonRes;
        switch (SslErrorLogic.reasonKey(primaryError)) {
            case "expired":
                reasonRes = R.string.ssl_reason_expired;
                break;
            case "not_yet_valid":
                reasonRes = R.string.ssl_reason_not_yet_valid;
                break;
            case "wrong_host":
                reasonRes = R.string.ssl_reason_wrong_host;
                break;
            case "untrusted":
                reasonRes = R.string.ssl_reason_untrusted;
                break;
            case "bad_date":
                reasonRes = R.string.ssl_reason_bad_date;
                break;
            default:
                reasonRes = R.string.ssl_reason_invalid;
                break;
        }
        String failingHost = SslErrorLogic.hostOf(errorUrl);
        if (failingHost.isEmpty()) {
            return host.getString(R.string.error_ssl);
        }
        return host.getString(R.string.ssl_error_detail,
                failingHost, host.getString(reasonRes));
    }

    /**
     * HTTPS-first: upgrade a public http main-frame navigation to https and
     * remember the original, so a failure can offer the warning choice instead
     * of silently falling back. LAN/local/port-exempt hosts never reach here.
     */
    private boolean upgradeNavigation(@NonNull WebView view, @NonNull String url) {
        Tab tab = host.tabManager.findTab(view);
        String upgraded = HttpsFirst.upgrade(url,
                host.browserSettings.isHttpsFirstEnabled(),
                host.browserSettings.httpAllowedHosts(tab != null && tab.incognito));
        if (upgraded == null) {
            return false;
        }
        if (tab != null) {
            tab.httpsUpgradeFrom = url;
        }
        if (host.adBlocker != null) {
            upgraded = host.adBlocker.cleanUrl(upgraded,
                    tab == null ? null : tab.pageHost);
        }
        if (tab != null) {
            tab.mainPageUrl = upgraded;
        }
        view.loadUrl(upgraded);
        return true;
    }

    /**
     * Loads the $removeparam-cleaned form of a main-frame navigation instead of the
     * tracked original. The cleaned URL has those parameters gone, so the reload
     * does not loop.
     */
    private boolean cleanNavigation(@NonNull WebView view, @NonNull String url) {
        if (host.adBlocker == null
                || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return false;
        }
        Tab tab = host.tabManager.findTab(view);
        String cleaned = host.adBlocker.cleanUrl(url, tab == null ? null : tab.pageHost);
        if (cleaned.equals(url)) {
            return false;
        }
        if (tab != null) {
            tab.mainPageUrl = cleaned;
        }
        view.loadUrl(cleaned);
        return true;
    }

    /** Closes a new popup whose address matches the filter lists. */
    private boolean blockPopup(@NonNull Tab tab, @NonNull String url) {
        Tab opener = tab.opener;
        if (host.adBlocker == null || !tab.isPopup || tab.popupLoaded || opener == null
                || !host.adBlocker.shouldBlock(url, opener.pageHost, true, tab.incognito)) {
            return false;
        }
        opener.blocked.incrementAndGet();
        StatsStore.get(host).recordPopup();
        host.browserController.notifyBlockedCountChanged();
        host.runOnUiThread(() -> {
            if (!host.tabs.contains(tab)) {
                return;
            }
            if (!host.tabManager.closePopupToOpener(tab)) {
                host.tabManager.closeTab(host.tabs.indexOf(tab));
            }
            Toast.makeText(host, R.string.popup_blocked, Toast.LENGTH_SHORT).show();
        });
        return true;
    }


    /** Stops redirects the user did not tap: ad pages and surprise app or store launches. */
    private boolean blockRedirect(@NonNull WebView view, @NonNull WebResourceRequest request) {
        Tab tab = host.tabManager.findTab(view);
        if (tab == null || host.adBlocker == null || !host.adBlocker.isEnabled()) {
            return false;
        }
        Uri target = request.getUrl();
        String url = target.toString();
        if (blockPopup(tab, url)) {
            return true;
        }
        if (request.hasGesture() || host.adBlocker.isSiteAllowed(tab.pageHost)) {
            return false;
        }
        String scheme = target.getScheme();
        boolean appLaunch = "intent".equalsIgnoreCase(scheme) || "market".equalsIgnoreCase(scheme);
        if (!appLaunch && !host.adBlocker.shouldBlock(url, tab.pageHost, true, tab.incognito)) {
            return false;
        }
        Toast.makeText(host, R.string.popup_blocked, Toast.LENGTH_SHORT).show();
        return true;
    }


    /** Service-worker fetches bypass WebViewClient, so filter them here too. */
    static void blockInServiceWorkers(@NonNull AdBlocker blocker) {
        android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(
                new android.webkit.ServiceWorkerClient() {
                    @Override
                    public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                        String origin = request.getRequestHeaders().get("Referer");
                        String pageHost = origin == null ? null : Uri.parse(origin).getHost();
                        return blocker.intercept(request.getUrl().toString(), pageHost, false);
                    }
                });
    }


    void installScriptlets(@NonNull Tab tab) {
        if (host.adBlocker == null || tab.webView == null) {
            return; // hibernated tab: scriptlets install when it wakes
        }
        removeScriptlets(tab);
        // Bind the GM bridge to this tab (also after renderer-crash recreate).
        UserScriptBridge bridge = userScriptBridges.get(tab.webView);
        if (bridge != null) {
            bridge.setTab(tab);
            tab.userScriptBridge = bridge;
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return; // fallback injection happens in onPageStarted/onPageFinished
        }
        if (host.adBlocker.isEnabled()) {
            String js = EARLY_CSS_JS + host.adBlocker.getScriptletJs();
            if (!js.isEmpty()) {
                try {
                    tab.scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                            tab.webView, js, Collections.singleton("*"));
                } catch (Exception ignored) {
                    tab.scriptHandler = null;
                }
            }
        }
        installUserScripts(tab);
    }

    /**
     * Register each enabled document-start userscript separately with origin
     * rules derived from its @match/@include hosts. The wrapper re-checks
     * the full match (path/exclude/allow-deny) in JS before running.
     */
    private void installUserScripts(@NonNull Tab tab) {
        if (!host.browserSettings.isUserScriptsEnabled() || tab.webView == null) {
            return;
        }
        UserScripts store = new UserScripts(host);
        for (UserScripts.Script script : store.all()) {
            if (!script.enabled || (tab.incognito && !script.allowPrivate)) continue;
            if (script.meta().runAt != UserScriptMeta.RunAt.DOCUMENT_START) continue;
            String token = UUID.randomUUID().toString();
            if (tab.userScriptBridge != null) {
                tab.userScriptBridge.registerToken(token, script.id);
            }
            try {
                tab.userScriptHandlers.add(WebViewCompat.addDocumentStartJavaScript(
                        tab.webView, store.buildWrapper(script, token),
                        UserScriptMeta.originRules(script.meta(), script.extraAllow)));
            } catch (Exception ignored) {
                // Origin-rule rejection: SPA/finished injection still covers it.
            }
        }
    }

    /**
     * Inject userscripts for a lifecycle phase via evaluateJavascript:
     * document-end/idle on page finished, document-start as fallback when
     * document-start scripts are unsupported, and all phases on SPA route
     * change (the wrapper's guard prevents duplicate execution per URL).
     */
    void injectUserScripts(@Nullable WebView view, @Nullable Tab tab,
                           @Nullable UserScriptMeta.RunAt phase) {
        if (view == null || tab == null
                || !host.browserSettings.isUserScriptsEnabled()) return;
        String url = tab.mainPageUrl != null ? tab.mainPageUrl : tab.url;
        if (!UserScriptMeta.isWebUrl(url)) return;
        UserScripts store = new UserScripts(host);
        for (UserScripts.Script script : store.all()) {
            if (phase != null && script.meta().runAt != phase) continue;
            if (!script.shouldRun(url, tab.incognito)) continue;
            String token = UUID.randomUUID().toString();
            if (tab.userScriptBridge != null) {
                tab.userScriptBridge.registerToken(token, script.id);
            }
            String js = store.buildWrapper(script, token);
            if (script.meta().runAt == UserScriptMeta.RunAt.DOCUMENT_IDLE
                    && phase == UserScriptMeta.RunAt.DOCUMENT_IDLE) {
                js = "(function(){var run=function(){" + js + "};"
                        + "if(window.requestIdleCallback)requestIdleCallback(run,{timeout:2000});"
                        + "else setTimeout(run,50);})();";
            }
            try {
                view.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        }
    }


    void removeScriptlets(@NonNull Tab tab) {
        if (tab.scriptHandler != null) {
            try {
                tab.scriptHandler.remove();
            } catch (Exception ignored) {
                // The WebView may already be gone.
            }
            tab.scriptHandler = null;
        }
        for (androidx.webkit.ScriptHandler handler : tab.userScriptHandlers) {
            try {
                handler.remove();
            } catch (Exception ignored) {}
        }
        tab.userScriptHandlers.clear();
        if (tab.userScriptBridge != null) tab.userScriptBridge.clearTokens();
    }


    /** Re-applies scriptlets and cosmetic rules after filters are reloaded or toggled. */
    void onAdblockChanged() {
        for (Tab tab : new ArrayList<>(host.tabs)) {
            installScriptlets(tab);
            injectCosmeticCss(tab.webView);
        }
    }


    /** Last-resort scriptlet injection when document-start scripts are unavailable. */
    void injectScriptletsFallback(@Nullable WebView view) {
        if (host.adBlocker == null || view == null
                || WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return;
        }
        String js = host.adBlocker.getScriptletJs();
        if (!js.isEmpty()) {
            view.evaluateJavascript(js, null);
        }
    }


    // ------------------------------------------------------------------
    // Cookies, private tabs, and floating media button
    // ------------------------------------------------------------------






    /**
     * Applies cookie settings for a freshly created WebView. Private WebViews that are
     * bound to the isolated profile use that profile's own CookieManager; normal
     * WebViews (and the legacy non-profile fallback) use the default manager.
     */
    void configureCookiesForNewWebView(@NonNull WebView wv, boolean incognito) {
        try {
            CookieManager manager = CookieManager.getInstance();
            Profile bound = IncognitoProfile.boundProfile(wv);
            if (bound != null && !"Default".equals(bound.getName())) {
                if (incognito) {
                    host.incognitoProfile = bound;
                }
                manager = bound.getCookieManager();
            }
            manager.setAcceptCookie(host.browserSettings.isAcceptCookies());
            manager.setAcceptThirdPartyCookies(wv, !incognito && host.browserSettings.isThirdPartyCookies());
        } catch (Exception ignored) {
        }
    }


}
