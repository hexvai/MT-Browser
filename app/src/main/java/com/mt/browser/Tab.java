package com.mt.browser;

import android.graphics.Bitmap;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.webkit.ScriptHandler;

/** One open browser tab and all per-tab runtime state. */
final class Tab {
    WebView webView;
    String title;
    String url;
    /** Host of {@link #url}, cached for the ad-block fast path. Written on the UI thread. */
    volatile String pageHost = "";
    boolean start;
    boolean desktopSite;
    boolean incognito;
    /** True when this tab's WebView is bound to the isolated private Profile. */
    boolean incognitoProfile;
    /** Browser profile this tab belongs to (Phase 2); private tabs use "private". */
    String profileId = BrowserProfiles.DEFAULT_ID;
    /** True when the WebView is actually bound to that profile's WebView profile. */
    boolean profileBound;
    String mobileUserAgent;
    ScriptHandler scriptHandler;
    /** Document-start handlers for enabled userscripts (one per script). */
    final java.util.List<ScriptHandler> userScriptHandlers = new java.util.ArrayList<>();
    /** GM write-back bridge bound to this tab's current WebView. */
    UserScriptBridge userScriptBridge;
    MediaSniffer sniffer;
    /** Independent metadata-only native media capture for this tab. */
    NativeMediaCapture nativeCapture;
    /** Per-tab merged media repository (Existing + Native + Proxy). */
    MediaRepository mediaRepository;
    /** Wall-clock start of the current top-level navigation (stale proxy drop). */
    volatile long pageCaptureStartedAt;
    /**
     * Per-tab Capture audio/video choice, remembered across a Stealth Mode
     * suspension so turning stealth off restores it instead of forcing
     * capture back on for a tab the user had muted.
     */
    boolean captureEnabled = true;
    /** Playable media count from this tab's sniffer (floating button badge). */
    volatile int mediaCount;
    /**
     * Current page's resources for the Page resources screen. Memory only
     * (private tabs included), cleared on main-frame navigation, kept
     * while hibernated, dropped when the tab closes.
     */
    final PageResourceLog resources = new PageResourceLog();
    /**
     * Network inspector capture for the current page. Memory only
     * (private tabs included), cleared on main-frame navigation,
     * dropped when the tab closes. Never written to disk.
     */
    final InspectorLog inspector = new InspectorLog();
    boolean clearHistoryPending;
    boolean cosmeticInjected;
    String pendingUrl; // lazy-restore: loaded on first select
    Bitmap preview; // cached screenshot for the tab overview
    boolean previewUnavailable;
    /** True when the WebView was destroyed to save RAM; wakes on select. */
    boolean hibernated;
    /** WebView back/forward state saved at hibernation (in memory only). */
    android.os.Bundle savedWebState;
    /** Last time this tab was selected/created, for LRU hibernation. */
    long lastUsedAt = System.currentTimeMillis();
    /** Last preview capture time, to throttle screenshot work. */
    long lastPreviewAt;
    /** Tab whose page opened this popup (window.open / target=_blank), if any. */
    Tab opener;
    /** True when this tab was created as a popup/window by another page. */
    boolean isPopup;
    /** Set once a popup has shown a real page; later navigations are the user's own. */
    volatile boolean popupLoaded;
    /** When this tab last opened a popup, to stop one tap from spawning several. */
    long lastPopupAt;
    /** True while the user is choosing an element to hide. */
    boolean picking;
    /** Original http URL while an HTTPS-first upgrade attempt is in flight. */
    String httpsUpgradeFrom;
    /**
     * URL of the main page being loaded, including redirects. Tracked so an
     * SSL error can be told apart: matching this URL is a main-frame failure
     * (error page), anything else is a subresource (cancel silently).
     * Written from shouldInterceptRequest (off UI thread) too, hence volatile.
     */
    volatile String mainPageUrl;
    /** Tab group id, or null when ungrouped. Private tabs are never grouped. */
    String groupId;
    /** Pinned tabs sit in their own overview section and survive close-all.
     *  Private tabs cannot be pinned (a pin must persist, private must not). */
    boolean pinned;
    /** Web App Manifest URL detected on the current page, if any. */
    volatile String manifestUrl;
    /** True while this page shows provider-translated text (Phase 4). */
    boolean translated;
    String translatedLang;
    /** Saved web app this tab belongs to (standalone-like mode), if any. */
    String webAppId;
    String webAppScope;
    String webAppName;
    /** Requests blocked on the current page. */
    final java.util.concurrent.atomic.AtomicInteger blocked =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Latest blocked addresses on this page, newest first. */
    private final java.util.ArrayDeque<String> blockLog = new java.util.ArrayDeque<>();

    synchronized void logBlocked(@NonNull String url) {
        blocked.incrementAndGet();
        blockLog.remove(url);
        blockLog.addFirst(url);
        if (blockLog.size() > 100) {
            blockLog.removeLast();
        }
    }

    synchronized void clearBlocked() {
        blocked.set(0);
        blockLog.clear();
    }

    @NonNull
    synchronized String[] blockedUrls() {
        return blockLog.toArray(new String[0]);
    }

    Tab(@NonNull WebView webView) {
        this.webView = webView;
    }
}
