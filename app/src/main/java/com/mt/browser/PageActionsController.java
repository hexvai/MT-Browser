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

/** Extracted from BrowserController (behavior-preserving split). */
final class PageActionsController {
    private final MainActivity host;
    private final BrowserController browser;

    PageActionsController(MainActivity host, BrowserController browser) {
        this.host = host;
        this.browser = browser;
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
        browser.updateBookmarkButton();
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
        final boolean incognito = tab.incognito;
        tab.webView.evaluateJavascript(ReaderExtractor.SCRIPT, result -> {
            ReaderHtml.Article article = ReaderExtractor.parse(result, pageUrl, domain);
            if (article != null) {
                openReader(article, incognito);
                return;
            }
            // No clear article structure: try visible-text fallback before
            // giving up, and say so plainly when even that has too little.
            tab.webView.evaluateJavascript(ReaderExtractor.FALLBACK_SCRIPT,
                    fallbackResult -> {
                        ReaderHtml.Article fallback = ReaderExtractor
                                .parseFallback(fallbackResult, pageUrl, domain);
                        if (fallback == null) {
                            Toast.makeText(host, R.string.reader_unavailable,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        openReader(fallback, incognito);
                    });
        });
    }

    private void openReader(ReaderHtml.Article article, boolean incognito) {
        ReaderActivity.pendingArticle = article;
        ReaderActivity.pendingIncognito = incognito;
        ReaderActivity.pendingNightDefault =
                host.browserSettings.isNightModeActive();
        host.startActivity(new Intent(host, ReaderActivity.class));
    }

    /** Saved reader articles list (Phase 4); tap reopens in Reader. */
    void showSavedArticles() {
        java.util.List<ReaderLogic.Saved> saved = SavedArticles.list(host);
        if (saved.isEmpty()) {
            Toast.makeText(host, R.string.reader_saved_empty,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] labels = new CharSequence[saved.size()];
        for (int i = 0; i < saved.size(); i++) {
            ReaderHtml.Article a = saved.get(i).article;
            labels[i] = (a.title.isEmpty() ? a.domain : a.title)
                    + "\n" + a.domain + " · "
                    + host.getString(R.string.reader_minutes,
                            ReaderLogic.readingMinutes(a));
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.reader_saved)
                .setItems(labels, (dialog, which) -> {
                    ReaderLogic.Saved item = saved.get(which);
                    new AlertDialog.Builder(host)
                            .setTitle(item.article.title.isEmpty()
                                    ? item.article.domain : item.article.title)
                            .setMessage(item.article.url)
                            .setPositiveButton(R.string.reader_open, (d, w) ->
                                    openReader(item.article, false))
                            .setNeutralButton(R.string.reader_export_text, (d, w) ->
                                    exportArticleText(item.article))
                            .setNegativeButton(R.string.delete, (d, w) -> {
                                SavedArticles.delete(host, item.id);
                                Toast.makeText(host, R.string.reader_deleted,
                                        Toast.LENGTH_SHORT).show();
                            })
                            .show();
                })
                .setNegativeButton(R.string.close, null)
                .show();
    }

    void exportArticleText(ReaderHtml.Article article) {
        String name = PdfNames.pdfFileName(article.title, article.domain)
                .replaceAll("\\.pdf$", ".txt");
        new InspectorExporter(host,
                java.util.concurrent.Executors.newSingleThreadExecutor())
                .saveText(name, ReaderLogic.toPlainText(article));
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
            browser.showKeyboard(input);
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

    /**
     * Fetches the current page HTML (capped at 200k chars) for the page
     * source dialog and the DevTools Source tab. Callback on UI thread,
     * null when unavailable.
     */
    void fetchPageSource(Tab tab,
                         java.util.function.Consumer<String> callback) {
        if (tab == null || tab.webView == null || tab.start) {
            callback.accept(null);
            return;
        }
        tab.webView.evaluateJavascript(
                "(function(){var h=document.documentElement.outerHTML;"
                        + "return h.length>200000?h.substring(0,200000)+'\\n<!-- truncated -->':h;})();",
                result -> host.runOnUiThread(() -> {
                    String decoded = null;
                    if (result != null && !result.equals("null")) {
                        try {
                            decoded = new org.json.JSONTokener(result)
                                    .nextValue().toString();
                        } catch (Exception ignored) {
                            decoded = result;
                        }
                    }
                    callback.accept(decoded);
                }));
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
        fetchPageSource(tab, decoded -> {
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
        });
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

}
