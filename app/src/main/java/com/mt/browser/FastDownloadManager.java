package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.URLUtil;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Multi-connection download engine.
 *
 * <p>Downloads are split into several HTTP Range requests that run in parallel and are
 * merged into one file afterwards. Servers without Range support automatically fall back
 * to a normal single-stream download. Completed files are written to the public Downloads
 * collection on Android 10+ (MediaStore) or to the Downloads folder on older releases.
 *
 * <p>Reliability rules:
 * <ul>
 *   <li>A range request must answer with 206; a 200 (server ignored Range) would corrupt
 *       the merged file, so it is rejected and retried as a whole-part failure.</li>
 *   <li>Each part is retried a few times; bytes written by a failed attempt are removed
 *       from the progress counter so percentages never exceed 100%.</li>
 *   <li>The merged file size is verified against the advertised length before it is saved.</li>
 *   <li>Free space is checked before the first byte is written.</li>
 * </ul>
 */
public final class FastDownloadManager {

    static final String TAG = "FastDownload";
    static final String PREFS = "fast_download_prefs";
    static final String KEY_TASKS = "tasks";
    static final String KEY_CONNECTIONS = "connections";
    static final String KEY_WIFI_ONLY = "wifi_only";
    static final String KEY_AUTO_RESUME = "auto_resume_interrupted";
    /**
     * Ids of tasks paused only because Wi-Fi-only is on and the current network
     * is metered. Kept in prefs (not the task table) so the pause reason
     * survives process death without a schema change; a paused task whose id is
     * absent here was paused by the user and must never auto-resume.
     */
    static final String KEY_WIFI_WAITING_IDS = "wifi_waiting_ids";
    static final String BROWSER_PREFS = "browser_settings";
    static final String KEY_DNT = "dnt";
    static final String WORK_ROOT = "fastdl_work";

    public static final int STATUS_QUEUED = DownloadLogic.STATUS_QUEUED;
    public static final int STATUS_RUNNING = DownloadLogic.STATUS_RUNNING;
    public static final int STATUS_PAUSED = DownloadLogic.STATUS_PAUSED;
    public static final int STATUS_COMPLETED = DownloadLogic.STATUS_COMPLETED;
    public static final int STATUS_FAILED = DownloadLogic.STATUS_FAILED;
    public static final int STATUS_CANCELED = DownloadLogic.STATUS_CANCELED;

    /** Why a task is {@link #STATUS_PAUSED}. */
    public static final int PAUSE_NONE = DownloadLogic.PAUSE_NONE;
    /** Paused by the user (per-task or pause all); never auto-resumes. */
    public static final int PAUSE_USER = DownloadLogic.PAUSE_USER;
    /** Held by Wi-Fi-only on a metered network; auto-resumes on unmetered Wi-Fi. */
    public static final int PAUSE_WIFI = DownloadLogic.PAUSE_WIFI;
    /** Held by the download schedule until its start window. */
    public static final int PAUSE_SCHEDULED = DownloadLogic.PAUSE_SCHEDULED;
    /** Was queued/running when the process died; Resume is manual by default. */
    public static final int PAUSE_INTERRUPTED = DownloadLogic.PAUSE_INTERRUPTED;
    /** Auto-paused on connectivity loss; auto-resumes when network returns. */
    public static final int PAUSE_NETWORK = DownloadLogic.PAUSE_NETWORK;

    /** User-facing task error values that the downloads screen translates. */
    public static final String ERROR_INTERRUPTED = "Interrupted";
    public static final String ERROR_CANCELED = "Canceled";
    public static final String ERROR_STORAGE = "Not enough storage space";
    public static final String ERROR_INCOMPLETE = "Incomplete download";
    public static final String ERROR_CORRUPT = "File corrupted (checksum mismatch)";
    /** Notice shown when partial bytes were discarded after a remote change. */
    public static final String NOTICE_REMOTE_CHANGED =
            "File changed on server - download restarted";

    static final long MIN_MULTI_BYTES = 1024L * 1024L;
    static final long MIN_PART_BYTES = 512L * 1024L;
    static final int BUFFER_SIZE = 64 * 1024;
    static final int MAX_TASKS = 100;
    static final int MAX_ATTEMPTS = 3;
    static final long RETRY_BASE_DELAY_MS = 400L;
    /** Headroom kept free on top of the payload itself. */
    static final long STORAGE_HEADROOM = 8L * 1024L * 1024L;

    static volatile FastDownloadManager instance;

    public interface Listener {
        void onDownloadsChanged();
    }

    public static final class Task {
        public final String id;
        public volatile String url;
        public volatile String fileName;
        public volatile String mimeType;
        public volatile String userAgent;
        public volatile String cookie;
        public volatile String referer;
        public volatile String fileUri;
        public volatile String error;
        public volatile long totalBytes;
        public volatile long speedBps;
        public volatile long createdAt;
        public volatile long finishedAt;
        public volatile int status = STATUS_QUEUED;
        public volatile int connections = 8;
        public volatile boolean cancelRequested;
        public volatile boolean pauseRequested;
        /** One of the {@code PAUSE_*} constants; meaningful while paused. */
        public volatile int pauseReason = PAUSE_NONE;
        /** Next scheduled start time while PAUSE_SCHEDULED, else 0. */
        public volatile long scheduledAt;
        /** Final URL after probe redirects; parts are fetched from here. */
        public volatile String finalUrl;
        public volatile String etag;
        public volatile String lastModified;
        /** SHA-256 hex of the completed file, computed before saving. */
        public volatile String sha256;
        /** Server-provided Content-MD5 (Base64), verified before saving. */
        public volatile String contentMd5;
        /** One-line notice for the list/detail (e.g. remote file changed). */
        public volatile String notice;
        /** Persisted part-offset snapshot ("1024,2048"); files stay truth. */
        public volatile String partOffsets;
        /**
         * Number of part files currently owned by this task (1 = single stream,
         * 2..16 = parallel ranges). Persisted so a process restart resumes the same
         * fixed part boundaries instead of rewriting the stored partial bytes.
         */
        public volatile int partsCount;
        /** Caller supplied a display name with its own extension; keep it if possible. */
        volatile boolean keepFileName;
        /**
         * Whether an empty in-memory cookie may be filled from the default profile's
         * CookieManager on retry/resume. Disabled for downloads started from private
         * tabs or with an explicitly captured cookie, so normal-profile cookies can
         * never leak into them after a pause or process restart.
         */
        volatile boolean allowGlobalCookieFallback = true;
        /** Bumped on pause/cancel/resume/retry so stale worker threads can't touch state. */
        volatile int runToken;
        /** True while a worker owns the on-disk files. Guarded by synchronized(task). */
        boolean workerRunning;

        /** Extra request headers (Origin, Authorization, ...); memory-only, never persisted. */
        final Map<String, String> extraHeaders = new LinkedHashMap<>();

        final AtomicLong downloaded = new AtomicLong(0);
        final List<Call> calls = new CopyOnWriteArrayList<>();

        Task(@NonNull String id, @NonNull String url, @NonNull String fileName,
             @Nullable String mimeType, @Nullable String userAgent,
             @Nullable String cookie, @Nullable String referer, int connections) {
            this.id = id;
            this.url = url;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.userAgent = userAgent;
            this.cookie = cookie;
            this.referer = referer;
            this.connections = connections;
            this.createdAt = System.currentTimeMillis();
        }

        public long getDownloadedBytes() {
            return downloaded.get();
        }

        public int getProgressPercent() {
            if (totalBytes <= 0) {
                return -1;
            }
            return (int) Math.min(100, downloaded.get() * 100 / totalBytes);
        }

        public boolean isActive() {
            return status == STATUS_QUEUED || status == STATUS_RUNNING || status == STATUS_PAUSED;
        }

        /** True when the task is waiting for / using the network right now. */
        public boolean isRunningOrQueued() {
            int s = status;
            return s == STATUS_QUEUED || s == STATUS_RUNNING;
        }

        public boolean isPaused() {
            return status == STATUS_PAUSED;
        }

        /** True when Wi-Fi-only is holding this task for an unmetered network. */
        public boolean isWaitingForWifi() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_WIFI;
        }

        public boolean isScheduled() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_SCHEDULED;
        }

        public boolean isInterrupted() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_INTERRUPTED;
        }

        public boolean isWaitingForNetwork() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_NETWORK;
        }

        /** Adds (or subtracts) counted bytes without ever going below zero. */
        void adjustDownloaded(long delta) {
            while (true) {
                long current = downloaded.get();
                long next = Math.max(0, current + delta);
                if (downloaded.compareAndSet(current, next)) {
                    return;
                }
            }
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("url", url);
                o.put("fileName", fileName);
                o.put("mimeType", mimeType == null ? "" : mimeType);
                o.put("userAgent", userAgent == null ? "" : userAgent);
                // Cookie and extraHeaders stay in memory only (never persisted); they
                // are re-fetched on resume/retry after a process restart.
                o.put("referer", referer == null ? "" : referer);
                o.put("finalUrl", finalUrl == null ? "" : finalUrl);
                o.put("etag", etag == null ? "" : etag);
                o.put("lastModified", lastModified == null ? "" : lastModified);
                o.put("fileUri", fileUri == null ? "" : fileUri);
                o.put("error", error == null ? "" : error);
                o.put("totalBytes", totalBytes);
                o.put("downloaded", downloaded.get());
                o.put("createdAt", createdAt);
                o.put("finishedAt", finishedAt);
                o.put("status", status);
                o.put("connections", connections);
                o.put("partsCount", partsCount);
                o.put("keepFileName", keepFileName);
                o.put("cookieFallback", allowGlobalCookieFallback);
                o.put("pauseReason", pauseReason);
                o.put("scheduledAt", scheduledAt);
                o.put("sha256", sha256 == null ? "" : sha256);
                o.put("contentMd5", contentMd5 == null ? "" : contentMd5);
                o.put("notice", notice == null ? "" : notice);
                o.put("partOffsets", partOffsets == null ? "" : partOffsets);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Task fromJson(JSONObject o, boolean autoResumeInterrupted) {
            String id = o.optString("id", UUID.randomUUID().toString());
            String url = o.optString("url", "");
            String name = o.optString("fileName", "download");
            Task t = new Task(id, url, name,
                    emptyToNull(o.optString("mimeType", "")),
                    emptyToNull(o.optString("userAgent", "")),
                    null, // never restore a persisted cookie (older versions stored one)
                    emptyToNull(o.optString("referer", "")),
                    o.optInt("connections", 8));
            String restoredFinal = emptyToNull(o.optString("finalUrl", ""));
            t.finalUrl = restoredFinal != null && isHttpUrl(restoredFinal)
                    ? restoredFinal : null;
            t.etag = emptyToNull(o.optString("etag", ""));
            t.lastModified = emptyToNull(o.optString("lastModified", ""));
            t.sha256 = emptyToNull(o.optString("sha256", ""));
            t.contentMd5 = emptyToNull(o.optString("contentMd5", ""));
            t.notice = emptyToNull(o.optString("notice", ""));
            t.partOffsets = emptyToNull(o.optString("partOffsets", ""));
            t.keepFileName = o.optBoolean("keepFileName", false);
            t.allowGlobalCookieFallback = o.optBoolean("cookieFallback", true);
            t.partsCount = Math.max(0, Math.min(16, o.optInt("partsCount", 0)));
            t.fileUri = emptyToNull(o.optString("fileUri", ""));
            t.error = emptyToNull(o.optString("error", ""));
            // Legacy rows from the removed video-download feature (kind 1)
            // cannot run any more: unfinished ones load as failed below.
            boolean legacyKind = o.optInt("kind", 0) != 0;
            t.totalBytes = o.optLong("totalBytes", -1);
            t.downloaded.set(o.optLong("downloaded", 0));
            t.createdAt = o.optLong("createdAt", System.currentTimeMillis());
            t.finishedAt = o.optLong("finishedAt", 0);
            int restoredStatus = o.optInt("status", STATUS_FAILED);
            if (legacyKind && restoredStatus != STATUS_COMPLETED
                    && restoredStatus != STATUS_CANCELED) {
                restoredStatus = STATUS_FAILED;
                t.error = ERROR_INTERRUPTED;
                t.speedBps = 0;
            }
            // Unfinished work survives a process restart with its part files.
            // Queued/running tasks were interrupted: Paused/Interrupted with a
            // manual Resume by default, auto-resumed only when the user opted in.
            int[] restored = DownloadLogic.restoredState(restoredStatus,
                    o.optInt("pauseReason", PAUSE_USER), autoResumeInterrupted);
            t.status = restored[0];
            t.pauseReason = restored[1];
            t.speedBps = 0;
            t.scheduledAt = t.pauseReason == PAUSE_SCHEDULED
                    ? o.optLong("scheduledAt", 0L) : 0L;
            return t;
        }

        @Nullable
        private static String emptyToNull(String value) {
            return value == null || value.isEmpty() ? null : value;
        }
    }

    final Context appContext;
    final SharedPreferences prefs;
    final DownloadStore store;
    final Handler mainHandler = new Handler(Looper.getMainLooper());
    final Map<String, Task> tasks = new LinkedHashMap<>();
    final List<Listener> listeners = new CopyOnWriteArrayList<>();
    final AtomicBoolean notifyPending = new AtomicBoolean(false);

    /** At most 3 downloads run at once; the rest stay QUEUED. */
    final ExecutorService controlPool = new ThreadPoolExecutor(
            3, 3, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_TASKS),
            new ThreadPoolExecutor.AbortPolicy());
    /** Shared bounded part pool: 3 tasks x up to 16 connections, queued beyond that. */
    final ExecutorService ioPool = new ThreadPoolExecutor(
            16, 16, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
            new ThreadPoolExecutor.AbortPolicy());
    volatile long lastServiceEnsureAt = 0;
    volatile boolean wifiOnly;
    final SmartDownload.TokenBucket speedBucket = new SmartDownload.TokenBucket();
    final Object wifiWaitingLock = new Object();
    ConnectivityManager.NetworkCallback networkCallback;
    final Runnable networkEvaluateRunnable = this::evaluateNetworkForWifiOnly;
    final ScheduledExecutorService monitorPool =
            Executors.newSingleThreadScheduledExecutor();

    final OkHttpClient http = new OkHttpClient.Builder()
            // The request tag carries the original host; credentials captured for
            // that host must not follow a redirect to a different host.
            .addNetworkInterceptor(chain -> {
                Request request = chain.request();
                Object tag = request.tag();
                if (tag instanceof String
                        && !((String) tag).equalsIgnoreCase(request.url().host())
                        && (request.header("Cookie") != null
                        || request.header("Authorization") != null)) {
                    request = request.newBuilder()
                            .removeHeader("Cookie")
                            .removeHeader("Authorization")
                            .build();
                }
                return chain.proceed(request);
            })
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build();

    private FastDownloadManager(@NonNull Context context) {
        appContext = context.getApplicationContext();
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false);
        speedBucket.setRate(prefs.getLong("speed_limit_bps", 0L));
        store = new DownloadStore(appContext);
        loadTasks();
        applyPersistedWifiWaiting();
        reconcileWorkState();
        cleanupStaleWorkDirs();
        // Publish the singleton first, then re-schedule queued/running tasks that
        // survived a process restart (user-paused tasks stay paused, failed tasks
        // keep their part files for Retry, Wi-Fi-held tasks follow Wi-Fi-only).
        registerNetworkCallback();
        mainHandler.post(this::resumeRecoveredTasks);
        // Interrupted downloads wait for a manual Resume; surface them in a
        // notification with a Resume action instead of silently sitting paused.
        for (Task task : getTasks()) {
            if (task.isInterrupted()) {
                mainHandler.post(this::ensureService);
                break;
            }
        }
        if (isScheduleEnabled()) {
            armScheduleAlarm();
        }
    }

    @NonNull
    public static FastDownloadManager get(@NonNull Context context) {
        FastDownloadManager local = instance;
        if (local == null) {
            synchronized (FastDownloadManager.class) {
                local = instance;
                if (local == null) {
                    local = new FastDownloadManager(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    // ------------------------------------------------------------------
    // Settings / listeners
    // ------------------------------------------------------------------

    public int getConnections() {
        return Math.max(1, Math.min(16, prefs.getInt(KEY_CONNECTIONS, 8)));
    }

    /** Auto-resume interrupted downloads after process death (default off). */
    public boolean isAutoResumeInterrupted() {
        return prefs.getBoolean(KEY_AUTO_RESUME, false);
    }

    public void setAutoResumeInterrupted(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_RESUME, enabled).apply();
        notifyChanged();
    }

    public void setConnections(int connections) {
        prefs.edit().putInt(KEY_CONNECTIONS, Math.max(1, Math.min(16, connections))).apply();
        notifyChanged();
    }

    final DownloadGate gate = new DownloadGate(this);

    public boolean isWifiOnly() { return gate.isWifiOnly(); }
    public int setWifiOnly(boolean enabled) { return gate.setWifiOnly(enabled); }
    public boolean isFolderByType() { return gate.isFolderByType(); }
    public void setFolderByType(boolean v) { gate.setFolderByType(v); }
    public long speedLimitBps() { return gate.speedLimitBps(); }
    public void setSpeedLimitBps(long bps) { gate.setSpeedLimitBps(bps); }
    public boolean isScheduleEnabled() { return gate.isScheduleEnabled(); }
    public int scheduleStartHour() { return gate.scheduleStartHour(); }
    public int scheduleStartMinute() { return gate.scheduleStartMinute(); }
    public int scheduleEndHour() { return gate.scheduleEndHour(); }
    public int scheduleEndMinute() { return gate.scheduleEndMinute(); }
    public void setSchedule(boolean enabled, int sh, int sm, int eh, int em) {
        gate.setSchedule(enabled, sh, sm, eh, em);
    }
    public boolean isInScheduleWindow() { return gate.isInScheduleWindow(); }
    public long nextScheduleStart() { return gate.nextScheduleStart(); }
    void armScheduleAlarm() { gate.armScheduleAlarm(); }
    public void onScheduleAlarm() { gate.onScheduleAlarm(); }
    public boolean isWifiOnlySatisfied() { return gate.isWifiOnlySatisfied(); }
    public boolean shouldWaitForWifi() { return gate.shouldWaitForWifi(); }
    public boolean isWaitingForWifi(@Nullable String id) {
        return gate.isWaitingForWifi(id);
    }
    public int getWaitingForWifiCount() { return gate.getWaitingForWifiCount(); }
    void registerNetworkCallback() { gate.registerNetworkCallback(); }
    int resumeWifiWaiting() { return gate.resumeWifiWaiting(); }
    void applyPersistedWifiWaiting() { gate.applyPersistedWifiWaiting(); }
    void setWifiWaitingPersisted(@NonNull String id, boolean waiting) {
        gate.setWifiWaitingPersisted(id, waiting);
    }
    void evaluateNetworkForWifiOnly() { gate.evaluateNetworkForWifiOnly(); }
    boolean isOnline() { return gate.isOnline(); }
    int resumeNetworkWaiting() { return gate.resumeNetworkWaiting(); }
    Set<String> readWifiWaitingIds() { return gate.readWifiWaitingIds(); }
    void writeWifiWaitingIds(@NonNull Set<String> ids) { gate.writeWifiWaitingIds(ids); }


    public void addListener(@NonNull Listener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(@NonNull Listener listener) {
        listeners.remove(listener);
    }

    @NonNull
    public List<Task> getTasks() {
        synchronized (tasks) {
            return new ArrayList<>(tasks.values());
        }
    }

    @Nullable
    public Task getTask(@Nullable String id) {
        if (id == null) {
            return null;
        }
        synchronized (tasks) {
            return tasks.get(id);
        }
    }

    /** Number of downloads that need the foreground service right now (queued/running). */
    public int getActiveCount() {
        int count = 0;
        for (Task task : getTasks()) {
            if (task.isRunningOrQueued()) {
                count++;
            }
        }
        return count;
    }

    public long getTotalSpeed() {
        long speed = 0;
        for (Task task : getTasks()) {
            if (task.status == STATUS_RUNNING) {
                speed += Math.max(0, task.speedBps);
            }
        }
        return speed;
    }

    // ------------------------------------------------------------------
    // Public actions
    // ------------------------------------------------------------------

    final DownloadControls controls = new DownloadControls(this);

    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer) {
        return controls.startDownload(url, userAgent, contentDisposition, mimeType, referer);
    }
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie) {
        return controls.startDownload(url, userAgent, contentDisposition, mimeType, referer,
                extraHeaders, forcedName, forcedCookie);
    }
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie,
                              boolean allowGlobalCookieFallback) {
        return controls.startDownload(url, userAgent, contentDisposition, mimeType, referer,
                extraHeaders, forcedName, forcedCookie, allowGlobalCookieFallback);
    }
    /** Existing task with the same URL+file name, for the duplicate dialog. */
    @Nullable
    public Task findDuplicate(@NonNull String url, @Nullable String fileName) {
        return controls.findDuplicate(url, fileName);
    }
    /** Starts a fresh copy even when a duplicate exists (re-download). */
    @Nullable
    public Task startDownloadForceNew(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie,
                              boolean allowGlobalCookieFallback) {
        return controls.startDownloadForceNew(url, userAgent, contentDisposition, mimeType,
                referer, extraHeaders, forcedName, forcedCookie, allowGlobalCookieFallback);
    }
    /** Renames a completed download's file + record. False when not possible. */
    public boolean renameCompleted(@Nullable String id, @Nullable String newName) {
        return controls.renameCompleted(id, newName);
    }
    /** Deletes a completed download's file and its record. */
    public void deleteFileAndRecord(@Nullable String id) {
        controls.deleteFileAndRecord(id);
    }
    public boolean pause(@Nullable String id) { return controls.pause(id); }
    public boolean resume(@Nullable String id) { return controls.resume(id); }
    public int pauseAll() { return controls.pauseAll(); }
    public int resumeAll() { return controls.resumeAll(); }
    int pauseActiveInternal(int reason) { return controls.pauseActiveInternal(reason); }
    public void cancel(@Nullable String id) { controls.cancel(id); }
    public void cancelAll() { controls.cancelAll(); }
    public void remove(@Nullable String id) { controls.remove(id); }
    @Nullable
    public Task retry(@Nullable String id) { return controls.retry(id); }
    public void clearFinished() { controls.clearFinished(); }
    public void shutdown() { controls.shutdown(); }

    // Download execution
    // ------------------------------------------------------------------
    final DownloadEngine engine = new DownloadEngine(this);

    boolean enqueueRun(@NonNull Task task) { return engine.enqueueRun(task); }
    static boolean isStale(@NonNull Task task, int token) {
        return DownloadEngine.isStale(task, token);
    }
    void fail(@NonNull Task task, @NonNull String message) { engine.fail(task, message); }
    void deleteSaved(@NonNull Uri saved) { engine.deleteSaved(saved); }

    final DownloadSaver saver = new DownloadSaver(this);

    void mergeParts(@NonNull Task task, int token, @NonNull File dir,
                    @NonNull File merged, int expectedParts) throws IOException {
        saver.mergeParts(task, token, dir, merged, expectedParts);
    }
    Uri saveToDownloads(@NonNull Task task, int token, @NonNull File source)
            throws IOException {
        return saver.saveToDownloads(task, token, source);
    }

    final DownloadWorkFiles workFiles = new DownloadWorkFiles(this);

    File workRoot() { return workFiles.workRoot(); }
    File workDir(@NonNull Task task) { return workFiles.workDir(task); }
    void deleteWorkDir(@NonNull Task task) { workFiles.deleteWorkDir(task); }
    void resetWorkDir(@NonNull File dir, @NonNull Task task) {
        workFiles.resetWorkDir(dir, task);
    }
    static long partBytes(@Nullable File dir) { return DownloadWorkFiles.partBytes(dir); }
    static int partIndex(@Nullable String name) { return DownloadWorkFiles.partIndex(name); }
    static int inferLegacyPartsCount(@NonNull File dir, long total) {
        return DownloadWorkFiles.inferLegacyPartsCount(dir, total);
    }
    void pruneExtraParts(@NonNull File dir, int parts) {
        workFiles.pruneExtraParts(dir, parts);
    }
    static long clampToTotal(@NonNull Task task, long bytes) {
        return DownloadWorkFiles.clampToTotal(task, bytes);
    }
    void cleanupStaleWorkDirs() { workFiles.cleanupStaleWorkDirs(); }
    void resumeRecoveredTasks() { workFiles.resumeRecoveredTasks(); }
    static String normalizeValidator(@NonNull String v) {
        return DownloadWorkFiles.normalizeValidator(v);
    }
    static boolean validatorChanged(@Nullable String a, @Nullable String b) {
        return DownloadWorkFiles.validatorChanged(a, b);
    }
    static String firstValidator(@NonNull Task task) {
        return DownloadWorkFiles.firstValidator(task);
    }
    static long parseRangeTotal(@Nullable String r) {
        return DownloadWorkFiles.parseRangeTotal(r);
    }
    static void cancelCalls(@NonNull List<Call> calls) {
        DownloadWorkFiles.cancelCalls(calls);
    }
    static void cancelCalls(@NonNull Task task) { DownloadWorkFiles.cancelCalls(task); }
    boolean hasEnoughSpace(long total, long downloaded, boolean multiPart) {
        return workFiles.hasEnoughSpace(total, downloaded, multiPart);
    }
    String storageError(long total, long downloaded, boolean multiPart) {
        return workFiles.storageError(total, downloaded, multiPart);
    }
    Request.Builder baseRequest(@NonNull Task task) { return workFiles.baseRequest(task); }
    static Map<String, String> sanitizeExtraHeaders(
            @Nullable Map<String, String> headers) {
        return DownloadWorkFiles.sanitizeExtraHeaders(headers);
    }

    final DownloadPersistence persistence = new DownloadPersistence(this);

    void loadTasks() { persistence.loadTasks(); }
    void saveTask(@NonNull Task task) { persistence.saveTask(task); }
    void deleteTask(@Nullable String id) { persistence.deleteTask(id); }
    void reconcileWorkState() { persistence.reconcileWorkState(); }
    void pruneLocked() { persistence.pruneLocked(); }
    void ensureService() { persistence.ensureService(); }
    void notifyChanged() { persistence.notifyChanged(); }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    static boolean isHttpUrl(@Nullable String url) {
        return DownloadFileHelpers.isHttpUrl(url);
    }
    static String hostOf(@Nullable String url) { return DownloadFileHelpers.hostOf(url); }
    static String cleanHeader(@NonNull String v) { return DownloadFileHelpers.cleanHeader(v); }
    static String cleanMime(@Nullable String m) { return DownloadFileHelpers.cleanMime(m); }
    static long parseRangeStart(@Nullable String r) {
        return DownloadFileHelpers.parseRangeStart(r);
    }
    static String describe(@NonNull Exception e) { return DownloadFileHelpers.describe(e); }
    static boolean hasFileExtension(@Nullable String n) {
        return DownloadFileHelpers.hasFileExtension(n);
    }
    static String sanitizeFileName(@Nullable String i) {
        return DownloadFileHelpers.sanitizeFileName(i);
    }
    static String truncateUtf8(@NonNull String n, int max) {
        return DownloadFileHelpers.truncateUtf8(n, max);
    }
    static File uniqueFile(@NonNull File dir, @NonNull String name) throws IOException {
        return DownloadFileHelpers.uniqueFile(dir, name);
    }
    static String guessMime(@NonNull String n) { return DownloadFileHelpers.guessMime(n); }
    static void deleteQuietly(@Nullable File f) { DownloadFileHelpers.deleteQuietly(f); }
    static void deleteRecursive(@Nullable File f) { DownloadFileHelpers.deleteRecursive(f); }

    static final class Probe {
        final long totalBytes;
        final boolean rangeSupported;
        @Nullable final String finalUrl;
        @Nullable final String etag;
        @Nullable final String lastModified;
        @Nullable final String contentDisposition;
        @Nullable final String mimeType;
        @Nullable final String contentMd5;

        Probe(long totalBytes, boolean rangeSupported, @Nullable String finalUrl,
              @Nullable String etag, @Nullable String lastModified,
              @Nullable String contentDisposition, @Nullable String mimeType,
              @Nullable String contentMd5) {
            this.totalBytes = totalBytes;
            this.rangeSupported = rangeSupported;
            this.finalUrl = finalUrl;
            this.etag = etag;
            this.lastModified = lastModified;
            this.contentDisposition = contentDisposition;
            this.mimeType = mimeType;
            this.contentMd5 = contentMd5;
        }
    }

    /** Signals that a server ignored a Range request (answered 200 instead of 206). */
    static final class RangeUnsupportedException extends IOException {
        RangeUnsupportedException(String message) {
            super(message);
        }
    }
}
