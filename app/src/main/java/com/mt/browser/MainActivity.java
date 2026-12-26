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

    private static final String ROW_TYPE_KEY = "KEY";

    WebView webView; // Currently active tab's WebView.

    // Runtime permission prompts, file upload chooser and notification permission.
    final PermissionManager permissionManager = new PermissionManager(this);
    final WebViewFactory webViewFactory = new WebViewFactory(this);
    final TabManager tabManager = new TabManager(this);
    final BrowserController browserController = new BrowserController(this);
    private final ActivityResultLauncher<Intent> fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> permissionManager.onFileChooserResult(result));

    EditText urlBar;
    ProgressBar progressBar;
    ImageButton btnGo;
    ImageButton btnBookmark;
    View floatingMedia;
    private TextView floatingMediaBadge;
    private View incognitoChip;
    private float floatingDownRawX, floatingDownRawY, floatingStartX, floatingStartY;
    private boolean floatingMoved;
    private int floatingRestoreRetries;
    private int lastMediaBadgeCount;
    final BrowserSettings browserSettings = new BrowserSettings(this);
    final MenuController menuController = new MenuController(this);
    AdBlocker adBlocker;
    MediaSniffer mediaSniffer;
    /** Cached private WebKit profile once the provider has created it in this process. */
    Profile incognitoProfile;

    FrameLayout webContainer;
    View browserTopBar;
    LinearLayout btnTabs;
    View startScreen;
    private View bottomNavigation;
    View bottomToolbar;
    TextView pageTitle;
    ImageButton btnBack;
    ImageButton btnForward;
    ImageButton btnShield;
    EditText startUrlBar;
    BookmarkStore bookmarkStore;
    FaviconLoader faviconLoader;
    HistoryStore historyStore;
    private BottomSheetDialog bookmarksSheet;
    private BottomSheetDialog historySheet;

    // Modern tab overview switcher.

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
                            browserController.showStartForActiveTab();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_TABS) {
                            tabManager.showTabsDialog();
                        } else if (result.getResultCode() == DownloadActivity.RESULT_MENU) {
                            menuController.showMainMenu();
                        } else if (getActiveTab() == null || getActiveTab().start) {
                            setBottomNavActive(R.id.navHome);
                        }
                    });

    // Read from the WebView network thread (findTab), so it must be thread-safe.
    final List<Tab> tabs = new CopyOnWriteArrayList<>();
    int activeTabIndex = -1;

    View browserRoot;
    FrameLayout fullscreenContainer;

    View fullscreenView;
    WebChromeClient.CustomViewCallback fullscreenCallback;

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
        permissionManager.attachFileChooserLauncher(fileChooserLauncher);
        browserSettings.applyThemeMode();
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
            btnBookmark.setOnClickListener(v -> browserController.toggleBookmarkForCurrentPage());
        }
        floatingMedia = findViewById(R.id.floatingMedia);
        floatingMediaBadge = findViewById(R.id.floatingMediaBadge);
        incognitoChip = findViewById(R.id.incognitoChip);
        View btnMore = findViewById(R.id.btnMore);

        applyCookieSettings();
        setupFloatingMediaButton();

        browserController.setupUrlBar();
        setupAdBlocker();
        browserController.setupStartScreen();
        setupBottomNavigation();

        btnGo.setOnClickListener(v -> browserController.onGoClicked());
        btnTabs.setOnClickListener(v -> tabManager.showTabsDialog());
        btnMore.setOnClickListener(v -> menuController.showMainMenu());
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
            if (initial != null && !initial.isEmpty()) {
                tabManager.addTab(initial, true);
            } else {
                tabManager.addStartTab(true);
            }
        }
        browserController.updateGoButton();
        updateIncognitoChip();
        applyResponsiveLayout();
    }

    /** Asks before closing the app so a stray back press never drops the user out. */
    void confirmExit() {
        if (isFinishing()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.exit_title)
                .setMessage(R.string.exit_message)
                .setPositiveButton(R.string.exit, (dialog, which) -> {
                    if (browserSettings.isClearCookiesOnExit()) {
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

    /** Screenshot-style chrome: shield/title/refresh on top,
     *  back/forward/home/tabs/menu at the bottom while browsing. */
    private void setupScreenshotChrome() {
        if (btnShield != null) {
            btnShield.setOnClickListener(v -> {
                if (adBlocker == null) {
                    return;
                }
                boolean enabled = adBlocker.toggle();
                browserController.updateShieldIcon();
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
                browserController.showKeyboard(urlBar);
                browserController.updateGoButton();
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
                if (tabManager.canReturnToOpener(active)) {
                    tabManager.closePopupToOpener(active);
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
            btnHomeBottom.setOnClickListener(v -> browserController.showStartForActiveTab());
        }
        browserController.updateShieldIcon();
        updateNavButtons();
    }

    void updateNavButtons() {
        boolean canGoBack = webView != null && webView.canGoBack();
        boolean canPopupBack = !canGoBack && tabManager.canReturnToOpener(getActiveTab());
        if (btnBack != null) {
            btnBack.setAlpha((canGoBack || canPopupBack) ? 1f : 0.35f);
        }
        if (btnForward != null) {
            boolean can = webView != null && webView.canGoForward();
            btnForward.setAlpha(can ? 1f : 0.35f);
        }
    }

    // ------------------------------------------------------------------------------------
    // Address bar suggestions (Chrome-style local completions)
    // ------------------------------------------------------------------------------------

    // ------------------------------------------------------------------------------------
    // Bookmark current page
    // ------------------------------------------------------------------------------------

    private void setupBottomNavigation() {
        findViewById(R.id.navHome).setOnClickListener(v -> {
            setBottomNavActive(R.id.navHome);
            browserController.showStartForActiveTab();
        });
        findViewById(R.id.navTabs).setOnClickListener(v -> {
            setBottomNavActive(R.id.navTabs);
            tabManager.showTabsDialog();
        });
        findViewById(R.id.navDownloads).setOnClickListener(v -> {
            setBottomNavActive(R.id.navDownloads);
            openDownloads();
        });
        findViewById(R.id.navMenu).setOnClickListener(v -> {
            setBottomNavActive(R.id.navMenu);
            menuController.showMainMenu();
        });
        setBottomNavActive(R.id.navHome);
    }

    void setBottomNavActive(int selectedId) {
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
    int resolveThemeColor(int attr) {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return getColor(value.resourceId);
            }
            return value.data;
        }
        return 0;
    }

    void updateBottomNavigationVisibility(boolean visible) {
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
        adBlocker.setListener(webViewFactory::onAdblockChanged);
    }



    /**
     * Sizes a sheet's scroll viewport to its content, capped by the real space inside the
     * bottom sheet. Keeps the panel within the screen so nothing is cut off.
     */
    void fitSheetScrollHeight(@NonNull BottomSheetDialog dialog, @NonNull View content,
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


    void showBookmarksDialog() {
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
                browserController.showBookmarkDialog(null);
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
                faviconLoader.load(bookmark.url, favicon, browserController.iconFor(bookmark.url));
            } else {
                favicon.setImageResource(browserController.iconFor(bookmark.url));
            }
            row.setOnClickListener(v -> {
                dialog.dismiss();
                browserController.openBookmark(bookmark.url);
            });
            row.setOnLongClickListener(v -> {
                dialog.dismiss();
                browserController.showBookmarkOptions(bookmark);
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
                            browserController.renderBookmarks();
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

























    /** Mutable paging state for one history sheet. */
    private static final class HistoryPageState {
        int offset;
        int generation;
        boolean loading;
        boolean hasMore = true;
        final java.util.Set<String> renderedHeaders = new java.util.HashSet<>();
    }

    /** Shows history bottom sheet. */
    void showHistoryDialog() {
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
            faviconLoader.load(item.url, favicon, browserController.iconFor(item.url));
        } else {
            favicon.setImageResource(browserController.iconFor(item.url));
        }

        // Click to open
        itemView.setOnClickListener(v -> {
            browserController.openBookmark(item.url);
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

    void showClearHistoryRangeDialog(@Nullable BottomSheetDialog parentDialog) {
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









    /** Creates the per-tab sniffer and keeps the footer button in sync for the active tab. */
    @NonNull
    MediaSniffer createSniffer(@NonNull final Tab tab) {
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

    void updateMediaButton(int count) {
        updateFloatingMediaVisibility();
        if (floatingMedia != null) {
            floatingMedia.setContentDescription(count > 0
                    ? getString(R.string.media_found, count)
                    : getString(R.string.media_none));
        }
        updateFloatingMediaBadge(count);
    }

    // ------------------------------------------------------------------------------------
    // Tabs
    // ------------------------------------------------------------------------------------


    /** Extracts domain from URL for display. */
    @NonNull
    String extractDomain(@Nullable String url) {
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

    int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    // ------------------------------------------------------------------------------------
    // Page source
    // ------------------------------------------------------------------------------------

    // ------------------------------------------------------------------------------------
    // Media list
    // ------------------------------------------------------------------------------------

    void showMediaListDialog() {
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
                    if (permissionManager.needsLegacyStoragePermission()) {
                        pendingMediaDownload = media;
                        permissionManager.requestLegacyStoragePermission();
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
        permissionManager.requestNotificationPermission();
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
            if (browserSettings.isDnt()) {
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

    void copyToClipboard(@NonNull String text) {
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

    /** Rebuilds the start screen's bookmarks grid. */
    /** Cleans a bookmark title for display: removes scheme, www, path. */
    /** Walks up from a child view to its enclosing TextInputLayout (null if none). */
    /** Shows the add (bookmark == null) or edit dialog. */
    /** Long-press menu for a bookmark tile. Shows a Material bottom sheet. */
    /** Adds a scheme to bare hosts so "example.com" becomes a usable URL. */
    /** Loads a URL in the active tab, leaving the start screen if it is visible. */
    /** Shows the centered start screen for the current tab. */
    /**
     * Shows or hides the start screen and the active tab's WebView together.
     * The bottom navigation stays available on the start screen.
     */
    @Nullable
    Tab getActiveTab() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return null;
        }
        return tabs.get(activeTabIndex);
    }

    /**
     * Turns address-bar input into a URL, falling back to a search query.
     */
    /**
     * @return true when the URL was handled outside the WebView.
     */
    /**
     * Entry point for every download trigger (WebView download listener, link menu, image
     * save). On Android 9 and older the storage permission is requested first so the file
     * can land in the public Downloads folder.
     */
    void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType) {
        enqueueDownload(url, userAgent, contentDisposition, mimeType, getActiveTab());
    }

    void enqueueDownload(String url, String userAgent,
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
        if (permissionManager.needsLegacyStoragePermission()) {
            pendingUrl = url;
            pendingUserAgent = userAgent;
            pendingContentDisposition = contentDisposition;
            pendingMimeType = mimeType;
            pendingReferer = originTab == null ? null : originTab.url;
            pendingDownloadCookie = cookie;
            pendingDownloadAllowGlobalCookie = allowGlobalCookie;
            permissionManager.requestLegacyStoragePermission();
            return;
        }
        enqueueDownloadNow(url, userAgent, contentDisposition, mimeType,
                originTab == null ? null : originTab.url, cookie, allowGlobalCookie);
    }

    private void enqueueDownloadNow(String url, String userAgent,
                                    String contentDisposition, String mimeType,
                                    @Nullable String referer, @Nullable String cookie,
                                    boolean allowGlobalCookie) {
        permissionManager.requestNotificationPermission();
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
            if (browserSettings.isDnt()) {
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

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        permissionManager.onRequestPermissionsResult(requestCode, grantResults);
    }

    /** Continues downloads/media requests after the legacy storage permission prompt. */
    void onStoragePermissionResult(@NonNull int[] grantResults) {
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
    String hostLabel(@Nullable String url) {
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

    void showProgress() {
        progressBar.setVisibility(View.VISIBLE);
    }

    void hideProgress() {
        progressBar.setVisibility(View.GONE);
        progressBar.setProgress(0);
    }

    void showErrorPage(@NonNull WebView view, @NonNull String url, @NonNull String message) {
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
    String getErrorMessage(int errorCode) {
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

    void clearIncognitoProfileData() {
        Profile profile = activeIncognitoProfile();
        if (profile != null) {
            IncognitoProfile.clearData(profile);
        }
    }

    void applyCookieSettings() {
        try {
            boolean accept = browserSettings.isAcceptCookies();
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
                        !tab.incognito && browserSettings.isThirdPartyCookies());
            }
        } catch (Exception ignored) {
        }
    }

    void updateCookieSummary(@Nullable TextView summary) {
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

    void showSiteCookiesDialog() {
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

    void clearSiteDataFor(@Nullable String url) {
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

    void updateIncognitoChip() {
        if (incognitoChip == null) {
            return;
        }
        Tab tab = getActiveTab();
        incognitoChip.setVisibility(tab != null && tab.incognito
                ? View.VISIBLE : View.GONE);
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

    void updateFloatingMediaVisibility() {
        if (floatingMedia == null) {
            return;
        }
        Tab tab = getActiveTab();
        boolean show = browserSettings.isFloatingMediaEnabled() && tab != null && !tab.start;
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
        SharedPreferences prefs = browserSettings.prefs();
        if (prefs != null && prefs.contains("floating_media_x")) {
            x = prefs.getFloat("floating_media_x", 0.85f) * parent.getWidth();
            y = prefs.getFloat("floating_media_y", 0.80f) * parent.getHeight();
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
        if (floatingMedia == null || browserSettings.prefs() == null
                || !(floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0) {
            return;
        }
        browserSettings.prefs().edit()
                .putFloat("floating_media_x", floatingMedia.getX() / parent.getWidth())
                .putFloat("floating_media_y", floatingMedia.getY() / parent.getHeight())
                .apply();
    }

    private void resetFloatingPosition() {
        if (browserSettings.prefs() != null) {
            browserSettings.prefs().edit()
                    .remove("floating_media_x")
                    .remove("floating_media_y")
                    .apply();
        }
        restoreFloatingPosition();
    }





    boolean handleLongPress(@NonNull WebView view) {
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
                            if (tabManager.addTab(url, true) == null) {
                                Toast.makeText(this, R.string.tab_limit,
                                        Toast.LENGTH_SHORT).show();
                            }
                            break;
                        case 1:
                            browserController.loadInActiveTab(url);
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

    void shareText(@NonNull String text) {
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(share, getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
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
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            String scheme = intent.getData().getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return;
            }
            if (tabManager.addTab(intent.getData().toString(), true) == null) {
                browserController.loadInActiveTab(intent.getData().toString());
            }
        }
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
            browserController.renderBookmarks();
        }
        tabManager.updateOverviewSpanCount();
    }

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
        backupExecutor.shutdown();
        if (faviconLoader != null) {
            faviconLoader.shutdown();
        }
        if (adBlocker != null) {
            adBlocker.shutdown();
        }
        FastDownloadManager.get(this).removeListener(mediaDownloadListener);
        mediaDownloadRows.clear();
        tabManager.releaseAllTabs();
        super.onDestroy();
    }
}