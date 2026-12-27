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

    private ListPopupWindow suggestionPopup;
    private SuggestionAdapter suggestionAdapter;
    private EditText suggestionBar;
    private View suggestionAnchor;
    private int suggestionGeneration;
    private boolean suppressSuggestionUpdates;

    final SpeedDialController speedDial;

    BrowserController(@NonNull MainActivity host) {
        this.host = host;
        this.speedDial = new SpeedDialController(host, this);
    }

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
                row = host.getLayoutInflater().inflate(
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

    void setupUrlBar() {
        suggestionAdapter = new SuggestionAdapter();
        suggestionPopup = new ListPopupWindow(host);
        suggestionPopup.setAdapter(suggestionAdapter);
        suggestionPopup.setModal(false);
        suggestionPopup.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NEEDED);
        suggestionPopup.setVerticalOffset(host.dp(2));
        GradientDrawable popupBg = new GradientDrawable();
        popupBg.setColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorSurfaceContainer));
        popupBg.setCornerRadius(host.dp(16));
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

        host.urlBar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (!suppressSuggestionUpdates) {
                    requestUrlSuggestions(host.urlBar,
                            editable == null ? "" : editable.toString());
                }
            }
        });

        host.urlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromBar();
                return true;
            }
            return false;
        });

        host.urlBar.setOnFocusChangeListener((v, hasFocus) -> {
            updateGoButton();
            if (hasFocus) {
                host.urlBar.selectAll();
                return;
            }
            dismissUrlSuggestions();
            Tab active = host.getActiveTab();
            if (active != null && active.start) {
                host.urlBar.setText("");
            } else if (host.webView != null && host.webView.getUrl() != null) {
                host.urlBar.setText(host.webView.getUrl());
            }
            host.urlBar.setVisibility(View.GONE);
            if (host.pageTitle != null) {
                host.pageTitle.setVisibility(View.VISIBLE);
            }
            updatePageTitle();
            updateGoButton();
        });
    }

    void requestUrlSuggestions(@NonNull EditText bar, @Nullable String raw) {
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

        if (host.historyStore != null) {
            host.historyStore.searchHistory(query, results -> {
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
    List<UrlSuggestion> buildSyncSuggestions(@NonNull String query,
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
                    host.getString(R.string.url_suggestion_open), toUrl(raw),
                    R.drawable.ic_lucide_globe));
        }

        // Bookmarks matching the query.
        if (host.bookmarkStore != null) {
            for (BookmarkStore.Bookmark bookmark : host.bookmarkStore.getAll()) {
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

    void addSearchSuggestion(@NonNull List<UrlSuggestion> items,
                                     @NonNull String query) {
        items.add(new UrlSuggestion(query,
                host.getString(R.string.url_suggestion_search, host.browserSettings.searchEngineName()),
                toUrl(query), R.drawable.ic_search));
    }

    void addSuggestion(@NonNull List<UrlSuggestion> items,
                               @NonNull Set<String> seen,
                               @NonNull UrlSuggestion suggestion) {
        String key = bookmarkKey(suggestion.url);
        if (key.isEmpty() || !seen.add(key)) {
            return;
        }
        items.add(suggestion);
    }

    void showUrlSuggestions(@NonNull EditText bar,
                                    @NonNull List<UrlSuggestion> items) {
        if (suggestionPopup == null || suggestionAdapter == null || items.isEmpty()) {
            if (suggestionPopup != null && suggestionPopup.isShowing()) {
                suggestionPopup.dismiss();
            }
            return;
        }
        View anchor = bar == host.urlBar ? host.browserTopBar : (View) bar.getParent();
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
            width = host.getResources().getDisplayMetrics().widthPixels;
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

    void dismissUrlSuggestions() {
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

    void selectUrlSuggestion(@NonNull EditText bar,
                                     @NonNull UrlSuggestion suggestion) {
        suppressSuggestionUpdates = true;
        bar.setText(suggestion.url);
        bar.setSelection(bar.getText().length());
        suppressSuggestionUpdates = false;
        dismissUrlSuggestions();
        if (bar == host.urlBar) {
            navigateFromBar();
        } else {
            navigateFromStart();
        }
    }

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
                if (!suppressSuggestionUpdates) {
                    requestUrlSuggestions(host.startUrlBar,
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

    private final java.util.concurrent.atomic.AtomicBoolean shieldBadgeUpdatePending =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Called from the WebView intercept thread on every blocked request. Coalesces a
     * burst of blocks into one UI-thread badge refresh.
     */
    void notifyBlockedCountChanged() {
        if (!shieldBadgeUpdatePending.compareAndSet(false, true)) {
            return;
        }
        host.runOnUiThread(() -> {
            shieldBadgeUpdatePending.set(false);
            updateShieldIcon();
        });
    }

    void updateShieldIcon() {
        boolean enabled = host.adBlocker != null && host.adBlocker.isEnabled();
        if (host.btnShield != null) {
            host.btnShield.setAlpha(enabled ? 1f : 0.35f);
        }
        if (host.shieldBadge == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        int count = tab == null ? 0 : tab.blocked.get();
        boolean show = enabled && tab != null && !tab.start && count > 0
                && !host.adBlocker.isSiteAllowed(tab.pageHost);
        if (!show) {
            host.shieldBadge.setVisibility(View.GONE);
            if (host.btnShield != null) {
                host.btnShield.setContentDescription(host.getString(R.string.adblock));
            }
            return;
        }
        host.shieldBadge.setText(count > 99 ? "99+" : String.valueOf(count));
        host.shieldBadge.setVisibility(View.VISIBLE);
        if (host.btnShield != null) {
            host.btnShield.setContentDescription(
                    host.getString(R.string.adblock_blocked_count, count));
        }
    }

    void updatePageTitle() {
        updateBookmarkButton();
        if (host.pageTitle == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        if (tab != null && tab.start) {
            host.pageTitle.setText(R.string.app_name);
            return;
        }
        String title = tab != null && tab.title != null ? tab.title.trim() : "";
        if (title.isEmpty() || title.startsWith("http://") || title.startsWith("https://")) {
            String domain = tab != null ? host.extractDomain(tab.url) : "";
            title = domain.isEmpty() ? host.getString(R.string.app_name) : domain;
        }
        host.pageTitle.setText(title);
    }

    void translateCurrentPage() {
        String url = host.webView == null ? null : host.webView.getUrl();
        Tab tab = host.getActiveTab();
        if (url == null || url.isEmpty() || (tab != null && (tab.start || tab.incognito))) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String target = Locale.getDefault().getLanguage();
            loadInActiveTab("https://translate.google.com/translate?sl=auto&tl=" + target + "&u="
                    + URLEncoder.encode(url, "UTF-8"));
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Could not prepare page translation", e);
            Toast.makeText(host, R.string.error_unknown, Toast.LENGTH_SHORT).show();
        }
    }

    void toggleDesktopSite() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.start || tab.webView.getUrl() == null) {
            Toast.makeText(host, R.string.desktop_site_desc, Toast.LENGTH_SHORT).show();
            return;
        }
        setDesktopSite(tab, !tab.desktopSite);
    }

    void setDesktopSite(@NonNull Tab tab, boolean enabled) {
        android.webkit.WebSettings settings = tab.webView.getSettings();
        String url = tab.webView.getUrl();
        if (enabled) {
            tab.mobileUserAgent = settings.getUserAgentString();
            settings.setUserAgentString(MainActivity.DESKTOP_USER_AGENT);
        } else {
            settings.setUserAgentString(tab.mobileUserAgent);
        }
        tab.desktopSite = enabled;
        if (url != null && !url.isEmpty()) {
            tab.webView.loadUrl(url);
        }
        Toast.makeText(host, enabled
                ? R.string.desktop_site_enabled : R.string.desktop_site_disabled,
                Toast.LENGTH_SHORT).show();
    }

    void shareCurrentPage() {
        String url = host.webView == null ? null : host.webView.getUrl();
        Tab tab = host.getActiveTab();
        if (url == null || url.isEmpty() || (tab != null && tab.start)
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, url);
        try {
            host.startActivity(Intent.createChooser(share, host.getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }


    /** Warning shown when an HTTPS-first upgrade attempt fails. Never auto-falls back. */
    void showHttpsWarning(@NonNull WebView view, @NonNull Tab tab,
                          @NonNull String originalHttpUrl, boolean certError) {
        String hostName = HttpsFirst.hostOf(originalHttpUrl);
        host.runOnUiThread(() -> new AlertDialog.Builder(host)
                .setTitle(R.string.https_warning_title)
                .setMessage(host.getString(certError
                        ? R.string.https_warning_cert_message
                        : R.string.https_warning_message, hostName))
                .setPositiveButton(R.string.go_back, (dialog, which) -> {
                    if (view.canGoBack()) {
                        view.goBack();
                    }
                })
                .setNegativeButton(R.string.https_continue_http, (dialog, which) -> {
                    host.browserSettings.allowHttpHost(hostName, tab.incognito);
                    view.loadUrl(originalHttpUrl);
                })
                .setCancelable(false)
                .show());
    }

    void savePageAsPdf() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start || host.webView == null) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        String title = tab.webView.getTitle();
        if (title == null || title.trim().isEmpty()) {
            title = tab.title;
        }
        PagePdfSaver.save(host, tab.webView, title, host.extractDomain(tab.url),
                host.permissionManager.needsLegacyStoragePermission());
    }

    void fullPageScreenshot() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        String title = tab.title == null || tab.title.isEmpty()
                ? host.extractDomain(tab.url) : tab.title;
        FullPageScreenshot.capture(host, tab.webView, title);
    }

    void openReaderMode() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.reader_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        final String pageUrl = tab.webView.getUrl() == null ? tab.url : tab.webView.getUrl();
        final String domain = host.extractDomain(pageUrl);
        tab.webView.evaluateJavascript(ReaderExtractor.SCRIPT, result -> {
            ReaderHtml.Article article = ReaderExtractor.parse(result, pageUrl, domain);
            if (article == null) {
                Toast.makeText(host, R.string.reader_unavailable,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            ReaderActivity.pendingArticle = article;
            ReaderActivity.pendingNightDefault =
                    host.browserSettings.isNightModeActive();
            host.startActivity(new Intent(host, ReaderActivity.class));
        });
    }

    void showFindInPageDialog() {
        if (host.webView == null) {
            return;
        }
        final WebView target = host.webView;
        EditText input = new EditText(host);
        input.setSingleLine(true);
        input.setHint(R.string.find_in_page_hint);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        input.setSelectAllOnFocus(true);
        int pad = host.dp(20);
        input.setPadding(pad, host.dp(12), pad, host.dp(12));
        target.setFindListener((activeMatchOrdinal, numberOfMatches, isDoneCounting) -> {
            if (isDoneCounting) {
                Toast.makeText(host, numberOfMatches == 0
                        ? host.getString(R.string.find_no_matches)
                        : host.getString(R.string.find_matches, numberOfMatches),
                        Toast.LENGTH_SHORT).show();
            }
        });
        AlertDialog dialog = new AlertDialog.Builder(host)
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
                    input.setError(host.getString(R.string.find_in_page_hint));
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

    void showPageSourceDialog() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.webView == null || tab.start) {
            Toast.makeText(host, R.string.no_page_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        View content = host.getLayoutInflater().inflate(R.layout.dialog_page_source, null);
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
                result -> host.runOnUiThread(() -> {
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
        copyBtn.setOnClickListener(v -> host.copyToClipboard(sourceView.getText().toString()));
        shareBtn.setOnClickListener(v -> {
            Intent shareIntent = new Intent(Intent.ACTION_SEND);
            shareIntent.setType("text/plain");
            shareIntent.putExtra(Intent.EXTRA_TEXT, sourceView.getText().toString());
            try {
                host.startActivity(Intent.createChooser(shareIntent,
                        host.getString(R.string.view_page_source)));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            }
        });
        dialog.setContentView(content);
        dialog.show();
    }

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
            host.browserTopBar.setVisibility(show ? View.GONE : View.VISIBLE);
        }
        host.updateBottomNavigationVisibility(false);
        host.updateFloatingMediaVisibility();
        if (show) {
            host.setBottomNavActive(R.id.navHome);
            host.startScreen.bringToFront();
            tab.webView.setVisibility(View.GONE);
            host.tabManager.rebuildTabStrip();
        } else {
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


    private static final String ROW_TYPE_KEY = "KEY";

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

    /** Registers for in-app media download progress; called from the activity's onCreate. */
    void attachMediaDownloads() {
        FastDownloadManager.get(host).addListener(mediaDownloadListener);
    }

    /** Removes the download listener and clears card state; called from onDestroy. */
    void detachMediaDownloads() {
        FastDownloadManager.get(host).removeListener(mediaDownloadListener);
        mediaDownloadRows.clear();
    }

    /** Live UI state for one media card's download button while its dialog is open. */
    private static final class MediaDownloadRow {
        String itemUrl;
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

    void showMediaListDialog() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.sniffer == null) {
            return;
        }
        final MediaSniffer sniffer = tab.sniffer;
        final List<MediaItem> items = sniffer.getItems();
        final List<MediaSniffer.ClearKeyEntry> keys = sniffer.getClearKeyEntries();
        if (items.isEmpty() && keys.isEmpty()) {
            Toast.makeText(host, R.string.media_none, Toast.LENGTH_SHORT).show();
            return;
        }

        // One row per captured video: quality versions of the same video are grouped
        // (see MediaGrouper + manifest relationships learned by the sniffer).
        final Map<String, List<MediaItem>> groups = new LinkedHashMap<>();
        for (MediaItem item : items) {
            groups.computeIfAbsent(sniffer.groupKeyFor(item),
                    k -> new ArrayList<>()).add(item);
        }

        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        View content = host.getLayoutInflater().inflate(R.layout.dialog_media_list, null);
        LinearLayout mediaList = content.findViewById(R.id.mediaList);
        TextView titleView = content.findViewById(R.id.dialogTitle);
        TextView clearAllBtn = content.findViewById(R.id.btnClearAll);

        // Matched ClearKeys live inside their MPD card and are not double-counted.
        List<List<MediaItem>> groupList = new ArrayList<>(groups.values());
        List<ClearKeyMatcher.GroupInfo> groupInfos = new ArrayList<>();
        for (List<MediaItem> versions : groupList) {
            ClearKeyMatcher.GroupInfo info = new ClearKeyMatcher.GroupInfo();
            for (MediaItem version : versions) {
                info.urls.add(version.url);
                info.kids.addAll(version.kids);
            }
            groupInfos.add(info);
        }
        List<ClearKeyMatcher.KeyInfo> keyInfos = new ArrayList<>();
        for (MediaSniffer.ClearKeyEntry key : keys) {
            keyInfos.add(new ClearKeyMatcher.KeyInfo(key.kid, key.key, key.mpd));
        }
        ClearKeyMatcher.Result keyMatch = ClearKeyMatcher.match(groupInfos, keyInfos);
        titleView.setText(host.getString(R.string.media_title,
                groups.size() + keyMatch.unmatched.size()));

        clearAllBtn.setOnClickListener(v -> {
            sniffer.reset();
            dialog.dismiss();
            host.updateMediaButton(0);
        });

        mediaDownloadRows.clear();
        final boolean[] sheetOpen = {true};
        dialog.setOnDismissListener(d -> {
            sheetOpen[0] = false;
            mediaDownloadRows.clear();
        });

        // Only unmatched ClearKeys get their own row.
        for (ClearKeyMatcher.KeyInfo key : keyMatch.unmatched) {
            View itemView = host.getLayoutInflater().inflate(R.layout.item_media, mediaList, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            itemView.findViewById(R.id.mediaDownloadBtn).setVisibility(View.GONE);
            itemView.findViewById(R.id.mediaPlayBtn).setVisibility(View.GONE);
            mediaType.setText(ROW_TYPE_KEY);
            mediaTitle.setText(key.kid + ":" + key.key);
            mediaTitle.setTypeface(android.graphics.Typeface.MONOSPACE);
            mediaTitle.setTextIsSelectable(true);
            String payload = key.line();
            mediaUrl.setText(key.mpd == null || key.mpd.isEmpty()
                    ? payload : key.mpd);
            mediaMeta.setVisibility(View.GONE);
            itemView.findViewById(R.id.mediaCopyBtn)
                    .setOnClickListener(v -> host.copyToClipboard(payload));
            itemView.setOnClickListener(v -> host.copyToClipboard(payload));
            itemView.setOnLongClickListener(v -> {
                host.copyToClipboard(payload);
                return true;
            });
            mediaList.addView(itemView);
        }

        for (int groupIndex = 0; groupIndex < groupList.size(); groupIndex++) {
            final List<MediaItem> versions = groupList.get(groupIndex);
            View itemView = host.getLayoutInflater().inflate(R.layout.item_media, mediaList, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            TextView drmIndicator = itemView.findViewById(R.id.mediaDrmIndicator);
            ImageButton downloadBtn = itemView.findViewById(R.id.mediaDownloadBtn);
            ImageButton playBtn = itemView.findViewById(R.id.mediaPlayBtn);
            ImageButton copyBtn = itemView.findViewById(R.id.mediaCopyBtn);

            final MediaItem[] defaultItem = {pickDefaultVersion(versions, sniffer)};
            mediaType.setText(defaultItem[0].type);
            mediaTitle.setText(mediaName(defaultItem[0].url));
            mediaUrl.setText(shortUrl(defaultItem[0].url));
            boolean hasClearKey = false;
            for (MediaItem v : versions) {
                hasClearKey |= v.hasClearKey();
            }
            drmIndicator.setVisibility(hasClearKey ? View.VISIBLE : View.GONE);

            final MediaDownloadRow downloadRow = new MediaDownloadRow(
                    defaultItem[0].url, downloadBtn, mediaUrl,
                    mediaUrl.getText().toString());
            Runnable refreshMeta = () -> {
                defaultItem[0] = pickDefaultVersion(versions, sniffer);
                mediaType.setText(defaultItem[0].type);
                mediaMeta.setText(groupMetaLine(versions, sniffer));
                mediaMeta.setVisibility(View.VISIBLE);
            };
            refreshMeta.run();
            for (MediaItem version : versions) {
                sniffer.requestMeta(version, meta -> {
                    if (sheetOpen[0]) {
                        refreshMeta.run();
                    }
                });
            }

            // Reflect a download already running for any version when reopening.
            for (MediaItem version : versions) {
                FastDownloadManager.Task active = findActiveMediaTask(version.url);
                if (active != null) {
                    downloadRow.itemUrl = version.url;
                    downloadRow.taskId = active.id;
                    mediaDownloadRows.put(version.url, downloadRow);
                    applyMediaTaskState(downloadRow, active);
                    break;
                }
            }

            downloadBtn.setOnClickListener(v -> {
                java.util.function.Consumer<MediaItem> start = chosen -> {
                    downloadRow.itemUrl = chosen.url;
                    downloadRow.taskId = null;
                    downloadRow.terminalShown = false;
                    mediaDownloadRows.put(chosen.url, downloadRow);
                    if (host.permissionManager.needsLegacyStoragePermission()) {
                        pendingMediaDownload = chosen;
                        host.permissionManager.requestLegacyStoragePermission();
                        return;
                    }
                    startMediaDownload(chosen, downloadRow);
                };
                if (versions.size() > 1) {
                    showVersionChooser(versions, sniffer, start);
                } else {
                    start.accept(defaultItem[0]);
                }
            });
            playBtn.setOnClickListener(v -> playMedia(defaultItem[0], dialog));
            copyBtn.setOnClickListener(v -> {
                if (versions.size() > 1) {
                    showVersionChooser(versions, sniffer,
                            chosen -> host.copyToClipboard(chosen.url));
                } else {
                    host.copyToClipboard(defaultItem[0].url);
                }
            });
            itemView.setOnClickListener(v -> playMedia(defaultItem[0], dialog));
            itemView.setOnLongClickListener(v -> {
                if (versions.size() > 1) {
                    showVersionChooser(versions, sniffer,
                            chosen -> host.copyToClipboard(chosen.url));
                } else {
                    host.copyToClipboard(defaultItem[0].url);
                }
                return true;
            });
            List<ClearKeyMatcher.KeyInfo> matchedKeys = keyMatch.byGroup.get(groupIndex);
            if (matchedKeys != null && !matchedKeys.isEmpty()) {
                LinearLayout keySection = itemView.findViewById(R.id.mediaKeySection);
                keySection.setVisibility(View.VISIBLE);
                String mpdUrl = defaultItem[0].url;
                for (ClearKeyMatcher.KeyInfo key : matchedKeys) {
                    if (key.mpd != null && !key.mpd.isEmpty()) {
                        mpdUrl = key.mpd;
                        break;
                    }
                }
                final String cardUrl = mpdUrl;
                TextView urlLine = new TextView(host);
                urlLine.setText(cardUrl);
                urlLine.setTextSize(12);
                urlLine.setTextIsSelectable(true);
                urlLine.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                keySection.addView(urlLine);
                for (ClearKeyMatcher.KeyInfo key : matchedKeys) {
                    TextView keyLine = new TextView(host);
                    keyLine.setText(key.line());
                    keyLine.setTypeface(android.graphics.Typeface.MONOSPACE);
                    keyLine.setTextSize(12);
                    keyLine.setTextIsSelectable(true);
                    keyLine.setTextColor(host.resolveThemeColor(
                            com.google.android.material.R.attr.colorOnSurface));
                    keySection.addView(keyLine);
                }
                LinearLayout buttons = new LinearLayout(host);
                buttons.setOrientation(LinearLayout.HORIZONTAL);
                String keyLines = ClearKeyMatcher.keyLines(matchedKeys);
                buttons.addView(copyButton(R.string.copy_url,
                        v -> host.copyToClipboard(cardUrl)));
                buttons.addView(copyButton(R.string.copy_key,
                        v -> host.copyToClipboard(keyLines)));
                buttons.addView(copyButton(R.string.copy_both,
                        v -> host.copyToClipboard(cardUrl + "\n" + keyLines)));
                keySection.addView(buttons);
                drmIndicator.setVisibility(View.VISIBLE);
            }
            mediaList.addView(itemView);
        }

        dialog.setContentView(content);
        dialog.show();
        // Refresh if a ClearKey arrives while the sheet is open (coalesced poll).
        final String keySignature = keySignature(keys);
        final android.os.Handler pollHandler =
                new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!sheetOpen[0] || !dialog.isShowing()) {
                    return;
                }
                if (!keySignature(sniffer.getClearKeyEntries()).equals(keySignature)) {
                    dialog.dismiss();
                    showMediaListDialog();
                    return;
                }
                pollHandler.postDelayed(this, 1500L);
            }
        };
        pollHandler.postDelayed(poll, 1500L);
    }

    private android.widget.Button copyButton(int labelRes, View.OnClickListener click) {
        android.widget.Button button = new android.widget.Button(host, null,
                android.R.attr.borderlessButtonStyle);
        button.setText(labelRes);
        button.setAllCaps(false);
        button.setMinHeight(host.dp(48));
        button.setOnClickListener(click);
        return button;
    }

    private static String keySignature(List<MediaSniffer.ClearKeyEntry> keys) {
        StringBuilder out = new StringBuilder();
        for (MediaSniffer.ClearKeyEntry key : keys) {
            out.append(key.kid).append(':').append(key.key).append(';');
        }
        return out.toString();
    }

    /** Master playlist first (player adapts), else the highest known quality. */
    @NonNull
    static MediaItem pickDefaultVersion(@NonNull List<MediaItem> versions,
                                        @NonNull MediaSniffer sniffer) {
        MediaItem best = versions.get(0);
        int bestScore = -1;
        for (MediaItem item : versions) {
            int score = qualityRank(sniffer.cachedMeta(item));
            String path = item.url.toLowerCase(Locale.ROOT);
            boolean master = (MediaItem.TYPE_HLS.equals(item.type)
                    || MediaItem.TYPE_DASH.equals(item.type))
                    && (path.contains("master") || path.contains("playlist")
                    || path.contains("manifest")
                    || sniffer.cachedMeta(item).variantCount > 1);
            if (master) {
                score += 100000;
            }
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    static int qualityRank(@NonNull MediaMeta meta) {
        int rank = 0;
        if (meta.quality != null) {
            String q = meta.quality.toLowerCase(Locale.ROOT);
            if (q.contains("8k")) {
                rank = 4320;
            } else if (q.contains("4k")) {
                rank = 2160;
            } else {
                java.util.regex.Matcher m =
                        java.util.regex.Pattern.compile("(\\d{3,4})p").matcher(q);
                if (m.find()) {
                    rank = Integer.parseInt(m.group(1));
                }
            }
        }
        return rank * 1000 + (int) Math.min(999, meta.bitrateBps / 100000);
    }

    @NonNull
    String groupMetaLine(@NonNull List<MediaItem> versions,
                         @NonNull MediaSniffer sniffer) {
        if (versions.size() == 1) {
            return sniffer.cachedMeta(versions.get(0)).displayLine();
        }
        List<MediaItem> sorted = sortedVersions(versions, sniffer);
        List<String> parts = new ArrayList<>();
        java.util.Set<String> seenQuality = new java.util.LinkedHashSet<>();
        java.util.Set<String> formats = new java.util.LinkedHashSet<>();
        for (MediaItem item : sorted) {
            MediaMeta meta = sniffer.cachedMeta(item);
            if (meta.quality != null) {
                seenQuality.add(meta.quality);
            }
            formats.add(meta.format);
        }
        parts.addAll(seenQuality);
        if (parts.isEmpty()) {
            parts.add(host.getString(R.string.media_versions, versions.size()));
        }
        parts.addAll(formats);
        MediaMeta defaultMeta = sniffer.cachedMeta(pickDefaultVersion(versions, sniffer));
        if (defaultMeta.sizeBytes > 0) {
            parts.add((defaultMeta.sizeEstimated ? "~" : "")
                    + MediaMeta.formatSize(defaultMeta.sizeBytes));
        }
        return String.join(" \u00B7 ", parts);
    }

    @NonNull
    static List<MediaItem> sortedVersions(@NonNull List<MediaItem> versions,
                                          @NonNull MediaSniffer sniffer) {
        List<MediaItem> sorted = new ArrayList<>(versions);
        sorted.sort((a, b) -> Integer.compare(
                qualityRank(sniffer.cachedMeta(b)),
                qualityRank(sniffer.cachedMeta(a))));
        return sorted;
    }

    /** Lets the user pick which quality version Download/Copy acts on. */
    void showVersionChooser(@NonNull List<MediaItem> versions,
                            @NonNull MediaSniffer sniffer,
                            @NonNull java.util.function.Consumer<MediaItem> action) {
        List<MediaItem> sorted = sortedVersions(versions, sniffer);
        String[] labels = new String[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            MediaItem item = sorted.get(i);
            labels[i] = sniffer.cachedMeta(item).displayLine()
                    + " \u00B7 " + mediaName(item.url);
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(host)
                .setTitle(R.string.media_choose_quality)
                .setItems(labels, (d, which) -> action.accept(sorted.get(which)))
                .show();
    }

    @Nullable
    FastDownloadManager.Task findActiveMediaTask(@NonNull String url) {
        FastDownloadManager.Task newest = null;
        for (FastDownloadManager.Task task : FastDownloadManager.get(host).getTasks()) {
            if (task.isActive() && url.equals(task.url)) {
                if (newest == null || task.createdAt > newest.createdAt) {
                    newest = task;
                }
            }
        }
        return newest;
    }

    @NonNull
    Map<String, String> buildMediaHeaders(@NonNull MediaItem item) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = host.getActiveTab();
        String itemHost = host.extractDomain(item.url);
        String pageHost = tab == null ? "" : host.extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab != null && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && host.webView != null) {
            merged.put("User-Agent", host.webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = host.resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }
        return merged;
    }

    @Nullable
    static String takeHeaderIgnoreCase(@NonNull Map<String, String> headers,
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
    static String mediaMimeType(@NonNull MediaItem item) {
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

    @NonNull
    static String mediaDownloadFileName(@NonNull MediaItem item) {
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

    void startMediaDownload(@NonNull MediaItem item, @Nullable MediaDownloadRow row) {
        if (item.url == null || item.url.isEmpty()) {
            Toast.makeText(host, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        host.permissionManager.requestNotificationPermission();
        Map<String, String> headers = buildMediaHeaders(item);
        String userAgent = takeHeaderIgnoreCase(headers, "User-Agent");
        String referer = takeHeaderIgnoreCase(headers, "Referer");
        String cookie = takeHeaderIgnoreCase(headers, "Cookie");
        String fileName = mediaDownloadFileName(item);
        String mimeType = mediaMimeType(item);

        FastDownloadManager.Task task = null;
        try {
            task = FastDownloadManager.get(host).startDownload(
                    item.url, userAgent, null, mimeType, referer,
                    headers, fileName, cookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Media download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(host, task.isWaitingForWifi()
                            ? host.getString(R.string.download_waiting_for_wifi)
                            : host.getString(R.string.download_started, task.fileName),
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

    void enqueueSystemMediaDownload(@NonNull MediaItem item, @NonNull String fileName,
                                            @NonNull String mimeType, @Nullable String userAgent,
                                            @Nullable String referer, @Nullable String cookie,
                                            @NonNull Map<String, String> extraHeaders) {
        try {
            DownloadManager.Request request =
                    new DownloadManager.Request(Uri.parse(item.url));
            if (FastDownloadManager.get(host).isWifiOnly()) {
                request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
            }
            request.setMimeType(mimeType);
            request.setTitle(fileName);
            request.setDescription(host.extractDomain(item.url));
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
            if (host.browserSettings.isDnt()) {
                request.addRequestHeader("DNT", "1");
            }
            DownloadManager manager = (DownloadManager) host.getSystemService(android.content.Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(host,
                        host.getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
                return;
            }
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "System media download failed", e);
        }
        Toast.makeText(host, R.string.download_failed, Toast.LENGTH_SHORT).show();
    }

    void onFastDownloadsChanged() {
        if (mediaDownloadRows.isEmpty()) {
            return;
        }
        FastDownloadManager manager = FastDownloadManager.get(host);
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

    void applyMediaTaskState(@NonNull MediaDownloadRow row,
                                     @NonNull FastDownloadManager.Task task) {
        if (task.status == FastDownloadManager.STATUS_PAUSED) {
            // Paused downloads can be resumed by tapping the same button again.
            row.terminalShown = false;
            row.button.setEnabled(true);
            row.button.setAlpha(1f);
            int percent = task.getProgressPercent();
            if (task.isWaitingForWifi()) {
                row.urlView.setText(host.getString(R.string.download_waiting_for_wifi));
            } else {
                row.urlView.setText(percent >= 0
                        ? host.getString(R.string.download_paused_progress, percent)
                        : host.getString(R.string.download_paused));
            }
            return;
        }
        if (task.isRunningOrQueued()) {
            row.terminalShown = false;
            row.button.setEnabled(false);
            row.button.setAlpha(0.45f);
            int percent = task.getProgressPercent();
            row.urlView.setText(percent >= 0
                    ? host.getString(R.string.download_progress, percent)
                    : host.getString(R.string.download_pending));
            return;
        }
        row.button.setEnabled(true);
        row.button.setAlpha(1f);
        row.urlView.setText(row.originalUrlText);
        if (task.status == FastDownloadManager.STATUS_COMPLETED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(host,
                        host.getString(R.string.media_downloaded,
                                task.fileName == null ? "" : task.fileName),
                        Toast.LENGTH_LONG).show();
            }
        } else if (task.status == FastDownloadManager.STATUS_FAILED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(host, R.string.download_failed, Toast.LENGTH_LONG).show();
            }
        } else {
            // Canceled by the user: return the card to its idle state silently.
            row.terminalShown = true;
            mediaDownloadRows.remove(row.itemUrl);
        }
    }

    void playMedia(@NonNull MediaItem item, @Nullable android.app.Dialog dialog) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = host.getActiveTab();
        String itemHost = host.extractDomain(item.url);
        String pageHost = tab == null ? "" : host.extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && host.webView != null) {
            merged.put("User-Agent", host.webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = host.resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }

        Bundle headerBundle = new Bundle();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            headerBundle.putString(entry.getKey(), entry.getValue());
        }

        Intent intent = new Intent(host, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_URL, item.url);
        intent.putExtra(PlayerActivity.EXTRA_TITLE, item.title);
        intent.putExtra(PlayerActivity.EXTRA_HEADERS, headerBundle);
        intent.putExtra(PlayerActivity.EXTRA_TYPE, item.type);
        // Isolated private host.tabs must never let the player read the default profile's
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
                Toast.makeText(host, R.string.dash_no_key, Toast.LENGTH_LONG).show();
            }
        }

        try {
            host.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        if (dialog != null) {
            dialog.dismiss();
        }
    }

    @NonNull
    static String mediaName(@NonNull String url) {
        Uri uri = Uri.parse(url);
        String last = uri.getLastPathSegment();
        if (last != null && !last.isEmpty()) {
            return last;
        }
        String host = uri.getHost();
        return host != null ? host : shortUrl(url);
    }

    @NonNull
    static String shortUrl(@NonNull String url) {
        return url.length() > 72 ? url.substring(0, 69) + "..." : url;
    }

    @NonNull
    static String shortHex(@NonNull String hex) {
        if (hex.length() <= 12) {
            return hex;
        }
        return hex.substring(0, 6) + "…" + hex.substring(hex.length() - 4);
    }

    void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType) {
        enqueueDownload(url, userAgent, contentDisposition, mimeType, host.getActiveTab());
    }

    void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType,
                                 @Nullable Tab originTab) {
        if (url == null || url.isEmpty()) {
            Toast.makeText(host, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        // Resolve the cookie from the originating tab's profile now. Isolated private
        // host.tabs never consult the default profile's CookieManager, including after a
        // retry or process restart.
        boolean isolatedPrivate = originTab != null && originTab.incognito
                && originTab.incognitoProfile;
        boolean allowGlobalCookie = !isolatedPrivate;
        String cookie = url.startsWith("https://") ? host.resolveCookieForUrl(originTab, url) : null;
        if (host.permissionManager.needsLegacyStoragePermission()) {
            pendingUrl = url;
            pendingUserAgent = userAgent;
            pendingContentDisposition = contentDisposition;
            pendingMimeType = mimeType;
            pendingReferer = originTab == null ? null : originTab.url;
            pendingDownloadCookie = cookie;
            pendingDownloadAllowGlobalCookie = allowGlobalCookie;
            host.permissionManager.requestLegacyStoragePermission();
            return;
        }
        enqueueDownloadNow(url, userAgent, contentDisposition, mimeType,
                originTab == null ? null : originTab.url, cookie, allowGlobalCookie);
    }

    void enqueueDownloadNow(String url, String userAgent,
                                    String contentDisposition, String mimeType,
                                    @Nullable String referer, @Nullable String cookie,
                                    boolean allowGlobalCookie) {
        host.permissionManager.requestNotificationPermission();
        FastDownloadManager.Task task = null;
        try {
            // For isolated private host.tabs the already-resolved cookie is forced (even
            // when null/empty) and global fallback stays disabled. Normal host.tabs keep
            // the original allow-fallback behaviour so resume can restore the cookie.
            task = FastDownloadManager.get(host).startDownload(
                    url, userAgent, contentDisposition, mimeType, referer,
                    null, null, allowGlobalCookie ? null : cookie, allowGlobalCookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Fast download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(host, host.getString(R.string.download_started, task.fileName),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        enqueueSystemDownload(url, userAgent, contentDisposition, mimeType,
                cookie, allowGlobalCookie);
    }

    void enqueueSystemDownload(String url, String userAgent,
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
            request.setDescription(host.extractDomain(url));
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
            if (host.browserSettings.isDnt()) {
                request.addRequestHeader("DNT", "1");
            }

            DownloadManager manager = (DownloadManager) host.getSystemService(android.content.Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(host,
                        host.getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(host, R.string.download_failed, Toast.LENGTH_SHORT).show();
        }
    }

    void onStoragePermissionResult(@NonNull int[] grantResults) {
        boolean storageGranted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingUrl != null) {
            if (storageGranted) {
                enqueueDownloadNow(pendingUrl, pendingUserAgent,
                        pendingContentDisposition, pendingMimeType, pendingReferer,
                        pendingDownloadCookie, pendingDownloadAllowGlobalCookie);
            } else {
                Toast.makeText(host, R.string.download_storage_denied,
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
                Toast.makeText(host, R.string.download_storage_denied,
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private BottomSheetDialog bookmarksSheet;
    private BottomSheetDialog historySheet;

    /** Mutable paging state for one history sheet. */
    private static final class HistoryPageState {
        int offset;
        int generation;
        boolean loading;
        boolean hasMore = true;
        final java.util.Set<String> renderedHeaders = new java.util.HashSet<>();
    }

    void showBookmarksDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        bookmarksSheet = dialog;
        View content = host.getLayoutInflater().inflate(R.layout.dialog_bookmarks, null);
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
            importBtn.setOnClickListener(v -> host.requestImportBackup(MainActivity.BackupTarget.BOOKMARKS));
        }
        View exportBtn = content.findViewById(R.id.bookmarksExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> host.requestExportBackup(MainActivity.BackupTarget.BOOKMARKS));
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
                    host.fitSheetScrollHeight(dialog, content, scroll);
                }
            });
        }
    }

    void populateBookmarksSheetList(@NonNull LinearLayout list,
                                            @NonNull TextView emptyState,
                                            @NonNull BottomSheetDialog dialog) {
        list.removeAllViews();
        List<BookmarkStore.Bookmark> bookmarks = host.bookmarkStore.getAll();
        emptyState.setVisibility(bookmarks.isEmpty() ? View.VISIBLE : View.GONE);
        for (final BookmarkStore.Bookmark bookmark : bookmarks) {
            View row = host.getLayoutInflater().inflate(R.layout.item_bookmark_row, list, false);
            TextView title = row.findViewById(R.id.bookmarkRowTitle);
            TextView domain = row.findViewById(R.id.bookmarkRowDomain);
            ImageView favicon = row.findViewById(R.id.bookmarkRowFavicon);
            title.setText(bookmark.title);
            String hostName = host.extractDomain(bookmark.url);
            domain.setText(hostName.isEmpty() ? bookmark.url : hostName);
            if (host.faviconLoader != null) {
                host.faviconLoader.load(bookmark.url, favicon, iconFor(bookmark.url));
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

    void refreshBookmarksSheet() {
        if (bookmarksSheet != null && bookmarksSheet.isShowing()) {
            bookmarksSheet.dismiss();
            showBookmarksDialog();
        }
    }

    void refreshHistorySheet() {
        if (historySheet != null && historySheet.isShowing()) {
            historySheet.dismiss();
            showHistoryDialog();
        }
    }

    void showHistoryDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        historySheet = dialog;
        View content = host.getLayoutInflater().inflate(R.layout.dialog_history, null);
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
                    host.historyStore.searchHistory(query, results -> {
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
            importBtn.setOnClickListener(v -> host.requestImportBackup(MainActivity.BackupTarget.HISTORY));
        }
        View exportBtn = content.findViewById(R.id.historyExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> host.requestExportBackup(MainActivity.BackupTarget.HISTORY));
        }

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (historySheet == dialog) {
                historySheet = null;
            }
        });
        dialog.show();
    }

    void loadHistoryPage(@NonNull BottomSheetDialog dialog,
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
        host.historyStore.getHistoryPage(HistoryStore.PAGE_SIZE, requestedOffset, grouped -> {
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

    void addHistoryHeader(@NonNull LinearLayout historyList, @NonNull String headerText) {
        TextView header = new TextView(host);
        header.setText(headerText);
        header.setTextColor(host.getColor(R.color.mt_on_surface_variant));
        header.setTextSize(12f);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        header.setPadding(host.dp(16), host.dp(16), host.dp(16), host.dp(4));
        historyList.addView(header);
    }

    void addHistoryItemToList(@NonNull LinearLayout historyList, @NonNull HistoryStore.HistoryItem item, @Nullable BottomSheetDialog dialog) {
        View itemView = host.getLayoutInflater().inflate(R.layout.item_history, historyList, false);
        ImageView favicon = itemView.findViewById(R.id.historyFavicon);
        TextView title = itemView.findViewById(R.id.historyTitle);
        TextView domain = itemView.findViewById(R.id.historyDomain);
        TextView time = itemView.findViewById(R.id.historyTime);
        ImageButton deleteBtn = itemView.findViewById(R.id.historyDeleteBtn);

        title.setText(item.title);
        String domainName = host.extractDomain(item.url);
        domain.setText(domainName);
        time.setText(formatTime(item.visitTime));

        // Load favicon
        if (host.faviconLoader != null) {
            host.faviconLoader.load(item.url, favicon, iconFor(item.url));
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
            host.historyStore.deleteItem(item.id, success -> {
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
                    Toast.makeText(host, R.string.history_item_deleted, Toast.LENGTH_SHORT).show();
                }
            });
        });

        historyList.addView(itemView);
    }

    void showClearHistoryRangeDialog(@Nullable BottomSheetDialog parentDialog) {
        // Keep the history sheet open underneath so Cancel returns to it.

        String[] options = {host.getString(R.string.clear_last_hour), host.getString(R.string.clear_today), host.getString(R.string.clear_all_time)};
        new AlertDialog.Builder(host)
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
                    host.historyStore.clearRange(fromTime, now, success -> {
                        if (success) {
                            Toast.makeText(host, R.string.history_cleared, Toast.LENGTH_SHORT).show();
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

    long getDayStart(long timestamp) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    String formatTime(long timestamp) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault());
        return sdf.format(new java.util.Date(timestamp));
    }
}
