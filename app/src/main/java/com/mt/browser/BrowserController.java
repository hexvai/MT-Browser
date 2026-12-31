package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.app.DownloadManager;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import java.util.LinkedHashMap;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Owns browsing interactions that are not tab lifecycle or WebView construction:
 * URL-bar/search suggestions, navigation and URL-to-search resolution, the home/start
 * screen toggle, page actions (find, translate, desktop site, share, source), the
 * bookmarks grid/editor, and the entry points wired into the browser chrome.
 */
final class BrowserController {

    private final MainActivity host;

    final SpeedDialController speedDial;

    BrowserController(@NonNull MainActivity host) {
        this.host = host;
        this.speedDial = new SpeedDialController(host, this);
        this.urlBarController = new UrlBarController(host, this);
        this.pageActions = new PageActionsController(host, this);
        this.mediaSheet = new MediaSheetController(host, this);
        this.pageResources = new PageResourcesController(host, this);
        this.networkInspector = new NetworkInspectorController(host);
        this.historyBookmarks = new HistoryBookmarksController(host, this);
    }

    final UrlBarController urlBarController;

    void setupUrlBar() { urlBarController.setupUrlBar(); }
    void dismissUrlSuggestions() { urlBarController.dismissUrlSuggestions(); }

    void toggleBookmarkForCurrentPage() {
        Tab tab = host.getActiveTab();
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
            String domain = host.extractDomain(url);
            title = domain.isEmpty() ? url : domain;
        }
        try {
            host.bookmarkStore.add(title, url);
            renderBookmarks();
            updateBookmarkButton();
            Toast.makeText(host, R.string.bookmark_added_message, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Saving bookmark failed", e);
            Toast.makeText(host, R.string.bookmark_save_failed,
                    Toast.LENGTH_LONG).show();
        }
    }

    @Nullable
    BookmarkStore.Bookmark findBookmarkForUrl(@Nullable String url) {
        if (host.bookmarkStore == null) {
            return null;
        }
        String key = bookmarkKey(url);
        if (key.isEmpty()) {
            return null;
        }
        for (BookmarkStore.Bookmark bookmark : host.bookmarkStore.getAll()) {
            if (key.equals(bookmarkKey(bookmark.url))) {
                return bookmark;
            }
        }
        return null;
    }

    @NonNull
    static String bookmarkKey(@Nullable String url) {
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

    void updateBookmarkButton() {
        if (host.btnBookmark == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        boolean browsing = tab != null && !tab.start && tab.url != null
                && (tab.url.startsWith("http://") || tab.url.startsWith("https://"));
        if (!browsing) {
            host.btnBookmark.setVisibility(View.GONE);
            return;
        }
        boolean saved = findBookmarkForUrl(tab.url) != null;
        host.btnBookmark.setVisibility(View.VISIBLE);
        host.btnBookmark.setImageResource(saved
                ? R.drawable.ic_lucide_bookmark : R.drawable.ic_lucide_bookmark_plus);
        host.btnBookmark.setContentDescription(host.getString(saved
                ? R.string.bookmarked : R.string.add_bookmark));
        host.btnBookmark.setColorFilter(host.resolveThemeColor(saved
                ? com.google.android.material.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurface));
    }

    void setupStartScreen() {
        View btnStartGo = host.findViewById(R.id.btnStartGo);

        host.startUrlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromStart();
                return true;
            }
            return false;
        });
        btnStartGo.setOnClickListener(v -> navigateFromStart());
        host.startUrlBar.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                dismissUrlSuggestions();
            }
        });

        host.startUrlBar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                setStartGoVisible(text != null && text.length() > 0);
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (!urlBarController.suppressSuggestionUpdates) {
                    urlBarController.requestUrlSuggestions(host.startUrlBar,
                            editable == null ? "" : editable.toString());
                }
            }
        });
        setStartGoVisible(false);

        // Render bookmarks grid
        renderBookmarks();
    }

    void setStartGoVisible(boolean visible) {
        View button = host.findViewById(R.id.btnStartGo);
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

    final PageActionsController pageActions;

    void notifyBlockedCountChanged() { pageActions.notifyBlockedCountChanged(); }
    void updateShieldIcon() { pageActions.updateShieldIcon(); }
    void updatePageTitle() { pageActions.updatePageTitle(); }
    void translateCurrentPage() { host.translateController.translateCurrentPage(); }
    void translateSelection() { host.translateController.translateSelection(); }
    void showSavedArticles() { pageActions.showSavedArticles(); }
    void installWebApp() { host.webAppController.installCurrentPage(); }
    void showWebApps() { host.webAppController.showManager(); }
    void toggleDesktopSite() { pageActions.toggleDesktopSite(); }
    void setDesktopSite(@NonNull Tab tab, boolean enabled) {
        pageActions.setDesktopSite(tab, enabled);
    }
    void shareCurrentPage() { pageActions.shareCurrentPage(); }
    void showHttpsWarning(@NonNull WebView view, @NonNull Tab tab,
                          @NonNull String originalHttpUrl, boolean certError) {
        pageActions.showHttpsWarning(view, tab, originalHttpUrl, certError);
    }
    void savePageAsPdf() { pageActions.savePageAsPdf(); }
    void fullPageScreenshot() { pageActions.fullPageScreenshot(); }
    void openReaderMode() { pageActions.openReaderMode(); }
    void showFindInPageDialog() { pageActions.showFindInPageDialog(); }
    void showPageSourceDialog() { pageActions.showPageSourceDialog(); }


    void navigateFromBar() {
        String input = host.urlBar.getText().toString().trim();
        if (input.isEmpty()) {
            return;
        }
        String url = toUrl(input);
        host.urlBar.clearFocus();
        updateUrlBar(url);
        host.startUrlBar.setText("");
        loadInActiveTab(url);
    }

    void navigateFromStart() {
        String input = host.startUrlBar.getText().toString().trim();
        if (input.isEmpty()) {
            return;
        }
        String url = toUrl(input);
        host.startUrlBar.setText("");
        updateUrlBar(url);
        loadInActiveTab(url);
    }

    void openBookmark(@NonNull String url) {
        String safe = normalizeBookmarkUrl(url.trim());
        if (safe.isEmpty()) {
            Toast.makeText(host, R.string.invalid_host, Toast.LENGTH_SHORT).show();
            return;
        }
        url = safe;
        host.startUrlBar.setText("");
        updateUrlBar(url);
        loadInActiveTab(url);
    }

    void renderBookmarks() {
        speedDial.render();
    }

    @NonNull
    String cleanBookmarkTitle(@Nullable String title, @NonNull String url) {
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

    boolean isLikelyRawUrl(@NonNull String str) {
        return str.contains("://") || str.startsWith("www.") ||
                (str.contains(".") && !str.contains(" "));
    }

    @NonNull
    String extractDomainName(@NonNull String url) {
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
    String capitalizeFirst(@NonNull String str) {
        if (str.isEmpty()) return str;
        return Character.toUpperCase(str.charAt(0)) + str.substring(1).toLowerCase(Locale.ROOT);
    }

    @Nullable
    static com.google.android.material.textfield.TextInputLayout findTextInputLayout(@NonNull View child) {
        android.view.ViewParent parent = child.getParent();
        while (parent != null) {
            if (parent instanceof com.google.android.material.textfield.TextInputLayout) {
                return (com.google.android.material.textfield.TextInputLayout) parent;
            }
            parent = parent.getParent();
        }
        return null;
    }

    void showBookmarkDialog(@Nullable final BookmarkStore.Bookmark bookmark) {
        View content = host.getLayoutInflater().inflate(R.layout.dialog_bookmark, null);
        final com.google.android.material.textfield.TextInputEditText titleInput = content.findViewById(R.id.bookmarkTitleInput);
        final com.google.android.material.textfield.TextInputEditText urlInput = content.findViewById(R.id.bookmarkUrlInput);
        final com.google.android.material.textfield.TextInputLayout urlLayout = findTextInputLayout(urlInput);
        if (bookmark != null) {
            titleInput.setText(bookmark.title);
            urlInput.setText(bookmark.url);
        } else {
            Tab active = host.getActiveTab();
            if (active != null && !active.start && active.url != null
                    && (active.url.startsWith("http://") || active.url.startsWith("https://"))) {
                titleInput.setText(active.title == null ? "" : active.title);
                urlInput.setText(active.url);
            }
        }

        final AlertDialog dialog = new AlertDialog.Builder(host)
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
                        if (urlLayout != null) urlLayout.setError(host.getString(R.string.bookmark_required)); else urlInput.setError(host.getString(R.string.bookmark_required));
                        return;
                    } else if (urlLayout != null) {
                        urlLayout.setError(null);
                    }
                    if (title.isEmpty()) {
                        title = url;
                    }
                    try {
                        if (bookmark == null) {
                            host.bookmarkStore.add(title, url);
                        } else {
                            host.bookmarkStore.update(bookmark.id, title, url);
                        }
                        renderBookmarks();
                    } catch (Exception e) {
                        android.util.Log.e("MTBrowser", "Saving bookmark failed", e);
                        Toast.makeText(host,
                                R.string.bookmark_save_failed, Toast.LENGTH_LONG).show();
                    }
                    dialog.dismiss();
                }));
        dialog.show();
    }

    void confirmDeleteBookmark(@NonNull final BookmarkStore.Bookmark bookmark) {
        new AlertDialog.Builder(host)
                .setTitle(R.string.delete_bookmark)
                .setMessage(host.getString(R.string.delete_bookmark_confirm, bookmark.title))
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    host.bookmarkStore.remove(bookmark.id);
                    renderBookmarks();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    void showBookmarkOptions(@NonNull final BookmarkStore.Bookmark bookmark) {
        speedDial.showBookmarkOptions(bookmark,
                bookmark.folderId != null && !bookmark.folderId.isEmpty());
    }

    @NonNull
    static String normalizeBookmarkUrl(@NonNull String input) {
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

    int iconFor(@NonNull String url) {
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

    void loadInActiveTab(@NonNull String url) {
        Tab tab = host.getActiveTab();
        // HTTPS-first for address bar, bookmarks, history and external links.
        String upgraded = HttpsFirst.upgrade(url,
                host.browserSettings.isHttpsFirstEnabled(),
                host.browserSettings.httpAllowedHosts(tab != null && tab.incognito));
        if (upgraded != null) {
            if (tab != null) {
                tab.httpsUpgradeFrom = url;
            }
            url = upgraded;
        }
        if (host.adBlocker != null) {
            // Address bar, bookmarks and history all land here: strip tracking
            // parameters ($removeparam) before the page ever loads.
            url = host.adBlocker.cleanUrl(url,
                    tab == null || tab.start ? null : tab.pageHost);
        }
        if (tab == null) {
            host.tabManager.addTab(url, true);
            return;
        }
        // Opening from the home screen starts a fresh back-stack, so Back returns home.
        tab.clearHistoryPending = tab.start;
        tab.start = false;
        tab.url = url;
        tab.pageHost = host.extractDomain(url);
        host.startUrlBar.clearFocus();
        applyStartScreen(tab);
        tab.webView.onResume();
        if (host.browserSettings.isDnt()) {
            Map<String, String> headers = new HashMap<>();
            headers.put("DNT", "1");
            tab.webView.loadUrl(url, headers);
        } else {
            tab.webView.loadUrl(url);
        }
        tab.webView.requestFocus();
        host.urlBar.clearFocus();
        hideKeyboard();
    }

    void showStartForActiveTab() {
        Tab tab = host.getActiveTab();
        if (tab == null) {
            host.tabManager.addStartTab(true);
            return;
        }
        tab.start = true;
        tab.preview = null;
        tab.previewUnavailable = false;
        if (tab.webView != null) {
            tab.webView.onPause();
        }
        applyStartScreen(tab);
        host.startUrlBar.clearFocus();
        host.startUrlBar.setText("");
        host.urlBar.clearFocus();
        host.urlBar.setText("");
        hideKeyboard();
    }

    void applyStartScreen(@Nullable Tab tab) {
        if (tab == null) {
            host.startScreen.setVisibility(View.GONE);
            if (host.bottomToolbar != null) {
                host.bottomToolbar.setVisibility(View.GONE);
            }
            host.updateBottomNavigationVisibility(false);
            host.updateFloatingMediaVisibility();
            if (host.browserTopBar != null) {
                host.browserTopBar.setVisibility(View.VISIBLE);
            }
            return;
        }
        boolean show = tab.start;
        updateShieldIcon();
        // Same header + footer chrome on home and browsing (same size/style).
        if (host.bottomToolbar != null) {
            host.bottomToolbar.setVisibility(View.VISIBLE);
        }
        updatePageTitle();
        host.updateNavButtons();
        host.startScreen.setVisibility(show ? View.VISIBLE : View.GONE);
        if (host.browserTopBar != null) {
            // No top URL bar on home (home has its own search); footer stays.
            // Standalone web-app tabs also hide it (minimal chrome).
            boolean standalone = tab.webAppId != null && !show;
            host.browserTopBar.setVisibility(
                    show || standalone ? View.GONE : View.VISIBLE);
        }
        host.updateBottomNavigationVisibility(false);
        host.updateFloatingMediaVisibility();
        if (show) {
            host.setBottomNavActive(R.id.navHome);
            host.startScreen.bringToFront();
            if (tab.webView != null) {
                tab.webView.setVisibility(View.GONE);
            }
            host.tabManager.rebuildTabStrip();
        } else if (tab.webView != null) {
            tab.webView.setVisibility(View.VISIBLE);
        }
    }

    String toUrl(String input) {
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
            if (hostOnly.contains(".") && BrowserSettings.isValidHost(hostOnly.toLowerCase(Locale.ROOT))) {
                return "https://" + value;
            }
        }
        return host.browserSettings.searchUrlFor(value);
    }

    boolean handleUri(Uri uri) {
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
                    host.startActivity(view);
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
                }
                return true;
            default:
                Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
                return true;
        }
    }

    boolean openIntentUri(Uri uri) {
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
            host.startActivity(intent);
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
                Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            }
        }
        return true;
    }

    void updateUrlBar(String url) {
        updatePageTitle();
        host.updateNavButtons();
        if (url == null || url.isEmpty() || host.urlBar.hasFocus()) {
            return;
        }
        host.urlBar.setText(url);
        host.urlBar.setSelection(0);
    }

    void onGoClicked() {
        Tab tab = host.getActiveTab();
        boolean browsing = tab != null && !tab.start && host.webView != null;
        if (!browsing && !host.urlBar.hasFocus()) {
            return; // refresh button on home screen
        }
        if (browsing && !host.urlBar.hasFocus()) {
            int progress = host.webView.getProgress();
            if (progress > 0 && progress < 100) {
                host.webView.stopLoading();
                host.hideProgress();
                updateGoButton();
            } else {
                host.webView.reload();
            }
            return;
        }
        navigateFromBar();
    }

    void updateGoButton() {
        if (host.btnGo == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        boolean browsing = tab != null && !tab.start && host.webView != null;
        int progress = host.webView == null ? 100 : host.webView.getProgress();
        if (browsing && !host.urlBar.hasFocus() && progress > 0 && progress < 100) {
            host.btnGo.setImageResource(R.drawable.ic_close);
            host.btnGo.setContentDescription(host.getString(R.string.stop_loading));
        } else if (browsing && !host.urlBar.hasFocus()) {
            host.btnGo.setImageResource(R.drawable.ic_reload);
            host.btnGo.setContentDescription(host.getString(R.string.reload));
        } else {
            host.btnGo.setImageResource(R.drawable.ic_go);
            host.btnGo.setContentDescription(host.getString(R.string.go));
        }
    }

    @Nullable
    /** HTTPS-first + tracking-parameter cleaning for external/shared links. */
    String cleanExternalUrl(@NonNull String url) {
        String upgraded = HttpsFirst.upgrade(url,
                host.browserSettings.isHttpsFirstEnabled(),
                host.browserSettings.httpAllowedHosts(false));
        String result = upgraded != null ? upgraded : url;
        if (host.adBlocker != null) {
            result = host.adBlocker.cleanUrl(result, null);
        }
        return result;
    }

    String getInitialUrl() {
        Intent intent = host.getIntent();
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            String scheme = intent.getData().getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                return intent.getData().toString();
            }
        }
        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            return ClipboardLinks.extract(intent.getStringExtra(Intent.EXTRA_TEXT));
        }
        return null;
    }

    void showKeyboard(@NonNull View view) {
        InputMethodManager imm = (InputMethodManager) host.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) host.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm == null) {
            return;
        }
        View focus = host.getCurrentFocus();
        if (focus == null) {
            focus = host.urlBar;
        }
        imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }


    final MediaSheetController mediaSheet;

    void attachMediaDownloads() { mediaSheet.attachMediaDownloads(); }
    void detachMediaDownloads() { mediaSheet.detachMediaDownloads(); }
    void showMediaListDialog() {
        if (!StealthMode.devToolsAllowed(StealthMode.isEnabled())) {
            android.widget.Toast.makeText(host, R.string.stealth_capture_disabled,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        mediaSheet.showMediaListDialog();
    }
    final PageResourcesController pageResources;
    void showPageResources() {
        if (!StealthMode.devToolsAllowed(StealthMode.isEnabled())) {
            stealthToast();
            return;
        }
        pageResources.show();
    }
    final NetworkInspectorController networkInspector;
    void showNetworkInspector() {
        if (!StealthMode.devToolsAllowed(StealthMode.isEnabled())) {
            stealthToast();
            return;
        }
        networkInspector.show();
    }
    void showDevTools(NetworkInspectorController.Section section) {
        if (!StealthMode.devToolsAllowed(StealthMode.isEnabled())) {
            stealthToast();
            return;
        }
        networkInspector.show(section);
    }
    private void stealthToast() {
        android.widget.Toast.makeText(host, R.string.stealth_devtools_disabled,
                android.widget.Toast.LENGTH_SHORT).show();
    }
    void enqueueDownload(String url, String userAgent,
                         String contentDisposition, String mimeType) {
        mediaSheet.enqueueDownload(url, userAgent, contentDisposition, mimeType);
    }
    void enqueueDownload(String url, String userAgent,
                         String contentDisposition, String mimeType,
                         @Nullable Tab originTab) {
        mediaSheet.enqueueDownload(url, userAgent, contentDisposition, mimeType, originTab);
    }
    void onStoragePermissionResult(@NonNull int[] grantResults) {
        mediaSheet.onStoragePermissionResult(grantResults);
    }

    final HistoryBookmarksController historyBookmarks;

    void showBookmarksDialog() { historyBookmarks.showBookmarksDialog(); }
    void showHistoryDialog() { historyBookmarks.showHistoryDialog(); }
    void refreshBookmarksSheet() { historyBookmarks.refreshBookmarksSheet(); }
    void refreshHistorySheet() { historyBookmarks.refreshHistorySheet(); }
    void showClearHistoryRangeDialog(@Nullable BottomSheetDialog parent) {
        historyBookmarks.showClearHistoryRangeDialog(parent);
    }

}
