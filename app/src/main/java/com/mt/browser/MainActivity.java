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

    static final String DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    static final int MAX_TABS = 20;

    WebView webView; // Currently active tab's WebView.

    // Runtime permission prompts, file upload chooser and notification permission.
    final PermissionManager permissionManager = new PermissionManager(this);
    final WebViewFactory webViewFactory = new WebViewFactory(this);
    final TabManager tabManager = new TabManager(this);
    final BrowserController browserController = new BrowserController(this);
    /** Optional loopback HTTP proxy engine (process-scoped; no VPN). */
    private static LocalProxyEngine localProxyEngine;
    private final ActivityResultLauncher<Intent> fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> permissionManager.onFileChooserResult(result));

    EditText urlBar;
    ProgressBar progressBar;
    ImageButton btnGo;
    ImageButton btnBookmark;
    View floatingMedia;
    View incognitoChip;
    View stealthChip;
    final BrowserSettings browserSettings = new BrowserSettings(this);
    final MenuController menuController = new MenuController(this);
    final SettingsExtras settingsExtras = new SettingsExtras(this);
    final UserscriptManagerController userscriptManager =
            new UserscriptManagerController(this);
    // Phase 0 extracted controllers. Constructors only store the host reference;
    // no Context/SharedPreferences access before attachBaseContext (see ARCHITECTURE.md).
    final ChromeController chromeController = new ChromeController(this);
    final HomeController homeController = new HomeController(this);
    final BackupController backupController = new BackupController(this);
    final CookieController cookieController = new CookieController(this);
    final SiteDataController siteDataController = new SiteDataController(this);
    final ProfileController profileController = new ProfileController(this);
    final PrivacyDashboardController privacyDashboard =
            new PrivacyDashboardController(this);
    final TranslateController translateController = new TranslateController(this);
    final WebAppController webAppController = new WebAppController(this);
    final FloatingButtonController floatingButtonController = new FloatingButtonController(this);
    final ErrorPageController errorPageController = new ErrorPageController(this);
    final LinkMenuController linkMenuController = new LinkMenuController(this);
    final UiHelpers uiHelpers = new UiHelpers(this);
    AdBlocker adBlocker;
    MediaSniffer mediaSniffer;
    /** Cached private WebKit profile once the provider has created it in this process. */
    Profile incognitoProfile;

    FrameLayout webContainer;
    View browserTopBar;
    LinearLayout btnTabs;
    View startScreen;
    View bottomNavigation;
    View bottomToolbar;
    TextView pageTitle;
    ImageButton btnBack;
    ImageButton btnForward;
    ImageButton btnShield;
    TextView shieldBadge;
    EditText startUrlBar;
    BookmarkStore bookmarkStore;
    FaviconLoader faviconLoader;
    HistoryStore historyStore;

    // Modern tab overview switcher.


    final ActivityResultLauncher<String> backupExportLauncher =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"),
                    uri -> backupController.onExportResult(uri));

    final ActivityResultLauncher<String[]> backupImportLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                    uri -> backupController.onImportResult(uri));

    final ActivityResultLauncher<String[]> userscriptImportLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                    uri -> userscriptManager.onImportResult(uri));

    final ActivityResultLauncher<String> userscriptExportLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.CreateDocument("application/octet-stream"),
                    uri -> userscriptManager.onExportResult(uri));

    private final ActivityResultLauncher<Intent> downloadsLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() == DownloadActivity.RESULT_HOME) {
                            browserController.showStartForActiveTab();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_TABS) {
                            tabManager.showTabsDialog();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_MENU) {
                            menuController.showMainMenu();
                        } else if (getActiveTab() == null || getActiveTab().start) {
                            setBottomNavActive(R.id.navHome);
                        }
                    });

    private final ActivityResultLauncher<String[]> wallpaperLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) {
                    return;
                }
                new Thread(() -> {
                    try {
                        java.io.File out = new java.io.File(getFilesDir(), "home_wallpaper.jpg");
                        android.graphics.BitmapFactory.Options bounds =
                                new android.graphics.BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                            android.graphics.BitmapFactory.decodeStream(in, null, bounds);
                        }
                        int sample = 1;
                        while (bounds.outWidth / sample > 1440
                                || bounds.outHeight / sample > 2560) {
                            sample *= 2;
                        }
                        android.graphics.BitmapFactory.Options options =
                                new android.graphics.BitmapFactory.Options();
                        options.inSampleSize = sample;
                        android.graphics.Bitmap bitmap;
                        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                            bitmap = android.graphics.BitmapFactory.decodeStream(in, null, options);
                        }
                        if (bitmap == null) {
                            return;
                        }
                        try (java.io.OutputStream stream =
                                     new java.io.FileOutputStream(out)) {
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream);
                        }
                        bitmap.recycle();
                        runOnUiThread(() -> {
                            browserSettings.setHomeWallpaper(out.getAbsolutePath());
                            applyHomeCustomize();
                        });
                    } catch (Exception ignored) {
                    }
                }).start();
            });

    void pickWallpaper() {
        wallpaperLauncher.launch(new String[]{"image/*"});
    }

    // Read from the WebView network thread (findTab), so it must be thread-safe.
    final List<Tab> tabs = new CopyOnWriteArrayList<>();
    int activeTabIndex = -1;

    View browserRoot;
    FrameLayout fullscreenContainer;

    View fullscreenView;
    WebChromeClient.CustomViewCallback fullscreenCallback;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        permissionManager.attachFileChooserLauncher(fileChooserLauncher);
        browserSettings.applyThemeMode();
        setContentView(R.layout.activity_main);

        chromeController.updateSystemBarAppearance();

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
        shieldBadge = findViewById(R.id.shieldBadge);
        startUrlBar = findViewById(R.id.startUrlBar);
        bookmarkStore = new BookmarkStore(this);
        historyStore = new HistoryStore(this);
        faviconLoader = new FaviconLoader(this);
        browserController.attachMediaDownloads();
        if (localProxyEngine == null) {
            localProxyEngine = new LocalProxyEngine();
        }
        // Apply the persisted toggle before attaching listeners so an
        // unsupported WebView provider reports its status in Settings without
        // prompting a Toast on every launch.
        localProxyEngine.init(null, null);
        if (browserSettings.isLocalProxyEnabled()) {
            localProxyEngine.setEnabled(true);
        }
        localProxyEngine.init(this::onProxyEvent, this::onProxyStatusChanged);

        btnGo = findViewById(R.id.btnGo);
        btnBookmark = findViewById(R.id.btnBookmark);
        if (btnBookmark != null) {
            btnBookmark.setOnClickListener(v -> browserController.toggleBookmarkForCurrentPage());
        }
        floatingMedia = findViewById(R.id.floatingMedia);
        floatingButtonController.bindViews();
        // Hide the floating button while the keyboard is open.
        ViewCompat.setOnApplyWindowInsetsListener(
                findViewById(android.R.id.content), (v, insets) -> {
                    floatingButtonController.setKeyboardOpen(
                            insets.isVisible(WindowInsetsCompat.Type.ime()));
                    return insets;
                });
        incognitoChip = findViewById(R.id.incognitoChip);
        stealthChip = findViewById(R.id.stealthChip);
        updateStealthChip();
        View btnMore = findViewById(R.id.btnMore);

        applyCookieSettings();
        floatingButtonController.setupFloatingMediaButton();

        browserController.setupUrlBar();
        setupAdBlocker();
        browserController.setupStartScreen();
        chromeController.setupBottomNavigation();

        btnGo.setOnClickListener(v -> browserController.onGoClicked());
        btnTabs.setOnClickListener(v -> tabManager.showTabsDialog());
        btnMore.setOnClickListener(v -> menuController.showMainMenu());
        chromeController.setupScreenshotChrome();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (fullscreenView != null) {
                    exitFullscreen();
                    return;
                }
                if (urlBar.hasFocus()) {
                    urlBar.clearFocus();
                    browserController.hideKeyboard();
                    return;
                }
                if (startUrlBar.hasFocus()) {
                    startUrlBar.clearFocus();
                    browserController.hideKeyboard();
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
                    if (tabManager.canReturnToOpener(activeTab)) {
                        tabManager.closePopupToOpener(activeTab);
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
                if (tabManager.canReturnToOpener(activeTab) && tabManager.closePopupToOpener(activeTab)) {
                    return;
                }
                browserController.showStartForActiveTab();
                return;
            }
        });

        boolean restored = tabManager.restoreTabs(savedInstanceState);
        if (!restored) {
            String initial = browserController.getInitialUrl();
            boolean sessionRestored = browserSettings.isRestoreTabsEnabled()
                    && tabManager.restoreSession();
            if (initial != null && !initial.isEmpty()) {
                // External link opens in its own tab; restored session stays.
                Tab initialTab = tabManager.addTab(initial, true);
                if (initialTab == null && !sessionRestored) {
                    tabManager.addStartTab(true);
                } else if (initialTab != null) {
                    applyWebAppIntent(initialTab, getIntent());
                }
            } else if (!sessionRestored) {
                tabManager.addStartTab(true);
            }
        }
        browserController.updateGoButton();
        updateIncognitoChip();
        chromeController.applyResponsiveLayout();
        applyToolbarPosition();
        applyHomeCustomize();
        if (!browserSettings.onboardingShown()) {
            boolean hasSession = !new TabSessionStore(this).session().isEmpty()
                    || browserSettings.hasExistingSettings();
            if (hasSession) {
                // Existing user upgrading: no onboarding nag.
                browserSettings.setOnboardingShown();
            } else {
                getWindow().getDecorView().postDelayed(
                        () -> settingsExtras.showOnboarding(true), 600L);
            }
        }
    }











    /** Opens the system Downloads screen. */
    void openDownloads() {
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
        WebViewFactory.blockInServiceWorkers(adBlocker);
        adBlocker.setListener(webViewFactory::onAdblockChanged);
    }





    // ---------------------------------------------------------------------------------
    // Bookmark / history backup (export and import JSON files)
    // ---------------------------------------------------------------------------------































    /** Creates the per-tab sniffer and keeps the footer button in sync for the active tab. */
    @NonNull
    MediaSniffer createSniffer(@NonNull final Tab tab) {
        MediaSniffer.CookieProvider cookieProvider = null;
        if (tab.incognito && tab.incognitoProfile) {
            // Probe requests for a private tab must read the private profile's cookie
            // jar only; even an empty result must never fall back to the default one.
            final Profile profile = cookieController.profileForTab(tab);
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
            MediaRepository repo = tab.mediaRepository;
            final int merged = repo == null ? count : repo.totalDisplayCount();
            tab.mediaCount = merged;
            if (tab == getActiveTab()) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()
                            && tab == getActiveTab()) {
                        updateMediaButton(merged);
                    }
                });
            }
        }, cookieProvider);
        if (StealthMode.isEnabled()) {
            // Born suspended: no monitoring until stealth is turned off,
            // when applyStealthMode restores the tab's Capture choice.
            sniffer.setEnabled(false);
        } else if (!tab.captureEnabled) {
            sniffer.setEnabled(false);
        }
        Object bridge = tab.webView.getTag();
        if (bridge instanceof MediaBridge) {
            // DevTools targets always bind; media target only outside
            // Stealth Mode (media reports are also native-guarded).
            if (!StealthMode.isEnabled()) {
                ((MediaBridge) bridge).setSniffer(sniffer);
            }
            ((MediaBridge) bridge).setResourceLog(tab.resources);
            ((MediaBridge) bridge).setInspectorLog(tab.inspector);
        }
        attachTabCapture(tab, sniffer);
        return sniffer;
    }

    // --------------------------------------------------------- media capture

    /** Creates/attaches the per-tab native capture engine and repository. */
    private void attachTabCapture(@NonNull final Tab tab,
                                  @NonNull MediaSniffer sniffer) {
        tab.inspector.recordingEnabled = browserSettings.isNetworkInspectorEnabled();
        if (tab.nativeCapture == null) {
            tab.nativeCapture = new NativeMediaCapture();
        }
        if (tab.mediaRepository == null || tab.mediaRepository.sniffer() != sniffer) {
            tab.mediaRepository = new MediaRepository(sniffer);
        } else {
            tab.mediaRepository.syncExisting();
        }
        final NativeMediaCapture capture = tab.nativeCapture;
        final MediaRepository repo = tab.mediaRepository;
        repo.attachNative(capture);
        capture.setListener(item -> {
            if (item == null) {
                return;
            }
            MediaRepository current = tab.mediaRepository;
            if (current != null) {
                current.recordNative(item);
            }
            InspectorLog log = tab.inspector;
            if (log != null && !item.segment) {
                log.addNativeMediaCapture(item);
            }
            if (!item.segment) {
                onCapturedMediaChanged(tab);
            }
        });
        capture.setEnabled(browserSettings.isNativeMediaCaptureEnabled()
                && !StealthMode.isEnabled());
    }

    /** Ensures a tab that already has a sniffer also has capture/repository. */
    void ensureTabCapture(@Nullable Tab tab) {
        if (tab == null) {
            return;
        }
        tab.inspector.recordingEnabled = browserSettings.isNetworkInspectorEnabled();
        if (tab.sniffer != null) {
            attachTabCapture(tab, tab.sniffer);
        }
    }

    /** Merged media count for the floating badge / Media sheet. */
    int mediaCountForTab(@NonNull Tab tab) {
        MediaRepository repo = tab.mediaRepository;
        if (repo != null) {
            return repo.totalDisplayCount();
        }
        return tab.sniffer == null ? 0 : tab.sniffer.groupedSize();
    }

    /** Coalesced UI refresh after Native/Proxy events (safe off UI thread). */
    void onCapturedMediaChanged(@NonNull final Tab tab) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (!tabs.contains(tab) || tab.mediaRepository == null) {
                return;
            }
            int count = mediaCountForTab(tab);
            tab.mediaCount = count;
            if (tab == getActiveTab()) {
                updateMediaButton(count);
            }
        });
    }

    void setNativeMediaCaptureEnabled(boolean enabled) {
        browserSettings.setNativeMediaCaptureEnabled(enabled);
        boolean active = enabled && !StealthMode.isEnabled();
        for (Tab tab : new ArrayList<>(tabs)) {
            if (tab.nativeCapture != null) {
                tab.nativeCapture.setEnabled(active);
            }
        }
    }

    void setLocalProxyEnabled(boolean enabled) {
        browserSettings.setLocalProxyEnabled(enabled);
        if (localProxyEngine == null) {
            localProxyEngine = new LocalProxyEngine();
        }
        localProxyEngine.init(this::onProxyEvent, this::onProxyStatusChanged);
        localProxyEngine.setEnabled(enabled);
    }

    void setNetworkInspectorEnabled(boolean enabled) {
        browserSettings.setNetworkInspectorEnabled(enabled);
        for (Tab tab : new ArrayList<>(tabs)) {
            tab.inspector.recordingEnabled = enabled;
        }
    }

    @NonNull
    String localProxyStatusText() {
        return localProxyEngine == null
                ? getString(R.string.local_proxy_off)
                : localProxyEngine.statusText();
    }

    /** Clears captured media, segments and Network Inspector data on all tabs. */
    void clearCapturedData() {
        for (Tab tab : new ArrayList<>(tabs)) {
            if (tab.sniffer != null) {
                tab.sniffer.reset();
            }
            if (tab.nativeCapture != null) {
                tab.nativeCapture.clear();
            }
            if (tab.mediaRepository != null) {
                tab.mediaRepository.clear();
            }
            tab.inspector.clearAll();
            tab.mediaCount = 0;
        }
        updateMediaButton(0);
        Toast.makeText(this, R.string.clear_captured_data_done,
                Toast.LENGTH_SHORT).show();
    }

    private void onProxyStatusChanged(@NonNull LocalProxyEngine.Status status) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (status.state == LocalProxyEngine.State.ERROR
                || status.state == LocalProxyEngine.State.UNSUPPORTED) {
            Toast.makeText(this, status.message, Toast.LENGTH_LONG).show();
        }
    }

    private void onProxyEvent(@NonNull final ProxyRequest request,
                              @NonNull final ProxyResponse response) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            routeProxyEvent(request, response);
        });
    }

    private void routeProxyEvent(@NonNull ProxyRequest request,
                                 @NonNull ProxyResponse response) {
        Tab tab = findTabForProxy(request);
        if (tab == null) {
            return;
        }
        if (request.timestampMillis > 0
                && request.timestampMillis < tab.pageCaptureStartedAt) {
            // In-flight request from the previous page: do not attribute it
            // to the newly navigated page.
            return;
        }
        MediaRepository repo = tab.mediaRepository;
        if (repo != null) {
            repo.recordProxy(request, response);
        }
        if (tab.inspector.recordingEnabled) {
            tab.inspector.addProxyCapture(request, response);
        }
        String format = NativeMediaClassifier.classifyUrl(request.url);
        if (format.isEmpty() && !response.tunneled) {
            format = NativeMediaClassifier.classifyContentType(response.contentType);
        }
        if (NativeMediaClassifier.isPlayable(format)) {
            int count = mediaCountForTab(tab);
            tab.mediaCount = count;
            if (tab == getActiveTab()) {
                updateMediaButton(count);
            }
        }
    }

    @Nullable
    private Tab findTabForProxy(@NonNull ProxyRequest request) {
        String refererHost = hostOfUrl(request.header("Referer"));
        String requestHost = request.host == null
                ? "" : request.host.toLowerCase(Locale.ROOT);
        Tab active = getActiveTab();
        if (!refererHost.isEmpty()) {
            if (active != null && tabMatchesHost(active, refererHost)) {
                return active;
            }
            for (Tab tab : tabs) {
                if (tabMatchesHost(tab, refererHost)) {
                    return tab;
                }
            }
        }
        if (!requestHost.isEmpty()) {
            if (active != null && tabMatchesHost(active, requestHost)) {
                return active;
            }
            for (Tab tab : tabs) {
                if (tabMatchesHost(tab, requestHost)) {
                    return tab;
                }
            }
        }
        return active;
    }

    private static boolean tabMatchesHost(@NonNull Tab tab,
                                          @NonNull String hostLower) {
        String pageHost = tab.pageHost == null ? ""
                : tab.pageHost.toLowerCase(Locale.ROOT);
        if (!pageHost.isEmpty() && pageHost.equals(hostLower)) {
            return true;
        }
        String urlHost = hostOfUrl(tab.url);
        if (!urlHost.isEmpty() && urlHost.equals(hostLower)) {
            return true;
        }
        String mainHost = hostOfUrl(tab.mainPageUrl);
        return !mainHost.isEmpty() && mainHost.equals(hostLower);
    }

    @NonNull
    private static String hostOfUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return "";
        }
    }



    // ------------------------------------------------------------------------------------
    // Shared helpers and media state
    // ------------------------------------------------------------------------------------



    int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }


    /** Returns the active tab, or null when no tab is selected. */
    @Nullable
    Tab getActiveTab() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return null;
        }
        return tabs.get(activeTabIndex);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        permissionManager.onRequestPermissionsResult(requestCode, grantResults);
    }


    void showProgress() {
        progressBar.setVisibility(View.VISIBLE);
    }

    void hideProgress() {
        progressBar.setVisibility(View.GONE);
        progressBar.setProgress(0);
    }

































    void exitFullscreen() {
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

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        tabManager.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String shared = null;
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            String scheme = intent.getData().getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                shared = intent.getData().toString();
            }
        } else if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            shared = ClipboardLinks.extract(intent.getStringExtra(Intent.EXTRA_TEXT));
        }
        if (shared != null) {
            String cleaned = browserController.cleanExternalUrl(shared);
            Tab created = tabManager.addTab(cleaned, true);
            if (created == null) {
                browserController.loadInActiveTab(cleaned);
                created = getActiveTab();
            }
            if (created != null) {
                applyWebAppIntent(created, intent);
            }
        }
    }

    /** Marks a tab as a saved web app (standalone-like minimal chrome). */
    void applyWebAppIntent(@NonNull Tab tab, @Nullable Intent intent) {
        if (intent == null) {
            return;
        }
        String id = intent.getStringExtra(WebAppController.EXTRA_WEBAPP_ID);
        if (id == null || id.isEmpty()) {
            return;
        }
        tab.webAppId = id;
        tab.webAppScope = intent.getStringExtra(
                WebAppController.EXTRA_WEBAPP_SCOPE);
        tab.webAppName = intent.getStringExtra(
                WebAppController.EXTRA_WEBAPP_NAME);
        browserController.applyStartScreen(tab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
        getWindow().getDecorView().postDelayed(this::maybeShowClipboardLink, 400L);
    }


    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Hibernate background tabs under memory pressure (low-RAM phones).
        tabManager.onTrimMemory(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        tabManager.onTrimMemory(
                android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE);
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



    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        chromeController.updateSystemBarAppearance();
        chromeController.applyResponsiveLayout();
        // Keep the floating button on-screen after a rotation or resize.
        floatingButtonController.onConfigurationChanged();
        // Re-render bookmark grid on orientation/size change
        Tab activeTab = getActiveTab();
        if (activeTab != null && activeTab.start) {
            browserController.renderBookmarks();
        }
        tabManager.updateOverviewSpanCount();
    }


    // --- Facade delegates to Phase 0 controllers (callers unchanged) ---
    void applyToolbarPosition() { chromeController.applyToolbarPosition(); }
    void updateNavButtons() { chromeController.updateNavButtons(); }
    void setBottomNavActive(int id) { chromeController.setBottomNavActive(id); }
    void updateBottomNavigationVisibility(boolean v) { chromeController.updateBottomNavigationVisibility(v); }
    void updateIncognitoChip() { chromeController.updateIncognitoChip(); }

    /** Stealth Mode toggle entry point (menu + Settings). */
    void setStealthMode(boolean stealth) {
        if (StealthMode.isEnabled() == stealth) {
            updateStealthChip();
            return;
        }
        StealthMode.setEnabled(this, stealth);
        webViewFactory.applyStealthMode(stealth);
        updateStealthChip();
        updateMediaButton(0);
        android.widget.Toast.makeText(this,
                stealth ? R.string.stealth_on : R.string.stealth_off,
                android.widget.Toast.LENGTH_SHORT).show();
    }

    void updateStealthChip() {
        if (stealthChip != null) {
            stealthChip.setVisibility(StealthMode.isEnabled()
                    ? View.VISIBLE : View.GONE);
        }
    }
    void applyHomeCustomize() { homeController.applyHomeCustomize(); }
    void maybeShowClipboardLink() { homeController.maybeShowClipboardLink(); }
    void confirmExit() { homeController.confirmExit(); }
    void requestExportBackup(@NonNull BackupController.BackupTarget t) { backupController.requestExportBackup(t); }
    void requestImportBackup(@NonNull BackupController.BackupTarget t) { backupController.requestImportBackup(t); }
    String resolveCookieForUrl(@Nullable Tab t, @Nullable String u) { return cookieController.resolveCookieForUrl(t, u); }
    void clearIncognitoProfileData() { cookieController.clearIncognitoProfileData(); }
    void applyCookieSettings() { cookieController.applyCookieSettings(); }
    void updateCookieSummary(@Nullable TextView v) { cookieController.updateCookieSummary(v); }
    void showSiteCookiesDialog() { cookieController.showSiteCookiesDialog(); }
    void showWebsiteData() { siteDataController.show(); }

    /**
     * Phase 2 profile switch: save the old profile's tab session, swap the
     * active profile (all namespaced stores follow), close normal tabs and
     * restore the new profile's tabs. Private tabs stay open.
     */
    void switchProfile(@NonNull String profileId) {
        if (profileId.equals(BrowserProfiles.activeId(this))
                || BrowserProfiles.byId(this, profileId) == null
                || BrowserProfiles.PRIVATE_ID.equals(profileId)) {
            return;
        }
        tabManager.saveSessionNow();
        StatsStore.get(this).flush();
        BrowserProfiles.setActive(this, profileId);
        if (bookmarkStore != null) {
            bookmarkStore.ensureSeeded();
        }
        browserSettings.applyThemeMode();
        applyCookieSettings();
        tabManager.swapTabsForProfileSwitch();
        if (localProxyEngine != null) {
            localProxyEngine.init(this::onProxyEvent, this::onProxyStatusChanged);
            localProxyEngine.setEnabled(browserSettings.isLocalProxyEnabled());
        }
        applyHomeCustomize();
        updateIncognitoChip();
        BrowserProfiles.Profile profile = BrowserProfiles.byId(this, profileId);
        android.widget.Toast.makeText(this,
                getString(R.string.profile_switched,
                        profile == null ? profileId : profile.name),
                android.widget.Toast.LENGTH_SHORT).show();
    }

    /** Deletes a custom profile and all of its namespaced/WebView data. */
    void deleteProfile(@NonNull String profileId) {
        if (BrowserProfiles.isBuiltin(profileId)) {
            return;
        }
        if (profileId.equals(BrowserProfiles.activeId(this))) {
            switchProfile(BrowserProfiles.DEFAULT_ID);
        }
        // Namespaced app data.
        for (String base : new String[]{"mt_bookmarks", "browser_settings",
                "mt_stats"}) {
            getSharedPreferences(BrowserProfiles.prefsName(base, profileId),
                    MODE_PRIVATE).edit().clear().apply();
        }
        android.content.SharedPreferences session =
                getSharedPreferences("mt_tab_session", MODE_PRIVATE);
        android.content.SharedPreferences.Editor editor = session.edit();
        for (String key : new String[]{"groups", "tabs", "active",
                "recently_closed"}) {
            editor.remove(key + BrowserProfiles.suffix(profileId));
        }
        editor.apply();
        if (historyStore != null) {
            historyStore.deleteProfileHistory(profileId);
        }
        // WebView profile data (cookies/storage/cache) when supported.
        String webName = BrowserProfiles.webProfileName(profileId);
        boolean deleted = webName != null && IncognitoProfile.deleteNamed(webName);
        BrowserProfiles.remove(this, profileId);
        android.widget.Toast.makeText(this,
                deleted || !IncognitoProfile.isSupported()
                        ? R.string.profile_deleted
                        : R.string.profile_deleted_wiped,
                android.widget.Toast.LENGTH_SHORT).show();
    }
    void clearSiteDataFor(@Nullable String u) { cookieController.clearSiteDataFor(u); }
    private void flushCookies() { cookieController.flushCookies(); }
    void updateMediaButton(int c) { floatingButtonController.updateMediaButton(c); }
    void onFloatingUrlChanged(@Nullable Tab t) { floatingButtonController.onFloatingUrlChanged(t); }
    void updateFloatingMediaVisibility() { floatingButtonController.updateFloatingMediaVisibility(); }
    void showErrorPage(@NonNull WebView v, @NonNull String u, @NonNull String m) { errorPageController.showErrorPage(v, u, m); }
    void showErrorPageInTab(@NonNull WebView v, @NonNull String u, @NonNull String m) { errorPageController.showErrorPageInTab(v, u, m); }
    String getErrorMessage(int c) { return errorPageController.getErrorMessage(c); }
    boolean handleLongPress(@NonNull WebView v) { return linkMenuController.handleLongPress(v); }
    void shareText(@NonNull String t) { linkMenuController.shareText(t); }
    void fitSheetScrollHeight(@NonNull BottomSheetDialog d, @NonNull View c, @Nullable View s) { uiHelpers.fitSheetScrollHeight(d, c, s); }
    int resolveThemeColor(int attr) { return uiHelpers.resolveThemeColor(attr); }
    @NonNull String extractDomain(@Nullable String u) { return uiHelpers.extractDomain(u); }
    void copyToClipboard(@NonNull String t) { uiHelpers.copyToClipboard(t); }
    @NonNull String hostLabel(@Nullable String u) { return uiHelpers.hostLabel(u); }

    @Override
    protected void onDestroy() {
        if (fullscreenView != null) {
            exitFullscreen();
        }
        permissionManager.onDestroy();
        tabManager.dismissDialogs();
        if (browserSettings.isClearCookiesOnExit() && isFinishing()) {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
        }
        browserController.dismissUrlSuggestions();
        if (historyStore != null) {
            historyStore.shutdown();
        }
        backupController.shutdown();
        if (faviconLoader != null) {
            faviconLoader.shutdown();
        }
        if (adBlocker != null) {
            adBlocker.shutdown();
        }
        browserController.detachMediaDownloads();
        tabManager.releaseAllTabs();
        if (localProxyEngine != null) {
            if (isFinishing() || !isChangingConfigurations()) {
                localProxyEngine.shutdown();
                localProxyEngine = null;
            } else {
                localProxyEngine.detachListeners();
            }
        }
        super.onDestroy();
    }
}