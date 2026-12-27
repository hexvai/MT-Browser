package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Clean article view. The extracted article arrives through a static holder
 * (it can be far too large for an intent extra); the WebView runs with
 * JavaScript and file access disabled over sanitized HTML.
 */
public class ReaderActivity extends AppCompatActivity {

    private static final String PREFS = "mt_reader";
    private static final String KEY_FONT = "font_size";
    private static final String KEY_THEME = "theme";

    static ReaderHtml.Article pendingArticle;
    static boolean pendingNightDefault;

    private ReaderHtml.Article article;
    private WebView webView;
    private int fontSize;
    private int theme;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        article = pendingArticle;
        pendingArticle = null;
        if (article == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_reader);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        fontSize = prefs.getInt(KEY_FONT, 18);
        theme = prefs.getInt(KEY_THEME,
                pendingNightDefault ? ReaderHtml.THEME_DARK : ReaderHtml.THEME_LIGHT);

        TextView domain = findViewById(R.id.readerDomain);
        domain.setText(article.domain);
        webView = findViewById(R.id.readerWebView);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(false);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setLoadsImagesAutomatically(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                                                    WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    Intent open = new Intent(ReaderActivity.this, MainActivity.class);
                    open.setAction(Intent.ACTION_VIEW);
                    open.setData(uri);
                    startActivity(open);
                    finish();
                }
                return true;
            }
        });
        render();

        findViewById(R.id.readerClose).setOnClickListener(v -> finish());
        findViewById(R.id.readerFontDown).setOnClickListener(v -> {
            fontSize = Math.max(14, fontSize - 1);
            prefs.edit().putInt(KEY_FONT, fontSize).apply();
            render();
        });
        findViewById(R.id.readerFontUp).setOnClickListener(v -> {
            fontSize = Math.min(26, fontSize + 1);
            prefs.edit().putInt(KEY_FONT, fontSize).apply();
            render();
        });
        findViewById(R.id.readerTheme).setOnClickListener(v -> {
            theme = (theme + 1) % 3;
            prefs.edit().putInt(KEY_THEME, theme).apply();
            render();
            Toast.makeText(this, theme == ReaderHtml.THEME_DARK
                    ? R.string.reader_theme_dark
                    : theme == ReaderHtml.THEME_SEPIA
                    ? R.string.reader_theme_sepia
                    : R.string.reader_theme_light, Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.readerShare).setOnClickListener(v -> {
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_SUBJECT, article.title);
            share.putExtra(Intent.EXTRA_TEXT, article.url);
            try {
                startActivity(Intent.createChooser(share, getString(R.string.share)));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.readerPdf).setOnClickListener(v ->
                PagePdfSaver.save(this, webView, article.title, article.domain,
                        android.os.Build.VERSION.SDK_INT
                                <= android.os.Build.VERSION_CODES.P
                                && checkSelfPermission(
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED));
    }

    private void render() {
        String html = ReaderHtml.buildDocument(article, theme, fontSize);
        webView.loadDataWithBaseURL(article.url, html, "text/html", "utf-8", null);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
