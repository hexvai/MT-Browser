package com.mt.browser;
import android.graphics.Bitmap;import android.graphics.Canvas;import android.graphics.Rect;
import android.os.Build;import android.view.View;import android.webkit.WebView;
import androidx.annotation.NonNull;import androidx.annotation.Nullable;
/** Tab overview preview capture (PixelCopy + software-draw fallback). */
final class TabPreviewCapture {
    private final MainActivity host;
    private final TabManager tabs;
    TabPreviewCapture(MainActivity host, TabManager tabs){this.host=host;this.tabs=tabs;}
    /**
     * Schedules an off-critical-path preview capture for the active tab:
     * PixelCopy (Android 8+) copies asynchronously from the window, so tab
     * switching and page load never wait on a synchronous WebView draw.
     * Throttled per tab; stale results (tab switched / page changed) drop.
     */
    void schedulePreviewCapture(@Nullable Tab tab) {
        if (tab == null || tab.start || tab.previewUnavailable || tab.webView == null
                || tab.pendingUrl != null || tab != host.getActiveTab()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - tab.lastPreviewAt < 1500L) {
            return;
        }
        tab.lastPreviewAt = now;
        final Tab target = tab;
        final String urlAtSchedule = tab.url;
        tabs.sessionHandler.postDelayed(() -> {
            if (target != host.getActiveTab() || target.webView == null
                    || target.start || !java.util.Objects.equals(urlAtSchedule, target.url)) {
                return;
            }
            capturePreviewAsync(target);
        }, 500L);
    }

    private void capturePreviewAsync(@NonNull Tab tab) {
        WebView wv = tab.webView;
        if (wv == null || wv.getWidth() <= 0 || wv.getHeight() <= 0
                || host.getWindow() == null) {
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < 26) {
            // Pre-PixelCopy: draw once, posted idle — never during a switch.
            wv.post(() -> {
                if (tab == host.getActiveTab()) {
                    captureTabPreview(tab);
                    tabs.refreshTabCard(tab);
                }
            });
            return;
        }
        final String urlAtCapture = tab.url;
        int[] location = new int[2];
        wv.getLocationInWindow(location);
        android.graphics.Rect rect = new android.graphics.Rect(
                location[0], location[1],
                location[0] + wv.getWidth(), location[1] + wv.getHeight());
        Bitmap full;
        try {
            full = Bitmap.createBitmap(wv.getWidth(), wv.getHeight(),
                    Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return;
        }
        try {
            android.view.PixelCopy.request(host.getWindow(), rect, full, result -> {
                if (result != android.view.PixelCopy.SUCCESS
                        || tab.webView == null
                        || !java.util.Objects.equals(urlAtCapture, tab.url)) {
                    full.recycle();
                    return;
                }
                Bitmap scaled = scalePreview(full);
                full.recycle();
                if (scaled != null) {
                    tab.preview = scaled;
                    tabs.refreshTabCard(tab);
                }
            }, tabs.sessionHandler);
        } catch (Throwable t) {
            full.recycle();
        }
    }

    /** Downscales a viewport bitmap to preview size; null when it looks blank. */
    @Nullable
    private Bitmap scalePreview(@NonNull Bitmap full) {
        int width = full.getWidth();
        int height = full.getHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        int outWidth = TabManager.TAB_PREVIEW_WIDTH_PX;
        int outHeight = Math.max(1, Math.round(outWidth * (height / (float) width)));
        if (outHeight > TabManager.TAB_PREVIEW_MAX_HEIGHT_PX) {
            outHeight = TabManager.TAB_PREVIEW_MAX_HEIGHT_PX;
            outWidth = Math.max(1, Math.round(outHeight * (width / (float) height)));
        }
        try {
            Bitmap scaled = Bitmap.createScaledBitmap(full, outWidth, outHeight, true);
            // Blank check: a uniform frame means capture raced a blank page.
            int first = scaled.getPixel(outWidth / 2, outHeight / 2);
            boolean varied = false;
            int stepX = Math.max(1, outWidth / 8);
            int stepY = Math.max(1, outHeight / 12);
            for (int y = 2; y < outHeight && !varied; y += stepY) {
                for (int x = 2; x < outWidth; x += stepX) {
                    if (scaled.getPixel(x, y) != first) {
                        varied = true;
                        break;
                    }
                }
            }
            if (!varied) {
                scaled.recycle();
                return null;
            }
            return scaled;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Software-draw fallback preview. Only called posted/idle or from the
     * overview grid — never synchronously during selectTab.
     */
    void captureTabPreview(@Nullable Tab tab) {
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
            int outWidth = TabManager.TAB_PREVIEW_WIDTH_PX;
            int outHeight = Math.max(1, Math.round(outWidth * (height / (float) width)));
            if (outHeight > TabManager.TAB_PREVIEW_MAX_HEIGHT_PX) {
                outHeight = TabManager.TAB_PREVIEW_MAX_HEIGHT_PX;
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

}
