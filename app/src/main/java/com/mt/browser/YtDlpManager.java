package com.mt.browser;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.mapper.VideoFormat;
import com.yausername.youtubedl_android.mapper.VideoInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import kotlin.Unit;

/**
 * yt-dlp ("Get video") engine on top of youtubedl-android + ffmpeg.
 *
 * <p>Initialisation is lazy: the bundled Python/yt-dlp/ffmpeg payload is
 * extracted on a background thread the first time the feature is used, never
 * at app start. Downloads run as {@link FastDownloadManager#KIND_YTDLP}
 * tasks, so they appear in the existing Downloads screen, use the same
 * foreground {@link DownloadService} (dataSync, cancel action) and land in
 * the same Downloads folder via the existing saver.
 *
 * <p>Cookies: only the cookies the WebView holds for the page URL itself,
 * written to a temporary Netscape file in cache and deleted in a finally
 * block (also on cancel/error). Private tabs pass no cookies at all.
 */
final class YtDlpManager {

    private static final String TAG = "YtDlpManager";
    private static volatile YtDlpManager instance;

    private final Context appContext;
    /** Info fetches, updates and at most 2 concurrent yt-dlp downloads. */
    final ExecutorService executor = Executors.newFixedThreadPool(2);
    private volatile boolean initialized;
    private volatile String initError;

    private YtDlpManager(@NonNull Context context) {
        appContext = context.getApplicationContext();
    }

    @NonNull
    static YtDlpManager get(@NonNull Context context) {
        YtDlpManager local = instance;
        if (local == null) {
            synchronized (YtDlpManager.class) {
                local = instance;
                if (local == null) {
                    local = new YtDlpManager(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    /** Kills a running yt-dlp process by task id. Safe before init. */
    static void destroyProcess(@NonNull String taskId) {
        try {
            YoutubeDL.getInstance().destroyProcessById(taskId);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Extracts/initialises yt-dlp + ffmpeg once. Blocking: call off the main
     * thread. Returns null on success, an error message on failure (the
     * failure is surfaced to the user, never a crash; a later call retries).
     */
    @Nullable
    synchronized String ensureInitialized() {
        if (initialized) {
            return null;
        }
        try {
            YoutubeDL.getInstance().init(appContext);
            FFmpeg.getInstance().init(appContext);
            initialized = true;
            initError = null;
            return null;
        } catch (Throwable e) {
            // Throwable, not Exception: R8-stripped reflective deps surface
            // as NoClassDefFoundError etc. and must not crash the app.
            Log.e(TAG, "yt-dlp init failed", e);
            initError = "Could not start yt-dlp: " + shortMessage(e);
            return initError;
        }
    }

    interface InfoCallback {
        void onInfo(@NonNull VideoInfo info, @NonNull List<YtDlpLogic.Option> options);

        void onError(@NonNull String message);
    }

    /**
     * Fetches title/thumbnail/formats for a page URL on the executor.
     * {@code cookieHeader} must be only that site's cookies (or null, e.g.
     * from a private tab); it is written to a temp file deleted afterwards.
     */
    void fetchInfo(@NonNull String pageUrl, @Nullable String userAgent,
                   @Nullable String cookieHeader, @NonNull InfoCallback callback) {
        executor.execute(() -> {
            String error = ensureInitialized();
            if (error != null) {
                callback.onError(error);
                return;
            }
            File cookieFile = null;
            try {
                cookieFile = writeCookieFile(pageUrl, cookieHeader);
                YoutubeDLRequest request = baseRequest(pageUrl, userAgent, cookieFile);
                request.addOption("--no-playlist");
                VideoInfo info = YoutubeDL.getInstance().getInfo(request);
                if (info == null) {
                    callback.onError("No video found on this page");
                    return;
                }
                callback.onInfo(info, YtDlpLogic.buildOptions(rawFormats(info)));
            } catch (Throwable e) {
                Log.e(TAG, "yt-dlp fetchInfo failed", e);
                callback.onError("Could not get video info: " + shortMessage(e));
            } finally {
                deleteQuietly(cookieFile);
            }
        });
    }

    @NonNull
    private static List<YtDlpLogic.RawFormat> rawFormats(@NonNull VideoInfo info) {
        List<YtDlpLogic.RawFormat> out = new ArrayList<>();
        ArrayList<VideoFormat> formats = info.getFormats();
        if (formats != null) {
            for (VideoFormat f : formats) {
                if (f == null) {
                    continue;
                }
                out.add(new YtDlpLogic.RawFormat(
                        f.getFormatId(), f.getExt(), f.getVcodec(), f.getAcodec(),
                        f.getWidth(), f.getHeight(), f.getFps(), f.getTbr(),
                        f.getAbr(), f.getFileSize(), f.getFileSizeApproximate()));
            }
        }
        return out;
    }

    interface UpdateCallback {
        void onResult(@NonNull String message);
    }

    /** Updates the bundled yt-dlp binary (stable channel) in background. */
    void update(@NonNull UpdateCallback callback) {
        executor.execute(() -> {
            String error = ensureInitialized();
            if (error != null) {
                callback.onResult(error);
                return;
            }
            try {
                YoutubeDL.UpdateStatus status = YoutubeDL.getInstance()
                        .updateYoutubeDL(appContext,
                                YoutubeDL.UpdateChannel.STABLE.INSTANCE);
                String version = versionName();
                callback.onResult(status == YoutubeDL.UpdateStatus.DONE
                        ? "yt-dlp updated" + (version == null ? "" : " to " + version)
                        : "yt-dlp is already up to date"
                                + (version == null ? "" : " (" + version + ")"));
            } catch (Throwable e) {
                Log.e(TAG, "yt-dlp update failed", e);
                callback.onResult("yt-dlp update failed: " + shortMessage(e));
            }
        });
    }

    /** Current yt-dlp version, or null before first init / on error. */
    @Nullable
    String versionName() {
        try {
            String v = YoutubeDL.getInstance().versionName(appContext);
            return v == null || v.trim().isEmpty() ? null : v.trim();
        } catch (Throwable e) {
            Log.e(TAG, "yt-dlp version check failed", e);
            return null;
        }
    }

    boolean isInitialized() {
        return initialized;
    }

    // ------------------------------------------------------------------
    // Download execution (called by DownloadEngine after the Wi-Fi /
    // schedule gate, with the task already QUEUED and persisted)
    // ------------------------------------------------------------------

    void enqueue(@NonNull FastDownloadManager mgr,
                 @NonNull FastDownloadManager.Task task, int token) {
        executor.execute(() -> runDownload(mgr, task, token));
    }

    private void runDownload(@NonNull FastDownloadManager mgr,
                             @NonNull FastDownloadManager.Task task, int token) {
        synchronized (task) {
            if (task.runToken != token || task.cancelRequested
                    || task.status != FastDownloadManager.STATUS_QUEUED) {
                return;
            }
            task.status = FastDownloadManager.STATUS_RUNNING;
            task.workerRunning = true;
            task.error = null;
            task.speedBps = 0;
            mgr.saveTask(task);
        }
        mgr.ensureService();
        mgr.notifyChanged();

        File cookieFile = null;
        try {
            String error = ensureInitialized();
            if (error != null) {
                mgr.fail(task, error);
                return;
            }
            if (FastDownloadManager.isStale(task, token)) {
                return;
            }
            String cookie = task.cookie;
            if ((cookie == null || cookie.isEmpty()) && task.allowGlobalCookieFallback) {
                // Retry/resume after process death: cookies are never persisted,
                // so re-read only this page's cookies from the default profile.
                // Private-tab tasks have the fallback disabled and stay cookieless.
                try {
                    cookie = CookieManager.getInstance().getCookie(task.url);
                } catch (Exception ignored) {
                }
            }
            cookieFile = writeCookieFile(task.url, cookie);

            File dir = mgr.workDir(task);
            if (!dir.exists() && !dir.mkdirs()) {
                mgr.fail(task, "Cannot create download folder");
                return;
            }
            YoutubeDLRequest request = baseRequest(task.url, task.userAgent, cookieFile);
            request.addOption("--no-playlist");
            request.addOption("--newline");
            request.addOption("-f", task.formatSelector == null
                    ? "best" : task.formatSelector);
            if (!task.audioOnly) {
                // Merged video+audio lands as MP4 (ffmpeg), playable everywhere.
                request.addOption("--merge-output-format", "mp4");
            }
            request.addOption("-o", new File(dir, "%(title).150s.%(ext)s")
                    .getAbsolutePath());

            long[] last = {SystemClock.elapsedRealtime(), task.downloaded.get(), 0L};
            YoutubeDL.getInstance().execute(request, task.id,
                    (progress, etaSeconds, line) -> {
                        onProgress(mgr, task, token, progress, last);
                        return Unit.INSTANCE;
                    });

            if (FastDownloadManager.isStale(task, token)) {
                return;
            }
            File output = newestOutput(dir);
            if (output == null) {
                mgr.fail(task, "Download finished but no file was produced");
                return;
            }
            task.fileName = output.getName();
            task.mimeType = FastDownloadManager.guessMime(output.getName());
            task.totalBytes = output.length();
            task.downloaded.set(output.length());
            task.speedBps = 0;
            Uri saved = mgr.saveToDownloads(task, token, output);
            synchronized (task) {
                if (FastDownloadManager.isStale(task, token)) {
                    mgr.deleteSaved(saved);
                    return;
                }
                task.fileUri = saved.toString();
                task.status = FastDownloadManager.STATUS_COMPLETED;
                task.finishedAt = System.currentTimeMillis();
                task.error = null;
                mgr.saveTask(task);
            }
            mgr.deleteWorkDir(task);
            mgr.notifyChanged();
        } catch (YoutubeDL.CanceledException e) {
            // User cancel: DownloadControls already set CANCELED + cleaned up.
            Log.i(TAG, "yt-dlp download canceled");
        } catch (Throwable e) {
            Log.e(TAG, "yt-dlp download failed", e);
            if (!FastDownloadManager.isStale(task, token)) {
                mgr.fail(task, shortMessage(e));
            }
        } finally {
            deleteQuietly(cookieFile);
            synchronized (task) {
                task.workerRunning = false;
                task.notifyAll();
            }
            mgr.notifyChanged();
        }
    }

    private void onProgress(@NonNull FastDownloadManager mgr,
                            @NonNull FastDownloadManager.Task task, int token,
                            float progress, long[] last) {
        if (FastDownloadManager.isStale(task, token) || progress < 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (task.totalBytes > 0) {
            long bytes = (long) (Math.min(100f, progress) * task.totalBytes / 100.0);
            task.downloaded.set(Math.max(task.downloaded.get(), bytes));
        }
        long dt = now - last[0];
        if (dt >= 500) {
            task.speedBps = Math.max(0,
                    (task.downloaded.get() - last[1]) * 1000L / dt);
            last[0] = now;
            last[1] = task.downloaded.get();
        }
        if (now - last[2] >= 500) {
            last[2] = now;
            mgr.notifyChanged();
        }
    }

    /** Largest finished (non-.part) file yt-dlp left in the work dir. */
    @Nullable
    private static File newestOutput(@NonNull File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        File best = null;
        for (File f : files) {
            String name = f.getName().toLowerCase();
            if (!f.isFile() || name.endsWith(".part") || name.endsWith(".ytdl")
                    || name.endsWith(".temp")) {
                continue;
            }
            if (best == null || f.length() > best.length()) {
                best = f;
            }
        }
        return best;
    }

    @NonNull
    private YoutubeDLRequest baseRequest(@NonNull String pageUrl,
                                         @Nullable String userAgent,
                                         @Nullable File cookieFile) {
        YoutubeDLRequest request = new YoutubeDLRequest(pageUrl);
        String ua = YtDlpLogic.cleanUserAgent(userAgent);
        if (ua != null) {
            request.addOption("--user-agent", ua);
        }
        if (cookieFile != null) {
            request.addOption("--cookies", cookieFile.getAbsolutePath());
        }
        return request;
    }

    /**
     * Writes the site's cookies to a private temp file in cache, or returns
     * null when there are none. Caller must delete it in a finally block.
     */
    @Nullable
    private File writeCookieFile(@NonNull String pageUrl,
                                 @Nullable String cookieHeader) {
        String content = YtDlpLogic.netscapeCookies(pageUrl, cookieHeader);
        if (content == null) {
            return null;
        }
        File file = null;
        try {
            File dir = new File(appContext.getCacheDir(), "ytdlp");
            if (!dir.exists() && !dir.mkdirs()) {
                return null;
            }
            file = File.createTempFile("cookies-", ".txt", dir);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return file;
        } catch (Exception e) {
            Log.w(TAG, "Could not write cookie file", e);
            deleteQuietly(file);
            return null;
        }
    }

    private static void deleteQuietly(@Nullable File file) {
        if (file != null) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    /** Last meaningful line of a yt-dlp error, capped for the UI. */
    @NonNull
    static String shortMessage(@Nullable Throwable e) {
        if (e == null) {
            return "Unknown error";
        }
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        String[] lines = message.trim().split("\n");
        String last = lines[lines.length - 1].trim();
        if (last.startsWith("ERROR:")) {
            last = last.substring("ERROR:".length()).trim();
        }
        return last.length() > 200 ? last.substring(0, 200) : last;
    }
}
