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
        if (FloatingButtonLogic.isSocialFeedPage(pageUrl)
                && tab.webView != null) {
            // Feed: resolve the on-screen video's permalink; never send
            // the feed URL to yt-dlp.
            tab.webView.evaluateJavascript(FEED_PERMALINK_JS, value -> {
                String link = unquoteJs(value);
                if (link == null || !FloatingButtonLogic.isSocialVideoPage(link)) {
                    Toast.makeText(host, R.string.get_video_open_video_first,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                startFlow(tab, link);
            });
            return;
        }
        startFlow(tab, pageUrl);
    }

    private void startFlow(@NonNull Tab tab, @NonNull String pageUrl) {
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
                                       @NonNull List<YtDlpLogic.Option> options,
                                       @Nullable String infoJsonPath) {
                        mainHandler.post(() -> {
                            if (!dialog.isShowing() || host.isFinishing()) {
                                deleteInfoFile(infoJsonPath);
                                return;
                            }
                            showOptions(dialog, content, info, options, pageUrl,
                                    userAgent, cookie, allowCookieFallback,
                                    infoJsonPath);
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
                            Tab active = host.getActiveTab();
                            int detected = active != null ? active.mediaCount : 0;
                            if (detected > 0) {
                                TextView media = label(host.getString(
                                        R.string.get_video_detected_media,
                                        detected), 16, false);
                                media.setPadding(host.dp(8), host.dp(14),
                                        host.dp(8), host.dp(14));
                                media.setClickable(true);
                                media.setOnClickListener(v -> {
                                    dialog.dismiss();
                                    host.browserController.showMediaListDialog();
                                });
                                content.addView(media);
                            }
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
                             boolean allowCookieFallback,
                             @Nullable String infoJsonPath) {
        boolean[] chosen = {false};
        dialog.setOnDismissListener(d -> {
            if (!chosen[0]) {
                deleteInfoFile(infoJsonPath);
            }
        });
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
                chosen[0] = true;
                FastDownloadManager.Task task = FastDownloadManager.get(host)
                        .startYtDlpDownload(pageUrl, videoTitle, option.selector,
                                option.audioOnly, option.approxBytes, userAgent,
                                cookie, allowCookieFallback, infoJsonPath);
                if (task == null) {
                    deleteInfoFile(infoJsonPath);
                }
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

    /**
     * Finds the playing / most-visible <video> in a feed and walks its
     * ancestors for a permalink href matching social video patterns.
     * Returns the absolute URL or null.
     */
    private static final String FEED_PERMALINK_JS =
            "(function(){try{"
            + "var vids=[].slice.call(document.querySelectorAll('video'));"
            + "var best=null,bestScore=-1;"
            + "vids.forEach(function(v){var r=v.getBoundingClientRect();"
            + "var vis=Math.max(0,Math.min(r.bottom,innerHeight)"
            + "-Math.max(r.top,0))*Math.max(0,Math.min(r.right,innerWidth)"
            + "-Math.max(r.left,0));"
            + "var score=vis+((!v.paused&&!v.ended)?1e12:0);"
            + "if(score>bestScore){bestScore=score;best=v;}});"
            + "if(!best)return null;"
            + "var pat=/(\\/@[^/]+\\/video\\/|\\/watch|\\/reel\\/|\\/videos\\/"
            + "|\\/p\\/|\\/tv\\/|\\/status\\/|\\/video\\/)/;"
            + "var el=best;"
            + "for(var i=0;i<12&&el;i++){"
            + "var a=el.querySelectorAll?el.querySelectorAll('a[href]'):[];"
            + "for(var j=0;j<a.length;j++){"
            + "if(pat.test(a[j].href))return a[j].href;}"
            + "if(el.tagName==='A'&&pat.test(el.href))return el.href;"
            + "el=el.parentElement;}"
            + "return null;}catch(e){return null;}})()";

    @Nullable
    private static String unquoteJs(@Nullable String value) {
        if (value == null || "null".equals(value)) {
            return null;
        }
        String v = value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1)
                    .replace("\\\\/", "/").replace("\\\"", "\"");
        }
        return v.isEmpty() ? null : v;
    }

    private static void deleteInfoFile(@Nullable String path) {
        if (path != null) {
            //noinspection ResultOfMethodCallIgnored
            new java.io.File(path).delete();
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
