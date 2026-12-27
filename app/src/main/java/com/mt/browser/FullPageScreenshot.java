package com.mt.browser;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;

import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * Full-page screenshot by scrolling the WebView in viewport tiles and drawing
 * each slice into one bitmap. Fixed elements are hidden during capture so
 * sticky headers do not repeat; scroll position is restored afterwards.
 */
final class FullPageScreenshot {
    private FullPageScreenshot() {}

    private static final String HIDE_FIXED_JS =
            "(function(){window.__mtFixed=[];var all=document.querySelectorAll('*');"
            + "for(var i=0;i<all.length;i++){var e=all[i];"
            + "if(getComputedStyle(e).position==='fixed'){"
            + "window.__mtFixed.push([e,e.style.visibility]);e.style.visibility='hidden';}}})()";
    private static final String SHOW_FIXED_JS =
            "(function(){if(window.__mtFixed){for(var i=0;i<window.__mtFixed.length;i++)"
            + "window.__mtFixed[i][0].style.visibility=window.__mtFixed[i][1];"
            + "window.__mtFixed=null;}})()";

    static void capture(@NonNull Activity activity, @NonNull WebView webView,
                        @NonNull String title) {
        int width = webView.getWidth();
        int height = webView.getHeight();
        if (width <= 0 || height <= 0) {
            Toast.makeText(activity, R.string.screenshot_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, R.string.screenshot_capturing, Toast.LENGTH_SHORT).show();
        webView.evaluateJavascript(
                "Math.max(document.documentElement.scrollHeight,document.body?document.body.scrollHeight:0)",
                result -> {
                    int cssHeight = 0;
                    try {
                        cssHeight = (int) Double.parseDouble(
                                result == null ? "0" : result.replace("\"", ""));
                    } catch (Exception ignored) {}
                    if (cssHeight <= 0) {
                        cssHeight = (int) (webView.getContentHeight() * webView.getScale());
                    }
                    float scale = webView.getScale();
                    ScreenshotTiles.Plan plan = ScreenshotTiles.plan(width, cssHeight, 1f);
                    // cssHeight is in CSS px; device height = css * scale.
                    int deviceHeight = (int) Math.round(cssHeight * scale);
                    plan = ScreenshotTiles.plan(width, deviceHeight, 1f);
                    startTiles(activity, webView, title, plan);
                });
    }

    private static void startTiles(Activity activity, WebView webView, String title,
                                   ScreenshotTiles.Plan plan) {
        final int viewportHeight = webView.getHeight();
        final int originalScrollY = webView.getScrollY();
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(plan.outWidth, plan.outHeight,
                    Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError e) {
            Toast.makeText(activity, R.string.screenshot_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(0xFFFFFFFF);
        Handler handler = new Handler(Looper.getMainLooper());
        webView.evaluateJavascript(HIDE_FIXED_JS, ignored -> {
            int tiles = ScreenshotTiles.tileCount(plan.outHeight, viewportHeight);
            captureTile(activity, webView, title, plan, bitmap, canvas, handler,
                    0, tiles, viewportHeight, originalScrollY);
        });
    }

    private static void captureTile(Activity activity, WebView webView, String title,
                                    ScreenshotTiles.Plan plan, Bitmap bitmap, Canvas canvas,
                                    Handler handler, int tile, int tiles,
                                    int viewportHeight, int originalScrollY) {
        if (tile >= tiles) {
            webView.scrollTo(0, originalScrollY);
            webView.evaluateJavascript(SHOW_FIXED_JS, null);
            save(activity, bitmap, title, plan.truncated);
            return;
        }
        int y = tile * viewportHeight;
        webView.scrollTo(0, y);
        handler.postDelayed(() -> {
            canvas.save();
            canvas.translate(0, y);
            webView.draw(canvas);
            canvas.restore();
            captureTile(activity, webView, title, plan, bitmap, canvas, handler,
                    tile + 1, tiles, viewportHeight, originalScrollY);
        }, 120L);
    }

    private static void save(Activity activity, Bitmap bitmap, String title,
                             boolean truncated) {
        String name = PdfNames.pdfFileName(title, "screenshot")
                .replace(".pdf", "") + "-" + System.currentTimeMillis() + ".png";
        new Thread(() -> {
            Uri uri = null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/MT Browser");
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    uri = activity.getContentResolver().insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    if (uri != null) {
                        try (OutputStream out = activity.getContentResolver()
                                .openOutputStream(uri)) {
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                        }
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        activity.getContentResolver().update(uri, done, null, null);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_PICTURES), "MT Browser");
                    if (!dir.exists() && !dir.mkdirs()) {
                        dir = activity.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                    }
                    File file = new File(dir, name);
                    try (OutputStream out = new FileOutputStream(file)) {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                    }
                    uri = FileProvider.getUriForFile(activity,
                            activity.getPackageName() + ".fileprovider", file);
                }
            } catch (Exception ignored) {
                uri = null;
            }
            bitmap.recycle();
            final Uri saved = uri;
            activity.runOnUiThread(() -> {
                if (saved == null) {
                    Toast.makeText(activity, R.string.screenshot_failed,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                String message = activity.getString(R.string.screenshot_saved)
                        + (truncated ? " " + activity.getString(R.string.screenshot_truncated) : "");
                Snackbar.make(activity.findViewById(android.R.id.content), message,
                                Snackbar.LENGTH_LONG)
                        .setAction(R.string.share, v -> {
                            Intent share = new Intent(Intent.ACTION_SEND);
                            share.setType("image/png");
                            share.putExtra(Intent.EXTRA_STREAM, saved);
                            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            activity.startActivity(Intent.createChooser(share, null));
                        })
                        .show();
            });
        }).start();
    }
}
