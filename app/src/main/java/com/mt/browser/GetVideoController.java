package com.mt.browser;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.yausername.youtubedl_android.mapper.VideoInfo;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Get video" sheet: fetches yt-dlp info for the current page (title,
 * thumbnail, quality list including audio-only) and starts the chosen
 * download, which then lives in the existing Downloads screen.
 *
 * <p>The page's current User-Agent (desktop mode included) is passed
 * through. Cookies are only the ones the WebView holds for this page URL,
 * and private tabs pass none at all.
 */
final class GetVideoController {

    private final MainActivity host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService thumbExecutor = Executors.newSingleThreadExecutor();

    GetVideoController(@NonNull MainActivity host) {
        // Field-initialised from MainActivity: store the host only, touch no
        // Context here (see the v1.13 launch-crash lesson).
        this.host = host;
    }

    void showGetVideo() {
        Tab tab = host.getActiveTab();
        String pageUrl = tab == null ? null
                : (tab.mainPageUrl != null ? tab.mainPageUrl : tab.url);
        if (tab == null || tab.start || !YtDlpLogic.isSupportedPage(pageUrl)) {
            Toast.makeText(host, R.string.get_video_no_page, Toast.LENGTH_SHORT).show();
            return;
        }
        String userAgent = tab.webView != null
                ? tab.webView.getSettings().getUserAgentString() : null;
        // Only this site's cookies; private tabs pass none (safest: a private
        // session cookie must never reach a file or a persisted task).
        String cookie = tab.incognito ? null : host.resolveCookieForUrl(tab, pageUrl);
        boolean allowCookieFallback = !tab.incognito;

        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        LinearLayout content = new LinearLayout(host);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(host.dp(20), host.dp(16), host.dp(20), host.dp(20));

        TextView heading = label(host.getString(R.string.get_video), 18, false);
        content.addView(heading);
        TextView status = label(host.getString(R.string.get_video_loading), 14, true);
        status.setPadding(0, host.dp(12), 0, host.dp(12));
        content.addView(status);
        ProgressBar progress = new ProgressBar(host);
        content.addView(progress);
        dialog.setContentView(content);
        dialog.show();

        YtDlpManager.get(host).fetchInfo(pageUrl, userAgent, cookie,
                new YtDlpManager.InfoCallback() {
                    @Override
                    public void onInfo(@NonNull VideoInfo info,
                                       @NonNull List<YtDlpLogic.Option> options) {
                        mainHandler.post(() -> {
                            if (!dialog.isShowing() || host.isFinishing()) {
                                return;
                            }
                            showOptions(dialog, content, info, options, pageUrl,
                                    userAgent, cookie, allowCookieFallback);
                        });
                    }

                    @Override
                    public void onError(@NonNull String message) {
                        mainHandler.post(() -> {
                            if (!dialog.isShowing() || host.isFinishing()) {
                                return;
                            }
                            progress.setVisibility(View.GONE);
                            status.setText(message);
                        });
                    }
                });
    }

    private void showOptions(@NonNull BottomSheetDialog dialog,
                             @NonNull LinearLayout content,
                             @NonNull VideoInfo info,
                             @NonNull List<YtDlpLogic.Option> options,
                             @NonNull String pageUrl,
                             @Nullable String userAgent,
                             @Nullable String cookie,
                             boolean allowCookieFallback) {
        content.removeAllViews();
        String title = info.getTitle();
        if (title == null || title.trim().isEmpty()) {
            title = host.getString(R.string.get_video);
        }
        final String videoTitle = title.trim();

        ImageView thumb = new ImageView(host);
        thumb.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(180)));
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setVisibility(View.GONE);
        content.addView(thumb);
        loadThumbnail(info.getThumbnail(), thumb);

        TextView titleView = label(videoTitle, 17, false);
        titleView.setMaxLines(2);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setPadding(0, host.dp(12), 0, host.dp(4));
        content.addView(titleView);
        if (info.getDuration() > 0) {
            TextView duration = label(formatDuration(info.getDuration()), 13, true);
            content.addView(duration);
        }

        ScrollView scroll = new ScrollView(host);
        LinearLayout list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollParams.topMargin = host.dp(8);
        content.addView(scroll, scrollParams);

        for (YtDlpLogic.Option option : options) {
            TextView row = label(option.label, 16, false);
            row.setPadding(host.dp(8), host.dp(14), host.dp(8), host.dp(14));
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> {
                FastDownloadManager.Task task = FastDownloadManager.get(host)
                        .startYtDlpDownload(pageUrl, videoTitle, option.selector,
                                option.audioOnly, option.approxBytes, userAgent,
                                cookie, allowCookieFallback);
                dialog.dismiss();
                Toast.makeText(host, task != null
                                ? R.string.get_video_started
                                : R.string.get_video_no_page,
                        Toast.LENGTH_SHORT).show();
                if (task != null) {
                    host.openDownloads();
                }
            });
            list.addView(row);
            View divider = new View(host);
            divider.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1));
            divider.setBackgroundColor(host.resolveThemeColor(
                    com.google.android.material.R.attr.colorOutlineVariant));
            list.addView(divider);
        }
    }

    private void loadThumbnail(@Nullable String url, @NonNull ImageView target) {
        if (url == null || !YtDlpLogic.isSupportedPage(url)) {
            return;
        }
        thumbExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                try (InputStream in = conn.getInputStream()) {
                    Bitmap bitmap = BitmapFactory.decodeStream(in);
                    if (bitmap != null) {
                        mainHandler.post(() -> {
                            target.setImageBitmap(bitmap);
                            target.setVisibility(View.VISIBLE);
                        });
                    }
                }
            } catch (Exception ignored) {
                // Thumbnail is decoration; the quality list still works.
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    @NonNull
    private TextView label(@NonNull String text, float size, boolean muted) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(host.resolveThemeColor(muted
                ? com.google.android.material.R.attr.colorOnSurfaceVariant
                : com.google.android.material.R.attr.colorOnSurface));
        return view;
    }

    @NonNull
    private static String formatDuration(int seconds) {
        int h = seconds / 3600;
        int m = (seconds % 3600) / 60;
        int s = seconds % 60;
        return h > 0
                ? String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.US, "%d:%02d", m, s);
    }
}
