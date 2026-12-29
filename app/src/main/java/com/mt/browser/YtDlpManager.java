package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
import java.util.Collections;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.Unit;

/**
 * yt-dlp ("Get video") engine on top of youtubedl-android (no ffmpeg;
 * separate video+audio merges via Android MediaMuxer).
 *
 * <p>Initialisation is lazy: the bundled Python/yt-dlp payload is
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
    /** Downloads currently executing; background update waits for zero. */
    private final AtomicInteger activeDownloads = new AtomicInteger();
    private final ExecutorService updateExecutor =
            Executors.newSingleThreadExecutor();
    private static final long AUTO_UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000;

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
            YoutubeDL.getInstance().destroyProcessById(taskId + "-audio");
        } catch (Throwable ignored) {
        }
    }

    /**
     * Extracts/initialises yt-dlp once. Blocking: call off the main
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
            initialized = true;
            initError = null;
            return null;
        } catch (Throwable e) {
            // Throwable, not Exception: R8-stripped reflective deps surface
            // as NoClassDefFoundError etc. and must not crash the app.
            logError("yt-dlp init failed", e);
            initError = "Could not start yt-dlp: " + shortMessage(e);
            return initError;
        }
    }

    interface InfoCallback {
        /**
         * @param infoJsonPath saved --dump-single-json file in cache, to be
         *                     handed to the download task (--load-info-json,
         *                     no re-extraction). Caller owns it: pass it to
         *                     startYtDlpDownload or delete it.
         */
        void onInfo(@NonNull VideoInfo info, @NonNull List<YtDlpLogic.Option> options,
                    @Nullable String infoJsonPath);

        void onError(@NonNull String message);
    }

    /**
     * Fetches title/thumbnail/formats for a page URL on the executor and
     * saves the info JSON so the download needs no second extraction.
     * {@code cookieHeader} must be only that site's cookies (or null, e.g.
     * from a private tab); it is written to a temp file deleted afterwards.
     * Cookies are only sent if the no-cookie attempt says login required
     * (private tabs: never).
     */
    void fetchInfo(@NonNull String pageUrl, @Nullable String userAgent,
                   @Nullable String cookieHeader, @NonNull InfoCallback callback) {
        executor.execute(() -> {
            long t0 = SystemClock.elapsedRealtime();
            String error = ensureInitialized();
            if (error != null) {
                callback.onError(error);
                return;
            }
            Log.i(TAG, "timing fetchInfo initMs="
                    + (SystemClock.elapsedRealtime() - t0));
            File cookieFile = null;
            File infoFile = null;
            try {
                long extractStart = SystemClock.elapsedRealtime();
                try {
                    infoFile = extractInfoJson(pageUrl, userAgent, null);
                } catch (Throwable first) {
                    if (cookieHeader == null || cookieHeader.isEmpty()
                            || !YtDlpLogic.isLoginRequiredError(
                                    String.valueOf(first.getMessage()))) {
                        throw first;
                    }
                    Log.i(TAG, "fetchInfo login required, retrying with cookies");
                    cookieFile = writeCookieFile(pageUrl, cookieHeader);
                    infoFile = extractInfoJson(pageUrl, userAgent, cookieFile);
                }
                long extractMs = SystemClock.elapsedRealtime() - extractStart;
                VideoInfo info = YoutubeDL.getInstance().getObjectMapper()
                        .readValue(infoFile, VideoInfo.class);
                if (info == null) {
                    deleteQuietly(infoFile);
                    callback.onError("No video found on this page");
                    return;
                }
                Log.i(TAG, "timing fetchInfo extractionMs=" + extractMs
                        + " totalMs=" + (SystemClock.elapsedRealtime() - t0));
                String path = infoFile.getAbsolutePath();
                infoFile = null; // ownership passes to the caller/task
                callback.onInfo(info, YtDlpLogic.buildOptions(rawFormats(info)), path);
                maybeAutoUpdate();
            } catch (Throwable e) {
                logError("yt-dlp fetchInfo failed", e);
                deleteQuietly(infoFile);
                callback.onError("Could not get video info: " + shortMessage(e));
            } finally {
                deleteQuietly(cookieFile);
            }
        });
    }

    /**
     * One extraction: --dump-single-json saved to a cache file (signed URLs
     * inside: cache only, never logged, caller deletes promptly).
     */
    @NonNull
    private File extractInfoJson(@NonNull String pageUrl,
                                 @Nullable String userAgent,
                                 @Nullable File cookieFile) throws Exception {
        YoutubeDLRequest request = baseRequest(pageUrl, userAgent, cookieFile);
        request.addOption("--no-playlist");
        request.addOption("--dump-single-json");
        long start = SystemClock.elapsedRealtime();
        com.yausername.youtubedl_android.YoutubeDLResponse response =
                YoutubeDL.getInstance().execute(request);
        String json = response.getOut();
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalStateException("yt-dlp returned no info");
        }
        File dir = new File(appContext.getCacheDir(), "ytdlp");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("Cannot create cache folder");
        }
        File file = File.createTempFile("info-", ".json", dir);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "timing extraction processMs="
                + (SystemClock.elapsedRealtime() - start));
        return file;
    }

    /**
     * Background yt-dlp update: at most once a day, unmetered network only,
     * never while a download is running, silent on failure. Never runs
     * before a download (that would add its whole runtime to the delay).
     */
    void maybeAutoUpdate() {
        updateExecutor.execute(() -> {
            try {
                if (activeDownloads.get() > 0 || !initialized) {
                    return;
                }
                SharedPreferences prefs = appContext.getSharedPreferences(
                        "ytdlp", Context.MODE_PRIVATE);
                long last = prefs.getLong("lastAutoUpdate", 0L);
                if (System.currentTimeMillis() - last < AUTO_UPDATE_INTERVAL_MS) {
                    return;
                }
                ConnectivityManager cm = (ConnectivityManager)
                        appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null || cm.isActiveNetworkMetered()) {
                    return;
                }
                if (activeDownloads.get() > 0) {
                    return;
                }
                YoutubeDL.getInstance().updateYoutubeDL(appContext,
                        YoutubeDL.UpdateChannel.STABLE.INSTANCE);
                prefs.edit().putLong("lastAutoUpdate",
                        System.currentTimeMillis()).apply();
                Log.i(TAG, "background yt-dlp update done");
            } catch (Throwable e) {
                Log.i(TAG, "background yt-dlp update skipped: "
                        + e.getClass().getSimpleName());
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
                        f.getAbr(), f.getFileSize(), f.getFileSizeApproximate(),
                        f.getManifestUrl() != null
                                && !f.getManifestUrl().isEmpty()));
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
                logError("yt-dlp update failed", e);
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
            logError("yt-dlp version check failed", e);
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
        activeDownloads.incrementAndGet();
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
            File dir = mgr.workDir(task);
            if (!dir.exists() && !dir.mkdirs()) {
                mgr.fail(task, "Cannot create download folder");
                return;
            }
            // Saved info JSON from Get video: both parts load it, so no
            // re-extraction stands between tap and first byte. Missing file
            // (retry after process death) falls back to URL extraction.
            File infoFile = task.infoJsonPath == null
                    ? null : new File(task.infoJsonPath);
            if (infoFile != null && !infoFile.isFile()) {
                infoFile = null;
            }
            boolean useCookies = false;
            boolean reExtracted = false;
            File output = null;
            for (int attempt = 0; attempt < 3 && output == null; attempt++) {
                try {
                    if (useCookies && cookieFile == null) {
                        cookieFile = writeCookieFile(task.url, cookie);
                    }
                    output = downloadAll(mgr, task, token, cookieFile, infoFile, dir);
                } catch (YoutubeDL.CanceledException e) {
                    throw e;
                } catch (Throwable e) {
                    if (FastDownloadManager.isStale(task, token)) {
                        return;
                    }
                    String msg = String.valueOf(e.getMessage());
                    boolean canCookie = cookie != null && !cookie.isEmpty();
                    if (!useCookies && canCookie
                            && YtDlpLogic.isLoginRequiredError(msg)) {
                        Log.i(TAG, "download login required, retrying with cookies");
                        useCookies = true;
                        mgr.deleteWorkDir(task);
                        if (!dir.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            dir.mkdirs();
                        }
                        continue;
                    }
                    if (infoFile != null && !reExtracted
                            && YtDlpLogic.isExpiredLinkError(msg)) {
                        // Signed URLs in the saved JSON expired: extract
                        // once more and retry once. Never a loop.
                        Log.i(TAG, "saved info link expired, re-extracting once");
                        reExtracted = true;
                        deleteQuietly(infoFile);
                        infoFile = null;
                        task.infoJsonPath = null;
                        mgr.deleteWorkDir(task);
                        if (!dir.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            dir.mkdirs();
                        }
                        try {
                            infoFile = extractInfoJson(task.url, task.userAgent,
                                    useCookies ? cookieFile : null);
                        } catch (Throwable extractError) {
                            if (!useCookies && canCookie && YtDlpLogic
                                    .isLoginRequiredError(String.valueOf(
                                            extractError.getMessage()))) {
                                useCookies = true;
                                cookieFile = writeCookieFile(task.url, cookie);
                                infoFile = extractInfoJson(task.url,
                                        task.userAgent, cookieFile);
                            } else {
                                throw extractError;
                            }
                        }
                        task.infoJsonPath = infoFile.getAbsolutePath();
                        continue;
                    }
                    throw e;
                }
            }
            if (output == null || FastDownloadManager.isStale(task, token)) {
                MediaMuxerMerge.deleteQuietly(output);
                return;
            }
            task.fileName = output.getName();
            task.mimeType = FastDownloadManager.guessMime(output.getName());
            task.totalBytes = output.length();
            task.downloaded.set(output.length());
            task.speedBps = 0;
            task.preparing = false;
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
            maybeAutoUpdate();
        } catch (YoutubeDL.CanceledException e) {
            Log.i(TAG, "yt-dlp download canceled");
            mgr.deleteWorkDir(task);
        } catch (Throwable e) {
            logError("yt-dlp download failed", e);
            mgr.deleteWorkDir(task);
            if (!FastDownloadManager.isStale(task, token)) {
                mgr.fail(task, shortMessage(e));
            }
        } finally {
            deleteQuietly(cookieFile);
            if (task.infoJsonPath != null) {
                deleteQuietly(new File(task.infoJsonPath));
                task.infoJsonPath = null;
            }
            task.preparing = false;
            activeDownloads.decrementAndGet();
            synchronized (task) {
                task.workerRunning = false;
                task.notifyAll();
            }
            mgr.notifyChanged();
        }
    }

    /** Both parts (or the single format) plus merge/remux. Null = stale. */
    @Nullable
    private File downloadAll(@NonNull FastDownloadManager mgr,
                             @NonNull FastDownloadManager.Task task, int token,
                             @Nullable File cookieFile, @Nullable File infoFile,
                             @NonNull File dir) throws Exception {
        String selector = task.formatSelector == null
                ? "best" : task.formatSelector;
        String[] parts = selector.split("\\|", -1);
        if (parts.length == 2) {
            File videoFile = downloadPart(mgr, task, token, cookieFile, infoFile,
                    dir, parts[0], "video", task.id, 0f, 0.75f);
            if (videoFile == null) {
                return null;
            }
            File audioFile = downloadPart(mgr, task, token, cookieFile, infoFile,
                    dir, parts[1], "audio", task.id + "-audio", 0.75f, 0.20f);
            if (audioFile == null) {
                MediaMuxerMerge.deleteQuietly(videoFile);
                return null;
            }
            if (FastDownloadManager.isStale(task, token)) {
                MediaMuxerMerge.deleteQuietly(videoFile);
                MediaMuxerMerge.deleteQuietly(audioFile);
                return null;
            }
            setProgress(mgr, task, 0.95f);
            File merged = new File(dir, safeBaseName(task) + ".mp4");
            try {
                MediaMuxerMerge.merge(videoFile, audioFile, merged);
            } finally {
                MediaMuxerMerge.deleteQuietly(videoFile);
                MediaMuxerMerge.deleteQuietly(audioFile);
            }
            return merged;
        }
        File single = downloadPart(mgr, task, token, cookieFile, infoFile,
                dir, selector, "%(title).150s", task.id, 0f, 0.98f);
        if (single == null) {
            return null;
        }
        return maybeRemux(task, dir, single);
    }

    /**
     * Downloads one format to {@code <baseName>.<ext>} in the work dir.
     * Returns the file, or null when the task went stale mid-download
     * (temps deleted). Throws on yt-dlp failure / cancel.
     */
    @Nullable
    private File downloadPart(@NonNull FastDownloadManager mgr,
                              @NonNull FastDownloadManager.Task task, int token,
                              @Nullable File cookieFile, @Nullable File infoFile,
                              @NonNull File dir,
                              @NonNull String format, @NonNull String baseName,
                              @NonNull String processId,
                              float offset, float scale) throws Exception {
        YoutubeDLRequest request = infoFile != null
                ? loadInfoRequest(infoFile, task.userAgent, cookieFile)
                : baseRequest(task.url, task.userAgent, cookieFile);
        request.addOption("--no-playlist");
        request.addOption("--newline");
        request.addOption("-f", format);
        request.addOption("-o", new File(dir, baseName + ".%(ext)s")
                .getAbsolutePath());
        long[] last = {SystemClock.elapsedRealtime(), task.downloaded.get(), 0L};
        long processStart = SystemClock.elapsedRealtime();
        boolean[] firstByteLogged = {false};
        Log.i(TAG, "timing download part=" + baseName
                + " extraction=" + (infoFile != null
                        ? "skipped(load-info-json)" : "inline(url)")
                + " tapToProcessMs="
                + Math.max(0, System.currentTimeMillis() - task.createdAt));
        YoutubeDL.getInstance().execute(request, processId,
                (progress, etaSeconds, line) -> {
                    if (!firstByteLogged[0] && progress > 0) {
                        firstByteLogged[0] = true;
                        task.preparing = false;
                        Log.i(TAG, "timing download part=" + baseName
                                + " firstByteMs="
                                + (SystemClock.elapsedRealtime() - processStart));
                        mgr.notifyChanged();
                    }
                    onProgress(mgr, task, token, progress, last, offset, scale);
                    return Unit.INSTANCE;
                });
        if (FastDownloadManager.isStale(task, token)) {
            mgr.deleteWorkDir(task);
            return null;
        }
        File file = outputWithBase(dir, baseName);
        if (file == null) {
            throw new IllegalStateException(
                    "Download finished but no file was produced");
        }
        return file;
    }

    /** Finished (non-.part) file in dir whose name starts with baseName. */
    @Nullable
    private static File outputWithBase(@NonNull File dir,
                                       @NonNull String baseName) {
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        String prefix = baseName.startsWith("%") ? "" : baseName + ".";
        File best = null;
        for (File f : files) {
            String name = f.getName().toLowerCase();
            if (!f.isFile() || name.endsWith(".part") || name.endsWith(".ytdl")
                    || name.endsWith(".temp")
                    || (!prefix.isEmpty() && !name.startsWith(prefix))) {
                continue;
            }
            if (best == null || f.length() > best.length()) {
                best = f;
            }
        }
        return best;
    }

    /**
     * HLS combined downloads arrive as TS (no ffmpeg to remux): remux
     * avc+aac TS to MP4 (audio-only AAC to M4A) with MediaMuxer. If the
     * tracks are not avc/aac, keep the original file as-is (.ts/.opus).
     */
    @NonNull
    private File maybeRemux(@NonNull FastDownloadManager.Task task,
                            @NonNull File dir, @NonNull File single) {
        String name = single.getName().toLowerCase();
        boolean ts = name.endsWith(".ts") || name.endsWith(".m2ts")
                || name.endsWith(".mts");
        boolean audioNeedsM4a = task.audioOnly && !name.endsWith(".m4a");
        if (!ts && !audioNeedsM4a) {
            return single;
        }
        String base = single.getName();
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        File out = new File(dir, base + (task.audioOnly ? ".m4a" : ".mp4"));
        try {
            MediaMuxerMerge.remux(single, out, !task.audioOnly);
            MediaMuxerMerge.deleteQuietly(single);
            return out;
        } catch (Exception e) {
            logError("remux failed, keeping original file", e);
            MediaMuxerMerge.deleteQuietly(out);
            return single;
        }
    }

    private void setProgress(@NonNull FastDownloadManager mgr,
                             @NonNull FastDownloadManager.Task task,
                             float fraction) {
        if (task.totalBytes > 0) {
            task.downloaded.set(Math.max(task.downloaded.get(),
                    (long) (fraction * task.totalBytes)));
        }
        mgr.notifyChanged();
    }

    @NonNull
    private static String safeBaseName(
            @NonNull FastDownloadManager.Task task) {
        String name = task.fileName == null ? "video" : task.fileName.trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (name.length() > 150) {
            name = name.substring(0, 150).trim();
        }
        return name.isEmpty() ? "video" : name;
    }

    private void onProgress(@NonNull FastDownloadManager mgr,
                            @NonNull FastDownloadManager.Task task, int token,
                            float progress, long[] last,
                            float offset, float scale) {
        if (FastDownloadManager.isStale(task, token) || progress < 0) {
            return;
        }
        progress = (offset + Math.min(100f, progress) / 100f * scale) * 100f;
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
        request.addOption("--cache-dir", cacheDir().getAbsolutePath());
        return request;
    }

    /** Download from saved info JSON: no URL, so no re-extraction. */
    @NonNull
    private YoutubeDLRequest loadInfoRequest(@NonNull File infoFile,
                                             @Nullable String userAgent,
                                             @Nullable File cookieFile) {
        YoutubeDLRequest request =
                new YoutubeDLRequest(Collections.emptyList());
        request.addOption("--load-info-json", infoFile.getAbsolutePath());
        String ua = YtDlpLogic.cleanUserAgent(userAgent);
        if (ua != null) {
            request.addOption("--user-agent", ua);
        }
        if (cookieFile != null) {
            request.addOption("--cookies", cookieFile.getAbsolutePath());
        }
        request.addOption("--cache-dir", cacheDir().getAbsolutePath());
        return request;
    }

    @NonNull
    private File cacheDir() {
        File dir = new File(appContext.getCacheDir(), "ytdlp-cache");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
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
            logError("Could not write cookie file", e);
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


    /**
     * Logs the full stack trace with cookie contents scrubbed out: yt-dlp
     * stderr (carried in exception messages) can echo request headers, and
     * cookie values must never reach logcat.
     */
    private static void logError(@NonNull String what, @NonNull Throwable e) {
        Log.e(TAG, what + "\n"
                + YtDlpLogic.scrubForDisplay(Log.getStackTraceString(e)));
    }

    /** Last meaningful line of a yt-dlp error, capped for the UI. */
    @NonNull
    static String shortMessage(@Nullable Throwable e) {
        if (e == null) {
            return "Unknown error";
        }
        String message = YtDlpLogic.scrubForDisplay(e.getMessage());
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
