package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Clean article view. The extracted article arrives through a static holder
 * (it can be far too large for an intent extra); the WebView runs with
 * JavaScript and file access disabled over sanitized HTML.
 *
 * <p>Phase 4: display settings (font size, line spacing, reading width,
 * theme — all persisted), save for offline reading (never from a private
 * tab), share link/text and export as .txt or PDF.
 */
public class ReaderActivity extends AppCompatActivity {

    private static final String PREFS = "mt_reader";
    private static final String KEY_FONT = "font_size";
    private static final String KEY_THEME = "theme";
    private static final String KEY_LINE_SPACING = "line_spacing";
    private static final String KEY_WIDTH = "reading_width";

    static ReaderHtml.Article pendingArticle;
    static boolean pendingNightDefault;
    static boolean pendingIncognito;

    private ReaderHtml.Article article;
    private boolean incognito;
    private WebView webView;
    private SharedPreferences prefs;
    private int fontSize;
    private int theme;
    private float lineSpacing;
    private int widthPx;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        article = pendingArticle;
        pendingArticle = null;
        incognito = pendingIncognito;
        pendingIncognito = false;
        if (article == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_reader);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        fontSize = prefs.getInt(KEY_FONT, 18);
        theme = prefs.getInt(KEY_THEME,
                pendingNightDefault ? ReaderHtml.THEME_DARK : ReaderHtml.THEME_LIGHT);
        lineSpacing = ReaderLogic.clampLineSpacing(
                prefs.getFloat(KEY_LINE_SPACING, ReaderLogic.DEFAULT_LINE_SPACING));
        widthPx = ReaderLogic.clampWidth(
                prefs.getInt(KEY_WIDTH, ReaderLogic.DEFAULT_WIDTH_PX));

        TextView domain = findViewById(R.id.readerDomain);
        int minutes = ReaderLogic.readingMinutes(article);
        domain.setText(minutes > 0
                ? article.domain + " · " + getString(R.string.reader_minutes, minutes)
                : article.domain);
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
        findViewById(R.id.readerSettings).setOnClickListener(v -> showDisplaySettings());
        findViewById(R.id.readerSave).setOnClickListener(v -> saveArticle());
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
        findViewById(R.id.readerShare).setOnClickListener(v -> showShareOptions());
        findViewById(R.id.readerPdf).setOnClickListener(v ->
                PagePdfSaver.save(this, webView, article.title, article.domain,
                        android.os.Build.VERSION.SDK_INT
                                <= android.os.Build.VERSION_CODES.P
                                && checkSelfPermission(
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED));
    }

    private void saveArticle() {
        if (incognito) {
            Toast.makeText(this, R.string.reader_save_private,
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean ok = SavedArticles.save(this, article);
        Toast.makeText(this, ok ? R.string.reader_saved_done
                        : R.string.reader_saved_full,
                Toast.LENGTH_SHORT).show();
    }

    private void showShareOptions() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.share)
                .setItems(new CharSequence[]{
                        getString(R.string.reader_share_link),
                        getString(R.string.reader_share_text),
                        getString(R.string.reader_export_text)}, (dialog, which) -> {
                    if (which == 2) {
                        String name = PdfNames.pdfFileName(article.title,
                                article.domain).replaceAll("\\.pdf$", ".txt");
                        exportText(name);
                        return;
                    }
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("text/plain");
                    share.putExtra(Intent.EXTRA_SUBJECT, article.title);
                    share.putExtra(Intent.EXTRA_TEXT, which == 0
                            ? article.url
                            : ReaderLogic.toPlainText(article));
                    try {
                        startActivity(Intent.createChooser(share,
                                getString(R.string.share)));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, R.string.no_app,
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Writes the article text to Downloads via MediaStore (API 29+). */
    private void exportText(String name) {
        String text = ReaderLogic.toPlainText(article);
        new Thread(() -> {
            boolean ok = false;
            try {
                if (android.os.Build.VERSION.SDK_INT
                        >= android.os.Build.VERSION_CODES.Q) {
                    android.content.ContentValues values =
                            new android.content.ContentValues();
                    values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                            name);
                    values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                            "text/plain");
                    values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS);
                    values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                    Uri uri = getContentResolver().insert(
                            android.provider.MediaStore.Downloads
                                    .EXTERNAL_CONTENT_URI, values);
                    if (uri != null) {
                        try (java.io.OutputStream out =
                                     getContentResolver().openOutputStream(uri)) {
                            if (out != null) {
                                out.write(text.getBytes(
                                        java.nio.charset.StandardCharsets.UTF_8));
                                ok = true;
                            }
                        }
                        android.content.ContentValues done =
                                new android.content.ContentValues();
                        done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                        getContentResolver().update(uri, done, null, null);
                    }
                } else {
                    java.io.File dir = android.os.Environment
                            .getExternalStoragePublicDirectory(
                                    android.os.Environment.DIRECTORY_DOWNLOADS);
                    if (dir != null && (dir.exists() || dir.mkdirs())) {
                        try (java.io.OutputStream out = new java.io.FileOutputStream(
                                new java.io.File(dir, name))) {
                            out.write(text.getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8));
                            ok = true;
                        }
                    }
                }
            } catch (Exception ignored) {
                ok = false;
            }
            boolean saved = ok;
            runOnUiThread(() -> Toast.makeText(this, saved
                            ? getString(R.string.inspector_saved, name)
                            : getString(R.string.inspector_save_failed),
                    Toast.LENGTH_LONG).show());
        }).start();
    }

    private void showDisplaySettings() {
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView fontLabel = label(getString(R.string.reader_font_size, fontSize));
        SeekBar fontBar = seek(14, 26, fontSize);
        TextView spacingLabel = label(getString(R.string.reader_line_spacing,
                String.format(java.util.Locale.US, "%.2f", lineSpacing)));
        SeekBar spacingBar = seek(130, 220, Math.round(lineSpacing * 100));
        TextView widthLabel = label(getString(R.string.reader_width, widthPx));
        SeekBar widthBar = seek(ReaderLogic.MIN_WIDTH_PX,
                ReaderLogic.MAX_WIDTH_PX, widthPx);

        SeekBar.OnSeekBarChangeListener listener =
                new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar bar, int progress,
                                                  boolean fromUser) {
                        fontSize = 14 + fontBar.getProgress();
                        lineSpacing = ReaderLogic.clampLineSpacing(
                                (130 + spacingBar.getProgress()) / 100f);
                        widthPx = ReaderLogic.clampWidth(
                                ReaderLogic.MIN_WIDTH_PX + widthBar.getProgress());
                        fontLabel.setText(getString(
                                R.string.reader_font_size, fontSize));
                        spacingLabel.setText(getString(
                                R.string.reader_line_spacing,
                                String.format(java.util.Locale.US, "%.2f",
                                        lineSpacing)));
                        widthLabel.setText(getString(
                                R.string.reader_width, widthPx));
                        render();
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar bar) {
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar bar) {
                        prefs.edit()
                                .putInt(KEY_FONT, fontSize)
                                .putFloat(KEY_LINE_SPACING, lineSpacing)
                                .putInt(KEY_WIDTH, widthPx)
                                .apply();
                    }
                };
        fontBar.setOnSeekBarChangeListener(listener);
        spacingBar.setOnSeekBarChangeListener(listener);
        widthBar.setOnSeekBarChangeListener(listener);

        box.addView(fontLabel);
        box.addView(fontBar);
        box.addView(spacingLabel);
        box.addView(spacingBar);
        box.addView(widthLabel);
        box.addView(widthBar);

        new AlertDialog.Builder(this)
                .setTitle(R.string.reader_display_settings)
                .setView(box)
                .setPositiveButton(R.string.done, null)
                .show();
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(14);
        view.setPadding(0, (int) (12 * getResources().getDisplayMetrics().density),
                0, 0);
        return view;
    }

    private SeekBar seek(int min, int max, int value) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        bar.setProgress(Math.max(0, Math.min(max - min, value - min)));
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    private void render() {
        String html = ReaderHtml.buildDocument(article, theme, fontSize,
                lineSpacing, widthPx);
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
