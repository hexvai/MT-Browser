package com.mt.browser;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.app.AppCompatDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import androidx.webkit.Profile;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

public class MainActivity extends AppCompatActivity {

    private static final String HOME_URL = "https://duckduckgo.com/";
    private static final String SEARCH_URL = "https://duckduckgo.com/?q=";
    // Engine indices: 0 = DuckDuckGo, 1 = Google, 2 = Bing. Default: Google.
    private static final int DEFAULT_SEARCH_ENGINE = 1;
    private static final String DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String PREF_BROWSER_SETTINGS = "browser_settings";
    private static final String KEY_SEARCH_ENGINE = "search_engine";
    private static final String KEY_ACCEPT_COOKIES = "accept_cookies";
    private static final String KEY_THIRD_PARTY_COOKIES = "third_party_cookies";
    private static final String KEY_DNT = "dnt";
    private static final String KEY_CLEAR_COOKIES_ON_EXIT = "clear_cookies_on_exit";
    private static final String KEY_FLOATING_MEDIA = "floating_media_enabled";
    private static final String KEY_THEME_MODE = "theme_mode";
    private static final String KEY_FLOATING_MEDIA_X = "floating_media_x";
    private static final String KEY_FLOATING_MEDIA_Y = "floating_media_y";
    private static final int REQUEST_WRITE_STORAGE = 42;
    private static final int REQUEST_WEB_PERMISSION = 43;
    private static final int REQUEST_WEB_GEO = 44;
    private static final int REQUEST_NOTIFICATIONS = 45;
    private static final int MAX_TABS = 20;

    /** Built-in completions for address-bar typing (e.g. "goo" -> google.com). */
    private static final String[][] POPULAR_SITES = {
            {"google.com", "Google"},
            {"youtube.com", "YouTube"},
            {"facebook.com", "Facebook"},
            {"instagram.com", "Instagram"},
            {"wikipedia.org", "Wikipedia"},
            {"amazon.com", "Amazon"},
            {"x.com", "X"},
            {"twitter.com", "Twitter"},
            {"gmail.com", "Gmail"},
            {"reddit.com", "Reddit"},
            {"github.com", "GitHub"},
            {"chatgpt.com", "ChatGPT"},
            {"whatsapp.com", "WhatsApp"},
            {"netflix.com", "Netflix"},
            {"linkedin.com", "LinkedIn"},
            {"pinterest.com", "Pinterest"},
            {"microsoft.com", "Microsoft"},
            {"apple.com", "Apple"},
            {"yahoo.com", "Yahoo"},
            {"ebay.com", "eBay"},
            {"quora.com", "Quora"},
            {"stackoverflow.com", "Stack Overflow"},
            {"spotify.com", "Spotify"},
            {"telegram.org", "Telegram"},
            {"tiktok.com", "TikTok"}
    };

    private static final String ROW_TYPE_KEY = "KEY";

    private WebView webView; // Currently active tab's WebView.

    // Real-browser features: file upload chooser and site permission prompts.
    private ValueCallback<Uri[]> fileChooserCallback;
    private final ActivityResultLauncher<Intent> fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileChooserCallback == null) {
                    return;
                }
                Uri[] uris = WebChromeClient.FileChooserParams.parseResult(
                        result.getResultCode(), result.getData());
                fileChooserCallback.onReceiveValue(uris);
                fileChooserCallback = null;
            });
    private PermissionRequest pendingWebPermission;
    private String[] pendingWebResources;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;

    private EditText urlBar;
    private ProgressBar progressBar;
    private ImageButton btnGo;
    private ImageButton btnBookmark;
    private ListPopupWindow suggestionPopup;
    private SuggestionAdapter suggestionAdapter;
    private EditText suggestionBar;
    private View suggestionAnchor;
    private int suggestionGeneration;
    private boolean suppressSuggestionUpdates;
    private View floatingMedia;
    private TextView floatingMediaBadge;
    private View incognitoChip;
    private float floatingDownRawX, floatingDownRawY, floatingStartX, floatingStartY;
    private boolean floatingMoved;
    private int floatingRestoreRetries;
    private int lastMediaBadgeCount;
    private SharedPreferences browserPrefs;
    private AdBlocker adBlocker;
    private MediaSniffer mediaSniffer;
    /** Cached private WebKit profile once the provider has created it in this process. */
    private Profile incognitoProfile;

    private FrameLayout webContainer;
    private View browserTopBar;
    private LinearLayout btnTabs;
    private View startScreen;
    private View bottomNavigation;
    private View bottomToolbar;
    private TextView pageTitle;
    private ImageButton btnBack;
    private ImageButton btnForward;
    private ImageButton btnShield;
    private EditText startUrlBar;
    private BookmarkStore bookmarkStore;
    private FaviconLoader faviconLoader;
    private HistoryStore historyStore;
    private BottomSheetDialog bookmarksSheet;
    private BottomSheetDialog historySheet;

    // Modern tab overview switcher.
    private AppCompatDialog tabSwitcherDialog;
    private AppCompatDialog tabActionSheet;
    private TabOverviewAdapter tabOverviewAdapter;
    private RecyclerView tabOverviewGrid;
    private TextView tabOverviewCount;
    private static final int MENU_TAB_CLOSE_ALL = 1;
    private static final int TAB_PREVIEW_WIDTH_PX = 280;
    private static final int TAB_PREVIEW_MAX_HEIGHT_PX = 500;

    /** Which data set a pending export/import file picker is for. */
    private enum BackupTarget { BOOKMARKS, HISTORY }

    private BackupTarget pendingExportTarget;
    private BackupTarget pendingImportTarget;
    private final java.util.concurrent.ExecutorService backupExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private final ActivityResultLauncher<String> backupExportLauncher =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"),
                    uri -> {
                        BackupTarget target = pendingExportTarget;
                        pendingExportTarget = null;
                        if (uri == null || target == null) {
                            return;
                        }
                        exportBackup(target, uri);
                    });

    private final ActivityResultLauncher<String[]> backupImportLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                BackupTarget target = pendingImportTarget;
                pendingImportTarget = null;
                if (uri == null || target == null) {
                    return;
                }
                importBackup(target, uri);
            });

    private final ActivityResultLauncher<Intent> downloadsLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() == DownloadActivity.RESULT_HOME) {
                            showStartForActiveTab();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_TABS) {
                            showTabsDialog();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_MENU) {
                            showMainMenu();
                        } else if (getActiveTab() == null || getActiveTab().start) {
                            setBottomNavActive(R.id.navHome);
                        }
                    });

    // Read from the WebView network thread (findTab), so it must be thread-safe.
    private final List<Tab> tabs = new CopyOnWriteArrayList<>();
    private int activeTabIndex = -1;

    private View browserRoot;
    private FrameLayout fullscreenContainer;

    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;

    // Pending download while the storage permission is being requested (API <= 28).
    private String pendingUrl;
    private String pendingUserAgent;
    private String pendingContentDisposition;
    private String pendingMimeType;
    private String pendingReferer;
    /** Cookie captured from an isolated private tab before its storage permission flow. */
    private String pendingDownloadCookie;
    /** False for isolated private tabs: never look up default-profile cookies for them. */
    private boolean pendingDownloadAllowGlobalCookie = true;
    // Media download waiting for the legacy storage permission (API <= 28).
    private MediaItem pendingMediaDownload;
    // Media cards currently visible in the detector dialog, keyed by original media URL.
    private final Map<String, MediaDownloadRow> mediaDownloadRows = new LinkedHashMap<>();
    private final FastDownloadManager.Listener mediaDownloadListener =
            this::onFastDownloadsChanged;

    /** Live UI state for one media card's download button while its dialog is open. */
    private static final class MediaDownloadRow {
        final String itemUrl;
        final ImageButton button;
        final TextView urlView;
        final String originalUrlText;
        String taskId;
        boolean terminalShown;

        MediaDownloadRow(String itemUrl, ImageButton button, TextView urlView,
                         String originalUrlText) {
            this.itemUrl = itemUrl;
            this.button = button;
            this.urlView = urlView;
            this.originalUrlText = originalUrlText;
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        browserPrefs = getSharedPreferences(PREF_BROWSER_SETTINGS, MODE_PRIVATE);
        applyThemeMode();
        setContentView(R.layout.activity_main);

        updateSystemBarAppearance();

        browserRoot = findViewById(R.id.browserRoot);
        fullscreenContainer = findViewById(R.id.fullscreenContainer);
        progressBar = findViewById(R.id.progressBar);
        urlBar = findViewById(R.id.urlBar);
        webContainer = findViewById(R.id.webContainer);
        browserTopBar = findViewById(R.id.browserTopBar);
        btnTabs = findViewById(R.id.btnTabs);
        startScreen = findViewById(R.id.startScreen);
        bottomNavigation = findViewById(R.id.bottomNavigation);
        bottomToolbar = findViewById(R.id.bottomToolbar);
        pageTitle = findViewById(R.id.pageTitle);
        btnBack = findViewById(R.id.btnBack);
        btnForward = findViewById(R.id.btnForward);
        btnShield = findViewById(R.id.btnShield);
        startUrlBar = findViewById(R.id.startUrlBar);
        bookmarkStore = new BookmarkStore(this);
        historyStore = new HistoryStore(this);
        faviconLoader = new FaviconLoader(this);
        FastDownloadManager.get(this).addListener(mediaDownloadListener);

        btnGo = findViewById(R.id.btnGo);
        btnBookmark = findViewById(R.id.btnBookmark);
        if (btnBookmark != null) {
            btnBookmark.setOnClickListener(v -> toggleBookmarkForCurrentPage());
        }
        floatingMedia = findViewById(R.id.floatingMedia);
        floatingMediaBadge = findViewById(R.id.floatingMediaBadge);
        incognitoChip = findViewById(R.id.incognitoChip);
        View btnMore = findViewById(R.id.btnMore);

        applyCookieSettings();
        setupFloatingMediaButton();

        setupUrlBar();
        setupAdBlocker();
        setupStartScreen();
        setupBottomNavigation();

        btnGo.setOnClickListener(v -> onGoClicked());
        btnTabs.setOnClickListener(v -> showTabsDialog());
        btnMore.setOnClickListener(v -> showMainMenu());
        setupScreenshotChrome();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (fullscreenView != null) {
                    exitFullscreen();
                    return;
                }
                if (urlBar.hasFocus()) {
                    urlBar.clearFocus();
                    hideKeyboard();
                    return;
                }
                if (startUrlBar.hasFocus()) {
                    startUrlBar.clearFocus();
                    hideKeyboard();
                    return;
                }
                Tab activeTab = getActiveTab();
                if (activeTab == null) {
                    confirmExit();
                    return;
                }
                // A popup tab (window.open / target=_blank popunder) returns to the
                // tab that opened it instead of dropping the user on a home screen.
                if (activeTab.start) {
                    if (canReturnToOpener(activeTab)) {
                        closePopupToOpener(activeTab);
                    } else {
                        confirmExit();
                    }
                    return;
                }
                // On a website: go to the previous page first.
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                    return;
                }
                // No previous page left: popup tabs close back to their opener;
                // normal tabs fall back to the home screen.
                if (canReturnToOpener(activeTab) && closePopupToOpener(activeTab)) {
                    return;
                }
                showStartForActiveTab();
                return;
            }
        });

        boolean restored = restoreTabs(savedInstanceState);
        if (!restored) {
            String initial = getInitialUrl();
            if (initial != null && !initial.isEmpty()) {
                addTab(initial, true);
            } else {
                addStartTab(true);
            }
        }
        updateGoButton();
        updateIncognitoChip();
        applyResponsiveLayout();
    }

    /** Asks before closing the app so a stray back press never drops the user out. */
    private void confirmExit() {
        if (isFinishing()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.exit_title)
                .setMessage(R.string.exit_message)
                .setPositiveButton(R.string.exit, (dialog, which) -> {
                    if (isClearCookiesOnExit()) {
                        CookieManager.getInstance().removeAllCookies(cleared -> {
                            CookieManager.getInstance().flush();
                            finish();
                        });
                    } else {
                        finish();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void setupWebViewSettings(@NonNull WebView wv) {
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
    }

    @NonNull
    private WebView createWebView(boolean incognito) {
        WebView wv = new WebView(this);
        if (incognito) {
            // Must be the very first WebView call: before settings, clients, script
            // interfaces or navigation (AndroidX WebKit's Profile contract).
            Profile profile = IncognitoProfile.bind(wv);
            if (profile != null) {
                incognitoProfile = profile;
            }
        }
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupWebViewSettings(wv);
        setupWebViewClients(wv, incognito);
        installMediaBridge(wv);
        return wv;
    }

    private void setupWebViewClients(@NonNull final WebView wv, boolean incognito) {
        configureCookiesForNewWebView(wv, incognito);

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUri(request.getUrl());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUri(Uri.parse(url));
            }

@Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                                WebResourceRequest request) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "shouldInterceptRequest: " + request.getUrl() + " mainFrame=" + request.isForMainFrame());
                Tab tab = findTab(view);
                if (tab != null && request.isForMainFrame()) {
                    // Cache the host once per navigation instead of parsing tab.url for
                    // every subresource request on this page.
                    tab.pageHost = extractDomain(request.getUrl().toString());
                    if (tab.sniffer != null) {
                        // New top-level navigation: reset here, in request order, so the new
                        // page's early requests can never be wiped by a late onPageStarted.
                        tab.sniffer.onMainFrameRequest(request.getUrl(),
                                request.getRequestHeaders());
                    }
                }
                if (adBlocker != null
                        && adBlocker.shouldBlock(request.getUrl().toString(),
                        tab == null ? null : tab.pageHost,
                        request.isForMainFrame())) {
                    return adBlocker.emptyResponse();
                }
                if (tab != null && tab.sniffer != null && !request.isForMainFrame()) {
                    tab.sniffer.onRequest(request.getUrl(), request.getRequestHeaders());
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageCommitVisible: " + url);
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(MediaBridge.script(), null);
                    if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Fallback script injection");
                }
                Tab tab = findTab(view);
                if (tab != null && !tab.cosmeticInjected) {
                    tab.cosmeticInjected = true;
                    injectCosmeticCss(view);
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageStarted: " + url);
                Tab tab = findTab(view);
                if (tab != null) {
                    tab.url = url;
                    tab.title = "";
                    tab.cosmeticInjected = false;
                    tab.pageHost = extractDomain(url);
                    tab.preview = null;
                    tab.previewUnavailable = false;
                    refreshTabCard(tab);
                }
                if (view == webView) {
                    showProgress();
                    updateUrlBar(url);
                    updateGoButton();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onPageFinished: " + url);
                Tab tab = findTab(view);
                if (tab != null) {
                    tab.url = url;
                    tab.pageHost = extractDomain(url);
                    if (tab.clearHistoryPending) {
                        tab.clearHistoryPending = false;
                        view.clearHistory();
                    }
                    refreshTabCard(tab);
                }
                if (view == webView) {
                    hideProgress();
                    if (tab == null || !tab.start) {
                        updateUrlBar(url);
                    }
                    updateGoButton();

                    // Save to history (skip start screen, failed loads, private tabs)
                    if (tab != null && !tab.start && !tab.incognito
                            && url != null && !url.isEmpty()
                            && !url.startsWith("about:") && !url.startsWith("data:")
                            && !url.startsWith("javascript:")) {
                        String title = tab.title != null && !tab.title.isEmpty() ? tab.title : url;
                        historyStore.addVisit(title, url, false);
                    }
                }
                view.evaluateJavascript("window.__mtmScan&&window.__mtmScan()", null);
                if (tab == null || !tab.cosmeticInjected) {
                    injectCosmeticCss(view);
                }
                injectScriptletsFallback(view);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                Tab tab = findTab(view);
                if (tab != null) {
                    tab.url = url;
                    tab.pageHost = extractDomain(url);
                    if (!isReload && !tab.start && !tab.incognito && url != null
                            && (url.startsWith("http://") || url.startsWith("https://"))) {
                        String title = tab.title != null && !tab.title.isEmpty() ? tab.title : url;
                        historyStore.addVisit(title, url, false);
                    }
                    refreshTabCard(tab);
                }
                if (view == webView) {
                    updateUrlBar(url);
                    updateGoButton();
                }
            }

            @android.annotation.TargetApi(26)
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "onRenderProcessGone: didCrash=" + detail.didCrash() + " rendererPriorityAtExit=" + detail.rendererPriorityAtExit());
                Tab tab = findTab(view);
                if (tab == null) {
                    webContainer.removeView(view);
                    view.setWebChromeClient(null);
                    view.setWebViewClient(null);
                    view.removeJavascriptInterface(MediaBridge.NAME);
                    view.destroy();
                    return true;
                }
                final String url = tab.url;
                final int index = tabs.indexOf(tab);
                if (index < 0) {
                    webContainer.removeView(view);
                    view.destroy();
                    return true;
                }

                // Clean up the dead WebView
                webContainer.removeView(view);
                view.stopLoading();
                view.setWebChromeClient(null);
                view.setWebViewClient(null);
                view.removeJavascriptInterface(MediaBridge.NAME);
                view.destroy();

                // Remove script handler reference
                removeScriptlets(tab);

                // Create a new WebView for this tab and restore its full setup:
                // sniffer/bridge binding, scriptlets, desktop UA, private-tab flags.
                // Private tabs must be recreated directly on the private profile.
                final WebView newWebView = createWebView(tab.incognito);
                tab.webView = newWebView;
                tab.incognitoProfile = tab.incognito
                        && IncognitoProfile.profileOf(newWebView) != null;
                if (tab.sniffer != null) {
                    tab.sniffer.reset();
                    Object bridge = newWebView.getTag();
                    if (bridge instanceof MediaBridge) {
                        ((MediaBridge) bridge).setSniffer(tab.sniffer);
                    }
                } else {
                    tab.sniffer = createSniffer(tab);
                }
                installScriptlets(tab);
                if (tab.desktopSite) {
                    setDesktopSite(tab, true);
                }
                newWebView.setDownloadListener((dlUrl, ua, cd, mime, len) ->
                        enqueueDownload(dlUrl, ua, cd, mime, tab));

                // Re-add to container
                webContainer.addView(newWebView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                newWebView.setVisibility(index == activeTabIndex ? View.VISIBLE : View.GONE);

                // If this was the active tab, update references
                if (index == activeTabIndex) {
                    webView = newWebView;
                    mediaSniffer = tab.sniffer;
                    updateMediaButton(tab.sniffer == null ? 0 : tab.sniffer.size());
                    applyStartScreen(tab);
                }

                // Reload the URL if it was a real page (not start screen)
                if (url != null && !url.isEmpty() && !url.startsWith("about:") && !tab.start) {
                    newWebView.post(() -> newWebView.loadUrl(url));
                }

                // Show a brief message
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        getString(R.string.renderer_crashed), Toast.LENGTH_SHORT).show());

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
                showErrorPage(view, errorUrl, getErrorMessage(error.getErrorCode()));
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
                // Only handle main-frame SSL errors
                if (view != webView) {
                    handler.cancel();
                    return;
                }
                // Cancel first (never proceed), then show our error page.
                String errorUrl = view.getUrl();
                handler.cancel();
                showErrorPage(view, errorUrl, getString(R.string.error_ssl));
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (view != webView) {
                    return;
                }
                progressBar.setProgress(newProgress);
                if (newProgress >= 100) {
                    hideProgress();
                } else {
                    showProgress();
                }
                updateGoButton();
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                Tab tab = findTab(view);
                if (tab == null) {
                    return;
                }
                String cleaned = title == null ? "" : title.trim();
                tab.title = cleaned.isEmpty() ? tab.url : cleaned;
                refreshTabCard(tab);
                if (view == webView) {
                    updatePageTitle();
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, Message resultMsg) {
                if (!isUserGesture) {
                    Toast.makeText(MainActivity.this,
                            R.string.popup_blocked, Toast.LENGTH_SHORT).show();
                    return false;
                }
                if (tabs.size() >= MAX_TABS) {
                    Toast.makeText(MainActivity.this,
                            R.string.tab_limit, Toast.LENGTH_SHORT).show();
                    return false;
                }
                // Ad popups fire without a user gesture: keep them in the background so they
                // never steal focus from the page the user is reading.
                Tab opener = findTab(view);
                // Popups opened from a private tab inherit its isolated profile and
                // stay out of history / saved tab state just like their opener.
                boolean privatePopup = opener != null && opener.incognito;
                WebView popup = createWebView(privatePopup);
                Tab tab = addTabWithWebView(popup, null, isUserGesture, false, privatePopup);
                if (tab == null) {
                    popup.destroy();
                    return false;
                }
                // Remember which tab opened this popup so Back/window.close can return
                // there instead of showing the popup's start screen.
                tab.isPopup = true;
                tab.opener = opener;
                // The popup's URL arrives through the WebView transport, so never park it
                // on the start screen.
                tab.start = false;
                if (popup == webView) {
                    applyStartScreen(tab);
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
                    Tab tab = findTab(window);
                    if (tab == null) {
                        return;
                    }
                    // A popup closing itself returns to the tab that opened it.
                    if (canReturnToOpener(tab) && closePopupToOpener(tab)) {
                        return;
                    }
                    int index = tabs.indexOf(tab);
                    if (index >= 0) {
                        closeTab(index);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                try {
                    fileChooserLauncher.launch(params.createIntent());
                } catch (Exception e) {
                    fileChooserCallback = null;
                    callback.onReceiveValue(null);
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                if (view != webView || isFinishing()) {
                    result.cancel();
                    return true;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(hostLabel(url))
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                if (view != webView || isFinishing()) {
                    result.cancel();
                    return true;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(hostLabel(url))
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
                if (view != webView || isFinishing()) {
                    result.cancel();
                    return true;
                }
                final EditText input = new EditText(MainActivity.this);
                input.setSingleLine(true);
                input.setText(defaultValue);
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(hostLabel(url))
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
                runOnUiThread(() -> handleWebPermission(request));
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback callback) {
                runOnUiThread(() -> handleGeolocationPrompt(origin, callback));
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                fullscreenView = view;
                fullscreenCallback = callback;
                fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                fullscreenContainer.setVisibility(View.VISIBLE);
                browserRoot.setVisibility(View.GONE);
                // Keep the media-sniffer button visible over fullscreen video.
                updateFloatingMediaVisibility();
                if (floatingMedia != null) {
                    floatingMedia.bringToFront();
                }
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

                WindowInsetsControllerCompat controller =
                        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
                controller.hide(WindowInsetsCompat.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }
        });

        wv.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                enqueueDownload(url, userAgent, contentDisposition, mimeType, findTab(wv)));

        wv.setOnLongClickListener(v -> handleLongPress(wv));
    }

    /** Screenshot-style chrome: shield/title/refresh on top,
     *  back/forward/home/tabs/menu at the bottom while browsing. */
    private void setupScreenshotChrome() {
        if (btnShield != null) {
            btnShield.setOnClickListener(v -> {
                if (adBlocker == null) {
                    return;
                }
                boolean enabled = adBlocker.toggle();
                updateShieldIcon();
                Toast.makeText(this, getString(R.string.adblock) + ": "
                        + getString(enabled ? R.string.state_on : R.string.state_off),
                        Toast.LENGTH_SHORT).show();
            });
        }
        if (pageTitle != null) {
            pageTitle.setOnClickListener(v -> {
                pageTitle.setVisibility(View.GONE);
                urlBar.setVisibility(View.VISIBLE);
                urlBar.requestFocus();
                urlBar.selectAll();
                showKeyboard(urlBar);
                updateGoButton();
            });
        }
        if (btnBack != null) {
            btnBack.setOnClickListener(v -> {
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                    return;
                }
                // On the first page of a popup tab, Back returns to its opener.
                Tab active = getActiveTab();
                if (canReturnToOpener(active)) {
                    closePopupToOpener(active);
                }
            });
        }
        if (btnForward != null) {
            btnForward.setOnClickListener(v -> {
                if (webView != null && webView.canGoForward()) {
                    webView.goForward();
                }
            });
        }
        View btnHomeBottom = findViewById(R.id.btnHomeBottom);
        if (btnHomeBottom != null) {
            btnHomeBottom.setOnClickListener(v -> showStartForActiveTab());
        }
        updateShieldIcon();
        updateNavButtons();
    }

    private void updateShieldIcon() {
        if (btnShield != null) {
            btnShield.setAlpha(adBlocker != null && adBlocker.isEnabled() ? 1f : 0.35f);
        }
    }

    private void updateNavButtons() {
        boolean canGoBack = webView != null && webView.canGoBack();
        boolean canPopupBack = !canGoBack && canReturnToOpener(getActiveTab());
        if (btnBack != null) {
            btnBack.setAlpha((canGoBack || canPopupBack) ? 1f : 0.35f);
        }
        if (btnForward != null) {
            boolean can = webView != null && webView.canGoForward();
            btnForward.setAlpha(can ? 1f : 0.35f);
        }
    }

    private void updatePageTitle() {
        updateBookmarkButton();
        if (pageTitle == null) {
            return;
        }
        Tab tab = getActiveTab();
        if (tab != null && tab.start) {
            pageTitle.setText(R.string.app_name);
            return;
        }
        String title = tab != null && tab.title != null ? tab.title.trim() : "";
        if (title.isEmpty() || title.startsWith("http://") || title.startsWith("https://")) {
            String host = tab != null ? extractDomain(tab.url) : "";
            title = host.isEmpty() ? getString(R.string.app_name) : host;
        }
        pageTitle.setText(title);
    }

    private void setupUrlBar() {
        suggestionAdapter = new SuggestionAdapter();
        suggestionPopup = new ListPopupWindow(this);
        suggestionPopup.setAdapter(suggestionAdapter);
        suggestionPopup.setModal(false);
        suggestionPopup.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NEEDED);
        suggestionPopup.setVerticalOffset(dp(2));
        GradientDrawable popupBg = new GradientDrawable();
        popupBg.setColor(resolveThemeColor(
                com.google.android.material.R.attr.colorSurfaceContainer));
        popupBg.setCornerRadius(dp(16));
        suggestionPopup.setBackgroundDrawable(popupBg);
        suggestionPopup.setOnItemClickListener((parent, view, position, id) -> {
            if (suggestionAdapter == null || position < 0
                    || position >= suggestionAdapter.getCount()) {
                return;
            }
            UrlSuggestion suggestion = suggestionAdapter.getItem(position);
            EditText bar = suggestionBar;
            dismissUrlSuggestions();
            if (bar != null) {
                selectUrlSuggestion(bar, suggestion);
            }
        });

        urlBar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (!suppressSuggestionUpdates) {
                    requestUrlSuggestions(urlBar,
                            editable == null ? "" : editable.toString());
                }
            }
        });

        urlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromBar();
                return true;
            }
            return false;
        });

        urlBar.setOnFocusChangeListener((v, hasFocus) -> {
            updateGoButton();
            if (hasFocus) {
                urlBar.selectAll();
                return;
            }
            dismissUrlSuggestions();
            Tab active = getActiveTab();
            if (active != null && active.start) {
                urlBar.setText("");
            } else if (webView != null && webView.getUrl() != null) {
                urlBar.setText(webView.getUrl());
            }
            urlBar.setVisibility(View.GONE);
            if (pageTitle != null) {
                pageTitle.setVisibility(View.VISIBLE);
            }
            updatePageTitle();
            updateGoButton();
        });
    }

    // ------------------------------------------------------------------------------------
    // Address bar suggestions (Chrome-style local completions)
    // ------------------------------------------------------------------------------------

    private void requestUrlSuggestions(@NonNull EditText bar, @Nullable String raw) {
        if (suggestionPopup == null || suggestionAdapter == null || !bar.hasFocus()) {
            return;
        }
        String query = raw == null ? "" : raw.trim();
        if (query.isEmpty() || query.length() > 200) {
            dismissUrlSuggestions();
            return;
        }
        final int generation = ++suggestionGeneration;
        suggestionBar = bar;
        Set<String> seen = new HashSet<>();
        List<UrlSuggestion> initial = buildSyncSuggestions(query, seen);
        while (initial.size() >= 7) {
            initial.remove(initial.size() - 1);
        }
        addSearchSuggestion(initial, query);
        showUrlSuggestions(bar, initial);

        if (historyStore != null) {
            historyStore.searchHistory(query, results -> {
                if (generation != suggestionGeneration || bar != suggestionBar
                        || !bar.hasFocus()) {
                    return;
                }
                String current = bar.getText() == null
                        ? "" : bar.getText().toString().trim();
                if (!query.equals(current)) {
                    return;
                }
                Set<String> historySeen = new HashSet<>();
                List<UrlSuggestion> all = buildSyncSuggestions(query, historySeen);
                if (results != null) {
                    for (HistoryStore.HistoryItem item : results) {
                        if (all.size() >= 6) {
                            break;
                        }
                        if (item == null || item.url == null || item.url.isEmpty()) {
                            continue;
                        }
                        String title = item.title == null ? "" : item.title.trim();
                        if (title.isEmpty() || title.startsWith("http://")
                                || title.startsWith("https://")) {
                            title = item.url;
                        }
                        addSuggestion(all, historySeen, new UrlSuggestion(
                                title, item.url, item.url,
                                R.drawable.ic_lucide_history));
                    }
                }
                while (all.size() >= 7) {
                    all.remove(all.size() - 1);
                }
                addSearchSuggestion(all, query);
                showUrlSuggestions(bar, all);
            });
        }
    }

    @NonNull
    private List<UrlSuggestion> buildSyncSuggestions(@NonNull String query,
                                                     @NonNull Set<String> seen) {
        List<UrlSuggestion> items = new ArrayList<>();
        String raw = query.trim();
        String lower = raw.toLowerCase(Locale.ROOT);
        String bare = lower.startsWith("www.") ? lower.substring(4) : lower;

        // Popular domains: "goo" -> google.com, "you" -> youtube.com, etc.
        if (bare.length() >= 2 && !bare.contains(" ") && !bare.contains("/")
                && !bare.contains("?") && !bare.contains("#")
                && !bare.contains(":")) {
            for (String[] site : POPULAR_SITES) {
                String domain = site[0];
                String name = site[1];
                String nameLower = name.toLowerCase(Locale.ROOT);
                boolean match = domain.startsWith(bare) || nameLower.startsWith(bare)
                        || (bare.length() >= 3 && domain.contains(bare));
                if (match) {
                    addSuggestion(items, seen, new UrlSuggestion(domain, name,
                            "https://" + domain + "/", R.drawable.ic_lucide_globe));
                    if (items.size() >= 4) {
                        break;
                    }
                }
            }
        }

        // Explicit links/domains: offer a direct "Open link" row.
        boolean looksLikeUrl = !raw.contains(" ")
                && (lower.startsWith("http://") || lower.startsWith("https://")
                || (raw.contains(".") && raw.matches(
                        "^[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+$")
                && !raw.endsWith(".")));
        if (looksLikeUrl) {
            addSuggestion(items, seen, new UrlSuggestion(raw,
                    getString(R.string.url_suggestion_open), toUrl(raw),
                    R.drawable.ic_lucide_globe));
        }

        // Bookmarks matching the query.
        if (bookmarkStore != null) {
            for (BookmarkStore.Bookmark bookmark : bookmarkStore.getAll()) {
                if (items.size() >= 6) {
                    break;
                }
                String title = bookmark.title == null ? "" : bookmark.title;
                String url = bookmark.url == null ? "" : bookmark.url;
                if (title.toLowerCase(Locale.ROOT).contains(lower)
                        || url.toLowerCase(Locale.ROOT).contains(lower)) {
                    String displayTitle = title.trim().isEmpty() ? url : title;
                    addSuggestion(items, seen, new UrlSuggestion(displayTitle, url,
                            url, R.drawable.ic_lucide_bookmark));
                }
            }
        }
        return items;
    }

    private void addSearchSuggestion(@NonNull List<UrlSuggestion> items,
                                     @NonNull String query) {
        int engine = getSharedPreferences(PREF_BROWSER_SETTINGS, MODE_PRIVATE)
                .getInt(KEY_SEARCH_ENGINE, DEFAULT_SEARCH_ENGINE);
        String engineName = engine == 1 ? "Google"
                : engine == 2 ? "Bing" : "DuckDuckGo";
        items.add(new UrlSuggestion(query,
                getString(R.string.url_suggestion_search, engineName),
                toUrl(query), R.drawable.ic_search));
    }

    private void addSuggestion(@NonNull List<UrlSuggestion> items,
                               @NonNull Set<String> seen,
                               @NonNull UrlSuggestion suggestion) {
        String key = bookmarkKey(suggestion.url);
        if (key.isEmpty() || !seen.add(key)) {
            return;
        }
        items.add(suggestion);
    }

    private void showUrlSuggestions(@NonNull EditText bar,
                                    @NonNull List<UrlSuggestion> items) {
        if (suggestionPopup == null || suggestionAdapter == null || items.isEmpty()) {
            if (suggestionPopup != null && suggestionPopup.isShowing()) {
                suggestionPopup.dismiss();
            }
            return;
        }
        View anchor = bar == urlBar ? browserTopBar : (View) bar.getParent();
        if (anchor == null) {
            anchor = bar;
        }
        suggestionAdapter.setItems(items);
        if (suggestionPopup.isShowing() && suggestionAnchor == anchor) {
            return;
        }
        if (suggestionPopup.isShowing()) {
            suggestionPopup.dismiss();
        }
        int width = anchor.getWidth();
        if (width <= 0) {
            width = getResources().getDisplayMetrics().widthPixels;
        }
        suggestionAnchor = anchor;
        suggestionPopup.setAnchorView(anchor);
        suggestionPopup.setWidth(width);
        suggestionPopup.setHorizontalOffset(0);
        try {
            suggestionPopup.show();
        } catch (Exception ignored) {
            suggestionAnchor = null;
        }
    }

    private void dismissUrlSuggestions() {
        suggestionGeneration++;
        suggestionBar = null;
        suggestionAnchor = null;
        if (suggestionPopup != null && suggestionPopup.isShowing()) {
            try {
                suggestionPopup.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    private void selectUrlSuggestion(@NonNull EditText bar,
                                     @NonNull UrlSuggestion suggestion) {
        suppressSuggestionUpdates = true;
        bar.setText(suggestion.url);
        bar.setSelection(bar.getText().length());
        suppressSuggestionUpdates = false;
        dismissUrlSuggestions();
        if (bar == urlBar) {
            navigateFromBar();
        } else {
            navigateFromStart();
        }
    }

    private final class SuggestionAdapter extends BaseAdapter {
        private List<UrlSuggestion> items = new ArrayList<>();

        void setItems(@NonNull List<UrlSuggestion> newItems) {
            items = newItems;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public UrlSuggestion getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = getLayoutInflater().inflate(
                        R.layout.item_url_suggestion, parent, false);
            }
            UrlSuggestion item = getItem(position);
            ImageView icon = row.findViewById(R.id.suggestionIcon);
            TextView title = row.findViewById(R.id.suggestionTitle);
            TextView subtitle = row.findViewById(R.id.suggestionSubtitle);
            icon.setImageResource(item.iconRes);
            title.setText(item.title);
            subtitle.setText(item.subtitle);
            return row;
        }
    }

    private static final class UrlSuggestion {
        final String title;
        final String subtitle;
        final String url;
        final int iconRes;

        UrlSuggestion(@NonNull String title, @NonNull String subtitle,
                      @NonNull String url, int iconRes) {
            this.title = title;
            this.subtitle = subtitle;
            this.url = url;
            this.iconRes = iconRes;
        }
    }

    // ------------------------------------------------------------------------------------
    // Bookmark current page
    // ------------------------------------------------------------------------------------

    private void toggleBookmarkForCurrentPage() {
        Tab tab = getActiveTab();
        if (tab == null || tab.start || tab.url == null
                || !(tab.url.startsWith("http://") || tab.url.startsWith("https://"))) {
            return;
        }
        BookmarkStore.Bookmark existing = findBookmarkForUrl(tab.url);
        if (existing != null) {
            showBookmarkDialog(existing);
            return;
        }
        String url = normalizeBookmarkUrl(tab.url);
        if (url.isEmpty()) {
            return;
        }
        String title = tab.title != null ? tab.title.trim() : "";
        if (title.isEmpty() || title.startsWith("http://")
                || title.startsWith("https://")) {
            String host = extractDomain(url);
            title = host.isEmpty() ? url : host;
        }
        try {
            bookmarkStore.add(title, url);
            renderBookmarks();
            updateBookmarkButton();
            Toast.makeText(this, R.string.bookmark_added_message, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Saving bookmark failed", e);
            Toast.makeText(this, R.string.bookmark_save_failed,
                    Toast.LENGTH_LONG).show();
        }
    }

    @Nullable
    private BookmarkStore.Bookmark findBookmarkForUrl(@Nullable String url) {
        if (bookmarkStore == null) {
            return null;
        }
        String key = bookmarkKey(url);
        if (key.isEmpty()) {
            return null;
        }
        for (BookmarkStore.Bookmark bookmark : bookmarkStore.getAll()) {
            if (key.equals(bookmarkKey(bookmark.url))) {
                return bookmark;
            }
        }
        return null;
    }

    @NonNull
    private static String bookmarkKey(@Nullable String url) {
        if (url == null) {
            return "";
        }
        String value = url.trim();
        if (value.isEmpty()) {
            return "";
        }
        try {
            Uri uri = Uri.parse(value);
            String host = uri.getHost();
            if (host != null) {
                host = host.toLowerCase(Locale.ROOT);
                if (host.startsWith("www.")) {
                    host = host.substring(4);
                }
                String path = uri.getPath() == null ? "" : uri.getPath();
                while (path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                String query = uri.getQuery();
                return host + path + (query == null || query.isEmpty()
                        ? "" : "?" + query);
            }
        } catch (Exception ignored) {
        }
        String key = value.toLowerCase(Locale.ROOT);
        int scheme = key.indexOf("://");
        if (scheme >= 0) {
            key = key.substring(scheme + 3);
        }
        if (key.startsWith("www.")) {
            key = key.substring(4);
        }
        while (key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return key;
    }

    private void updateBookmarkButton() {
        if (btnBookmark == null) {
            return;
        }
        Tab tab = getActiveTab();
        boolean browsing = tab != null && !tab.start && tab.url != null
                && (tab.url.startsWith("http://") || tab.url.startsWith("https://"));
        if (!browsing) {
            btnBookmark.setVisibility(View.GONE);
            return;
        }
        boolean saved = findBookmarkForUrl(tab.url) != null;
        btnBookmark.setVisibility(View.VISIBLE);
        btnBookmark.setImageResource(saved
                ? R.drawable.ic_lucide_bookmark : R.drawable.ic_lucide_bookmark_plus);
        btnBookmark.setContentDescription(getString(saved
                ? R.string.bookmarked : R.string.add_bookmark));
        btnBookmark.setColorFilter(resolveThemeColor(saved
                ? com.google.android.material.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurface));
    }

    private void setupStartScreen() {
        View btnStartGo = findViewById(R.id.btnStartGo);

        startUrlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromStart();
                return true;
            }
            return false;
        });
        btnStartGo.setOnClickListener(v -> navigateFromStart());
        startUrlBar.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                dismissUrlSuggestions();
            }
        });

        startUrlBar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                setStartGoVisible(text != null && text.length() > 0);
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (!suppressSuggestionUpdates) {
                    requestUrlSuggestions(startUrlBar,
                            editable == null ? "" : editable.toString());
                }
            }
        });
        setStartGoVisible(false);

        // Render bookmarks grid
        renderBookmarks();
    }

    private void setStartGoVisible(boolean visible) {
        View button = findViewById(R.id.btnStartGo);
        if (button == null) {
            return;
        }
        button.animate().cancel();
        if (visible) {
            if (button.getVisibility() != View.VISIBLE) {
                button.setAlpha(0f);
                button.setScaleX(0.9f);
                button.setScaleY(0.9f);
                button.setVisibility(View.VISIBLE);
            }
            button.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180)
                    .start();
        } else if (button.getVisibility() == View.VISIBLE) {
            button.animate()
                    .alpha(0f)
                    .scaleX(0.9f)
                    .scaleY(0.9f)
                    .setDuration(140)
                    .withEndAction(() -> button.setVisibility(View.GONE))
                    .start();
        }
    }

    private void setupBottomNavigation() {
        findViewById(R.id.navHome).setOnClickListener(v -> {
            setBottomNavActive(R.id.navHome);
            showStartForActiveTab();
        });
        findViewById(R.id.navTabs).setOnClickListener(v -> {
            setBottomNavActive(R.id.navTabs);
            showTabsDialog();
        });
        findViewById(R.id.navDownloads).setOnClickListener(v -> {
            setBottomNavActive(R.id.navDownloads);
            openDownloads();
        });
        findViewById(R.id.navMenu).setOnClickListener(v -> {
            setBottomNavActive(R.id.navMenu);
            showMainMenu();
        });
        setBottomNavActive(R.id.navHome);
    }

    private void setBottomNavActive(int selectedId) {
        int[] itemIds = {R.id.navHome, R.id.navTabs, R.id.navDownloads, R.id.navMenu};
        int[] iconIds = {R.id.navHomeIcon, R.id.navTabsIcon,
                R.id.navDownloadsIcon, R.id.navMenuIcon};
        int[] labelIds = {R.id.navHomeLabel, R.id.navTabsLabel,
                R.id.navDownloadsLabel, R.id.navMenuLabel};
        int[] indicatorIds = {R.id.navHomeIndicator, R.id.navTabsIndicator,
                R.id.navDownloadsIndicator, R.id.navMenuIndicator};
        int activeColor = resolveThemeColor(com.google.android.material.R.attr.colorPrimary);
        int inactiveColor = resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurfaceVariant);
        for (int i = 0; i < itemIds.length; i++) {
            boolean active = itemIds[i] == selectedId;
            ImageView icon = findViewById(iconIds[i]);
            TextView label = findViewById(labelIds[i]);
            View indicator = findViewById(indicatorIds[i]);
            if (icon == null || label == null || indicator == null) {
                continue;
            }
            icon.setColorFilter(active ? activeColor : inactiveColor);
            label.setTextColor(active ? activeColor : inactiveColor);
            indicator.setVisibility(active ? View.VISIBLE : View.GONE);
        }
    }

    /** Resolves a Material theme color attribute to an ARGB color. */
    private int resolveThemeColor(int attr) {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return getColor(value.resourceId);
            }
            return value.data;
        }
        return 0;
    }

    private void updateBottomNavigationVisibility(boolean visible) {
        if (bottomNavigation == null) {
            return;
        }
        bottomNavigation.animate().cancel();
        if (visible) {
            if (bottomNavigation.getVisibility() == View.VISIBLE) {
                return;
            }
            bottomNavigation.setVisibility(View.VISIBLE);
            bottomNavigation.setAlpha(0f);
            bottomNavigation.setTranslationY(dp(12));
            bottomNavigation.animate().alpha(1f).translationY(0f)
                    .setDuration(180).start();
        } else if (bottomNavigation.getVisibility() == View.VISIBLE) {
            bottomNavigation.animate().alpha(0f).translationY(dp(12))
                    .setDuration(140)
                    .withEndAction(() -> bottomNavigation.setVisibility(View.GONE))
                    .start();
        }
    }

    /** Opens the system Downloads screen. */
    private void openDownloads() {
        try {
            Intent intent = new Intent(this, DownloadActivity.class);
            intent.putExtra(DownloadActivity.EXTRA_TAB_COUNT, tabs.size());
            downloadsLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.downloads_empty, Toast.LENGTH_SHORT).show();
        }
    }

    private void setupAdBlocker() {
        adBlocker = new AdBlocker(this);
        adBlocker.setListener(this::onAdblockChanged);
    }

    /** Settings: ad blocking, blocked hosts, filter lists, and browsing data. */
    private void showSettingsDialog() {
        if (adBlocker == null) {
            return;
        }
        View content = getLayoutInflater().inflate(R.layout.dialog_settings, null);
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        dialog.setContentView(content);

        // AdBlock switch
        com.google.android.material.switchmaterial.SwitchMaterial toggle =
                content.findViewById(R.id.settingsAdblock);
        toggle.setChecked(adBlocker.isEnabled());
        toggle.setOnCheckedChangeListener((button, checked) -> {
            adBlocker.setEnabled(checked);
        });

        // Blocked-host input.
        final com.google.android.material.textfield.TextInputLayout hostInputLayout =
                content.findViewById(R.id.settingsHostInputLayout);
        final com.google.android.material.textfield.TextInputEditText hostInput =
                content.findViewById(R.id.settingsHostInput);
        final LinearLayout hostContainer = content.findViewById(R.id.settingsHostContainer);
        fillHostRows(hostContainer);

        if (hostInputLayout != null) {
            hostInputLayout.setEndIconOnClickListener(v -> {
                String value = hostInput.getText() == null ? ""
                        : hostInput.getText().toString().trim().toLowerCase(Locale.ROOT);
                if (!isValidHost(value)) {
                    Toast.makeText(this, R.string.invalid_host, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (adBlocker.addCustomHost(value)) {
                    hostInput.setText("");
                    fillHostRows(hostContainer);
                    Toast.makeText(this, R.string.host_added, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, R.string.host_exists, Toast.LENGTH_SHORT).show();
                }
            });
        }

        // Filter list management entry.
        TextView filterSummary = content.findViewById(R.id.settingsFilterSummary);
        updateFilterSummary(filterSummary);
        View manageFilters = content.findViewById(R.id.settingsFilterListsBtn);
        if (manageFilters != null) {
            manageFilters.setOnClickListener(v -> {
                dialog.dismiss();
                showFilterListsDialog();
            });
        }

        // Blocking strength preset.
        TextView presetSummary = content.findViewById(R.id.settingsFilterPresetSummary);
        updateFilterPresetSummary(presetSummary);
        View presetBtn = content.findViewById(R.id.settingsFilterPresetBtn);
        if (presetBtn != null) {
            presetBtn.setOnClickListener(v ->
                    showFilterPresetDialog(presetSummary, filterSummary));
        }

        View downloadsBtn = content.findViewById(R.id.settingsDownloadsBtn);
        if (downloadsBtn != null) {
            downloadsBtn.setOnClickListener(v -> {
                dialog.dismiss();
                openDownloads();
            });
        }

        // Cookies & site data.
        com.google.android.material.switchmaterial.SwitchMaterial acceptCookies =
                content.findViewById(R.id.settingsAcceptCookies);
        com.google.android.material.switchmaterial.SwitchMaterial thirdParty =
                content.findViewById(R.id.settingsThirdPartyCookies);
        com.google.android.material.switchmaterial.SwitchMaterial dnt =
                content.findViewById(R.id.settingsDnt);
        com.google.android.material.switchmaterial.SwitchMaterial clearOnExit =
                content.findViewById(R.id.settingsClearCookiesOnExit);
        TextView cookieSummary = content.findViewById(R.id.settingsCookieSummary);

        if (acceptCookies != null) {
            acceptCookies.setChecked(isAcceptCookies());
            acceptCookies.setOnCheckedChangeListener((button, checked) -> {
                browserPrefs.edit().putBoolean(KEY_ACCEPT_COOKIES, checked).apply();
                applyCookieSettings();
                updateCookieSummary(cookieSummary);
            });
        }
        if (thirdParty != null) {
            thirdParty.setChecked(isThirdPartyCookies());
            thirdParty.setOnCheckedChangeListener((button, checked) -> {
                browserPrefs.edit().putBoolean(KEY_THIRD_PARTY_COOKIES, checked).apply();
                applyCookieSettings();
            });
        }
        if (dnt != null) {
            dnt.setChecked(isDnt());
            dnt.setOnCheckedChangeListener((button, checked) ->
                    browserPrefs.edit().putBoolean(KEY_DNT, checked).apply());
        }
        if (clearOnExit != null) {
            clearOnExit.setChecked(isClearCookiesOnExit());
            clearOnExit.setOnCheckedChangeListener((button, checked) ->
                    browserPrefs.edit().putBoolean(KEY_CLEAR_COOKIES_ON_EXIT, checked).apply());
        }
        updateCookieSummary(cookieSummary);
        View siteCookiesBtn = content.findViewById(R.id.settingsSiteCookiesBtn);
        if (siteCookiesBtn != null) {
            siteCookiesBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showSiteCookiesDialog();
            });
        }

        // Floating media button.
        com.google.android.material.switchmaterial.SwitchMaterial floating =
                content.findViewById(R.id.settingsFloatingMedia);
        if (floating != null) {
            floating.setChecked(isFloatingMediaEnabled());
            floating.setOnCheckedChangeListener((button, checked) -> {
                browserPrefs.edit().putBoolean(KEY_FLOATING_MEDIA, checked).apply();
                updateFloatingMediaVisibility();
            });
        }

        // Download connections.
        TextView connectionsSummary =
                content.findViewById(R.id.settingsDownloadConnectionsSummary);
        updateDownloadConnectionsSummary(connectionsSummary);
        View connectionsBtn = content.findViewById(R.id.settingsDownloadConnectionsBtn);
        if (connectionsBtn != null) {
            connectionsBtn.setOnClickListener(v -> showDownloadConnectionsDialog(connectionsSummary));
        }
        View clearDownloadsBtn =
                content.findViewById(R.id.settingsClearCompletedDownloadsBtn);
        if (clearDownloadsBtn != null) {
            clearDownloadsBtn.setOnClickListener(v -> {
                FastDownloadManager.get(this).clearFinished();
                Toast.makeText(this, R.string.clear_completed_downloads_done,
                        Toast.LENGTH_SHORT).show();
            });
        }

        View closeBtn = content.findViewById(R.id.settingsCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }
        setupSettingsButtons(content, dialog);
        dialog.show();
    }

    /** Premium dark glass menu: 4-column cards grouped into primary and utility sections. */
    private void showMainMenu() {
        if (adBlocker == null) {
            return;
        }
        Tab activeMenuTab = getActiveTab();
        boolean browsing = activeMenuTab != null && !activeMenuTab.start && webView != null;
        boolean night = isNightModeActive();
        boolean snifferOn = activeMenuTab != null && activeMenuTab.sniffer != null
                && activeMenuTab.sniffer.isEnabled();

        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(R.layout.dialog_main_menu, null);
        TextView subtitle = content.findViewById(R.id.menuSubtitle);
        if (subtitle != null) {
            String host = browsing ? extractDomain(activeMenuTab.url) : "";
            subtitle.setText(host == null || host.isEmpty()
                    ? getString(R.string.menu_subtitle)
                    : getString(R.string.menu_subtitle_host, host));
        }
        View closeBtn = content.findViewById(R.id.menuClose);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }

        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        float widthDp = metrics.widthPixels / metrics.density;
        boolean compact = widthDp < 360f;
        boolean wide = widthDp >= 480f;

        android.widget.ScrollView scroll = content.findViewById(R.id.menuScroll);
        LinearLayout container = content.findViewById(R.id.menuContainer);

        // Primary browser actions.
        java.util.List<MenuGlassSpec> primary = new java.util.ArrayList<>();
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_moon,
                getString(R.string.night_mode), night, v -> {
            browserPrefs.edit().putInt(KEY_THEME_MODE, night ? 1 : 2).apply();
            dialog.dismiss();
            applyThemeMode();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_bookmark,
                getString(R.string.bookmarks), false, v -> {
            dialog.dismiss(); showBookmarksDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_bookmark_plus,
                getString(R.string.add_bookmark), false, v -> {
            dialog.dismiss(); if (browsing) showBookmarkDialog(null);
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_history,
                getString(R.string.history), false, v -> {
            dialog.dismiss(); showHistoryDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_download,
                getString(R.string.downloads), false, v -> {
            dialog.dismiss(); openDownloads();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_ghost,
                getString(R.string.incognito_mode),
                activeMenuTab != null && activeMenuTab.incognito, v -> {
            dialog.dismiss(); addPrivateTab();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_square_plus,
                getString(R.string.new_tab), false, v -> {
            dialog.dismiss();
            if (addStartTab(true) == null) {
                Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_layers,
                getString(R.string.tabs), false, v -> {
            dialog.dismiss(); showTabsDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_share,
                getString(R.string.share), false, v -> {
            dialog.dismiss(); if (browsing) shareCurrentPage();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_text_search,
                getString(R.string.find_in_page), false, v -> {
            dialog.dismiss(); if (browsing) showFindInPageDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_languages,
                getString(R.string.translate_page), false, v -> {
            dialog.dismiss(); if (browsing) translateCurrentPage();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_monitor,
                getString(R.string.desktop_site),
                activeMenuTab != null && activeMenuTab.desktopSite, v -> {
            dialog.dismiss(); if (browsing) toggleDesktopSite();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_cast,
                getString(R.string.capture_media), snifferOn, v -> {
            Tab tab = getActiveTab();
            if (tab != null && tab.sniffer != null) {
                tab.sniffer.setEnabled(!tab.sniffer.isEnabled());
                updateMediaButton(tab.sniffer.size());
            }
            dialog.dismiss();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_file_code,
                getString(R.string.view_page_source), false, v -> {
            dialog.dismiss(); if (browsing) showPageSourceDialog();
        }));
        primary.add(new MenuGlassSpec(R.drawable.ic_lucide_film,
                getString(R.string.view_page_resources), false, v -> {
            dialog.dismiss(); showMediaListDialog();
        }));

        // Utility and settings actions.
        java.util.List<MenuGlassSpec> utility = new java.util.ArrayList<>();
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_shield,
                getString(R.string.adblock), adBlocker.isEnabled(), v -> {
            adBlocker.toggle(); updateShieldIcon(); dialog.dismiss();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_list_filter,
                getString(R.string.manage_filter_lists), false, v -> {
            dialog.dismiss(); showFilterListsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_wrench,
                getString(R.string.tools), false, v -> {
            dialog.dismiss(); showSettingsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_settings,
                getString(R.string.settings_short), false, v -> {
            dialog.dismiss(); showSettingsDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_search,
                getString(R.string.search_engine), false, v -> {
            dialog.dismiss(); showSearchEngineDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_palette,
                getString(R.string.appearance), false, v -> {
            dialog.dismiss(); showAppearanceDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_cookie,
                getString(R.string.clear_cookies), false, v -> {
            dialog.dismiss(); confirmClearCookies();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_trash,
                getString(R.string.clear_browsing_data), false, v -> {
            dialog.dismiss(); showClearBrowsingDataDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_info,
                getString(R.string.about_browser), false, v -> {
            dialog.dismiss(); showAboutDialog();
        }));
        utility.add(new MenuGlassSpec(R.drawable.ic_lucide_power,
                getString(R.string.exit_browser), false, v -> {
            dialog.dismiss(); confirmExit();
        }));

        addGlassMenuSection(container, getString(R.string.menu_section_primary),
                primary, compact, wide);
        addGlassMenuSection(container, getString(R.string.menu_section_utility),
                utility, compact, wide);

        dialog.setContentView(content);
        dialog.show();
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) {
            sheet.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
        com.google.android.material.bottomsheet.BottomSheetBehavior<FrameLayout> behavior =
                dialog.getBehavior();
        behavior.setSkipCollapsed(true);
        behavior.setState(
                com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        if (scroll != null) {
            scroll.post(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                View sheetView = dialog.findViewById(
                        com.google.android.material.R.id.design_bottom_sheet);
                if (sheetView == null || !(sheetView.getParent() instanceof View)) {
                    return;
                }
                View parent = (View) sheetView.getParent();
                fitSheetScrollHeight(dialog, content, scroll);
                final int[] lastSize = {parent.getWidth(), parent.getHeight()};
                parent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                    int newWidth = r - l;
                    int newHeight = b - t;
                    if (newWidth == lastSize[0] && newHeight == lastSize[1]) {
                        return;
                    }
                    lastSize[0] = newWidth;
                    lastSize[1] = newHeight;
                    if (!dialog.isShowing()) {
                        return;
                    }
                    scroll.post(() -> fitSheetScrollHeight(dialog, content, scroll));
                });
            });
        }
    }

    /**
     * Sizes a sheet's scroll viewport to its content, capped by the real space inside the
     * bottom sheet. Keeps the panel within the screen so nothing is cut off.
     */
    private void fitSheetScrollHeight(@NonNull BottomSheetDialog dialog, @NonNull View content,
                                      @Nullable View scroll) {
        if (scroll == null || !dialog.isShowing() || !(content instanceof ViewGroup)) {
            return;
        }
        ViewGroup contentGroup = (ViewGroup) content;
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null || !(sheet.getParent() instanceof View)) {
            return;
        }
        View parent = (View) sheet.getParent();
        int parentHeight = parent.getHeight();
        int parentWidth = parent.getWidth();
        if (parentHeight <= 0 || parentWidth <= 0) {
            return;
        }

        int chrome = 0;
        for (int i = 0; i < contentGroup.getChildCount(); i++) {
            View child = contentGroup.getChildAt(i);
            if (child == scroll || child.getVisibility() == View.GONE) {
                continue;
            }
            chrome += child.getHeight();
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                chrome += mlp.topMargin + mlp.bottomMargin;
            }
        }

        int available = parentHeight - chrome - dp(6);
        if (available <= 0) {
            return;
        }
        if (!(scroll instanceof ViewGroup)) {
            return;
        }
        ViewGroup scrollGroup = (ViewGroup) scroll;
        View container = scrollGroup.getChildCount() > 0 ? scrollGroup.getChildAt(0) : null;
        if (container == null) {
            return;
        }
        int width = container.getWidth();
        if (width <= 0) {
            width = scroll.getWidth() - scroll.getPaddingLeft() - scroll.getPaddingRight();
        }
        if (width <= 0) {
            width = parentWidth;
        }
        container.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int natural = container.getMeasuredHeight()
                + scroll.getPaddingTop() + scroll.getPaddingBottom();
        int target = Math.min(natural, available);
        ViewGroup.LayoutParams lp = scroll.getLayoutParams();
        if (lp != null && lp.height != target) {
            lp.height = target;
            scroll.setLayoutParams(lp);
        }
    }

    private static final class MenuGlassSpec {
        final int iconRes;
        final String label;
        final boolean active;
        final View.OnClickListener click;

        MenuGlassSpec(int iconRes, String label, boolean active, View.OnClickListener click) {
            this.iconRes = iconRes;
            this.label = label;
            this.active = active;
            this.click = click;
        }
    }

    private void addGlassMenuSection(@NonNull LinearLayout container, @NonNull String title,
                                     @NonNull java.util.List<MenuGlassSpec> specs,
                                     boolean compact, boolean wide) {
        View header = getLayoutInflater().inflate(R.layout.item_menu_section, container, false);
        TextView titleView = header.findViewById(R.id.menuSectionTitle);
        titleView.setText(title);
        container.addView(header);

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int hPad = dp(compact ? 8 : 16);
        grid.setPadding(hPad, 0, hPad, dp(4));
        container.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int cardMinHeight = dp(wide ? 96 : compact ? 82 : 88);
        int margin = dp(compact ? 2 : 4);
        for (int i = 0; i < specs.size(); i += 4) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.setMinimumHeight(cardMinHeight + margin * 2);
            for (int j = 0; j < 4; j++) {
                int idx = i + j;
                LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                cellParams.setMargins(margin, margin, margin, margin);
                if (idx < specs.size()) {
                    View cell = getLayoutInflater().inflate(
                            R.layout.item_menu_glass_card, row, false);
                    cell.setMinimumHeight(cardMinHeight);
                    bindGlassMenuCell(cell, specs.get(idx), idx % 2 == 1, compact, wide);
                    row.addView(cell, cellParams);
                } else {
                    row.addView(new View(this), cellParams);
                }
            }
            // Wrap content so taller labels (large fonts / narrow screens) are never clipped.
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void bindGlassMenuCell(@NonNull View cell, @NonNull MenuGlassSpec spec,
                                   boolean purpleAccent, boolean compact, boolean wide) {
        FrameLayout iconWrap = cell.findViewById(R.id.menuCardIconWrap);
        ImageView icon = cell.findViewById(R.id.menuCardIcon);
        TextView label = cell.findViewById(R.id.menuCardLabel);
        icon.setImageResource(spec.iconRes);
        label.setText(spec.label);
        cell.setContentDescription(spec.label);

        if (spec.active) {
            cell.setBackgroundResource(R.drawable.bg_menu_card_active);
            iconWrap.setBackgroundResource(R.drawable.bg_menu_icon_active);
            icon.setColorFilter(0xFFFFFFFF);
            label.setTextColor(0xFFF5F8FF);
        } else {
            cell.setBackgroundResource(R.drawable.bg_menu_card);
            iconWrap.setBackgroundResource(purpleAccent
                    ? R.drawable.bg_menu_icon_purple : R.drawable.bg_menu_icon);
            icon.setColorFilter(purpleAccent ? 0xFFC7B7FF : 0xFFAFC6FF);
            label.setTextColor(0xFFDDE5F7);
        }

        if (compact) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f);
            label.setPadding(dp(1), 0, dp(1), 0);
            FrameLayout.LayoutParams iconParams =
                    (FrameLayout.LayoutParams) icon.getLayoutParams();
            iconParams.width = dp(18);
            iconParams.height = dp(18);
            icon.setLayoutParams(iconParams);
            ViewGroup.LayoutParams wrapParams = iconWrap.getLayoutParams();
            wrapParams.width = dp(36);
            wrapParams.height = dp(36);
            iconWrap.setLayoutParams(wrapParams);
            LinearLayout.LayoutParams labelParams =
                    (LinearLayout.LayoutParams) label.getLayoutParams();
            labelParams.topMargin = dp(6);
            label.setLayoutParams(labelParams);
        } else if (wide) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        }

        cell.setOnClickListener(spec.click);
    }

    private boolean isNightModeActive() {
        int mode = browserPrefs == null ? 0 : browserPrefs.getInt(KEY_THEME_MODE, 0);
        if (mode == 2) {
            return true;
        }
        if (mode == 1) {
            return false;
        }
        int ui = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return ui == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private void showMenuPage(LinearLayout[] pages, TextView[] dotViews, int index) {
        int active = resolveThemeColor(com.google.android.material.R.attr.colorOnSurface);
        int inactive = resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurfaceVariant);
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            dotViews[i].setTextColor(i == index ? active : inactive);
            dotViews[i].setAlpha(i == index ? 1f : 0.4f);
        }
    }

    private void addMenuGridRow(LinearLayout page, View... cells) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (View cell : cells) {
            row.addView(cell, new LinearLayout.LayoutParams(
                    0, dp(74), 1f));
        }
        page.addView(row);
    }

    private View menuCell(int iconRes, String label, boolean active,
                          View.OnClickListener click) {
        int color = resolveThemeColor(active
                ? com.google.android.material.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurface);
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(android.view.Gravity.CENTER);
        cell.setPadding(dp(2), dp(8), dp(2), dp(8));
        cell.setBackgroundResource(android.R.drawable.list_selector_background);
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setContentDescription(label);
        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(color);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(12);
        text.setTextColor(color);
        text.setGravity(android.view.Gravity.CENTER);
        text.setMaxLines(2);
        text.setPadding(0, dp(6), 0, 0);
        cell.addView(text);
        cell.setOnClickListener(click);
        return cell;
    }

    private void addMenuSection(@NonNull LinearLayout container, int titleRes) {
        View section = getLayoutInflater().inflate(R.layout.menu_section, container, false);
        TextView title = section.findViewById(R.id.menuSectionTitle);
        title.setText(titleRes);
        container.addView(section);
    }

    /** Four primary actions pinned to the top of the menu. */
    private void addQuickActions(@NonNull LinearLayout container,
                                 @NonNull BottomSheetDialog dialog) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(4));
        container.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addQuickAction(row, R.drawable.ic_new_tab, getString(R.string.new_tab), v -> {
            dialog.dismiss();
            if (addStartTab(true) == null) {
                Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        });
        addQuickAction(row, R.drawable.ic_switch_incognito,
                getString(R.string.private_tab_short), v -> {
            dialog.dismiss();
            addPrivateTab();
        });
        addQuickAction(row, R.drawable.ic_history, getString(R.string.history), v -> {
            dialog.dismiss();
            showHistoryDialog();
        });
        addQuickAction(row, R.drawable.ic_download, getString(R.string.downloads), v -> {
            dialog.dismiss();
            openDownloads();
        });
    }

    private void addQuickAction(@NonNull LinearLayout row, int iconRes, @NonNull String label,
                                @NonNull View.OnClickListener click) {
        View tile = getLayoutInflater().inflate(R.layout.menu_quick_action, row, false);
        ImageView icon = tile.findViewById(R.id.quickActionIcon);
        icon.setImageResource(iconRes);
        TextView text = tile.findViewById(R.id.quickActionLabel);
        text.setText(label);
        tile.setOnClickListener(click);
        row.addView(tile);
    }

    private void showBookmarksDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        bookmarksSheet = dialog;
        View content = getLayoutInflater().inflate(R.layout.dialog_bookmarks, null);
        LinearLayout list = content.findViewById(R.id.bookmarksList);
        TextView emptyState = content.findViewById(R.id.bookmarksEmptyState);
        View scroll = content.findViewById(R.id.bookmarksScroll);

        View closeBtn = content.findViewById(R.id.bookmarksCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }
        View addBtn = content.findViewById(R.id.bookmarksAddBtn);
        if (addBtn != null) {
            addBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showBookmarkDialog(null);
            });
        }
        View importBtn = content.findViewById(R.id.bookmarksImportBtn);
        if (importBtn != null) {
            importBtn.setOnClickListener(v -> requestImportBackup(BackupTarget.BOOKMARKS));
        }
        View exportBtn = content.findViewById(R.id.bookmarksExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> requestExportBackup(BackupTarget.BOOKMARKS));
        }

        populateBookmarksSheetList(list, emptyState, dialog);

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (bookmarksSheet == dialog) {
                bookmarksSheet = null;
            }
        });
        dialog.show();
        if (scroll != null) {
            scroll.post(() -> {
                if (dialog.isShowing()) {
                    fitSheetScrollHeight(dialog, content, scroll);
                }
            });
        }
    }

    private void populateBookmarksSheetList(@NonNull LinearLayout list,
                                            @NonNull TextView emptyState,
                                            @NonNull BottomSheetDialog dialog) {
        list.removeAllViews();
        List<BookmarkStore.Bookmark> bookmarks = bookmarkStore.getAll();
        emptyState.setVisibility(bookmarks.isEmpty() ? View.VISIBLE : View.GONE);
        for (final BookmarkStore.Bookmark bookmark : bookmarks) {
            View row = getLayoutInflater().inflate(R.layout.item_bookmark_row, list, false);
            TextView title = row.findViewById(R.id.bookmarkRowTitle);
            TextView domain = row.findViewById(R.id.bookmarkRowDomain);
            ImageView favicon = row.findViewById(R.id.bookmarkRowFavicon);
            title.setText(bookmark.title);
            String host = extractDomain(bookmark.url);
            domain.setText(host.isEmpty() ? bookmark.url : host);
            if (faviconLoader != null) {
                faviconLoader.load(bookmark.url, favicon, iconFor(bookmark.url));
            } else {
                favicon.setImageResource(iconFor(bookmark.url));
            }
            row.setOnClickListener(v -> {
                dialog.dismiss();
                openBookmark(bookmark.url);
            });
            row.setOnLongClickListener(v -> {
                dialog.dismiss();
                showBookmarkOptions(bookmark);
                return true;
            });
            list.addView(row);
        }
    }

    private void refreshBookmarksSheet() {
        if (bookmarksSheet != null && bookmarksSheet.isShowing()) {
            bookmarksSheet.dismiss();
            showBookmarksDialog();
        }
    }

    private void refreshHistorySheet() {
        if (historySheet != null && historySheet.isShowing()) {
            historySheet.dismiss();
            showHistoryDialog();
        }
    }

    // ---------------------------------------------------------------------------------
    // Bookmark / history backup (export and import JSON files)
    // ---------------------------------------------------------------------------------

    private void requestExportBackup(@NonNull BackupTarget target) {
        pendingExportTarget = target;
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                .format(new java.util.Date());
        String prefix = target == BackupTarget.BOOKMARKS
                ? "mt-browser-bookmarks-" : "mt-browser-history-";
        try {
            backupExportLauncher.launch(prefix + stamp + ".json");
        } catch (ActivityNotFoundException e) {
            pendingExportTarget = null;
            Toast.makeText(this, R.string.backup_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void requestImportBackup(@NonNull BackupTarget target) {
        pendingImportTarget = target;
        try {
            backupImportLauncher.launch(new String[]{
                    "application/json", "text/plain", "application/octet-stream", "*/*"});
        } catch (ActivityNotFoundException e) {
            pendingImportTarget = null;
            Toast.makeText(this, R.string.backup_import_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void exportBackup(@NonNull BackupTarget target, @NonNull Uri uri) {
        if (target == BackupTarget.BOOKMARKS) {
            final List<BookmarkStore.Bookmark> bookmarks = bookmarkStore.getAll();
            backupExecutor.execute(() -> {
                try {
                    String json = BackupUtils.encodeBookmarks(bookmarks);
                    BackupUtils.writeText(this, uri, json);
                    runOnUiThread(() -> Toast.makeText(this,
                            getString(R.string.backup_export_bookmarks_done, bookmarks.size()),
                            Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    android.util.Log.e("MTBrowser", "Bookmark export failed", e);
                    runOnUiThread(() -> Toast.makeText(this, R.string.backup_export_failed,
                            Toast.LENGTH_SHORT).show());
                }
            });
            return;
        }
        historyStore.getHistoryForExport(items -> {
            if (items == null) {
                Toast.makeText(this, R.string.backup_export_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            backupExecutor.execute(() -> {
                try {
                    String json = BackupUtils.encodeHistory(items);
                    BackupUtils.writeText(this, uri, json);
                    runOnUiThread(() -> Toast.makeText(this,
                            getString(R.string.backup_export_history_done, items.size()),
                            Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    android.util.Log.e("MTBrowser", "History export failed", e);
                    runOnUiThread(() -> Toast.makeText(this, R.string.backup_export_failed,
                            Toast.LENGTH_SHORT).show());
                }
            });
        });
    }

    private void importBackup(@NonNull BackupTarget target, @NonNull Uri uri) {
        backupExecutor.execute(() -> {
            try {
                String json = BackupUtils.readText(this, uri, BackupUtils.MAX_BACKUP_BYTES);
                if (target == BackupTarget.BOOKMARKS) {
                    List<BookmarkStore.Bookmark> parsed = BackupUtils.decodeBookmarks(json);
                    int added = bookmarkStore.importBookmarks(parsed);
                    runOnUiThread(() -> {
                        Toast.makeText(this, added > 0
                                        ? getString(R.string.backup_import_bookmarks_done, added)
                                        : getString(R.string.backup_import_none),
                                Toast.LENGTH_SHORT).show();
                        if (added > 0) {
                            renderBookmarks();
                            refreshBookmarksSheet();
                        }
                    });
                } else {
                    List<HistoryStore.HistoryItem> parsed = BackupUtils.decodeHistory(json);
                    historyStore.importHistoryItems(parsed, added -> {
                        if (added == null || added < 0) {
                            Toast.makeText(this, R.string.backup_import_failed,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        Toast.makeText(this, added > 0
                                        ? getString(R.string.backup_import_history_done, added)
                                        : getString(R.string.backup_import_none),
                                Toast.LENGTH_SHORT).show();
                        if (added > 0) {
                            refreshHistorySheet();
                        }
                    });
                }
            } catch (BackupUtils.WrongBackupTypeException e) {
                int message = target == BackupTarget.BOOKMARKS
                        ? R.string.backup_wrong_bookmarks : R.string.backup_wrong_history;
                runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                android.util.Log.e("MTBrowser", "Backup import failed", e);
                runOnUiThread(() -> Toast.makeText(this, R.string.backup_invalid_file,
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    private void shareCurrentPage() {
        String url = webView == null ? null : webView.getUrl();
        Tab tab = getActiveTab();
        if (url == null || url.isEmpty() || (tab != null && tab.start)
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, url);
        try {
            startActivity(Intent.createChooser(share, getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

    private void showFindInPageDialog() {
        if (webView == null) {
            return;
        }
        final WebView target = webView;
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.find_in_page_hint);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        input.setSelectAllOnFocus(true);
        int pad = dp(20);
        input.setPadding(pad, dp(12), pad, dp(12));
        target.setFindListener((activeMatchOrdinal, numberOfMatches, isDoneCounting) -> {
            if (isDoneCounting) {
                Toast.makeText(this, numberOfMatches == 0
                        ? getString(R.string.find_no_matches)
                        : getString(R.string.find_matches, numberOfMatches),
                        Toast.LENGTH_SHORT).show();
            }
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.find_in_page)
                .setView(input)
                .setPositiveButton(R.string.find_in_page, null)
                .setNeutralButton(R.string.find_next, null)
                .setNegativeButton(R.string.close, null)
                .create();
        dialog.setOnShowListener(ignored -> {
            input.requestFocus();
            showKeyboard(input);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String query = input.getText().toString().trim();
                if (query.isEmpty()) {
                    input.setError(getString(R.string.find_in_page_hint));
                    return;
                }
                target.findAllAsync(query);
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                    target.findNext(true));
        });
        // Highlights stay while the user reads; cleared only when dialog closes.
        dialog.setOnDismissListener(ignored -> {
            target.clearMatches();
            target.setFindListener(null);
        });
        dialog.show();
    }

    private void translateCurrentPage() {
        String url = webView == null ? null : webView.getUrl();
        Tab tab = getActiveTab();
        if (url == null || url.isEmpty() || (tab != null && (tab.start || tab.incognito))) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String target = Locale.getDefault().getLanguage();
            loadInActiveTab("https://translate.google.com/translate?sl=auto&tl=" + target + "&u="
                    + URLEncoder.encode(url, "UTF-8"));
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Could not prepare page translation", e);
            Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleDesktopSite() {
        Tab tab = getActiveTab();
        if (tab == null || tab.start || tab.webView.getUrl() == null) {
            Toast.makeText(this, R.string.desktop_site_desc, Toast.LENGTH_SHORT).show();
            return;
        }
        setDesktopSite(tab, !tab.desktopSite);
    }

    private void setDesktopSite(@NonNull Tab tab, boolean enabled) {
        android.webkit.WebSettings settings = tab.webView.getSettings();
        String url = tab.webView.getUrl();
        if (enabled) {
            tab.mobileUserAgent = settings.getUserAgentString();
            settings.setUserAgentString(DESKTOP_USER_AGENT);
        } else {
            settings.setUserAgentString(tab.mobileUserAgent);
        }
        tab.desktopSite = enabled;
        if (url != null && !url.isEmpty()) {
            tab.webView.loadUrl(url);
        }
        Toast.makeText(this, enabled
                ? R.string.desktop_site_enabled : R.string.desktop_site_disabled,
                Toast.LENGTH_SHORT).show();
    }

    private void showSearchEngineDialog() {
        String[] engines = {"DuckDuckGo", "Google", "Bing"};
        int selected = getSharedPreferences(PREF_BROWSER_SETTINGS, MODE_PRIVATE)
                .getInt(KEY_SEARCH_ENGINE, DEFAULT_SEARCH_ENGINE);
        final int clamped = Math.max(0, Math.min(selected, engines.length - 1));
        new AlertDialog.Builder(this)
                .setTitle(R.string.search_engine)
                .setSingleChoiceItems(engines, clamped, (dialog, which) -> {
                    getSharedPreferences(PREF_BROWSER_SETTINGS, MODE_PRIVATE).edit()
                            .putInt(KEY_SEARCH_ENGINE, which).apply();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyThemeMode() {
        int mode = browserPrefs == null ? 0 : browserPrefs.getInt(KEY_THEME_MODE, 0);
        int nightMode = mode == 1 ? AppCompatDelegate.MODE_NIGHT_NO
                : mode == 2 ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        AppCompatDelegate.setDefaultNightMode(nightMode);
    }

    private void showAppearanceDialog() {
        String[] options = {getString(R.string.theme_system),
                getString(R.string.theme_light), getString(R.string.theme_dark)};
        int selected = browserPrefs.getInt(KEY_THEME_MODE, 0);
        new AlertDialog.Builder(this)
                .setTitle(R.string.appearance)
                .setSingleChoiceItems(options, selected, (dialog, which) -> {
                    browserPrefs.edit().putInt(KEY_THEME_MODE, which).apply();
                    dialog.dismiss();
                    applyThemeMode();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showClearBrowsingDataDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.clear_browsing_data)
                .setMessage(R.string.clear_history_confirm)
                .setPositiveButton(R.string.clear, (dialog, which) -> {
                    historyStore.clearAll(success -> {
                        if (!success) {
                            android.util.Log.e("MTBrowser", "Clearing browsing history failed");
                        }
                    });
                    clearCache();
                    WebStorage.getInstance().deleteAllData();
                    // Isolated private profile gets the same clear-browsing-data wipe.
                    clearIncognitoProfileData();
                    for (Tab tab : tabs) {
                        if (tab.webView != null) {
                            tab.webView.clearHistory();
                            tab.webView.clearFormData();
                        }
                    }
                    CookieManager.getInstance().removeAllCookies(cleared -> {
                        CookieManager.getInstance().flush();
                        runOnUiThread(() -> Toast.makeText(this,
                                R.string.cookies_cleared, Toast.LENGTH_SHORT).show());
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showAboutDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.about_browser)
                .setMessage(getString(R.string.app_name) + " · " + BuildConfig.VERSION_NAME)
                .setPositiveButton(R.string.close, null)
                .show();
    }

    private void wireMenuItem(LinearLayout container, int id, int iconRes, String label,
                              View.OnClickListener click, boolean hasToggle, boolean checked) {
        View item = getLayoutInflater().inflate(R.layout.menu_item, container, false);
        item.setId(id);

        ImageView icon = item.findViewById(R.id.menuIcon);
        icon.setImageResource(iconRes);

        TextView text = item.findViewById(R.id.menuLabel);
        text.setText(label);

        android.widget.CompoundButton toggle = item.findViewById(R.id.menuCheckbox);
        if (hasToggle) {
            toggle.setVisibility(View.VISIBLE);
            toggle.setChecked(checked);
            toggle.setOnCheckedChangeListener(null);
            toggle.setClickable(false);
            toggle.setFocusable(false);
        } else {
            toggle.setVisibility(View.GONE);
        }

        item.setContentDescription(label);
        if (hasToggle && android.os.Build.VERSION.SDK_INT >= 30) {
            item.setStateDescription(checked ? getString(R.string.state_on)
                    : getString(R.string.state_off));
        }
        item.setOnClickListener(v -> {
            if (hasToggle) {
                toggle.toggle();
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    item.setStateDescription(toggle.isChecked()
                            ? getString(R.string.state_on) : getString(R.string.state_off));
                }
            }
            click.onClick(v);
        });

        container.addView(item);
    }

    private void updateFilterSummary(@Nullable TextView summary) {
        if (summary == null || adBlocker == null) {
            return;
        }
        summary.setText(getString(R.string.filter_lists_summary,
                adBlocker.getFilterSources().size(), formatBytes(adBlocker.getFilterCacheSize())));
    }

    private void updateFilterPresetSummary(@Nullable TextView summary) {
        if (summary == null || adBlocker == null) {
            return;
        }
        summary.setText(getString(R.string.filter_preset_summary,
                filterPresetLabel(adBlocker.getFilterPreset())));
    }

    @NonNull
    private String filterPresetLabel(@Nullable String preset) {
        if (FilterListLoader.PRESET_LIGHT.equals(preset)) {
            return getString(R.string.filter_preset_light);
        }
        if (FilterListLoader.PRESET_STRICT.equals(preset)) {
            return getString(R.string.filter_preset_strict);
        }
        return getString(R.string.filter_preset_standard);
    }

    /** Chooses how many built-in filter lists are active. */
    private void showFilterPresetDialog(@Nullable TextView presetSummary,
                                        @Nullable TextView filterSummary) {
        if (adBlocker == null) {
            return;
        }
        final String[] values = {
                FilterListLoader.PRESET_LIGHT,
                FilterListLoader.PRESET_STANDARD,
                FilterListLoader.PRESET_STRICT
        };
        final String[] labels = {
                getString(R.string.filter_preset_light),
                getString(R.string.filter_preset_standard),
                getString(R.string.filter_preset_strict)
        };
        final String[] descriptions = {
                getString(R.string.filter_preset_light_desc),
                getString(R.string.filter_preset_standard_desc),
                getString(R.string.filter_preset_strict_desc)
        };
        String[] options = new String[values.length];
        int checked = 1;
        String current = adBlocker.getFilterPreset();
        for (int i = 0; i < values.length; i++) {
            options[i] = getString(R.string.filter_preset_option, labels[i], descriptions[i]);
            if (values[i].equals(current)) {
                checked = i;
            }
        }

        new AlertDialog.Builder(this)
                .setTitle(R.string.filter_strength)
                .setSingleChoiceItems(options, checked, (dialog, which) -> {
                    adBlocker.setFilterPreset(values[which]);
                    updateFilterPresetSummary(presetSummary);
                    updateFilterSummary(filterSummary);
                    Toast.makeText(this,
                            getString(R.string.filter_preset_changed, labels[which]),
                            Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    @NonNull
    private static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** Screen for adding, removing, and refreshing ad-block filter list URLs. */
    private void showFilterListsDialog() {
        if (adBlocker == null) {
            return;
        }
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(R.layout.dialog_filter_lists, null);
        dialog.setContentView(content);

        LinearLayout list = content.findViewById(R.id.filterSourceList);
        TextView summary = content.findViewById(R.id.filterSummary);
        TextView count = content.findViewById(R.id.filterListCount);
        TextView updateAll = content.findViewById(R.id.filterUpdateAll);
        TextView restoreDefaults = content.findViewById(R.id.filterRestoreDefaults);
        ProgressBar progress = content.findViewById(R.id.filterUpdateProgress);
        TextInputLayout inputLayout = content.findViewById(R.id.filterSourceInputLayout);
        TextInputEditText input = content.findViewById(R.id.filterSourceInput);

        renderFilterSources(dialog, list, summary, count);

        View closeBtn = content.findViewById(R.id.filterCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }

        inputLayout.setEndIconOnClickListener(v -> {
            String value = input.getText() == null ? "" : input.getText().toString().trim();
            String lower = value.toLowerCase(Locale.ROOT);
            Uri parsed = Uri.parse(value);
            if (!lower.startsWith("https://") || parsed.getHost() == null
                    || parsed.getUserInfo() != null) {
                Toast.makeText(this, R.string.invalid_host, Toast.LENGTH_SHORT).show();
                return;
            }
            if (adBlocker.addFilterSource(value)) {
                input.setText("");
                renderFilterSources(dialog, list, summary, count);
                Toast.makeText(this, R.string.source_added, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.source_exists, Toast.LENGTH_SHORT).show();
            }
        });

        updateAll.setOnClickListener(v -> {
            progress.setVisibility(View.VISIBLE);
            updateAll.setEnabled(false);
            restoreDefaults.setEnabled(false);
            adBlocker.refreshAllFilters((updated, failed) -> runOnUiThread(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                progress.setVisibility(View.GONE);
                updateAll.setEnabled(true);
                restoreDefaults.setEnabled(true);
                renderFilterSources(dialog, list, summary, count);
                Toast.makeText(this, failed > 0
                                ? getString(R.string.filter_update_partial, updated, failed)
                                : getString(R.string.filter_updated_count, updated),
                        Toast.LENGTH_SHORT).show();
            }));
        });

        restoreDefaults.setOnClickListener(v -> {
            adBlocker.restoreDefaultSources();
            renderFilterSources(dialog, list, summary, count);
            Toast.makeText(this, R.string.defaults_restored, Toast.LENGTH_SHORT).show();
        });

        dialog.show();
    }

    private void renderFilterSources(@NonNull BottomSheetDialog dialog,
                                     @NonNull LinearLayout container,
                                     @NonNull TextView summary,
                                     @NonNull TextView count) {
        container.removeAllViews();
        List<String> sources = adBlocker.getFilterSources();
        String summaryText = getString(R.string.filter_lists_summary,
                sources.size(), formatBytes(adBlocker.getFilterCacheSize()));
        summary.setText(summaryText);
        count.setText(summaryText);

        if (sources.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.filter_empty);
            empty.setTextColor(getColor(R.color.mt_on_surface_variant));
            empty.setTextSize(13f);
            empty.setPadding(dp(12), dp(16), dp(12), dp(16));
            container.addView(empty);
            return;
        }

        for (final String source : sources) {
            View row = getLayoutInflater().inflate(R.layout.item_filter_source, container, false);
            TextView urlView = row.findViewById(R.id.filterSourceUrl);
            TextView statusView = row.findViewById(R.id.filterSourceStatus);
            ImageButton update = row.findViewById(R.id.filterSourceUpdate);
            ImageButton remove = row.findViewById(R.id.filterSourceRemove);

            urlView.setText(source);
            statusView.setText(describeFilterSource(source));

            update.setOnClickListener(v -> {
                statusView.setText(R.string.filter_updating);
                update.setEnabled(false);
                adBlocker.refreshFilterSource(source, (updated, failed) -> runOnUiThread(() -> {
                    if (!dialog.isShowing()) {
                        return;
                    }
                    renderFilterSources(dialog, container, summary, count);
                    Toast.makeText(this, failed > 0
                                    ? getString(R.string.filter_update_partial, updated, failed)
                                    : getString(R.string.filter_updated_count, updated),
                            Toast.LENGTH_SHORT).show();
                }));
            });

            remove.setOnClickListener(v -> {
                adBlocker.removeFilterSource(source);
                renderFilterSources(dialog, container, summary, count);
                Toast.makeText(this, R.string.filter_source_removed, Toast.LENGTH_SHORT).show();
            });

            container.addView(row);
        }
    }

    @NonNull
    private String describeFilterSource(@NonNull String source) {
        StringBuilder status = new StringBuilder();
        if (adBlocker.isDefaultSource(source)) {
            status.append(getString(R.string.filter_builtin)).append(" \u2022 ");
        }
        long updated = adBlocker.getSourceLastUpdated(source);
        if (adBlocker.isSourceCached(source) && updated > 0) {
            status.append(getString(R.string.filter_status_updated, relativeTime(updated)));
        } else {
            status.append(getString(R.string.filter_status_not_cached));
        }
        return status.toString();
    }

    @NonNull
    private String relativeTime(long timestamp) {
        long diff = Math.max(0, System.currentTimeMillis() - timestamp);
        if (diff < 60_000L) {
            return getString(R.string.time_just_now);
        }
        if (diff < 3_600_000L) {
            return getString(R.string.time_minutes_ago, diff / 60_000L);
        }
        if (diff < 86_400_000L) {
            return getString(R.string.time_hours_ago, diff / 3_600_000L);
        }
        return getString(R.string.time_days_ago, diff / 86_400_000L);
    }

    /** Wires the history and browsing-data actions inside the settings sheet. */
    private void setupSettingsButtons(@NonNull View content, @NonNull BottomSheetDialog dialog) {
        View historyBtn = content.findViewById(R.id.settingsHistoryBtn);
        if (historyBtn != null) {
            historyBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showHistoryDialog();
            });
        }

        View clearHistoryBtn = content.findViewById(R.id.settingsClearHistoryBtn);
        if (clearHistoryBtn != null) {
            clearHistoryBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showClearHistoryRangeDialog(null);
            });
        }

        View clearCacheBtn = content.findViewById(R.id.settingsClearCacheBtn);
        if (clearCacheBtn != null) {
            clearCacheBtn.setOnClickListener(v -> clearCache());
        }

        View clearCookiesBtn = content.findViewById(R.id.settingsClearCookiesBtn);
        if (clearCookiesBtn != null) {
            clearCookiesBtn.setOnClickListener(v -> confirmClearCookies());
        }
    }

    private void clearCache() {
        boolean any = false;
        for (Tab tab : tabs) {
            if (tab.webView != null) {
                tab.webView.clearCache(true);
                any = true;
            }
        }
        if (any) {
            Toast.makeText(this, R.string.cache_cleared, Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmClearCookies() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.clear_cookies)
                .setMessage(R.string.clear_cookies_confirm)
                .setPositiveButton(R.string.clear, (dialog, which) ->
                        CookieManager.getInstance().removeAllCookies(value -> runOnUiThread(() -> {
                            CookieManager.getInstance().flush();
                            clearIncognitoProfileData();
                            Toast.makeText(this, R.string.cookies_cleared,
                                    Toast.LENGTH_SHORT).show();
                        })))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Mutable paging state for one history sheet. */
    private static final class HistoryPageState {
        int offset;
        int generation;
        boolean loading;
        boolean hasMore = true;
        final java.util.Set<String> renderedHeaders = new java.util.HashSet<>();
    }

    /** Shows history bottom sheet. */
    private void showHistoryDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        historySheet = dialog;
        View content = getLayoutInflater().inflate(R.layout.dialog_history, null);
        LinearLayout historyList = content.findViewById(R.id.historyList);
        LinearLayout emptyState = content.findViewById(R.id.historyEmptyState);
        TextView clearAllBtn = content.findViewById(R.id.historyClearAllBtn);
        TextView loadMoreBtn = content.findViewById(R.id.historyLoadMoreBtn);
        com.google.android.material.textfield.TextInputEditText searchInput = content.findViewById(R.id.historySearchInput);

        final HistoryPageState state = new HistoryPageState();
        final int[] searchToken = {0};

        // First page only; older entries load on demand.
        loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, false);

        if (loadMoreBtn != null) {
            loadMoreBtn.setOnClickListener(v -> {
                if (!state.loading && state.hasMore) {
                    loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, true);
                }
            });
        }

        // Search listener
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                final int token = ++searchToken[0];
                final String text = s == null ? "" : s.toString();
                searchInput.postDelayed(() -> {
                    if (token != searchToken[0] || !dialog.isShowing()) {
                        return;
                    }
                    runHistorySearch(dialog, historyList, emptyState, loadMoreBtn, state,
                            searchToken, token, text);
                }, 250);
            }

            private void runHistorySearch(BottomSheetDialog dialog, LinearLayout historyList,
                    LinearLayout emptyState, TextView loadMoreBtn, HistoryPageState state,
                    int[] searchToken, int token, String text) {
                CharSequence s = text;
                state.generation++;
                state.loading = false;
                state.offset = 0;
                state.hasMore = false;
                state.renderedHeaders.clear();
                historyList.removeAllViews();
                emptyState.setVisibility(View.GONE);
                if (loadMoreBtn != null) {
                    loadMoreBtn.setVisibility(View.GONE);
                }

                if (s.length() > 0) {
                    final String query = s.toString();
                    historyStore.searchHistory(query, results -> {
                        if (token != searchToken[0] || !dialog.isShowing()) {
                            return;
                        }
                        historyList.removeAllViews();
                        if (results == null || results.isEmpty()) {
                            emptyState.setVisibility(View.VISIBLE);
                        } else {
                            emptyState.setVisibility(View.GONE);
                            for (HistoryStore.HistoryItem item : results) {
                                addHistoryItemToList(historyList, item, dialog);
                            }
                        }
                    });
                } else {
                    loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, false);
                }
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {}
        });

        // Clear all with time range dialog
        clearAllBtn.setOnClickListener(v -> {
            showClearHistoryRangeDialog(dialog);
        });

        View importBtn = content.findViewById(R.id.historyImportBtn);
        if (importBtn != null) {
            importBtn.setOnClickListener(v -> requestImportBackup(BackupTarget.HISTORY));
        }
        View exportBtn = content.findViewById(R.id.historyExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> requestExportBackup(BackupTarget.HISTORY));
        }

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (historySheet == dialog) {
                historySheet = null;
            }
        });
        dialog.show();
    }

    /**
     * Loads one page of history. When {@code append} is false the list is reset
     * first. Day headers are de-duplicated so a page boundary inside one day does
     * not create a second "Today" header.
     */
    private void loadHistoryPage(@NonNull BottomSheetDialog dialog,
                                 @NonNull LinearLayout historyList,
                                 @NonNull LinearLayout emptyState,
                                 @Nullable TextView loadMoreBtn,
                                 @NonNull HistoryPageState state,
                                 boolean append) {
        if (state.loading || (append && !state.hasMore)) {
            return;
        }
        if (!append) {
            state.generation++;
            state.offset = 0;
            state.hasMore = true;
            state.renderedHeaders.clear();
            historyList.removeAllViews();
            emptyState.setVisibility(View.GONE);
        }
        state.loading = true;
        if (loadMoreBtn != null) {
            loadMoreBtn.setVisibility(View.GONE);
        }

        final int generation = state.generation;
        final int requestedOffset = state.offset;
        historyStore.getHistoryPage(HistoryStore.PAGE_SIZE, requestedOffset, grouped -> {
            if (generation != state.generation) {
                state.loading = false;
                return;
            }
            state.loading = false;
            if (!dialog.isShowing()) {
                return;
            }
            if (grouped == null || grouped.isEmpty()) {
                state.hasMore = false;
                if (requestedOffset == 0) {
                    emptyState.setVisibility(View.VISIBLE);
                }
                if (loadMoreBtn != null) {
                    loadMoreBtn.setVisibility(View.GONE);
                }
                return;
            }

            emptyState.setVisibility(View.GONE);
            int added = 0;
            for (HistoryStore.GroupedHistory group : grouped) {
                if (state.renderedHeaders.add(group.header)) {
                    addHistoryHeader(historyList, group.header);
                }
                for (HistoryStore.HistoryItem item : group.items) {
                    addHistoryItemToList(historyList, item, dialog);
                    added++;
                }
            }

            state.offset = requestedOffset + added;
            state.hasMore = added >= HistoryStore.PAGE_SIZE;
            if (loadMoreBtn != null) {
                loadMoreBtn.setVisibility(state.hasMore ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void addHistoryHeader(@NonNull LinearLayout historyList, @NonNull String headerText) {
        TextView header = new TextView(this);
        header.setText(headerText);
        header.setTextColor(getColor(R.color.mt_on_surface_variant));
        header.setTextSize(12f);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        header.setPadding(dp(16), dp(16), dp(16), dp(4));
        historyList.addView(header);
    }

    private void addHistoryItemToList(@NonNull LinearLayout historyList, @NonNull HistoryStore.HistoryItem item, @Nullable BottomSheetDialog dialog) {
        View itemView = getLayoutInflater().inflate(R.layout.item_history, historyList, false);
        ImageView favicon = itemView.findViewById(R.id.historyFavicon);
        TextView title = itemView.findViewById(R.id.historyTitle);
        TextView domain = itemView.findViewById(R.id.historyDomain);
        TextView time = itemView.findViewById(R.id.historyTime);
        ImageButton deleteBtn = itemView.findViewById(R.id.historyDeleteBtn);

        title.setText(item.title);
        String domainName = extractDomain(item.url);
        domain.setText(domainName);
        time.setText(formatTime(item.visitTime));

        // Load favicon
        if (faviconLoader != null) {
            faviconLoader.load(item.url, favicon, iconFor(item.url));
        } else {
            favicon.setImageResource(iconFor(item.url));
        }

        // Click to open
        itemView.setOnClickListener(v -> {
            openBookmark(item.url);
            if (dialog != null) dialog.dismiss();
        });

        deleteBtn.setVisibility(View.VISIBLE);

        deleteBtn.setOnClickListener(v -> {
            historyStore.deleteItem(item.id, success -> {
                if (success) {
                    historyList.removeView(itemView);
                    // Drop day headers that no longer have items under them.
                    for (int i = historyList.getChildCount() - 1; i >= 0; i--) {
                        View child = historyList.getChildAt(i);
                        if (child instanceof TextView
                                && (i == historyList.getChildCount() - 1
                                || historyList.getChildAt(i + 1) instanceof TextView)) {
                            historyList.removeViewAt(i);
                        }
                    }
                    Toast.makeText(this, R.string.history_item_deleted, Toast.LENGTH_SHORT).show();
                }
            });
        });

        historyList.addView(itemView);
    }

    private void showClearHistoryRangeDialog(@Nullable BottomSheetDialog parentDialog) {
        // Keep the history sheet open underneath so Cancel returns to it.

        String[] options = {getString(R.string.clear_last_hour), getString(R.string.clear_today), getString(R.string.clear_all_time)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.clear_history_title)
                .setItems(options, (dialog, which) -> {
                    long now = System.currentTimeMillis();
                    long fromTime;
                    switch (which) {
                        case 0: // Last hour
                            fromTime = now - 60 * 60 * 1000;
                            break;
                        case 1: // Today
                            fromTime = getDayStart(now);
                            break;
                        default: // All time
                            fromTime = 0;
                            break;
                    }
                    historyStore.clearRange(fromTime, now, success -> {
                        if (success) {
                            Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show();
                            if (parentDialog != null && parentDialog.isShowing()) {
                                parentDialog.dismiss();
                                showHistoryDialog();
                            }
                        }
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private long getDayStart(long timestamp) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private String formatTime(long timestamp) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault());
        return sdf.format(new java.util.Date(timestamp));
    }

    private static boolean isValidHost(@NonNull String value) {
        if (value.isEmpty() || value.length() > 253 || value.contains(" ")
                || value.contains("/") || value.contains(":") || value.startsWith("*")
                || value.startsWith(".") || value.endsWith(".")) {
            return false;
        }
        return value.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");
    }

    private void fillHostRows(@NonNull LinearLayout container) {
        container.removeAllViews();
        List<String> hosts = adBlocker.getCustomHosts();
        if (hosts.isEmpty()) {
            container.addView(emptySettingRow(R.string.no_custom_hosts));
            return;
        }
        for (final String host : hosts) {
            container.addView(settingRow(host, v -> {
                adBlocker.removeCustomHost(host);
                fillHostRows(container);
            }));
        }
    }

    @NonNull
    private TextView emptySettingRow(int textRes) {
        TextView view = new TextView(this);
        view.setText(textRes);
        view.setTextSize(13f);
        view.setTextColor(getColor(R.color.mt_on_surface_variant));
        view.setPadding(dp(4), dp(8), dp(4), dp(8));
        return view;
    }

    @NonNull
    private View settingRow(@NonNull String text, @Nullable View.OnClickListener onRemove) {
        View row = getLayoutInflater().inflate(R.layout.item_source, null);
        TextView label = row.findViewById(R.id.sourceText);
        label.setText(text);
        View remove = row.findViewById(R.id.btnRemoveSource);
        if (onRemove == null) {
            // Built-in entries stay fixed: show a lock-ish hint instead of a delete button.
            remove.setVisibility(View.GONE);
        } else {
            remove.setVisibility(View.VISIBLE);
            remove.setOnClickListener(onRemove);
        }
        return row;
    }

    /** Creates the per-tab sniffer and keeps the footer button in sync for the active tab. */
    @NonNull
    private MediaSniffer createSniffer(@NonNull final Tab tab) {
        MediaSniffer.CookieProvider cookieProvider = null;
        if (tab.incognito && tab.incognitoProfile) {
            // Probe requests for a private tab must read the private profile's cookie
            // jar only; even an empty result must never fall back to the default one.
            final Profile profile = profileForTab(tab);
            cookieProvider = url -> {
                if (profile == null) {
                    return null;
                }
                try {
                    return profile.getCookieManager().getCookie(url);
                } catch (Exception e) {
                    return null;
                }
            };
        }
        MediaSniffer sniffer = new MediaSniffer(count -> {
            if (tab == getActiveTab()) {
                updateMediaButton(count);
            }
        }, cookieProvider);
        Object bridge = tab.webView.getTag();
        if (bridge instanceof MediaBridge) {
            ((MediaBridge) bridge).setSniffer(sniffer);
        }
        return sniffer;
    }

    /**
     * Exposes the JS bridge and installs the media hook at document start in every frame, so
     * extension-less HLS/MP4 (detected by Content-Type) and video src are captured as well.
     * The same hook also captures DASH (MPD) URLs and, silently, the ClearKey KID/key pair
     * from the page's EME calls so DASH streams can be decrypted in {@link PlayerActivity}.
     */
    @SuppressLint("JavascriptInterface")
    private void installMediaBridge(@NonNull WebView wv) {
        MediaBridge bridge = new MediaBridge();
        wv.addJavascriptInterface(bridge, MediaBridge.NAME);
        wv.setTag(bridge);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                        wv, MediaBridge.script(), Collections.singleton("*"));
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Document-start script injected");
            } catch (Exception e) {
                if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "Document-start script failed: " + e);
                // Falls back to onPageCommitVisible injection on the next page.
            }
        } else {
            if (MediaBridge.DEBUG_CAPTURE) android.util.Log.d("MTCAPTURE", "DOCUMENT_START_SCRIPT not supported");
        }
    }

    private void updateMediaButton(int count) {
        updateFloatingMediaVisibility();
        if (floatingMedia != null) {
            floatingMedia.setContentDescription(count > 0
                    ? getString(R.string.media_found, count)
                    : getString(R.string.media_none));
        }
        updateFloatingMediaBadge(count);
    }

    /** Injects the filter list's cosmetic (element-hiding) CSS into the page. */
    private void injectCosmeticCss(@Nullable WebView view) {
        if (adBlocker == null || view == null) {
            return;
        }
        String url = view.getUrl();
        if (url == null || url.isEmpty()) {
            return;
        }
        String css = adBlocker.getCosmeticCss(url);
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
    private void installScriptlets(@NonNull Tab tab) {
        if (adBlocker == null) {
            return;
        }
        removeScriptlets(tab);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return;
        }
        String js = adBlocker.getScriptletJs();
        if (js.isEmpty()) {
            return;
        }
        try {
            tab.scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    tab.webView, js, Collections.singleton("*"));
        } catch (Exception ignored) {
            tab.scriptHandler = null;
        }
    }

    private void removeScriptlets(@NonNull Tab tab) {
        if (tab.scriptHandler == null) {
            return;
        }
        try {
            tab.scriptHandler.remove();
        } catch (Exception ignored) {
            // The WebView may already be gone.
        }
        tab.scriptHandler = null;
    }

    /** Re-applies scriptlets and cosmetic rules after filters are reloaded or toggled. */
    private void onAdblockChanged() {
        for (Tab tab : new ArrayList<>(tabs)) {
            installScriptlets(tab);
            injectCosmeticCss(tab.webView);
        }
    }

    /** Last-resort scriptlet injection when document-start scripts are unavailable. */
    private void injectScriptletsFallback(@Nullable WebView view) {
        if (adBlocker == null || view == null
                || WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return;
        }
        String js = adBlocker.getScriptletJs();
        if (!js.isEmpty()) {
            view.evaluateJavascript(js, null);
        }
    }

    // ------------------------------------------------------------------------------------
    // Tabs
    // ------------------------------------------------------------------------------------

    private static final class Tab {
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
        String mobileUserAgent;
        ScriptHandler scriptHandler;
        MediaSniffer sniffer;
        boolean clearHistoryPending;
        boolean cosmeticInjected;
        String pendingUrl; // lazy-restore: loaded on first select
        Bitmap preview; // cached screenshot for the tab overview
        boolean previewUnavailable;
        /** Tab whose page opened this popup (window.open / target=_blank), if any. */
        Tab opener;
        /** True when this tab was created as a popup/window by another page. */
        boolean isPopup;

        Tab(@NonNull WebView webView) {
            this.webView = webView;
        }
    }

    @Nullable
    private Tab findTab(@NonNull WebView wv) {
        for (Tab tab : tabs) {
            if (tab.webView == wv) {
                return tab;
            }
        }
        return null;
    }

    @Nullable
    private Tab addTab(@NonNull String url, boolean foreground) {
        WebView wv = createWebView(false);
        Tab tab = addTabWithWebView(wv, url, foreground, true, false);
        if (tab == null) {
            discardUnusedWebView(wv);
        }
        return tab;
    }

    @Nullable
    private Tab addStartTab(boolean foreground) {
        return addStartTab(foreground, false);
    }

    @Nullable
    private Tab addStartTab(boolean foreground, boolean incognito) {
        WebView wv = createWebView(incognito);
        Tab tab = addTabWithWebView(wv, null, foreground, false, incognito);
        if (tab == null) {
            discardUnusedWebView(wv);
        }
        return tab;
    }

    /** Destroys a WebView that could not become a tab (e.g. tab limit reached). */
    private void discardUnusedWebView(@Nullable WebView wv) {
        if (wv == null) {
            return;
        }
        try {
            webContainer.removeView(wv);
            wv.stopLoading();
            wv.setWebChromeClient(null);
            wv.setWebViewClient(null);
            wv.removeJavascriptInterface(MediaBridge.NAME);
            wv.destroy();
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private Tab addTabWithWebView(@NonNull WebView wv, @Nullable String url,
                                  boolean foreground, boolean load, boolean incognito) {
        if (tabs.size() >= MAX_TABS) {
            return null;
        }
        Tab tab = new Tab(wv);
        tab.incognito = incognito;
        tab.incognitoProfile = incognito && IncognitoProfile.profileOf(wv) != null;
        tab.url = url == null ? "" : url;
        tab.pageHost = extractDomain(tab.url);
        tab.start = url == null || url.isEmpty();
        tab.title = getString(incognito ? R.string.private_tab : R.string.new_tab);
        tab.sniffer = createSniffer(tab);
        tabs.add(tab);
        installScriptlets(tab);

        webContainer.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setVisibility(View.GONE);

        rebuildTabStrip();

        if (foreground || activeTabIndex < 0) {
            selectTab(tabs.indexOf(tab));
        }
        if (load && url != null) {
            wv.loadUrl(url);
        }
        return tab;
    }

    private void selectTab(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        Tab previous = getActiveTab();
        Tab next = tabs.get(index);
        if (previous != null && previous != next && tabs.contains(previous)) {
            // Keep a screenshot of the page we are leaving for the tab overview.
            captureTabPreview(previous);
        }
        activeTabIndex = index;
        for (int i = 0; i < tabs.size(); i++) {
            WebView wv = tabs.get(i).webView;
            wv.setVisibility(i == index ? View.VISIBLE : View.GONE);
            if (i == index) {
                wv.onResume();
            } else {
                wv.onPause();
            }
        }
        webView = tabs.get(index).webView;
        Tab selected = tabs.get(index);
        if (selected.pendingUrl != null && !selected.pendingUrl.isEmpty()) {
            String toLoad = selected.pendingUrl;
            selected.pendingUrl = null;
            if (!selected.start) {
                selected.webView.loadUrl(toLoad);
            }
        }
        int progress = webView.getProgress();
        if (progress > 0 && progress < 100) {
            progressBar.setProgress(progress);
            showProgress();
        } else {
            hideProgress();
        }

        Tab tab = tabs.get(index);
        mediaSniffer = tab.sniffer;
        updateMediaButton(tab.sniffer == null ? 0 : tab.sniffer.size());
        urlBar.clearFocus();
        urlBar.setText(tab.start || tab.url == null ? "" : tab.url);
        updateGoButton();
        updateIncognitoChip();
        applyStartScreen(tab);
    }

    /** True when {@code tab} is a popup whose opener tab is still open. */
    private boolean canReturnToOpener(@Nullable Tab tab) {
        if (tab == null || !tab.isPopup) {
            return false;
        }
        Tab opener = tab.opener;
        return opener != null && opener != tab && tabs.contains(opener);
    }

    /**
     * Closes a popup tab and returns to the tab that opened it, instead of leaving
     * the user on the popup's start screen. Works for both Back on an active popup
     * and a background popup closing itself through {@code window.close()}.
     */
    private boolean closePopupToOpener(@NonNull Tab popup) {
        Tab opener = popup.opener;
        if (!popup.isPopup || opener == null || opener == popup
                || !tabs.contains(opener)) {
            return false;
        }
        int popupIndex = tabs.indexOf(popup);
        if (popupIndex < 0) {
            return false;
        }
        boolean wasActive = popupIndex == activeTabIndex;
        popup.opener = null;
        popup.isPopup = false;
        tabs.remove(popupIndex);
        releaseTab(popup);
        if (wasActive) {
            activeTabIndex = -1;
            rebuildTabStrip();
            int openerIndex = tabs.indexOf(opener);
            if (openerIndex >= 0) {
                selectTab(openerIndex);
            } else if (tabs.isEmpty()) {
                addStartTab(true);
            } else {
                selectTab(Math.min(popupIndex, tabs.size() - 1));
            }
        } else {
            if (popupIndex < activeTabIndex) {
                activeTabIndex--;
            }
            rebuildTabStrip();
        }
        notifyTabOverviewRemoved(popupIndex);
        return true;
    }

    /** Releases every resource owned by a permanently closed tab. */
    private void releaseTab(@NonNull Tab tab) {
        // Popups still open lose their opener instead of holding a dead tab reference.
        for (Tab other : tabs) {
            if (other != tab && other.opener == tab) {
                other.opener = null;
            }
        }
        removeScriptlets(tab);
        if (tab.sniffer != null) {
            tab.sniffer.release();
            tab.sniffer = null;
        }
        tab.preview = null;
        tab.previewUnavailable = false;
        WebView wv = tab.webView;
        tab.webView = null;
        if (wv == null) {
            return;
        }
        if (tab.incognito) {
            if (tab.incognitoProfile) {
                // Isolated private profile: clear only this WebView's profile cache, and
                // wipe all profile cookies/storage once the last private tab is gone.
                // Normal browsing's default profile is never touched.
                try {
                    wv.clearCache(true);
                } catch (Exception ignored) {
                }
                if (!hasOtherPrivateTab(tab)) {
                    clearIncognitoProfileData();
                }
            } else {
                // Legacy fallback (no MULTI_PROFILE): preserve the previous behaviour
                // without wiping the process-wide cookie jar used by normal tabs.
                clearSiteDataFor(tab.url);
                try {
                    wv.clearCache(true);
                } catch (Exception ignored) {
                }
            }
        }
        webContainer.removeView(wv);
        wv.stopLoading();
        wv.setWebChromeClient(null);
        wv.setWebViewClient(null);
        wv.removeJavascriptInterface(MediaBridge.NAME);
        wv.destroy();
    }

    private boolean hasOtherPrivateTab(@NonNull Tab closing) {
        for (Tab other : tabs) {
            if (other != closing && other.incognito && other.webView != null) {
                return true;
            }
        }
        return false;
    }

    /** Grabs a small software-rendered screenshot of the tab's current viewport. */
    private void captureTabPreview(@Nullable Tab tab) {
        if (tab == null || tab.start || tab.previewUnavailable) {
            return;
        }
        WebView wv = tab.webView;
        if (wv == null || tab.pendingUrl != null) {
            return;
        }
        int width = wv.getWidth();
        int height = wv.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        try {
            int outWidth = TAB_PREVIEW_WIDTH_PX;
            int outHeight = Math.max(1, Math.round(outWidth * (height / (float) width)));
            if (outHeight > TAB_PREVIEW_MAX_HEIGHT_PX) {
                outHeight = TAB_PREVIEW_MAX_HEIGHT_PX;
                outWidth = Math.max(1, Math.round(outHeight * (width / (float) height)));
            }
            Bitmap bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(0xFF0A101C);
            canvas.scale(outWidth / (float) width, outHeight / (float) height);
            wv.draw(canvas);
            // Some WebView builds cannot rasterise into a software canvas and leave
            // the backing colour untouched. Treat that as "no preview yet" instead of
            // showing an empty dark rectangle.
            boolean hasContent = false;
            int stepX = Math.max(1, outWidth / 8);
            int stepY = Math.max(1, outHeight / 12);
            for (int y = 2; y < outHeight && !hasContent; y += stepY) {
                for (int x = 2; x < outWidth; x += stepX) {
                    if (bitmap.getPixel(x, y) != 0xFF0A101C) {
                        hasContent = true;
                        break;
                    }
                }
            }
            if (!hasContent) {
                bitmap.recycle();
                return;
            }
            tab.preview = bitmap;
        } catch (Throwable t) {
            tab.previewUnavailable = true;
            android.util.Log.w("MTBrowser", "Tab preview capture failed", t);
        }
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        Tab removed = tabs.remove(index);
        releaseTab(removed);

        if (tabs.isEmpty()) {
            activeTabIndex = -1;
            webView = null;
            rebuildTabStrip();
            addStartTab(true);
            if (tabOverviewAdapter != null && tabSwitcherDialog != null
                    && tabSwitcherDialog.isShowing()) {
                tabOverviewAdapter.notifyDataSetChanged();
            }
            return;
        }

        int newActive;
        if (index < activeTabIndex) {
            newActive = activeTabIndex - 1;
        } else if (index == activeTabIndex) {
            newActive = Math.min(index, tabs.size() - 1);
        } else {
            newActive = activeTabIndex;
        }
        activeTabIndex = -1;
        rebuildTabStrip();
        selectTab(newActive);
        notifyTabOverviewRemoved(index);
    }

    /** Keeps a visible overview grid in sync when a tab closes from any path. */
    private void notifyTabOverviewRemoved(int index) {
        if (tabOverviewAdapter == null || tabSwitcherDialog == null
                || !tabSwitcherDialog.isShowing()) {
            return;
        }
        tabOverviewAdapter.notifyItemRemoved(index);
        if (!tabs.isEmpty()) {
            tabOverviewAdapter.notifyItemRangeChanged(0, tabs.size());
        }
    }

    /** Refreshes one card when its title or URL changes while the overview is open. */
    private void refreshTabCard(@Nullable Tab tab) {
        if (tab == null || tabOverviewAdapter == null || tabSwitcherDialog == null
                || !tabSwitcherDialog.isShowing()) {
            return;
        }
        int index = tabs.indexOf(tab);
        if (index >= 0) {
            tabOverviewAdapter.notifyItemChanged(index);
        }
    }

    private void rebuildTabStrip() {
        if (btnTabs == null) {
            return;
        }
        TextView tabCountText = findViewById(R.id.tabCountText);
        if (tabCountText != null) {
            tabCountText.setText(String.valueOf(tabs.size()));
        }
        btnTabs.setContentDescription(getResources().getQuantityString(
                R.plurals.tab_count_desc, tabs.size(), tabs.size()));

        TextView navTabsBadge = findViewById(R.id.navTabsBadge);
        if (navTabsBadge != null) {
            int count = tabs.size();
            if (count > 1) {
                navTabsBadge.setText(String.valueOf(count));
                navTabsBadge.setVisibility(View.VISIBLE);
            } else {
                navTabsBadge.setVisibility(View.GONE);
            }
        }
        if (tabOverviewCount != null && tabSwitcherDialog != null
                && tabSwitcherDialog.isShowing()) {
            updateTabOverviewHeader();
        }
    }

    /** Full-screen premium tab overview: preview grid, swipe/X to close, long-press actions. */
    private void showTabsDialog() {
        if (tabs.isEmpty()) {
            addStartTab(true);
            return;
        }
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            if (tabOverviewAdapter != null) {
                tabOverviewAdapter.notifyDataSetChanged();
            }
            updateTabOverviewHeader();
            return;
        }

        // Refresh the screenshot of the page currently on screen before covering it.
        captureTabPreview(getActiveTab());

        final AppCompatDialog dialog = new AppCompatDialog(
                this, R.style.Theme_MTBrowser_TabSwitcher);
        tabSwitcherDialog = dialog;
        View content = dialog.getLayoutInflater().inflate(R.layout.dialog_tabs, null);
        View overflowBtn = content.findViewById(R.id.tabOverviewOverflow);
        View newTabBtn = content.findViewById(R.id.tabOverviewNewTab);
        RecyclerView grid = content.findViewById(R.id.tabOverviewGrid);
        tabOverviewCount = content.findViewById(R.id.tabOverviewCount);
        tabOverviewGrid = grid;

        grid.setLayoutManager(new GridLayoutManager(this, calculateTabGridSpanCount()));
        grid.setItemAnimator(new DefaultItemAnimator());
        grid.setHasFixedSize(false);
        grid.setClipToPadding(false);
        grid.setClipChildren(false);

        TabOverviewAdapter adapter = new TabOverviewAdapter(dialog);
        tabOverviewAdapter = adapter;
        grid.setAdapter(adapter);
        new ItemTouchHelper(new TabSwipeCallback()).attachToRecyclerView(grid);

        newTabBtn.setOnClickListener(v -> {
            if (tabs.size() >= MAX_TABS) {
                Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            if (addStartTab(true) == null) {
                Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            }
        });
        overflowBtn.setOnClickListener(v -> showTabOverviewMenu(dialog, overflowBtn));

        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        dialog.setContentView(content);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(d -> {
            if (tabSwitcherDialog == dialog) {
                tabSwitcherDialog = null;
                tabOverviewAdapter = null;
                tabOverviewGrid = null;
                tabOverviewCount = null;
            }
            if (tabActionSheet != null && tabActionSheet.isShowing()) {
                tabActionSheet.dismiss();
            }
            setBottomNavActive(R.id.navHome);
        });

        updateTabOverviewHeader();
        setBottomNavActive(R.id.navTabs);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0xFF05070D));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            WindowCompat.setDecorFitsSystemWindows(window, false);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(0xFF05070D);
            window.setNavigationBarColor(0xFF05070D);
            WindowInsetsControllerCompat controller =
                    WindowCompat.getInsetsController(window, window.getDecorView());
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
        dialog.show();
    }

    /** Phones always use a 2-column grid; wide tablets get 3–4 columns. */
    private int calculateTabGridSpanCount() {
        Configuration cfg = getResources().getConfiguration();
        if (cfg.smallestScreenWidthDp < 600) {
            return 2;
        }
        return cfg.screenWidthDp >= 900 ? 4 : 3;
    }

    private void updateTabOverviewHeader() {
        if (tabOverviewCount == null) {
            return;
        }
        int count = tabs.size();
        tabOverviewCount.setText(String.valueOf(count));
        tabOverviewCount.setContentDescription(getResources().getQuantityString(
                R.plurals.tab_count_desc, count, count));
    }

    private void showTabOverviewMenu(@NonNull AppCompatDialog overview, @NonNull View anchor) {
        PopupMenu popup = new PopupMenu(overview.getContext(), anchor);
        MenuItem closeAll = popup.getMenu().add(Menu.NONE, MENU_TAB_CLOSE_ALL, 0,
                R.string.tab_overview_close_all);
        closeAll.setIcon(R.drawable.ic_lucide_trash);
        popup.setForceShowIcon(true);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == MENU_TAB_CLOSE_ALL) {
                confirmCloseAllTabs(overview);
                return true;
            }
            return false;
        });
        popup.show();
    }

    private void confirmCloseAllTabs(@NonNull AppCompatDialog overview) {
        if (tabs.isEmpty()) {
            return;
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(
                overview.getContext())
                .setTitle(R.string.tab_close_all_title)
                .setMessage(getString(R.string.tab_close_all_message, tabs.size()))
                .setPositiveButton(R.string.tab_close_all_confirm,
                        (d, which) -> closeAllTabsFromOverview())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void closeAllTabsFromOverview() {
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
        List<Tab> all = new ArrayList<>(tabs);
        tabs.clear();
        activeTabIndex = -1;
        webView = null;
        mediaSniffer = null;
        for (Tab tab : all) {
            releaseTab(tab);
        }
        rebuildTabStrip();
        addStartTab(true);
    }

    /** Closes one tab from the overview while keeping the switcher open when useful. */
    private void closeTabFromOverview(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        closeTab(index);
        if (tabs.size() <= 1
                && tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
    }

    private void duplicateTabFromOverview(@NonNull Tab source) {
        if (!tabs.contains(source)) {
            return;
        }
        if (tabs.size() >= MAX_TABS) {
            Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        Tab copy = addStartTab(false, source.incognito);
        if (copy == null) {
            Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        if (source.desktopSite) {
            copy.desktopSite = true;
            copy.mobileUserAgent = copy.webView.getSettings().getUserAgentString();
            copy.webView.getSettings().setUserAgentString(DESKTOP_USER_AGENT);
        }
        String sourceTitle = source.title == null ? "" : source.title;
        if (!source.start && source.url != null && !source.url.trim().isEmpty()) {
            copy.start = false;
            copy.url = source.url;
            copy.pageHost = extractDomain(copy.url);
            copy.title = sourceTitle.isEmpty() ? copy.url : sourceTitle;
            copy.webView.loadUrl(copy.url);
        } else {
            copy.title = sourceTitle.isEmpty() ? getString(R.string.new_tab) : sourceTitle;
        }
        if (tabOverviewAdapter != null) {
            int pos = tabs.indexOf(copy);
            if (pos >= 0) {
                tabOverviewAdapter.notifyItemInserted(pos);
                updateTabOverviewHeader();
                if (tabOverviewGrid != null) {
                    tabOverviewGrid.smoothScrollToPosition(pos);
                }
            }
        }
    }

    /** Closes every tab except the chosen one and switches to it. */
    private void closeOtherTabsFromOverview(@NonNull Tab keep) {
        if (!tabs.contains(keep)) {
            return;
        }
        if (tabSwitcherDialog != null && tabSwitcherDialog.isShowing()) {
            tabSwitcherDialog.dismiss();
        }
        List<Tab> closing = new ArrayList<>();
        for (Tab tab : tabs) {
            if (tab != keep) {
                closing.add(tab);
            }
        }
        for (Tab tab : closing) {
            tabs.remove(tab);
            releaseTab(tab);
        }
        activeTabIndex = -1;
        webView = null;
        mediaSniffer = null;
        rebuildTabStrip();
        int keepIndex = tabs.indexOf(keep);
        if (keepIndex >= 0) {
            selectTab(keepIndex);
        } else {
            addStartTab(true);
        }
    }

    /** Dark bottom action sheet shown when a tab card is long-pressed. */
    private void showTabActions(@NonNull final Tab tab) {
        if (tabSwitcherDialog == null || !tabSwitcherDialog.isShowing()) {
            return;
        }
        if (!tabs.contains(tab)) {
            return;
        }
        if (tabActionSheet != null && tabActionSheet.isShowing()) {
            tabActionSheet.dismiss();
        }
        final AppCompatDialog sheet = new AppCompatDialog(
                this, R.style.Theme_MTBrowser_TabActionSheet);
        tabActionSheet = sheet;
        View content = sheet.getLayoutInflater().inflate(R.layout.dialog_tab_actions, null);
        ImageView favicon = content.findViewById(R.id.tabActionFavicon);
        TextView titleView = content.findViewById(R.id.tabActionTitle);
        TextView domainView = content.findViewById(R.id.tabActionDomain);
        LinearLayout actionList = content.findViewById(R.id.tabActionList);

        bindTabFavicon(favicon, tab);
        titleView.setText(tabOverviewTitle(tab));
        domainView.setText(tabOverviewDomain(tab));
        final boolean hasUrl = !tab.start && tab.url != null && !tab.url.trim().isEmpty();

        addTabAction(sheet, actionList, R.drawable.ic_lucide_duplicate,
                R.string.tab_action_duplicate, false, v -> {
                    sheet.dismiss();
                    duplicateTabFromOverview(tab);
                });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_share,
                R.string.tab_action_share, false, v -> {
                    sheet.dismiss();
                    if (hasUrl) {
                        shareText(tab.url);
                    } else {
                        Toast.makeText(this, R.string.tab_no_link, Toast.LENGTH_SHORT).show();
                    }
                });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_copy,
                R.string.tab_action_copy_url, false, v -> {
                    sheet.dismiss();
                    if (hasUrl) {
                        copyToClipboard(tab.url);
                    } else {
                        Toast.makeText(this, R.string.tab_no_link, Toast.LENGTH_SHORT).show();
                    }
                });
        addTabAction(sheet, actionList, R.drawable.ic_lucide_close_others,
                R.string.tab_action_close_others, true, v -> {
                    sheet.dismiss();
                    closeOtherTabsFromOverview(tab);
                });

        sheet.setContentView(content);
        sheet.setCancelable(true);
        sheet.setCanceledOnTouchOutside(true);
        final int baseTop = content.getPaddingTop();
        final int baseBottom = content.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            // Keep the sheet card colour behind the navigation bar, rows above it.
            v.setPadding(bars.left, baseTop, bars.right, baseBottom + bars.bottom);
            return insets;
        });
        sheet.setOnDismissListener(d -> {
            if (tabActionSheet == sheet) {
                tabActionSheet = null;
            }
        });

        Window window = sheet.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.BOTTOM);
            WindowCompat.setDecorFitsSystemWindows(window, false);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.dimAmount = 0.6f;
            window.setAttributes(lp);
        }
        sheet.show();
    }

    private void addTabAction(@NonNull AppCompatDialog sheet, @NonNull LinearLayout list,
                              int iconRes, int labelRes, boolean danger,
                              @NonNull View.OnClickListener click) {
        View row = sheet.getLayoutInflater().inflate(R.layout.item_tab_action, list, false);
        ImageView icon = row.findViewById(R.id.tabActionIcon);
        TextView label = row.findViewById(R.id.tabActionLabel);
        icon.setImageResource(iconRes);
        icon.setColorFilter(getColor(danger
                ? R.color.tab_switcher_danger : R.color.tab_switcher_icon));
        label.setText(labelRes);
        if (danger) {
            label.setTextColor(getColor(R.color.tab_switcher_danger_text));
        }
        row.setOnClickListener(click);
        list.addView(row);
    }

    private void bindTabFavicon(@NonNull ImageView target, @NonNull Tab tab) {
        String url = tab.url == null ? "" : tab.url;
        if (tab.start || url.isEmpty()) {
            target.setTag(R.id.favicon_tag, null);
            target.setImageResource(R.drawable.ic_tab_fallback_globe);
            return;
        }
        if (faviconLoader != null) {
            faviconLoader.load(url, target, R.drawable.ic_tab_fallback_globe);
        } else {
            target.setTag(R.id.favicon_tag, null);
            target.setImageResource(R.drawable.ic_tab_fallback_globe);
        }
    }

    @NonNull
    private String tabOverviewTitle(@NonNull Tab tab) {
        String title = tab.title == null ? "" : tab.title.trim();
        if (title.isEmpty() || title.startsWith("http://") || title.startsWith("https://")) {
            String host = extractDomain(tab.url);
            if (!host.isEmpty()) {
                title = host;
            }
        }
        if (title.isEmpty()) {
            title = tab.start ? getString(R.string.new_tab) : getString(R.string.tab_start_page);
        }
        return title;
    }

    @NonNull
    private String tabOverviewDomain(@NonNull Tab tab) {
        if (tab.start || tab.url == null || tab.url.trim().isEmpty()) {
            return getString(R.string.tab_start_page);
        }
        String host = extractDomain(tab.url);
        return host.isEmpty() ? tab.url.trim() : host;
    }

    /** Two-column card grid bound live to the existing {@link #tabs} list. */
    private final class TabOverviewAdapter extends RecyclerView.Adapter<TabOverviewAdapter.TabCardHolder> {

        private final AppCompatDialog dialog;

        TabOverviewAdapter(@NonNull AppCompatDialog dialog) {
            this.dialog = dialog;
        }

        @NonNull
        @Override
        public TabCardHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View card = dialog.getLayoutInflater().inflate(R.layout.item_tab, parent, false);
            return new TabCardHolder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull TabCardHolder holder, int position) {
            if (position < 0 || position >= tabs.size()) {
                return;
            }
            holder.bind(tabs.get(position), position == activeTabIndex);
        }

        @Override
        public int getItemCount() {
            return tabs.size();
        }

        final class TabCardHolder extends RecyclerView.ViewHolder {
            final TextView title;
            final TextView domain;
            final ImageView preview;
            final ImageView placeholder;
            final ImageView favicon;
            final View activeDot;
            final View privateIcon;
            final ImageButton close;
            Tab boundTab;

            TabCardHolder(@NonNull View itemView) {
                super(itemView);
                title = itemView.findViewById(R.id.tabTitle);
                domain = itemView.findViewById(R.id.tabDomain);
                preview = itemView.findViewById(R.id.tabPreviewImage);
                placeholder = itemView.findViewById(R.id.tabPreviewPlaceholder);
                favicon = itemView.findViewById(R.id.tabFavicon);
                activeDot = itemView.findViewById(R.id.tabActiveDot);
                privateIcon = itemView.findViewById(R.id.tabPrivateIcon);
                close = itemView.findViewById(R.id.btnCloseTab);

                itemView.setOnClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null) {
                        return;
                    }
                    int index = tabs.indexOf(target);
                    if (index < 0) {
                        return;
                    }
                    // Switching must reuse the existing WebView so page state and scroll survive.
                    dialog.dismiss();
                    selectTab(index);
                });
                itemView.setOnLongClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null || !tabs.contains(target)) {
                        return true;
                    }
                    showTabActions(target);
                    return true;
                });
                close.setOnClickListener(v -> {
                    Tab target = boundTab;
                    if (target == null) {
                        return;
                    }
                    int index = tabs.indexOf(target);
                    if (index >= 0) {
                        closeTabFromOverview(index);
                    }
                });
            }

            void bind(@NonNull Tab tab, boolean selected) {
                boundTab = tab;
                String titleText = tabOverviewTitle(tab);
                String domainText = tabOverviewDomain(tab);
                title.setText(titleText);
                domain.setText(domainText);
                activeDot.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
                privateIcon.setVisibility(tab.incognito ? View.VISIBLE : View.GONE);
                bindTabFavicon(favicon, tab);

                itemView.setBackgroundResource(selected
                        ? R.drawable.bg_tab_card_active : R.drawable.bg_tab_card);
                itemView.setElevation(dp(selected ? 4 : 2));

                String desc = titleText + ", " + domainText;
                if (selected) {
                    desc += ", " + getString(R.string.tab_overview_current);
                }
                itemView.setContentDescription(desc);

                if (tab.preview != null) {
                    preview.setImageBitmap(tab.preview);
                    preview.setVisibility(View.VISIBLE);
                    placeholder.setVisibility(View.GONE);
                } else {
                    preview.setImageDrawable(null);
                    preview.setVisibility(View.GONE);
                    placeholder.setVisibility(View.VISIBLE);
                    if (!tab.start && !tab.previewUnavailable && tab.pendingUrl == null
                            && tab.webView != null) {
                        final Tab target = tab;
                        itemView.post(() -> {
                            if (target.webView == null || target.preview != null
                                    || target.start
                                    || target.webView.getProgress() < 100) {
                                return;
                            }
                            if (tabSwitcherDialog == null || !tabSwitcherDialog.isShowing()) {
                                return;
                            }
                            if (!tabs.contains(target)) {
                                return;
                            }
                            captureTabPreview(target);
                            if (target.preview != null && tabOverviewAdapter != null) {
                                int index = tabs.indexOf(target);
                                if (index >= 0) {
                                    tabOverviewAdapter.notifyItemChanged(index);
                                }
                            }
                        });
                    }
                }
            }
        }
    }

    /** Horizontal swipe-to-dismiss with a subtle red reveal and X cue. */
    private final class TabSwipeCallback extends ItemTouchHelper.SimpleCallback {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint xPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float radius = dp(18);
        private final float inset = dp(1);
        private final float xInset = dp(28);
        private final float xHalf = dp(7);

        TabSwipeCallback() {
            super(0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT);
            xPaint.setStyle(Paint.Style.STROKE);
            xPaint.setStrokeWidth(dp(2));
            xPaint.setStrokeCap(Paint.Cap.ROUND);
            xPaint.setColor(0xFFFF7A82);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView recyclerView,
                              @NonNull RecyclerView.ViewHolder viewHolder,
                              @NonNull RecyclerView.ViewHolder target) {
            return false;
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
            int position = viewHolder.getBindingAdapterPosition();
            if (position == RecyclerView.NO_POSITION) {
                return;
            }
            closeTabFromOverview(position);
        }

        @Override
        public void onChildDraw(@NonNull Canvas c, @NonNull RecyclerView recyclerView,
                                @NonNull RecyclerView.ViewHolder viewHolder,
                                float dX, float dY, int actionState,
                                boolean isCurrentlyActive) {
            View item = viewHolder.itemView;
            if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0f) {
                float progress = Math.min(1f,
                        Math.abs(dX) / Math.max(1f, item.getWidth() * 0.45f));
                float left = item.getLeft() + inset;
                float top = item.getTop() + inset;
                float right = item.getRight() - inset;
                float bottom = item.getBottom() - inset;
                bgPaint.setColor(Color.argb(Math.round(52 * progress), 255, 90, 99));
                c.drawRoundRect(left, top, right, bottom, radius, radius, bgPaint);
                xPaint.setAlpha(Math.round(235 * progress));
                float cx = dX > 0 ? left + xInset : right - xInset;
                float cy = (top + bottom) / 2f;
                c.drawLine(cx - xHalf, cy - xHalf, cx + xHalf, cy + xHalf, xPaint);
                c.drawLine(cx + xHalf, cy - xHalf, cx - xHalf, cy + xHalf, xPaint);
            }
            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState,
                    isCurrentlyActive);
        }
    }

    /** Extracts domain from URL for display. */
    @NonNull
    private String extractDomain(@Nullable String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return "";
            if (host.startsWith("www.")) host = host.substring(4);
            return host;
        } catch (Exception e) {
            return "";
        }
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    // ------------------------------------------------------------------------------------
    // Page source
    // ------------------------------------------------------------------------------------

    private void showPageSourceDialog() {
        Tab tab = getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(this, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(R.layout.dialog_page_source, null);
        TextView titleView = content.findViewById(R.id.dialogTitle);
        TextView sourceView = content.findViewById(R.id.pageSource);
        ProgressBar progressBar = content.findViewById(R.id.progressBar);
        android.widget.ScrollView scrollView = content.findViewById(R.id.sourceScrollView);
        TextView copyBtn = content.findViewById(R.id.btnCopySource);
        TextView shareBtn = content.findViewById(R.id.btnShareSource);
        titleView.setText(R.string.view_page_source);
        copyBtn.setEnabled(false);
        shareBtn.setEnabled(false);
        copyBtn.setAlpha(0.4f);
        shareBtn.setAlpha(0.4f);
        tab.webView.evaluateJavascript(
                "(function(){var h=document.documentElement.outerHTML;"
                        + "return h.length>200000?h.substring(0,200000)+'\\n<!-- truncated -->':h;})();",
                result -> runOnUiThread(() -> {
                    String decoded = null;
                    if (result != null && !result.equals("null")) {
                        try {
                            decoded = new org.json.JSONTokener(result).nextValue().toString();
                        } catch (Exception ignored) {
                            decoded = result;
                        }
                    }
                    progressBar.setVisibility(View.GONE);
                    scrollView.setVisibility(View.VISIBLE);
                    if (decoded != null && !decoded.isEmpty()) {
                        sourceView.setText(decoded);
                        copyBtn.setEnabled(true);
                        shareBtn.setEnabled(true);
                        copyBtn.setAlpha(1f);
                        shareBtn.setAlpha(1f);
                    } else {
                        sourceView.setText(R.string.page_source_unavailable);
                    }
                }));
        copyBtn.setOnClickListener(v -> copyToClipboard(sourceView.getText().toString()));
        shareBtn.setOnClickListener(v -> {
            Intent shareIntent = new Intent(Intent.ACTION_SEND);
            shareIntent.setType("text/plain");
            shareIntent.putExtra(Intent.EXTRA_TEXT, sourceView.getText().toString());
            try {
                startActivity(Intent.createChooser(shareIntent,
                        getString(R.string.view_page_source)));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            }
        });
        dialog.setContentView(content);
        dialog.show();
    }

    // ------------------------------------------------------------------------------------
    // Media list
    // ------------------------------------------------------------------------------------

    private void showMediaListDialog() {
        Tab tab = getActiveTab();
        if (tab == null || tab.sniffer == null) {
            return;
        }
        final List<MediaItem> items = tab.sniffer.getItems();
        final List<MediaSniffer.ClearKeyEntry> keys = tab.sniffer.getClearKeyEntries();
        if (items.isEmpty() && keys.isEmpty()) {
            Toast.makeText(this, R.string.media_none, Toast.LENGTH_SHORT).show();
            return;
        }

        // Rows are rendered in the extension's order: captured KID:KEY pairs first, then
        // detected media items. Each row keeps its own copy payload so long-press always
        // copies exactly what the user sees.
        final List<Map<String, Object>> rows = new ArrayList<>();
        for (MediaSniffer.ClearKeyEntry key : keys) {
            Map<String, Object> row = new HashMap<>();
            row.put("type", ROW_TYPE_KEY);
            row.put("title", shortHex(key.kid) + " : " + shortHex(key.key));
            row.put("url", key.kid + ":" + key.key);
            row.put("mpd", key.mpd);
            rows.add(row);
        }
        for (MediaItem item : items) {
            Map<String, Object> row = new HashMap<>();
            String title = mediaName(item.url);
            row.put("type", item.type);
            row.put("title", title);
            row.put("url", item.url);
            row.put("media", item);
            row.put("hasClearKey", item.hasClearKey());
            rows.add(row);
        }

        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(R.layout.dialog_media_list, null);
        LinearLayout mediaList = content.findViewById(R.id.mediaList);
        TextView titleView = content.findViewById(R.id.dialogTitle);
        TextView clearAllBtn = content.findViewById(R.id.btnClearAll);

        titleView.setText(getString(R.string.media_title, rows.size()));

        clearAllBtn.setOnClickListener(v -> {
            tab.sniffer.reset();
            dialog.dismiss();
            updateMediaButton(0);
        });

        mediaDownloadRows.clear();
        dialog.setOnDismissListener(d -> mediaDownloadRows.clear());

        for (int i = 0; i < rows.size(); i++) {
            final Map<String, Object> row = rows.get(i);
            View itemView = getLayoutInflater().inflate(R.layout.item_media, mediaList, false);

            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView drmIndicator = itemView.findViewById(R.id.mediaDrmIndicator);
            ImageButton downloadBtn = itemView.findViewById(R.id.mediaDownloadBtn);
            ImageButton playBtn = itemView.findViewById(R.id.mediaPlayBtn);
            ImageButton copyBtn = itemView.findViewById(R.id.mediaCopyBtn);

            String type = (String) row.get("type");
            String title = (String) row.get("title");
            String url = (String) row.get("url");

            mediaType.setText(type);
            if (ROW_TYPE_KEY.equals(type)) {
                playBtn.setVisibility(View.GONE);
                // KID:KEY rows have no downloadable media URL.
                downloadBtn.setVisibility(View.GONE);
            }
            mediaTitle.setText(title);
            mediaUrl.setText(shortUrl(url));

            boolean hasClearKey = Boolean.TRUE.equals(row.get("hasClearKey"));
            if (hasClearKey) {
                drmIndicator.setVisibility(View.VISIBLE);
            } else {
                drmIndicator.setVisibility(View.GONE);
            }

            final String rowUrl = url;
            final Object mediaObj = row.get("media");

            if (mediaObj instanceof MediaItem) {
                final MediaItem media = (MediaItem) mediaObj;
                final MediaDownloadRow downloadRow = new MediaDownloadRow(
                        media.url, downloadBtn, mediaUrl, mediaUrl.getText().toString());
                downloadBtn.setOnClickListener(v -> {
                    mediaDownloadRows.put(media.url, downloadRow);
                    if (needsLegacyStoragePermission()) {
                        pendingMediaDownload = media;
                        requestPermissions(
                                new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                                REQUEST_WRITE_STORAGE);
                        return;
                    }
                    startMediaDownload(media, downloadRow);
                });
                // Reflect a download already running for this URL when the dialog reopens.
                FastDownloadManager.Task active = findActiveMediaTask(media.url);
                if (active != null) {
                    downloadRow.taskId = active.id;
                    mediaDownloadRows.put(media.url, downloadRow);
                    applyMediaTaskState(downloadRow, active);
                }
            }

            itemView.setOnClickListener(v -> {
                if (ROW_TYPE_KEY.equals(row.get("type"))) {
                    copyToClipboard(rowUrl);
                } else if (mediaObj instanceof MediaItem) {
                    playMedia((MediaItem) mediaObj, dialog);
                }
            });

            playBtn.setOnClickListener(v -> {
                if (mediaObj instanceof MediaItem) {
                    playMedia((MediaItem) mediaObj, dialog);
                } else if (ROW_TYPE_KEY.equals(row.get("type"))) {
                    copyToClipboard(rowUrl);
                }
            });

            copyBtn.setOnClickListener(v -> {
                copyToClipboard(rowUrl);
            });

            itemView.setOnLongClickListener(v -> {
                copyToClipboard(rowUrl);
                return true;
            });

            mediaList.addView(itemView);
        }

        dialog.setContentView(content);
        dialog.show();
    }

    // ------------------------------------------------------------------------------------
    // Media downloads
    // ------------------------------------------------------------------------------------

    private boolean needsLegacyStoragePermission() {
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED;
    }

    @Nullable
    private FastDownloadManager.Task findActiveMediaTask(@NonNull String url) {
        FastDownloadManager.Task newest = null;
        for (FastDownloadManager.Task task : FastDownloadManager.get(this).getTasks()) {
            if (task.isActive() && url.equals(task.url)) {
                if (newest == null || task.createdAt > newest.createdAt) {
                    newest = task;
                }
            }
        }
        return newest;
    }

    /** Same header set playMedia() sends to the player, reused for the original URL fetch. */
    @NonNull
    private Map<String, String> buildMediaHeaders(@NonNull MediaItem item) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = getActiveTab();
        String itemHost = extractDomain(item.url);
        String pageHost = tab == null ? "" : extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab != null && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && webView != null) {
            merged.put("User-Agent", webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }
        return merged;
    }

    @Nullable
    private static String takeHeaderIgnoreCase(@NonNull Map<String, String> headers,
                                               @NonNull String name) {
        String found = null;
        java.util.Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> entry = it.next();
            if (name.equalsIgnoreCase(entry.getKey())) {
                if (found == null) {
                    found = entry.getValue();
                }
                it.remove();
            }
        }
        return found;
    }

    @NonNull
    private static String mediaMimeType(@NonNull MediaItem item) {
        if (MediaItem.TYPE_HLS.equals(item.type)) {
            return "application/vnd.apple.mpegurl";
        }
        if (MediaItem.TYPE_DASH.equals(item.type)) {
            return "application/dash+xml";
        }
        String path = Uri.parse(item.url).getPath();
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".ts")) return "video/mp2t";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".ogg") || lower.endsWith(".oga")) return "audio/ogg";
        if (lower.endsWith(".wav")) return "audio/wav";
        return "video/mp4";
    }

    /**
     * Builds a file name from the original media URL, keeping its path segment and
     * media extension. URLs whose path has no media extension (common for signed CDN
     * links) get the extension implied by the detected media type.
     */
    @NonNull
    private static String mediaDownloadFileName(@NonNull MediaItem item) {
        Uri uri = Uri.parse(item.url);
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            if (slash >= 0) {
                last = last.substring(slash + 1);
            }
        }
        last = last == null ? "" : last.trim();
        String base = last;
        String typeExtension = MediaItem.TYPE_HLS.equals(item.type) ? ".m3u8"
                : MediaItem.TYPE_DASH.equals(item.type) ? ".mpd" : ".mp4";
        String extension = typeExtension;
        int dot = last.lastIndexOf('.');
        if (dot > 0) {
            String candidate = last.substring(dot + 1).toLowerCase(Locale.ROOT);
            // Keep a real media extension from the original URL; replace endpoint
            // extensions like .php/.html with the type's media extension.
            if (candidate.matches(
                    "mp4|m4v|webm|mkv|mov|flv|ts|m3u8|m3u|mpd|mp3|m4a|aac|ogg|oga|wav")) {
                extension = last.substring(dot);
                base = last.substring(0, dot);
            } else if (candidate.matches("[a-z0-9]{1,4}")) {
                base = last.substring(0, dot);
            }
        }
        if (base.isEmpty()) {
            String host = uri.getHost();
            base = (host == null || host.isEmpty()) ? "media" : host;
        }
        String name = (base + extension).trim();
        StringBuilder safe = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || "\\/:*?\"<>|".indexOf(c) >= 0) {
                safe.append('_');
            } else {
                safe.append(c);
            }
        }
        while (safe.length() > 0 && (safe.charAt(0) == '.')) {
            safe.deleteCharAt(0);
        }
        String result = safe.toString().trim();
        return result.isEmpty() ? "media" + extension : result;
    }

    private void startMediaDownload(@NonNull MediaItem item, @Nullable MediaDownloadRow row) {
        if (item.url == null || item.url.isEmpty()) {
            Toast.makeText(this, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        requestNotificationPermission();
        Map<String, String> headers = buildMediaHeaders(item);
        String userAgent = takeHeaderIgnoreCase(headers, "User-Agent");
        String referer = takeHeaderIgnoreCase(headers, "Referer");
        String cookie = takeHeaderIgnoreCase(headers, "Cookie");
        String fileName = mediaDownloadFileName(item);
        String mimeType = mediaMimeType(item);

        FastDownloadManager.Task task = null;
        try {
            task = FastDownloadManager.get(this).startDownload(
                    item.url, userAgent, null, mimeType, referer,
                    headers, fileName, cookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Media download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(this, getString(R.string.download_started, task.fileName),
                    Toast.LENGTH_SHORT).show();
            MediaDownloadRow target = row != null ? row : mediaDownloadRows.get(item.url);
            if (target != null) {
                target.taskId = task.id;
                target.terminalShown = false;
                mediaDownloadRows.put(item.url, target);
                applyMediaTaskState(target, task);
            }
            return;
        }
        enqueueSystemMediaDownload(item, fileName, mimeType, userAgent, referer,
                cookie, headers);
    }

    /** Fallback when the in-app engine refuses the link (for example an invalid URL). */
    private void enqueueSystemMediaDownload(@NonNull MediaItem item, @NonNull String fileName,
                                            @NonNull String mimeType, @Nullable String userAgent,
                                            @Nullable String referer, @Nullable String cookie,
                                            @NonNull Map<String, String> extraHeaders) {
        try {
            DownloadManager.Request request =
                    new DownloadManager.Request(Uri.parse(item.url));
            request.setMimeType(mimeType);
            request.setTitle(fileName);
            request.setDescription(extractDomain(item.url));
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);
            if (userAgent != null) {
                request.addRequestHeader("User-Agent", userAgent);
            }
            if (referer != null) {
                request.addRequestHeader("Referer", referer);
            }
            if (cookie != null) {
                request.addRequestHeader("Cookie", cookie);
            }
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                request.addRequestHeader(entry.getKey(), entry.getValue());
            }
            if (isDnt()) {
                request.addRequestHeader("DNT", "1");
            }
            DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(this,
                        getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
                return;
            }
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "System media download failed", e);
        }
        Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
    }

    private void onFastDownloadsChanged() {
        if (mediaDownloadRows.isEmpty()) {
            return;
        }
        FastDownloadManager manager = FastDownloadManager.get(this);
        for (MediaDownloadRow row : new ArrayList<>(mediaDownloadRows.values())) {
            FastDownloadManager.Task task =
                    row.taskId == null ? null : manager.getTask(row.taskId);
            if (task == null && row.taskId == null) {
                task = findActiveMediaTask(row.itemUrl);
                if (task != null) {
                    row.taskId = task.id;
                }
            }
            if (task == null) {
                continue;
            }
            applyMediaTaskState(row, task);
        }
    }

    private void applyMediaTaskState(@NonNull MediaDownloadRow row,
                                     @NonNull FastDownloadManager.Task task) {
        if (task.status == FastDownloadManager.STATUS_PAUSED) {
            // Paused downloads can be resumed by tapping the same button again.
            row.terminalShown = false;
            row.button.setEnabled(true);
            row.button.setAlpha(1f);
            int percent = task.getProgressPercent();
            row.urlView.setText(percent >= 0
                    ? getString(R.string.download_paused_progress, percent)
                    : getString(R.string.download_paused));
            return;
        }
        if (task.isRunningOrQueued()) {
            row.terminalShown = false;
            row.button.setEnabled(false);
            row.button.setAlpha(0.45f);
            int percent = task.getProgressPercent();
            row.urlView.setText(percent >= 0
                    ? getString(R.string.download_progress, percent)
                    : getString(R.string.download_pending));
            return;
        }
        row.button.setEnabled(true);
        row.button.setAlpha(1f);
        row.urlView.setText(row.originalUrlText);
        if (task.status == FastDownloadManager.STATUS_COMPLETED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(this,
                        getString(R.string.media_downloaded,
                                task.fileName == null ? "" : task.fileName),
                        Toast.LENGTH_LONG).show();
            }
        } else if (task.status == FastDownloadManager.STATUS_FAILED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(this, R.string.download_failed, Toast.LENGTH_LONG).show();
            }
        } else {
            // Canceled by the user: return the card to its idle state silently.
            row.terminalShown = true;
            mediaDownloadRows.remove(row.itemUrl);
        }
    }

    private void playMedia(@NonNull MediaItem item, @Nullable android.app.Dialog dialog) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = getActiveTab();
        String itemHost = extractDomain(item.url);
        String pageHost = tab == null ? "" : extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && webView != null) {
            merged.put("User-Agent", webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }

        Bundle headerBundle = new Bundle();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            headerBundle.putString(entry.getKey(), entry.getValue());
        }

        Intent intent = new Intent(this, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_URL, item.url);
        intent.putExtra(PlayerActivity.EXTRA_TITLE, item.title);
        intent.putExtra(PlayerActivity.EXTRA_HEADERS, headerBundle);
        intent.putExtra(PlayerActivity.EXTRA_TYPE, item.type);
        // Isolated private tabs must never let the player read the default profile's
        // CookieManager when the captured header bundle had no cookie.
        intent.putExtra(PlayerActivity.EXTRA_ALLOW_GLOBAL_COOKIE,
                !(tab != null && tab.incognito && tab.incognitoProfile));

        if (MediaItem.TYPE_DASH.equals(item.type)) {
            if (item.hasClearKey()) {
                intent.putExtra(PlayerActivity.EXTRA_KIDS,
                        item.kids.toArray(new String[0]));
                intent.putExtra(PlayerActivity.EXTRA_CLEARKEY, item.clearKey);
            } else if (!item.kids.isEmpty()) {
                // Encrypted MPD (KIDs seen) but no key captured yet.
                Toast.makeText(this, R.string.dash_no_key, Toast.LENGTH_LONG).show();
            }
        }

        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        if (dialog != null) {
            dialog.dismiss();
        }
    }

    private void copyToClipboard(@NonNull String text) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) {
            ClipData clip = ClipData.newPlainText("url", text);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            clipboard.setPrimaryClip(clip);
            Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show();
        }
    }

    @NonNull
    private static String mediaName(@NonNull String url) {
        Uri uri = Uri.parse(url);
        String last = uri.getLastPathSegment();
        if (last != null && !last.isEmpty()) {
            return last;
        }
        String host = uri.getHost();
        return host != null ? host : shortUrl(url);
    }

    @NonNull
    private static String shortUrl(@NonNull String url) {
        return url.length() > 72 ? url.substring(0, 69) + "..." : url;
    }

    /** Compact form of a 32-char hex string, matching the extension's popup style. */
    @NonNull
    private static String shortHex(@NonNull String hex) {
        if (hex.length() <= 12) {
            return hex;
        }
        return hex.substring(0, 6) + "…" + hex.substring(hex.length() - 4);
    }

    // ------------------------------------------------------------------------------------
    // Navigation / URL handling
    // ------------------------------------------------------------------------------------

    private void navigateFromBar() {
        String input = urlBar.getText().toString().trim();
        if (input.isEmpty()) {
            return;
        }
        String url = toUrl(input);
        urlBar.clearFocus();
        updateUrlBar(url);
        startUrlBar.setText("");
        loadInActiveTab(url);
    }

    private void navigateFromStart() {
        String input = startUrlBar.getText().toString().trim();
        if (input.isEmpty()) {
            return;
        }
        String url = toUrl(input);
        startUrlBar.setText("");
        updateUrlBar(url);
        loadInActiveTab(url);
    }

    private void openBookmark(@NonNull String url) {
        String safe = normalizeBookmarkUrl(url.trim());
        if (safe.isEmpty()) {
            Toast.makeText(this, R.string.invalid_host, Toast.LENGTH_SHORT).show();
            return;
        }
        url = safe;
        startUrlBar.setText("");
        updateUrlBar(url);
        loadInActiveTab(url);
    }

    /** Rebuilds the start screen's bookmarks grid. */
    private void renderBookmarks() {
        updateBookmarkButton();
        LinearLayout bookmarksGrid = findViewById(R.id.bookmarksGrid);
        if (bookmarksGrid == null || bookmarkStore == null) {
            return;
        }
        bookmarksGrid.removeAllViews();

        List<BookmarkStore.Bookmark> bookmarks = bookmarkStore.getAll();

        // Calculate number of columns based on available width
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        float density = getResources().getDisplayMetrics().density;
        int horizontalPadding = (int) (60 * density); // Screen and shortcut-card padding.
        int maxContentWidth = (int) (560 * density);
        int availableWidth = Math.min(screenWidth - horizontalPadding, maxContentWidth);
        int tileWidth = (int) (64 * density);
        int spacing = (int) (8 * density); // 8dp spacing
        int minColumns = 3;
        int maxColumns = 8;

        // Calculate max columns that fit: (n * tileWidth) + ((n-1) * spacing) <= availableWidth
        int columns = Math.min(maxColumns, Math.max(minColumns,
                (availableWidth + spacing) / (tileWidth + spacing)));

        // Create rows
        LinearLayout currentRow = null;
        int countInRow = 0;

        // Add user bookmarks
        for (int i = 0; i < bookmarks.size(); i++) {
            if (countInRow == 0) {
                currentRow = new LinearLayout(this);
                currentRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowParams.gravity = Gravity.CENTER_HORIZONTAL;
                rowParams.topMargin = bookmarksGrid.getChildCount() > 0 ? dp(12) : 0;
                currentRow.setLayoutParams(rowParams);
                bookmarksGrid.addView(currentRow);
            }

            final BookmarkStore.Bookmark bookmark = bookmarks.get(i);
            View cell = getLayoutInflater().inflate(R.layout.item_quick_link, currentRow, false);
            LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                    tileWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (countInRow > 0) {
                cellParams.setMarginStart(spacing);
            }
            cell.setLayoutParams(cellParams);

            FrameLayout iconContainer = cell.findViewById(R.id.quickLinkIconContainer);
            ImageView icon = cell.findViewById(R.id.quickLinkIcon);
            TextView title = cell.findViewById(R.id.quickLinkTitle);

            // Clean the label: remove scheme, www., path; fallback to capitalized main domain
            String displayTitle = cleanBookmarkTitle(bookmark.title, bookmark.url);
            title.setText(displayTitle);

            // Load favicon with letter-tile fallback
            if (faviconLoader != null) {
                faviconLoader.load(bookmark.url, icon, iconFor(bookmark.url));
            } else {
                icon.setImageResource(iconFor(bookmark.url));
            }

            cell.setOnClickListener(v -> openBookmark(bookmark.url));
            cell.setOnLongClickListener(v -> {
                showBookmarkOptions(bookmark);
                return true;
            });

            currentRow.addView(cell);
            countInRow++;

            if (countInRow >= columns) {
                countInRow = 0;
            }
        }

        // Add the "+" Add tile at the end
        if (countInRow == 0) {
            currentRow = new LinearLayout(this);
            currentRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.gravity = Gravity.CENTER_HORIZONTAL;
            rowParams.topMargin = dp(12);
            currentRow.setLayoutParams(rowParams);
            bookmarksGrid.addView(currentRow);
        }

        View cell = getLayoutInflater().inflate(R.layout.item_quick_link, currentRow, false);
        LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                tileWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (countInRow > 0) {
            cellParams.setMarginStart(spacing);
        }
        cell.setLayoutParams(cellParams);

        FrameLayout iconContainer = cell.findViewById(R.id.quickLinkIconContainer);
        iconContainer.setBackgroundResource(R.drawable.bg_bookmark_tile_add);
        ImageView icon = cell.findViewById(R.id.quickLinkIcon);
        icon.setImageResource(R.drawable.ic_add);
        icon.setColorFilter(resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurface));
        icon.setPadding(0, 0, 0, 0);

        TextView title = cell.findViewById(R.id.quickLinkTitle);
        title.setText(R.string.add_bookmark);
        cell.setContentDescription(getString(R.string.add_bookmark));

        cell.setOnClickListener(v -> showBookmarkDialog(null));
        cell.setOnLongClickListener(v -> false);

        currentRow.addView(cell);
    }

    /** Cleans a bookmark title for display: removes scheme, www, path. */
    @NonNull
    private String cleanBookmarkTitle(@Nullable String title, @NonNull String url) {
        // If title is empty, equals URL, or looks like a raw URL, derive from domain
        if (title == null || title.trim().isEmpty() ||
                title.trim().equalsIgnoreCase(url.trim()) ||
                isLikelyRawUrl(title)) {
            return extractDomainName(url);
        }
        // Clean the title: remove scheme if present
        String cleaned = title.trim();
        if (cleaned.matches("(?i)^https?://.*")) {
            try {
                Uri uri = Uri.parse(cleaned);
                String host = uri.getHost();
                if (host != null && !host.isEmpty()) {
                    if (host.startsWith("www.")) host = host.substring(4);
                    return capitalizeFirst(host);
                }
            } catch (Exception ignored) {}
        }
        return cleaned.length() > 20 ? cleaned.substring(0, 20) + "…" : cleaned;
    }

    private boolean isLikelyRawUrl(@NonNull String str) {
        return str.contains("://") || str.startsWith("www.") ||
                (str.contains(".") && !str.contains(" "));
    }

    @NonNull
    private String extractDomainName(@NonNull String url) {
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return "?";
            if (host.startsWith("www.")) host = host.substring(4);
            int dotIndex = host.indexOf('.');
            String main = dotIndex > 0 ? host.substring(0, dotIndex) : host;
            return capitalizeFirst(main);
        } catch (Exception e) {
            return "?";
        }
    }

    @NonNull
    private String capitalizeFirst(@NonNull String str) {
        if (str.isEmpty()) return str;
        return Character.toUpperCase(str.charAt(0)) + str.substring(1).toLowerCase(Locale.ROOT);
    }

    /** Walks up from a child view to its enclosing TextInputLayout (null if none). */
    @Nullable
    private static com.google.android.material.textfield.TextInputLayout findTextInputLayout(@NonNull View child) {
        android.view.ViewParent parent = child.getParent();
        while (parent != null) {
            if (parent instanceof com.google.android.material.textfield.TextInputLayout) {
                return (com.google.android.material.textfield.TextInputLayout) parent;
            }
            parent = parent.getParent();
        }
        return null;
    }

    /** Shows the add (bookmark == null) or edit dialog. */
    private void showBookmarkDialog(@Nullable final BookmarkStore.Bookmark bookmark) {
        View content = getLayoutInflater().inflate(R.layout.dialog_bookmark, null);
        final com.google.android.material.textfield.TextInputEditText titleInput = content.findViewById(R.id.bookmarkTitleInput);
        final com.google.android.material.textfield.TextInputEditText urlInput = content.findViewById(R.id.bookmarkUrlInput);
        final com.google.android.material.textfield.TextInputLayout urlLayout = findTextInputLayout(urlInput);
        if (bookmark != null) {
            titleInput.setText(bookmark.title);
            urlInput.setText(bookmark.url);
        } else {
            Tab active = getActiveTab();
            if (active != null && !active.start && active.url != null
                    && (active.url.startsWith("http://") || active.url.startsWith("https://"))) {
                titleInput.setText(active.title == null ? "" : active.title);
                urlInput.setText(active.url);
            }
        }

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(bookmark == null ? R.string.new_bookmark : R.string.edit_bookmark)
                .setView(content)
                .setPositiveButton(R.string.save, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String url = normalizeBookmarkUrl(urlInput.getText() == null ? ""
                            : urlInput.getText().toString().trim());
                    String title = titleInput.getText() == null ? ""
                            : titleInput.getText().toString().trim();
                    if (url.isEmpty()) {
                        if (urlLayout != null) urlLayout.setError(getString(R.string.bookmark_required)); else urlInput.setError(getString(R.string.bookmark_required));
                        return;
                    } else if (urlLayout != null) {
                        urlLayout.setError(null);
                    }
                    if (title.isEmpty()) {
                        title = url;
                    }
                    try {
                        if (bookmark == null) {
                            bookmarkStore.add(title, url);
                        } else {
                            bookmarkStore.update(bookmark.id, title, url);
                        }
                        renderBookmarks();
                    } catch (Exception e) {
                        android.util.Log.e("MTBrowser", "Saving bookmark failed", e);
                        Toast.makeText(MainActivity.this,
                                R.string.bookmark_save_failed, Toast.LENGTH_LONG).show();
                    }
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private void confirmDeleteBookmark(@NonNull final BookmarkStore.Bookmark bookmark) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.delete_bookmark)
                .setMessage(getString(R.string.delete_bookmark_confirm, bookmark.title))
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    bookmarkStore.remove(bookmark.id);
                    renderBookmarks();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Long-press menu for a bookmark tile. Shows a Material bottom sheet. */
    private void showBookmarkOptions(@NonNull final BookmarkStore.Bookmark bookmark) {
        BottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(R.layout.bottom_sheet_bookmark_options, null);

        TextView title = content.findViewById(R.id.bsTitle);
        title.setText(bookmark.title);

        content.findViewById(R.id.bsEdit).setOnClickListener(v -> {
            dialog.dismiss();
            showBookmarkDialog(bookmark);
        });

        content.findViewById(R.id.bsDelete).setOnClickListener(v -> {
            dialog.dismiss();
            confirmDeleteBookmark(bookmark);
        });

        content.findViewById(R.id.bsCancel).setOnClickListener(v -> dialog.dismiss());

        dialog.setContentView(content);
        dialog.show();
    }

    /** Adds a scheme to bare hosts so "example.com" becomes a usable URL. */
    @NonNull
    private static String normalizeBookmarkUrl(@NonNull String input) {
        if (input.isEmpty()) {
            return "";
        }
        String lower = input.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return Uri.parse(input).getHost() == null ? "" : input;
        }
        if (input.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) {
            return ""; // javascript:, data:, file:, intent: etc. are not bookmarks
        }
        return "https://" + input;
    }

    private int iconFor(@NonNull String url) {
        String value = url.toLowerCase(Locale.ROOT);
        if (value.contains("facebook.")) {
            return R.drawable.ic_facebook;
        }
        if (value.contains("youtube.") || value.contains("youtu.be")) {
            return R.drawable.ic_youtube;
        }
        if (value.contains("instagram.")) {
            return R.drawable.ic_instagram;
        }
        return R.drawable.ic_globe;
    }

    /** Loads a URL in the active tab, leaving the start screen if it is visible. */
    private void loadInActiveTab(@NonNull String url) {
        Tab tab = getActiveTab();
        if (tab == null) {
            addTab(url, true);
            return;
        }
        // Opening from the home screen starts a fresh back-stack, so Back returns home.
        tab.clearHistoryPending = tab.start;
        tab.start = false;
        tab.url = url;
        tab.pageHost = extractDomain(url);
        startUrlBar.clearFocus();
        applyStartScreen(tab);
        tab.webView.onResume();
        if (isDnt()) {
            Map<String, String> headers = new HashMap<>();
            headers.put("DNT", "1");
            tab.webView.loadUrl(url, headers);
        } else {
            tab.webView.loadUrl(url);
        }
        tab.webView.requestFocus();
        urlBar.clearFocus();
        hideKeyboard();
    }

    /** Shows the centered start screen for the current tab. */
    private void showStartForActiveTab() {
        Tab tab = getActiveTab();
        if (tab == null) {
            addStartTab(true);
            return;
        }
        tab.start = true;
        tab.preview = null;
        tab.previewUnavailable = false;
        if (tab.webView != null) {
            tab.webView.onPause();
        }
        applyStartScreen(tab);
        startUrlBar.clearFocus();
        startUrlBar.setText("");
        urlBar.clearFocus();
        urlBar.setText("");
        hideKeyboard();
    }

    /**
     * Shows or hides the start screen and the active tab's WebView together.
     * The bottom navigation stays available on the start screen.
     */
    private void applyStartScreen(@Nullable Tab tab) {
        if (tab == null) {
            startScreen.setVisibility(View.GONE);
            if (bottomToolbar != null) {
                bottomToolbar.setVisibility(View.GONE);
            }
            updateBottomNavigationVisibility(false);
            updateFloatingMediaVisibility();
            if (browserTopBar != null) {
                browserTopBar.setVisibility(View.VISIBLE);
            }
            return;
        }
        boolean show = tab.start;
        // Same header + footer chrome on home and browsing (same size/style).
        if (bottomToolbar != null) {
            bottomToolbar.setVisibility(View.VISIBLE);
        }
        updatePageTitle();
        updateNavButtons();
        startScreen.setVisibility(show ? View.VISIBLE : View.GONE);
        if (browserTopBar != null) {
            // No top URL bar on home (home has its own search); footer stays.
            browserTopBar.setVisibility(show ? View.GONE : View.VISIBLE);
        }
        updateBottomNavigationVisibility(false);
        updateFloatingMediaVisibility();
        if (show) {
            setBottomNavActive(R.id.navHome);
            startScreen.bringToFront();
            tab.webView.setVisibility(View.GONE);
            rebuildTabStrip();
        } else {
            tab.webView.setVisibility(View.VISIBLE);
        }
    }

    @Nullable
    private Tab getActiveTab() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return null;
        }
        return tabs.get(activeTabIndex);
    }

    /**
     * Turns address-bar input into a URL, falling back to a search query.
     */
    private String toUrl(String input) {
        String value = input.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return value;
        }
        if (lower.startsWith("about:blank")) {
            return "about:blank";
        }
        // Any other explicit scheme typed in the bar is treated as a search,
        // never executed (javascript:/data:/file:/intent:).
        boolean hasScheme = value.matches("(?i)^[a-z][a-z0-9+.-]*:.*");
        if (!hasScheme && !value.contains(" ")) {
            String hostPart = value.split("[/?#]", 2)[0];
            String hostOnly = hostPart.contains(":")
                    ? hostPart.substring(0, hostPart.indexOf(':')) : hostPart;
            boolean local = hostOnly.equalsIgnoreCase("localhost")
                    || hostOnly.matches("\\d{1,3}(\\.\\d{1,3}){3}")
                    || hostOnly.endsWith(".local") || hostOnly.endsWith(".lan");
            if (local) {
                return "http://" + value;
            }
            if (hostOnly.contains(".") && isValidHost(hostOnly.toLowerCase(Locale.ROOT))) {
                return "https://" + value;
            }
        }
        int engine = getSharedPreferences(PREF_BROWSER_SETTINGS, MODE_PRIVATE)
                .getInt(KEY_SEARCH_ENGINE, DEFAULT_SEARCH_ENGINE);
        String searchUrl = engine == 1
                ? "https://www.google.com/search?q="
                : engine == 2 ? "https://www.bing.com/search?q=" : SEARCH_URL;
        try {
            return searchUrl + URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return searchUrl + value;
        }
    }

    /**
     * @return true when the URL was handled outside the WebView.
     */
    private boolean handleUri(Uri uri) {
        String scheme = uri.getScheme();
        if (scheme == null) {
            return false;
        }
        switch (scheme.toLowerCase(Locale.ROOT)) {
            case "http":
            case "https":
            case "about":
            case "data":
            case "blob":
                return false; // let the WebView handle these itself
            case "mtbrowser":
                if ("home".equals(uri.getHost())) {
                    showStartForActiveTab();
                }
                return true;
            case "intent":
                return openIntentUri(uri);
            case "tel":
            case "mailto":
            case "sms":
            case "smsto":
            case "geo":
            case "market":
                try {
                    Intent view = new Intent(Intent.ACTION_VIEW, uri);
                    view.addCategory(Intent.CATEGORY_BROWSABLE);
                    startActivity(view);
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
                }
                return true;
            default:
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
                return true;
        }
    }

    private boolean openIntentUri(Uri uri) {
        try {
            Intent intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
            // A web page must never choose a component, package, selector or
            // grant flags: strip everything that targets a specific app part.
            intent.setComponent(null);
            intent.setPackage(null);
            intent.setSelector(null);
            intent.removeCategory(Intent.CATEGORY_BROWSABLE);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setFlags(intent.getFlags()
                    & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            if (intent.getData() != null) {
                String dataScheme = intent.getData().getScheme();
                if (dataScheme != null && !dataScheme.equals("http")
                        && !dataScheme.equals("https")
                        && !dataScheme.equals("tel") && !dataScheme.equals("mailto")
                        && !dataScheme.equals("geo") && !dataScheme.equals("market")) {
                    throw new ActivityNotFoundException("blocked scheme");
                }
            }
            startActivity(intent);
        } catch (Exception e) {
            String fallback = null;
            try {
                fallback = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url");
            } catch (Exception ignored) {
            }
            if (fallback != null && (fallback.startsWith("https://")
                    || fallback.startsWith("http://"))) {
                loadInActiveTab(fallback);
            } else {
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            }
        }
        return true;
    }

    /**
     * Entry point for every download trigger (WebView download listener, link menu, image
     * save). On Android 9 and older the storage permission is requested first so the file
     * can land in the public Downloads folder.
     */
    private void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType) {
        enqueueDownload(url, userAgent, contentDisposition, mimeType, getActiveTab());
    }

    private void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType,
                                 @Nullable Tab originTab) {
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        // Resolve the cookie from the originating tab's profile now. Isolated private
        // tabs never consult the default profile's CookieManager, including after a
        // retry or process restart.
        boolean isolatedPrivate = originTab != null && originTab.incognito
                && originTab.incognitoProfile;
        boolean allowGlobalCookie = !isolatedPrivate;
        String cookie = url.startsWith("https://") ? resolveCookieForUrl(originTab, url) : null;
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingUrl = url;
            pendingUserAgent = userAgent;
            pendingContentDisposition = contentDisposition;
            pendingMimeType = mimeType;
            pendingReferer = originTab == null ? null : originTab.url;
            pendingDownloadCookie = cookie;
            pendingDownloadAllowGlobalCookie = allowGlobalCookie;
            requestPermissions(
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQUEST_WRITE_STORAGE);
            return;
        }
        enqueueDownloadNow(url, userAgent, contentDisposition, mimeType,
                originTab == null ? null : originTab.url, cookie, allowGlobalCookie);
    }

    private void enqueueDownloadNow(String url, String userAgent,
                                    String contentDisposition, String mimeType,
                                    @Nullable String referer, @Nullable String cookie,
                                    boolean allowGlobalCookie) {
        requestNotificationPermission();
        FastDownloadManager.Task task = null;
        try {
            // For isolated private tabs the already-resolved cookie is forced (even
            // when null/empty) and global fallback stays disabled. Normal tabs keep
            // the original allow-fallback behaviour so resume can restore the cookie.
            task = FastDownloadManager.get(this).startDownload(
                    url, userAgent, contentDisposition, mimeType, referer,
                    null, null, allowGlobalCookie ? null : cookie, allowGlobalCookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Fast download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(this, getString(R.string.download_started, task.fileName),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        enqueueSystemDownload(url, userAgent, contentDisposition, mimeType,
                cookie, allowGlobalCookie);
    }

    /** Engine failures fall back to the platform downloader. */
    private void enqueueSystemDownload(String url, String userAgent,
                                       String contentDisposition, String mimeType,
                                       @Nullable String cookie, boolean allowGlobalCookie) {
        try {
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            if (fileName == null || fileName.trim().isEmpty()) {
                fileName = "download";
            }
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            if (mimeType != null) {
                String cleanMime = mimeType.split(";", 2)[0].trim();
                if (cleanMime.contains("/") && !cleanMime.contains("*")) {
                    request.setMimeType(cleanMime);
                }
            }
            request.setTitle(fileName);
            request.setDescription(extractDomain(url));
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);

            if (userAgent != null) {
                request.addRequestHeader("User-Agent", userAgent);
            }
            if (url.startsWith("https://")) {
                String headerCookie = cookie;
                if ((headerCookie == null || headerCookie.isEmpty()) && allowGlobalCookie) {
                    try {
                        headerCookie = CookieManager.getInstance().getCookie(url);
                    } catch (Exception ignored) {
                    }
                }
                if (headerCookie != null && !headerCookie.isEmpty()) {
                    request.addRequestHeader("Cookie", headerCookie);
                }
            }
            if (isDnt()) {
                request.addRequestHeader("DNT", "1");
            }

            DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(this,
                        getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
        }
    }

    /** Android 13+ hides the progress notification without this runtime permission. */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (browserPrefs != null
                && browserPrefs.getBoolean("notif_perm_asked", false)
                && !shouldShowRequestPermissionRationale(
                        Manifest.permission.POST_NOTIFICATIONS)) {
            return; // permanently denied: do not nag on every download
        }
        if (browserPrefs != null) {
            browserPrefs.edit().putBoolean("notif_perm_asked", true).apply();
        }
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQUEST_NOTIFICATIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_WEB_PERMISSION) {
            if (pendingWebPermission != null) {
                boolean ok = grantResults.length > 0;
                for (int r : grantResults) {
                    ok &= r == PackageManager.PERMISSION_GRANTED;
                }
                if (ok) {
                    pendingWebPermission.grant(pendingWebResources);
                } else {
                    pendingWebPermission.deny();
                }
            }
            pendingWebPermission = null;
            pendingWebResources = null;
            return;
        }
        if (requestCode == REQUEST_WEB_GEO) {
            if (pendingGeoCallback != null) {
                boolean ok = grantResults.length > 0
                        && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                pendingGeoCallback.invoke(pendingGeoOrigin, ok, false);
            }
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
            return;
        }
        if (requestCode == REQUEST_NOTIFICATIONS) {
            // Only affects the progress notification; downloads continue either way.
            return;
        }
        if (requestCode != REQUEST_WRITE_STORAGE) {
            return;
        }
        boolean storageGranted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingUrl != null) {
            if (storageGranted) {
                enqueueDownloadNow(pendingUrl, pendingUserAgent,
                        pendingContentDisposition, pendingMimeType, pendingReferer,
                        pendingDownloadCookie, pendingDownloadAllowGlobalCookie);
            } else {
                Toast.makeText(this, R.string.download_storage_denied,
                        Toast.LENGTH_LONG).show();
            }
            pendingUrl = null;
            pendingUserAgent = null;
            pendingContentDisposition = null;
            pendingMimeType = null;
            pendingReferer = null;
            pendingDownloadCookie = null;
            pendingDownloadAllowGlobalCookie = true;
        }
        if (pendingMediaDownload != null) {
            MediaItem pending = pendingMediaDownload;
            pendingMediaDownload = null;
            if (storageGranted) {
                startMediaDownload(pending, null);
            } else {
                Toast.makeText(this, R.string.download_storage_denied,
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Short, readable site name for dialog titles. */
    @NonNull
    private String hostLabel(@Nullable String url) {
        try {
            String host = Uri.parse(url).getHost();
            if (host != null && !host.isEmpty()) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Exception ignored) {
            // Fall through.
        }
        return getString(R.string.app_name);
    }

    /** Camera / microphone / DRM requests from a web page, like Chrome's site permission prompt. */
    private void handleWebPermission(@NonNull final PermissionRequest request) {
        Tab active = getActiveTab();
        String originHost = request.getOrigin() == null ? ""
                : extractDomain(request.getOrigin().toString());
        if (active == null || active.start || !originHost.equals(extractDomain(active.url))) {
            request.deny();
            return;
        }
        if (pendingWebPermission != null) {
            pendingWebPermission.deny();
            pendingWebPermission = null;
            pendingWebResources = null;
        }
        List<String> silent = new ArrayList<>();
        final List<String> ask = new ArrayList<>();
        StringBuilder what = new StringBuilder();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                silent.add(r);
            } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) {
                ask.add(r);
                what.append(what.length() > 0 ? " & " : "").append("camera");
            } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                ask.add(r);
                what.append(what.length() > 0 ? " & " : "").append("microphone");
            }
        }
        if (ask.isEmpty()) {
            if (silent.isEmpty()) {
                request.deny();
            } else {
                request.grant(silent.toArray(new String[0]));
            }
            return;
        }
        if (isFinishing()) {
            request.deny();
            return;
        }
        final List<String> allowed = new ArrayList<>(silent);
        new AlertDialog.Builder(this)
                .setTitle(hostLabel(request.getOrigin().toString()))
                .setMessage(getString(R.string.site_permission_message, what.toString()))
                .setPositiveButton(R.string.allow, (d, w) -> {
                    allowed.addAll(ask);
                    List<String> needed = new ArrayList<>();
                    for (String r : ask) {
                        String perm = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                                ? Manifest.permission.CAMERA : Manifest.permission.RECORD_AUDIO;
                        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                            needed.add(perm);
                        }
                    }
                    if (needed.isEmpty()) {
                        request.grant(allowed.toArray(new String[0]));
                    } else {
                        pendingWebPermission = request;
                        pendingWebResources = allowed.toArray(new String[0]);
                        requestPermissions(needed.toArray(new String[0]), REQUEST_WEB_PERMISSION);
                    }
                })
                .setNegativeButton(R.string.block, (d, w) -> request.deny())
                .setOnCancelListener(d -> request.deny())
                .show();
    }

    /** Location request from a web page. */
    private void handleGeolocationPrompt(@NonNull final String origin,
                                         @NonNull final GeolocationPermissions.Callback callback) {
        Tab active = getActiveTab();
        if (active == null || active.start
                || !extractDomain(origin).equals(extractDomain(active.url))) {
            callback.invoke(origin, false, false);
            return;
        }
        if (pendingGeoCallback != null) {
            pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
        if (isFinishing()) {
            callback.invoke(origin, false, false);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(hostLabel(origin))
                .setMessage(R.string.site_location_message)
                .setPositiveButton(R.string.allow, (d, w) -> {
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED) {
                        callback.invoke(origin, true, false);
                    } else {
                        pendingGeoCallback = callback;
                        pendingGeoOrigin = origin;
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION},
                                REQUEST_WEB_GEO);
                    }
                })
                .setNegativeButton(R.string.block, (d, w) -> callback.invoke(origin, false, false))
                .setOnCancelListener(d -> callback.invoke(origin, false, false))
                .show();
    }

    private void showProgress() {
        progressBar.setVisibility(View.VISIBLE);
    }

    private void hideProgress() {
        progressBar.setVisibility(View.GONE);
        progressBar.setProgress(0);
    }

    private void showErrorPage(@NonNull WebView view, @NonNull String url, @NonNull String message) {
        if (view != webView || url == null) return;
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
                + escapeHtml(getString(R.string.retry)) + "</button></a>"
                + "<a href='mtbrowser://home'><button class='secondary'>"
                + escapeHtml(getString(R.string.home)) + "</button></a>"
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
    private String getErrorMessage(int errorCode) {
        switch (errorCode) {
            case WebViewClient.ERROR_HOST_LOOKUP:
            case WebViewClient.ERROR_CONNECT:
            case WebViewClient.ERROR_TIMEOUT:
            case WebViewClient.ERROR_IO:
                return getString(R.string.error_no_internet);
            case WebViewClient.ERROR_FAILED_SSL_HANDSHAKE:
                return getString(R.string.error_ssl);
            case WebViewClient.ERROR_AUTHENTICATION:
            case WebViewClient.ERROR_PROXY_AUTHENTICATION:
                return getString(R.string.error_client);
            case WebViewClient.ERROR_TOO_MANY_REQUESTS:
                return getString(R.string.error_server);
            default:
                return getString(R.string.error_unknown);
        }
    }

    private void updateUrlBar(String url) {
        updatePageTitle();
        updateNavButtons();
        if (url == null || url.isEmpty() || urlBar.hasFocus()) {
            return;
        }
        urlBar.setText(url);
        urlBar.setSelection(0);
    }

    private void onGoClicked() {
        Tab tab = getActiveTab();
        boolean browsing = tab != null && !tab.start && webView != null;
        if (!browsing && !urlBar.hasFocus()) {
            return; // refresh button on home screen
        }
        if (browsing && !urlBar.hasFocus()) {
            int progress = webView.getProgress();
            if (progress > 0 && progress < 100) {
                webView.stopLoading();
                hideProgress();
                updateGoButton();
            } else {
                webView.reload();
            }
            return;
        }
        navigateFromBar();
    }

    private void updateGoButton() {
        if (btnGo == null) {
            return;
        }
        Tab tab = getActiveTab();
        boolean browsing = tab != null && !tab.start && webView != null;
        int progress = webView == null ? 100 : webView.getProgress();
        if (browsing && !urlBar.hasFocus() && progress > 0 && progress < 100) {
            btnGo.setImageResource(R.drawable.ic_close);
            btnGo.setContentDescription(getString(R.string.stop_loading));
        } else if (browsing && !urlBar.hasFocus()) {
            btnGo.setImageResource(R.drawable.ic_reload);
            btnGo.setContentDescription(getString(R.string.reload));
        } else {
            btnGo.setImageResource(R.drawable.ic_go);
            btnGo.setContentDescription(getString(R.string.go));
        }
    }

    // ------------------------------------------------------------------
    // Cookies, private tabs, and floating media button
    // ------------------------------------------------------------------

    private boolean isAcceptCookies() {
        return browserPrefs == null || browserPrefs.getBoolean(KEY_ACCEPT_COOKIES, true);
    }

    private boolean isThirdPartyCookies() {
        return browserPrefs == null || browserPrefs.getBoolean(KEY_THIRD_PARTY_COOKIES, true);
    }

    private boolean isDnt() {
        return browserPrefs != null && browserPrefs.getBoolean(KEY_DNT, false);
    }

    private boolean isClearCookiesOnExit() {
        return browserPrefs != null && browserPrefs.getBoolean(KEY_CLEAR_COOKIES_ON_EXIT, false);
    }

    private boolean isFloatingMediaEnabled() {
        return browserPrefs == null || browserPrefs.getBoolean(KEY_FLOATING_MEDIA, true);
    }

    /**
     * Applies cookie settings for a freshly created WebView. Private WebViews that are
     * bound to the isolated profile use that profile's own CookieManager; normal
     * WebViews (and the legacy non-profile fallback) use the default manager.
     */
    private void configureCookiesForNewWebView(@NonNull WebView wv, boolean incognito) {
        try {
            CookieManager manager = CookieManager.getInstance();
            if (incognito) {
                Profile profile = IncognitoProfile.profileOf(wv);
                if (profile != null) {
                    incognitoProfile = profile;
                    manager = profile.getCookieManager();
                }
            }
            manager.setAcceptCookie(isAcceptCookies());
            manager.setAcceptThirdPartyCookies(wv, !incognito && isThirdPartyCookies());
        } catch (Exception ignored) {
        }
    }

    /** Cookie lookup scoped to the tab's WebKit profile; default manager for normal tabs. */
    @Nullable
    private String resolveCookieForUrl(@Nullable Tab tab, @Nullable String url) {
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

    /** Profile backing an isolated private tab, or null for normal/fallback tabs. */
    @Nullable
    private Profile profileForTab(@Nullable Tab tab) {
        if (tab == null || !tab.incognito || !tab.incognitoProfile) {
            return null;
        }
        if (tab.webView != null) {
            Profile live = IncognitoProfile.profileOf(tab.webView);
            if (live != null) {
                incognitoProfile = live;
                return live;
            }
        }
        return activeIncognitoProfile();
    }

    /** Returns the private profile already resident in this process, if any. */
    @Nullable
    private Profile activeIncognitoProfile() {
        if (incognitoProfile != null) {
            return incognitoProfile;
        }
        incognitoProfile = IncognitoProfile.getLoadedProfile();
        return incognitoProfile;
    }

    /** CookieManager scoped to the tab's profile (default manager for normal tabs). */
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

    private void clearIncognitoProfileData() {
        Profile profile = activeIncognitoProfile();
        if (profile != null) {
            IncognitoProfile.clearData(profile);
        }
    }

    private void applyCookieSettings() {
        if (browserPrefs == null) {
            return;
        }
        try {
            boolean accept = isAcceptCookies();
            CookieManager normal = CookieManager.getInstance();
            normal.setAcceptCookie(accept);
            for (Tab tab : tabs) {
                if (tab.webView == null) {
                    continue;
                }
                CookieManager manager = cookieManagerForTab(tab);
                if (manager != normal) {
                    manager.setAcceptCookie(accept);
                }
                manager.setAcceptThirdPartyCookies(tab.webView,
                        !tab.incognito && isThirdPartyCookies());
            }
        } catch (Exception ignored) {
        }
    }

    private void updateCookieSummary(@Nullable TextView summary) {
        if (summary == null) {
            return;
        }
        String url = webView == null ? null : webView.getUrl();
        if (url == null || url.isEmpty()) {
            summary.setText(R.string.no_site_loaded);
            return;
        }
        String host = extractDomain(url);
        if (host.isEmpty()) {
            host = url;
        }
        String cookie = cookieManagerForTab(getActiveTab()).getCookie(url);
        int count = cookie == null || cookie.trim().isEmpty()
                ? 0 : cookie.split(";").length;
        summary.setText(getString(R.string.cookie_summary, count, host));
    }

    private void showSiteCookiesDialog() {
        final Tab originTab = getActiveTab();
        String url = webView == null ? null : webView.getUrl();
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, R.string.no_site_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        String cookie = cookieManagerForTab(originTab).getCookie(url);
        if (cookie == null || cookie.trim().isEmpty()) {
            Toast.makeText(this, R.string.no_site_cookies, Toast.LENGTH_SHORT).show();
            return;
        }
        String host = extractDomain(url);
        if (host.isEmpty()) {
            host = url;
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.site_cookies_title, host))
                .setMessage(maskCookies(cookie))
                .setPositiveButton(R.string.clear, (dialog, which) -> {
                    clearCookiesForUrl(url, originTab);
                    Toast.makeText(this, R.string.site_cookies_cleared,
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
                        String host = Uri.parse(url).getHost();
                        String[] paths = {"/", Uri.parse(url).getPath()};
                        for (String path : paths) {
                            if (path == null || path.isEmpty()) continue;
                            manager.setCookie(url, name + "=; Max-Age=0; path=" + path);
                            if (host != null) {
                                manager.setCookie(url, name + "=; Max-Age=0; path=" + path
                                        + "; domain=" + host);
                                manager.setCookie(url, name + "=; Max-Age=0; path=" + path
                                        + "; domain=." + host);
                            }
                        }
                    }
                }
            }
            manager.flush();
        } catch (Exception ignored) {
        }
    }

    private void clearSiteDataFor(@Nullable String url) {
        // CookieManager is process-global: wiping cookies here would log the
        // same site out in normal tabs too, so only origin storage is cleared.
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

    private void updateIncognitoChip() {
        if (incognitoChip == null) {
            return;
        }
        Tab tab = getActiveTab();
        incognitoChip.setVisibility(tab != null && tab.incognito
                ? View.VISIBLE : View.GONE);
    }

    private void addPrivateTab() {
        if (tabs.size() >= MAX_TABS) {
            Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show();
            return;
        }
        // Creates the WebView directly on the isolated private profile (when supported)
        // before any settings/client/setup calls.
        Tab tab = addStartTab(true, true);
        if (tab == null) {
            return;
        }
        selectTab(tabs.indexOf(tab));
        updateIncognitoChip();
        Toast.makeText(this, R.string.private_tab_created, Toast.LENGTH_LONG).show();
    }

    private void setupFloatingMediaButton() {
        if (floatingMedia == null) {
            return;
        }
        updateFloatingMediaVisibility();
        floatingMedia.post(this::restoreFloatingPosition);
        floatingMedia.setOnClickListener(v -> showMediaListDialog());
        floatingMedia.setOnLongClickListener(v -> {
            resetFloatingPosition();
            Toast.makeText(this, R.string.floating_media_reset, Toast.LENGTH_SHORT).show();
            return true;
        });
        floatingMedia.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.postDelayed(() -> {
                        if (!floatingMoved && v.isPressed()) {
                            v.performLongClick();
                        }
                    }, 550);
                    floatingDownRawX = event.getRawX();
                    floatingDownRawY = event.getRawY();
                    floatingStartX = v.getX();
                    floatingStartY = v.getY();
                    floatingMoved = false;
                    v.setPressed(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - floatingDownRawX;
                    float dy = event.getRawY() - floatingDownRawY;
                    if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) {
                        floatingMoved = true;
                    }
                    if (v.getParent() instanceof View) {
                        View parent = (View) v.getParent();
                        float maxX = Math.max(0, parent.getWidth() - v.getWidth());
                        float maxY = Math.max(0, parent.getHeight() - v.getHeight());
                        v.setX(Math.max(0, Math.min(floatingStartX + dx, maxX)));
                        v.setY(Math.max(0, Math.min(floatingStartY + dy, maxY)));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    if (floatingMoved) {
                        saveFloatingPosition();
                    } else {
                        v.performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    return true;
                default:
                    return false;
            }
        });
    }

    private void updateFloatingMediaVisibility() {
        if (floatingMedia == null) {
            return;
        }
        Tab tab = getActiveTab();
        boolean show = isFloatingMediaEnabled() && tab != null && !tab.start;
        floatingMedia.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            floatingMedia.bringToFront();
            // Position may have been computed while the button was GONE
            // (width 0), leaving it off the right/bottom edge. Re-check
            // after layout and pull it back on screen if needed.
            floatingMedia.post(this::ensureFloatingPositionOnScreen);
        }
    }

    private void updateFloatingMediaBadge(int count) {
        if (floatingMediaBadge == null) {
            return;
        }
        if (count > 0) {
            floatingMediaBadge.setVisibility(View.VISIBLE);
            floatingMediaBadge.setText(count > 9 ? "9+" : String.valueOf(count));
            if (floatingMedia != null && count > lastMediaBadgeCount) {
                floatingMedia.animate().scaleX(1.08f).scaleY(1.08f)
                        .setDuration(120)
                        .withEndAction(() -> floatingMedia.animate()
                                .scaleX(1f).scaleY(1f).setDuration(140).start())
                        .start();
            }
        } else {
            floatingMediaBadge.setVisibility(View.GONE);
        }
        lastMediaBadgeCount = count;
    }

    /** Pulls the floating button back on screen if its position is off-edge. */
    private void ensureFloatingPositionOnScreen() {
        if (floatingMedia == null || floatingMedia.getVisibility() != View.VISIBLE
                || !(floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0
                || floatingMedia.getWidth() == 0 || floatingMedia.getHeight() == 0) {
            floatingMedia.postDelayed(this::ensureFloatingPositionOnScreen, 50);
            return;
        }
        float maxX = parent.getWidth() - floatingMedia.getWidth();
        float maxY = parent.getHeight() - floatingMedia.getHeight();
        if (floatingMedia.getX() < 0 || floatingMedia.getY() < 0
                || floatingMedia.getX() > maxX || floatingMedia.getY() > maxY) {
            floatingRestoreRetries = 0;
            restoreFloatingPosition();
        }
    }

    private void restoreFloatingPosition() {
        if (floatingMedia == null || !(floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0
                || floatingMedia.getWidth() == 0 || floatingMedia.getHeight() == 0) {
            // Not laid out yet (e.g. still GONE on the start screen).
            // Computing x/y now would use width 0 and park the button
            // off-screen; ensureFloatingPositionOnScreen retries on show.
            if (floatingRestoreRetries++ < 20) {
                floatingMedia.postDelayed(this::restoreFloatingPosition, 50);
            }
            return;
        }
        floatingRestoreRetries = 0;
        float x;
        float y;
        if (browserPrefs != null && browserPrefs.contains(KEY_FLOATING_MEDIA_X)) {
            x = browserPrefs.getFloat(KEY_FLOATING_MEDIA_X, 0.85f) * parent.getWidth();
            y = browserPrefs.getFloat(KEY_FLOATING_MEDIA_Y, 0.80f) * parent.getHeight();
        } else {
            x = parent.getWidth() - floatingMedia.getWidth() - dp(16);
            y = parent.getHeight() - floatingMedia.getHeight() - dp(88);
        }
        x = Math.max(0, Math.min(x, parent.getWidth() - floatingMedia.getWidth()));
        y = Math.max(0, Math.min(y, parent.getHeight() - floatingMedia.getHeight()));
        floatingMedia.setX(x);
        floatingMedia.setY(y);
    }

    private void saveFloatingPosition() {
        if (floatingMedia == null || browserPrefs == null
                || !(floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0) {
            return;
        }
        browserPrefs.edit()
                .putFloat(KEY_FLOATING_MEDIA_X, floatingMedia.getX() / parent.getWidth())
                .putFloat(KEY_FLOATING_MEDIA_Y, floatingMedia.getY() / parent.getHeight())
                .apply();
    }

    private void resetFloatingPosition() {
        if (browserPrefs != null) {
            browserPrefs.edit()
                    .remove(KEY_FLOATING_MEDIA_X)
                    .remove(KEY_FLOATING_MEDIA_Y)
                    .apply();
        }
        restoreFloatingPosition();
    }

    private void updateDownloadConnectionsSummary(@Nullable TextView summary) {
        if (summary == null) {
            return;
        }
        summary.setText(getString(R.string.download_connections_summary,
                FastDownloadManager.get(this).getConnections()));
    }

    private void showDownloadConnectionsDialog(@Nullable TextView summary) {
        final int[] values = {4, 8, 12, 16};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = getString(R.string.connections_option, values[i]);
        }
        int current = FastDownloadManager.get(this).getConnections();
        int selected = 1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) {
                selected = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_connections)
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    FastDownloadManager.get(this).setConnections(values[which]);
                    updateDownloadConnectionsSummary(summary);
                    dialog.dismiss();
                    Toast.makeText(this,
                            getString(R.string.connections_updated, values[which]),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private boolean handleLongPress(@NonNull WebView view) {
        WebView.HitTestResult result = view.getHitTestResult();
        if (result == null) {
            return false;
        }
        int type = result.getType();
        String extra = result.getExtra();
        if (extra == null || extra.isEmpty()) {
            return false;
        }
        boolean link = type == WebView.HitTestResult.SRC_ANCHOR_TYPE
                || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                || type == WebView.HitTestResult.ANCHOR_TYPE;
        boolean image = type == WebView.HitTestResult.IMAGE_TYPE
                || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE;
        if ((!link && !image)
                || (!extra.startsWith("http://") && !extra.startsWith("https://"))) {
            return false;
        }
        showLinkMenu(extra, image);
        return true;
    }

    private void showLinkMenu(@NonNull final String url, final boolean image) {
        List<String> options = new ArrayList<>();
        options.add(getString(R.string.open_in_new_tab));
        options.add(getString(R.string.open_in_current_tab));
        options.add(getString(R.string.copy_link));
        options.add(getString(R.string.share_link));
        options.add(image ? getString(R.string.save_image) : getString(R.string.download_link));

        new AlertDialog.Builder(this)
                .setTitle(extractDomain(url).isEmpty()
                        ? getString(R.string.link_options) : extractDomain(url))
                .setItems(options.toArray(new String[0]), (dialog, which) -> {
                    switch (which) {
                        case 0:
                            if (addTab(url, true) == null) {
                                Toast.makeText(this, R.string.tab_limit,
                                        Toast.LENGTH_SHORT).show();
                            }
                            break;
                        case 1:
                            loadInActiveTab(url);
                            break;
                        case 2:
                            copyToClipboard(url);
                            break;
                        case 3:
                            shareText(url);
                            break;
                        default:
                            String userAgent = webView == null ? null
                                    : webView.getSettings().getUserAgentString();
                            enqueueDownload(url, userAgent, null,
                                    image ? "image/*" : null);
                            break;
                    }
                })
                .show();
    }

    private void shareText(@NonNull String text) {
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(share, getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

    private void showKeyboard(@NonNull View view) {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null) {
            return;
        }
        View focus = getCurrentFocus();
        if (focus == null) {
            focus = urlBar;
        }
        imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    private void exitFullscreen() {
        if (fullscreenView == null) {
            return;
        }
        fullscreenContainer.removeView(fullscreenView);
        fullscreenContainer.setVisibility(View.GONE);
        browserRoot.setVisibility(View.VISIBLE);
        updateFloatingMediaVisibility();
        if (floatingMedia != null) {
            floatingMedia.bringToFront();
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.show(WindowInsetsCompat.Type.systemBars());

        WebChromeClient.CustomViewCallback callback = fullscreenCallback;
        fullscreenView = null;
        fullscreenCallback = null;
        if (callback != null) {
            callback.onCustomViewHidden();
        }
    }

    @Nullable
    private String getInitialUrl() {
        Intent intent = getIntent();
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            String scheme = intent.getData().getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                return intent.getData().toString();
            }
        }
        return null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            String scheme = intent.getData().getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return;
            }
            if (addTab(intent.getData().toString(), true) == null) {
                loadInActiveTab(intent.getData().toString());
            }
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        // Private tabs are never persisted. WebView state bundles are large,
        // so only the active tab keeps one; others restore by URL lazily.
        java.util.List<Tab> savable = new ArrayList<>();
        for (Tab tab : tabs) {
            if (!tab.incognito) {
                savable.add(tab);
            }
        }
        Tab active = getActiveTab();
        outState.putInt("tabCount", savable.size());
        outState.putInt("activeTab", Math.max(0, savable.indexOf(active)));
        for (int i = 0; i < savable.size(); i++) {
            Tab tab = savable.get(i);
            if (tab == active && !tab.start) {
                Bundle webState = new Bundle();
                tab.webView.saveState(webState);
                outState.putBundle("tabState" + i, webState);
            }
            outState.putString("tabUrl" + i, tab.start ? "" : tab.url);
            outState.putString("tabTitle" + i, tab.title);
            outState.putBoolean("tabStart" + i, tab.start);
            outState.putBoolean("tabDesktop" + i, tab.desktopSite);
        }
        super.onSaveInstanceState(outState);
    }

    private boolean restoreTabs(@Nullable Bundle state) {
        if (state == null) {
            return false;
        }
        int count = Math.min(state.getInt("tabCount", 0), MAX_TABS);
        if (count <= 0) {
            return false;
        }
        int active = Math.max(0, Math.min(state.getInt("activeTab", 0), count - 1));
        for (int i = 0; i < count; i++) {
            String url = state.getString("tabUrl" + i, "");
            String title = state.getString("tabTitle" + i, getString(R.string.new_tab));
            boolean start = state.getBoolean("tabStart" + i, url == null || url.isEmpty());
            boolean desktop = state.getBoolean("tabDesktop" + i, false);
            Bundle webState = state.getBundle("tabState" + i);

            WebView wv = createWebView(false);
            Tab tab = new Tab(wv);
            tab.url = url == null ? "" : url;
            tab.pageHost = extractDomain(tab.url);
            tab.title = title;
            tab.start = start;
            tab.sniffer = createSniffer(tab);
            tabs.add(tab);
            installScriptlets(tab);
            webContainer.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            wv.setVisibility(View.GONE);
            if (desktop) {
                tab.desktopSite = true;
                tab.mobileUserAgent = wv.getSettings().getUserAgentString();
                wv.getSettings().setUserAgentString(DESKTOP_USER_AGENT);
            }
            if (!start && !tab.url.isEmpty()) {
                if (i == active) {
                    boolean restored = webState != null && wv.restoreState(webState) != null;
                    if (!restored) {
                        wv.loadUrl(tab.url);
                    }
                } else {
                    tab.pendingUrl = tab.url; // lazy: loads on first select
                }
            }
        }
        rebuildTabStrip();
        selectTab(active);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
    }

    /** Flushes both the normal and (if loaded) isolated private cookie store. */
    private void flushCookies() {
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

    @Override
    protected void onPause() {
        for (Tab tab : tabs) {
            if (tab.webView != null) {
                tab.webView.onPause();
            }
        }
        flushCookies();
        super.onPause();
    }

    /** Keeps status/navigation bar icons readable in both light and dark themes. */
    private void updateSystemBarAppearance() {
        int nightMode = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        boolean lightBars = nightMode != Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(lightBars);
        controller.setAppearanceLightNavigationBars(lightBars);
    }

    /**
     * Applies size-dependent spacing that XML qualifiers cannot provide here because the
     * activity handles orientation and screen-size changes itself without re-inflating.
     */
    private void applyResponsiveLayout() {
        Configuration cfg = getResources().getConfiguration();
        int widthDp = cfg.screenWidthDp;
        boolean shortScreen = cfg.screenHeightDp > 0 && cfg.screenHeightDp < 480;
        boolean landscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;

        // Center and cap the home content at 600dp on tablets and wide windows.
        final int maxContentDp = 600;
        int sideDp = 16;
        if (widthDp > maxContentDp) {
            sideDp = Math.max(16, (widthDp - maxContentDp) / 2);
        }
        View startContent = findViewById(R.id.startContent);
        if (startContent != null) {
            startContent.setPadding(dp(sideDp), startContent.getPaddingTop(),
                    dp(sideDp), startContent.getPaddingBottom());
        }

        // The logo header is the only part we drop on very short landscape screens.
        View homeHero = findViewById(R.id.homeHero);
        if (homeHero != null) {
            homeHero.setVisibility(shortScreen && landscape ? View.GONE : View.VISIBLE);
        }

        // Compact bottom navigation on short screens.
        if (bottomNavigation != null) {
            ViewGroup.LayoutParams lp = bottomNavigation.getLayoutParams();
            if (lp != null) {
                int targetHeight = getResources().getDimensionPixelSize(shortScreen
                        ? R.dimen.bottom_nav_height_compact
                        : R.dimen.bottom_nav_height);
                if (lp.height != targetHeight) {
                    lp.height = targetHeight;
                    bottomNavigation.setLayoutParams(lp);
                }
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateSystemBarAppearance();
        applyResponsiveLayout();
        // Keep the floating button on-screen after a rotation or resize.
        if (floatingMedia != null) {
            floatingMedia.post(this::restoreFloatingPosition);
        }
        // Re-render bookmark grid on orientation/size change
        Tab activeTab = getActiveTab();
        if (activeTab != null && activeTab.start) {
            renderBookmarks();
        }
        if (tabOverviewGrid != null && tabSwitcherDialog != null
                && tabSwitcherDialog.isShowing()) {
            if (tabOverviewGrid.getLayoutManager() instanceof GridLayoutManager) {
                ((GridLayoutManager) tabOverviewGrid.getLayoutManager())
                        .setSpanCount(calculateTabGridSpanCount());
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (fullscreenView != null) {
            exitFullscreen();
        }
        if (pendingWebPermission != null) {
            pendingWebPermission.deny();
            pendingWebPermission = null;
            pendingWebResources = null;
        }
        if (pendingGeoCallback != null) {
            pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
        if (fileChooserCallback != null) {
            fileChooserCallback.onReceiveValue(null);
            fileChooserCallback = null;
        }
        if (tabActionSheet != null) {
            tabActionSheet.dismiss();
            tabActionSheet = null;
        }
        if (tabSwitcherDialog != null) {
            tabSwitcherDialog.dismiss();
            tabSwitcherDialog = null;
        }
        if (isClearCookiesOnExit() && isFinishing()) {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
        }
        dismissUrlSuggestions();
        if (historyStore != null) {
            historyStore.shutdown();
        }
        backupExecutor.shutdown();
        if (faviconLoader != null) {
            faviconLoader.shutdown();
        }
        if (adBlocker != null) {
            adBlocker.shutdown();
        }
        FastDownloadManager.get(this).removeListener(mediaDownloadListener);
        mediaDownloadRows.clear();
        for (Tab tab : new ArrayList<>(tabs)) {
            releaseTab(tab);
        }
        tabs.clear();
        activeTabIndex = -1;
        webView = null;
        mediaSniffer = null;
        super.onDestroy();
    }
}